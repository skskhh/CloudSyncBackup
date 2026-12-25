package com.cloudsync.backup.data.storage

import com.cloudsync.backup.data.db.RemoteConnectionEntity
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.data.model.SftpAuthType
import com.cloudsync.backup.transfer.ActiveIoRegistry
import com.cloudsync.backup.transfer.CancellableIo
import com.cloudsync.backup.transfer.IoScope
import com.cloudsync.backup.transfer.StreamCopy
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpATTRS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SFTP backend (JSch) with TOFU SSH host-key verification and single-stream exclusivity.
 */
class SftpStorageClient(private val conn: RemoteConnectionEntity) : StorageClient {
    override val isRemote = true
    override val isServerSideCopyAtomic = false
    override val isServerSideMoveAtomic = true
    override val supportsAtomicDirectoryMove = true

    @Volatile
    private var session: Session? = null
    @Volatile
    private var channel: ChannelSftp? = null
    private val connLock = Any()

    /** Exclusive access to [channel]. Held across the lifetime of any open get/put stream. */
    private val ioPermit = Semaphore(1, true)

    private fun disconnectInternal() {
        val ch: ChannelSftp?
        val s: Session?
        synchronized(connLock) {
            ch = channel
            s = session
            channel = null
            session = null
        }
        runCatching { ch?.quit() }
        runCatching { ch?.disconnect() }
        runCatching { s?.disconnect() }
    }

    private fun createConnectedSession(): Session {
        val jsch = JSch()
        var untrustedHostError: SftpUntrustedHostException? = null
        jsch.setHostKeyRepository(
            SftpHostTrustStore.createRepository(
                host = conn.host,
                port = conn.port,
                entityKnownKey = conn.sftpKnownHostKey,
                onUntrusted = { err -> untrustedHostError = err }
            )
        )

        if (conn.sftpAuthType == SftpAuthType.PRIVATE_KEY && conn.privateKey.isNotBlank()) {
            val pass = conn.privateKeyPassphrase.ifBlank { null }
            jsch.addIdentity(
                conn.username,
                conn.privateKey.toByteArray(Charsets.UTF_8),
                null,
                pass?.toByteArray(Charsets.UTF_8)
            )
        }
        val s = jsch.getSession(conn.username, conn.host.trim(), conn.port)
        if (conn.sftpAuthType == SftpAuthType.PASSWORD) {
            s.setPassword(conn.password)
        }
        val props = java.util.Properties()
        props["StrictHostKeyChecking"] = "yes"
        s.setConfig(props)
        s.timeout = 15000
        try {
            s.connect(15000)
            return s
        } catch (e: JSchException) {
            runCatching { s.disconnect() }
            untrustedHostError?.let { throw it }
            throw e
        } catch (t: Throwable) {
            runCatching { s.disconnect() }
            throw t
        }
    }

    private fun connect(): ChannelSftp {
        // Always close any half-dead session/channel first so reconnect never leaks SSH threads.
        disconnectInternal()
        val s = createConnectedSession()
        try {
            val ch = s.openChannel("sftp") as ChannelSftp
            ch.connect(15000)
            synchronized(connLock) {
                session = s
                channel = ch
            }
            return ch
        } catch (t: Throwable) {
            runCatching { s.disconnect() }
            throw t
        }
    }

    private fun ensureChannel(): ChannelSftp {
        synchronized(connLock) {
            val existingSession = session
            val existingChannel = channel
            if (existingSession != null && existingSession.isConnected &&
                existingChannel != null && existingChannel.isConnected
            ) {
                return existingChannel
            }
        }
        return connect()
    }

    private suspend inline fun <T> withChannel(crossinline block: (ChannelSftp) -> T): T {
        currentCoroutineContext().ensureActive()
        runInterruptible(Dispatchers.IO) { ioPermit.acquire() }
        try {
            currentCoroutineContext().ensureActive()
            return withContext(Dispatchers.IO) { block(ensureChannel()) }
        } finally {
            ioPermit.release()
        }
    }

    override suspend fun testConnection() = withContext(Dispatchers.IO) {
        withChannel { it.pwd() }
        Unit
    }

    override suspend fun list(path: String): List<FileItem> = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()[Job]
        withChannel { ch ->
            if (job?.isActive == false) {
                throw CancellationException("SFTP directory listing cancelled")
            }
            val target = path.ifBlank { "/" }
            val items = mutableListOf<FileItem>()
            val aborted = AtomicBoolean(false)
            ch.ls(
                target,
                object : ChannelSftp.LsEntrySelector {
                    override fun select(entry: ChannelSftp.LsEntry): Int {
                        val attrs = entry.attrs
                        return selectEntryOrAbort(
                            targetDir = target,
                            filename = entry.filename,
                            isDir = attrs.isDir,
                            size = attrs.size,
                            mTimeSec = attrs.mTime,
                            isActive = { job?.isActive != false },
                            aborted = aborted,
                            onItem = { items.add(it) }
                        )
                    }
                }
            )
            if (aborted.get() || job?.isActive == false) {
                throw CancellationException("SFTP directory listing cancelled")
            }
            items.sortedWith(compareByDescending<FileItem> { it.isDirectory }.thenBy { it.name.lowercase() })
        }
    }

    override suspend fun mkdir(path: String) = withContext(Dispatchers.IO) {
        val normalized = path.trim()
        if (normalized.isEmpty() || normalized == "/") return@withContext
        withChannel { ch ->
            mkdirRecursiveInternal(ch, normalized)
        }
    }

    private fun mkdirRecursiveInternal(ch: ChannelSftp, path: String) {
        val isAbsolute = path.startsWith("/")
        val segments = path.split('/').filter { it.isNotEmpty() }
        var current = if (isAbsolute) "" else "."
        for ((idx, seg) in segments.withIndex()) {
            current = when {
                current.isEmpty() -> "/$seg"
                current == "." -> seg
                else -> "$current/$seg"
            }
            val existsAsDir = try {
                ch.lstat(current).isDir
            } catch (_: Exception) {
                false
            }
            if (!existsAsDir) {
                try {
                    ch.mkdir(current)
                } catch (e: Exception) {
                    val nowDir = try { ch.lstat(current).isDir } catch (_: Exception) { false }
                    if (!nowDir && idx == segments.lastIndex) {
                        throw e
                    }
                }
            }
        }
    }

    override suspend fun delete(path: String, isDirectory: Boolean): Unit = withContext(Dispatchers.IO) {
        withChannel { ch ->
            deleteRecursive(ch, path, isDirectory)
        }
    }

    private fun deleteRecursive(ch: ChannelSftp, path: String, isDirectory: Boolean) {
        if (isDirectory) {
            val children = try {
                ch.ls(path)
            } catch (_: Exception) {
                emptyList<Any>()
            }
            @Suppress("UNCHECKED_CAST")
            (children as List<ChannelSftp.LsEntry>).forEach {
                if (it.filename != "." && it.filename != "..") {
                    deleteRecursive(ch, joinPath(path, it.filename), it.attrs.isDir)
                }
            }
            ch.rmdir(path)
        } else {
            ch.rm(path)
        }
    }

    override suspend fun rename(path: String, newName: String): String = withContext(Dispatchers.IO) {
        val validName = StorageClient.validateSingleEntryName(newName)
        val trimmed = path.trimEnd('/')
        val slashIdx = trimmed.lastIndexOf('/')
        val newPath = when {
            slashIdx < 0 -> validName
            slashIdx == 0 -> "/$validName"
            else -> "${trimmed.substring(0, slashIdx)}/$validName"
        }
        if (newPath == trimmed) return@withContext newPath
        withChannel { ch ->
            val dstExists = try {
                ch.lstat(newPath)
                true
            } catch (_: Exception) {
                false
            }
            if (dstExists) {
                throw IOException("目标名称已存在：$validName")
            }
            ch.rename(path, newPath)
        }
        newPath
    }

    override suspend fun exists(path: String): Boolean = withContext(Dispatchers.IO) {
        try {
            withChannel { it.lstat(path) }
            true
        } catch (_: Exception) {
            false
        }
    }

    override suspend fun readText(path: String): String = withContext(Dispatchers.IO) {
        withChannel { ch ->
            ch.get(path).use { it.readBytes().toString(Charsets.UTF_8) }
        }
    }

    override suspend fun writeText(path: String, content: String) = withContext(Dispatchers.IO) {
        withChannel { ch ->
            ch.put(content.byteInputStream(Charsets.UTF_8), path)
        }
        Unit
    }

    override suspend fun openInputStream(path: String): InputStream {
        val ioScope = ActiveIoRegistry.currentScope()
        return openLockedInput(path, ioScope)
    }

    override suspend fun openOutputStream(path: String): OutputStream {
        val ioScope = ActiveIoRegistry.currentScope()
        return openLockedOutput(path, ioScope)
    }

    override suspend fun writeStream(
        path: String,
        input: InputStream,
        contentLength: Long,
        sourceModifiedAt: Long,
        onBytesWritten: (Long) -> Unit
    ) {
        val ioScope = ActiveIoRegistry.currentScope()
        withContext(Dispatchers.IO) {
            openLockedOutput(path, ioScope).use { output ->
                StreamCopy.copy(input, output, onBytesWritten)
            }
            if (sourceModifiedAt > 0L) {
                try {
                    withChannel { it.setMtime(path, (sourceModifiedAt / 1000L).toInt()) }
                } catch (_: Exception) { }
            }
        }
    }

    private suspend fun openLockedInput(path: String, ioScope: IoScope): InputStream {
        runInterruptible(Dispatchers.IO) { ioPermit.acquire() }
        val raw: InputStream = try {
            withContext(Dispatchers.IO) { ensureChannel().get(path) }
        } catch (t: Throwable) {
            ioPermit.release()
            throw t
        }
        val locked = LockedInputStream(raw, ioPermit, ::disconnectInternal)
        ActiveIoRegistry.register(locked, ioScope)
        return locked
    }

    private suspend fun openLockedOutput(path: String, ioScope: IoScope): OutputStream {
        runInterruptible(Dispatchers.IO) { ioPermit.acquire() }
        val raw: OutputStream = try {
            withContext(Dispatchers.IO) { ensureChannel().put(path) }
        } catch (t: Throwable) {
            ioPermit.release()
            throw t
        }
        val locked = LockedOutputStream(raw, ioPermit, ::disconnectInternal)
        ActiveIoRegistry.register(locked, ioScope)
        return locked
    }

    override suspend fun stat(path: String): FileItem? = withContext(Dispatchers.IO) {
        try {
            val attrs: SftpATTRS = withChannel { it.lstat(path) }
            FileItem(
                name = path.trimEnd('/').substringAfterLast('/'),
                path = path,
                isDirectory = attrs.isDir,
                size = attrs.size,
                modifiedAt = (attrs.mTime.toLong() and 0xFFFFFFFFL) * 1000L,
                isRemote = true
            )
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun getStreamableUrl(path: String): String? = null

    override suspend fun copy(
        srcPath: String, destPath: String, isDirectory: Boolean,
        onBytesWritten: (Long) -> Unit
    ) {
        val ioScope = ActiveIoRegistry.currentScope()
        withContext(Dispatchers.IO) {
            if (srcPath.trimEnd('/') == destPath.trimEnd('/')) return@withContext
            if (isDirectory) {
                mkdir(destPath)
                for (child in list(srcPath)) {
                    currentCoroutineContext().ensureActive()
                    copy(child.path, joinPath(destPath, child.name), child.isDirectory, onBytesWritten)
                }
                return@withContext
            }
            runInterruptible(Dispatchers.IO) { ioPermit.acquire() }
            val cancelled = AtomicBoolean(false)
            var readChannel: ChannelSftp? = null
            var fallbackSession: Session? = null
            val handle = CancellableIo {
                cancelled.set(true)
                runCatching { readChannel?.disconnect() }
                runCatching { fallbackSession?.disconnect() }
                disconnectInternal()
            }
            ActiveIoRegistry.register(handle, ioScope)
            try {
                val writeCh = ensureChannel()
                // Open a dedicated secondary read channel (multiplexed over the active SSH session
                // when MaxSessions > 1, or falling back to a standalone SSH session) so we stream
                // 64 KB chunks directly in RAM with 0 bytes of phone disk usage and live progress!
                val readCh: ChannelSftp = try {
                    val activeSess = synchronized(connLock) { session }
                        ?: throw JSchException("No active SSH session")
                    (activeSess.openChannel("sftp") as ChannelSftp).apply { connect(15000) }
                } catch (_: Exception) {
                    val dedicated = createConnectedSession()
                    fallbackSession = dedicated
                    (dedicated.openChannel("sftp") as ChannelSftp).apply { connect(15000) }
                }
                readChannel = readCh

                val dstParent = destPath.trimEnd('/').substringBeforeLast('/', "")
                if (dstParent.isNotEmpty() && dstParent != "/") {
                    mkdirRecursiveInternal(writeCh, dstParent)
                }

                val srcMtimeSeconds = try { readCh.lstat(srcPath).mTime } catch (_: Exception) { -1 }
                val destExisted = try { writeCh.lstat(destPath); true } catch (_: Exception) { false }
                val writeTarget = if (destExisted) {
                    val parent = destPath.substringBeforeLast('/', "")
                    val name = destPath.substringAfterLast('/')
                    val part = ".cloudsync_part_${System.nanoTime()}_$name"
                    if (parent.isEmpty()) part else "$parent/$part"
                } else {
                    destPath
                }

                try {
                    if (cancelled.get()) throw IOException("copy cancelled")
                    readCh.get(srcPath).use { rawIn ->
                        writeCh.put(writeTarget).use { rawOut ->
                            val buffer = ByteArray(StreamCopy.BUFFER_SIZE)
                            var total = 0L
                            while (true) {
                                if (cancelled.get()) throw IOException("copy cancelled")
                                val read = rawIn.read(buffer)
                                if (read == -1) break
                                if (cancelled.get()) throw IOException("copy cancelled")
                                rawOut.write(buffer, 0, read)
                                total += read
                                onBytesWritten(total)
                            }
                            rawOut.flush()
                        }
                    }
                    if (writeTarget != destPath) {
                        runCatching { writeCh.rm(destPath) }
                        writeCh.rename(writeTarget, destPath)
                    }
                    if (srcMtimeSeconds >= 0) {
                        try { writeCh.setMtime(destPath, srcMtimeSeconds) } catch (_: Exception) { }
                    }
                } catch (t: Throwable) {
                    if (writeTarget != destPath) {
                        runCatching { writeCh.rm(writeTarget) }
                    } else if (!destExisted) {
                        runCatching { writeCh.rm(destPath) }
                    }
                    throw t
                }
            } finally {
                runCatching { readChannel?.quit() }
                runCatching { readChannel?.disconnect() }
                runCatching { fallbackSession?.disconnect() }
                ActiveIoRegistry.unregister(handle)
                ioPermit.release()
            }
        }
    }

    override suspend fun move(
        srcPath: String, destPath: String, isDirectory: Boolean,
        onBytesWritten: (Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        if (srcPath.trimEnd('/') == destPath.trimEnd('/')) return@withContext
        val dstParent = destPath.trimEnd('/').substringBeforeLast('/', "")
        try {
            withChannel { ch ->
                if (dstParent.isNotEmpty() && dstParent != "/") {
                    mkdirRecursiveInternal(ch, dstParent)
                }
                // SFTP rename fails on many servers if target already exists; remove existing file first.
                if (!isDirectory) {
                    runCatching { ch.rm(destPath) }
                }
                ch.rename(srcPath, destPath)
            }
        } catch (_: Exception) {
            copy(srcPath, destPath, isDirectory, onBytesWritten)
            delete(srcPath, isDirectory)
        }
        Unit
    }

    override fun close() {
        disconnectInternal()
    }

    private class LockedInputStream(
        inner: InputStream,
        private val permit: Semaphore,
        private val onForceAbortChannel: () -> Unit
    ) : FilterInputStream(inner), CancellableIo {
        private val closed = AtomicBoolean(false)
        private val aborted = AtomicBoolean(false)
        @Volatile
        private var eofReached = false

        override fun read(): Int {
            val r = super.read()
            if (r == -1) eofReached = true
            return r
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val r = super.read(b, off, len)
            if (r == -1) eofReached = true
            return r
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                if (!aborted.get()) {
                    if (eofReached) {
                        super.close()
                    } else {
                        // Stream closed before EOF (user backed out mid-download): recycle channel
                        // immediately instead of letting JSch drain hundreds of MB over the socket.
                        onForceAbortChannel()
                    }
                }
            } finally {
                ActiveIoRegistry.unregister(this)
                permit.release()
            }
        }

        override fun cancelIo() {
            // Force-disconnect the SSH session/channel socket rather than calling JSch stream close()
            // concurrently with an in-flight read() on another thread.
            if (aborted.compareAndSet(false, true)) {
                onForceAbortChannel()
            }
        }
    }

    private class LockedOutputStream(
        inner: OutputStream,
        private val permit: Semaphore,
        private val onForceAbortChannel: () -> Unit
    ) : FilterOutputStream(inner), CancellableIo {
        private val closed = AtomicBoolean(false)
        private val aborted = AtomicBoolean(false)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (aborted.get()) throw IOException("SFTP upload cancelled")
            out.write(b, off, len)
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                if (!aborted.get()) {
                    super.close()
                }
            } finally {
                ActiveIoRegistry.unregister(this)
                permit.release()
            }
        }

        override fun cancelIo() {
            if (aborted.compareAndSet(false, true)) {
                onForceAbortChannel()
            }
        }
    }

    companion object {
        private fun joinSftpPath(parent: String, childName: String): String {
            val p = parent.trimEnd('/')
            val c = childName.trimStart('/')
            return if (p.isEmpty()) "/$c" else "$p/$c"
        }

        /**
         * Core selector logic for JSch [ChannelSftp.LsEntrySelector]: returns [ChannelSftp.LsEntrySelector.BREAK]
         * immediately when [isActive] becomes false so JSch closes the remote directory handle and
         * releases [ioPermit] without draining remaining entries.
         */
        internal fun selectEntryOrAbort(
            targetDir: String,
            filename: String,
            isDir: Boolean,
            size: Long,
            mTimeSec: Int,
            isActive: () -> Boolean,
            aborted: AtomicBoolean,
            onItem: (FileItem) -> Unit
        ): Int {
            if (!isActive()) {
                aborted.set(true)
                return ChannelSftp.LsEntrySelector.BREAK
            }
            if (filename != "." && filename != "..") {
                onItem(
                    FileItem(
                        name = filename,
                        path = joinSftpPath(targetDir, filename),
                        isDirectory = isDir,
                        size = size,
                        modifiedAt = (mTimeSec.toLong() and 0xFFFFFFFFL) * 1000L,
                        isRemote = true
                    )
                )
            }
            return ChannelSftp.LsEntrySelector.CONTINUE
        }
    }
}

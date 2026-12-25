package com.cloudsync.backup.data.storage

import android.util.Base64
import com.cloudsync.backup.App
import com.cloudsync.backup.data.db.RemoteConnectionEntity
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.transfer.ActiveIoRegistry
import com.cloudsync.backup.transfer.CancellableIo
import com.cloudsync.backup.transfer.IoScope
import com.cloudsync.backup.transfer.StreamCopy
import com.thegrizzlylabs.sardineandroid.impl.OkHttpSardine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * WebDAV backend using a shared bounded-timeout [OkHttpClient] pool and Depth=0 `stat()`.
 */
class WebDavStorageClient(private val conn: RemoteConnectionEntity) : StorageClient {
    override val isRemote = true
    override val isServerSideCopyAtomic = true
    override val isServerSideMoveAtomic = true
    override val supportsAtomicDirectoryMove = true
    override val supportsBackgroundListingCache = true

    private val sardine by lazy {
        OkHttpSardine(HttpClients.shared).apply {
            setCredentials(conn.webdavUsername, conn.webdavPassword)
        }
    }

    private val http: OkHttpClient get() = HttpClients.shared

    private val activeCalls = Collections.newSetFromMap(ConcurrentHashMap<okhttp3.Call, Boolean>())

    private val baseUrl get() = conn.webdavUrl.trim().trimEnd('/')

    private fun fullUrl(path: String, isDirectory: Boolean = false): String {
        val parsedBase = baseUrl.toHttpUrlOrNull()
        if (parsedBase != null) {
            val builder = parsedBase.newBuilder()
            val segments = path.split('/').filter { it.isNotEmpty() }
            for (seg in segments) {
                builder.addPathSegment(seg)
            }
            if (isDirectory || path.endsWith("/")) {
                builder.addPathSegment("")
            }
            return builder.build().toString()
        }
        val p = if (path.startsWith("/")) path else "/$path"
        val encoded = baseUrl + p.split("/").joinToString("/") {
            java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }
        return if (isDirectory && !encoded.endsWith("/")) "$encoded/" else encoded
    }

    private fun normalizeDecodedWebPath(rawOrUrl: String): String {
        val fromHttpUrl = rawOrUrl.toHttpUrlOrNull()?.let { url ->
            "/" + url.pathSegments.filter { it.isNotEmpty() }.joinToString("/")
        }
        if (fromHttpUrl != null) return fromHttpUrl.trimEnd('/')
        val decoded = runCatching {
            java.net.URLDecoder.decode(rawOrUrl.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(rawOrUrl)
        return decoded.trimEnd('/')
    }

    private fun authHeader(): String = "Basic " + Base64.encodeToString(
        "${conn.webdavUsername}:${conn.webdavPassword}".toByteArray(Charsets.UTF_8), Base64.NO_WRAP
    )

    override suspend fun testConnection() = withContext(Dispatchers.IO) {
        sardine.list(fullUrl("/", isDirectory = true), 0); Unit
    }

    override suspend fun list(path: String): List<FileItem> = withContext(Dispatchers.IO) {
        val url = fullUrl(path, isDirectory = true)
        val resources = sardine.list(url)
        val selfPath = normalizeDecodedWebPath(url)
        resources
            .filterNot { normalizeDecodedWebPath(it.path ?: "") == selfPath }
            .filter { it.name.isNotBlank() }
            .map { res ->
                FileItem(
                    name = res.name,
                    path = joinPath(path, res.name),
                    isDirectory = res.isDirectory,
                    size = res.contentLength ?: 0L,
                    modifiedAt = res.modified?.time ?: 0L,
                    isRemote = true
                )
            }
            .sortedWith(compareByDescending<FileItem> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    override suspend fun mkdir(path: String) = withContext(Dispatchers.IO) {
        val normalized = path.trim()
        if (normalized.isEmpty() || normalized == "/") return@withContext
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        var acc = ""
        for ((idx, seg) in segments.withIndex()) {
            acc = "$acc/$seg"
            val url = fullUrl(acc, isDirectory = true)
            try {
                if (!sardine.exists(url)) {
                    sardine.createDirectory(url)
                }
            } catch (e: Exception) {
                if (idx == segments.lastIndex && !runCatching { sardine.exists(url) }.getOrDefault(false)) {
                    throw e
                }
            }
        }
    }

    override suspend fun delete(path: String, isDirectory: Boolean) = withContext(Dispatchers.IO) {
        sardine.delete(fullUrl(path, isDirectory = isDirectory)); Unit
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
        val srcMeta = stat(path)
        val isDir = srcMeta?.isDirectory ?: path.endsWith("/")
        val dstUrl = fullUrl(newPath, isDirectory = isDir)
        if (sardine.exists(dstUrl) || sardine.exists(fullUrl(newPath, isDirectory = !isDir))) {
            throw IOException("目标名称已存在：$validName")
        }
        sardine.move(fullUrl(path, isDirectory = isDir), dstUrl, false)
        newPath
    }

    override suspend fun exists(path: String): Boolean = withContext(Dispatchers.IO) {
        sardine.exists(fullUrl(path))
    }

    override suspend fun readText(path: String): String = withContext(Dispatchers.IO) {
        sardine.get(fullUrl(path)).use { it.readBytes().toString(Charsets.UTF_8) }
    }

    override suspend fun writeText(path: String, content: String) = withContext(Dispatchers.IO) {
        sardine.put(fullUrl(path), content.toByteArray(Charsets.UTF_8), "text/plain")
    }

    override suspend fun openInputStream(path: String): InputStream = withContext(Dispatchers.IO) {
        sardine.get(fullUrl(path))
    }

    override suspend fun openOutputStream(path: String): OutputStream {
        val ioScope = ActiveIoRegistry.currentScope()
        return withContext(Dispatchers.IO) {
            val tmp = File.createTempFile("webdav_put_", ".part", runCatching { App.instance.cacheDir }.getOrNull())
            object : FileOutputStream(tmp) {
                private var closed = false
                override fun close() {
                    if (closed) return
                    closed = true
                    try {
                        super.close()
                        FileInputStream(tmp).use { fis ->
                            putStreaming(path, fis, tmp.length(), -1L, ioScope) { }
                        }
                    } finally {
                        tmp.delete()
                    }
                }
            }
        }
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
            putStreaming(path, input, contentLength, sourceModifiedAt, ioScope, onBytesWritten)
        }
    }

    private fun putStreaming(
        path: String,
        input: InputStream,
        contentLength: Long,
        sourceModifiedAt: Long,
        ioScope: IoScope,
        onBytesWritten: (Long) -> Unit
    ) {
        val mediaType = "application/octet-stream".toMediaType()
        var callRef: okhttp3.Call? = null
        val body = object : RequestBody() {
            override fun contentType() = mediaType
            override fun contentLength(): Long = if (contentLength >= 0) contentLength else -1L

            override fun writeTo(sink: BufferedSink) {
                val buffer = ByteArray(StreamCopy.BUFFER_SIZE)
                var total = 0L
                while (true) {
                    if (callRef?.isCanceled() == true) {
                        throw IOException("upload cancelled")
                    }
                    val read = input.read(buffer)
                    if (read == -1) break
                    sink.write(buffer, 0, read)
                    sink.flush()
                    total += read
                    onBytesWritten(total)
                }
            }
        }

        val requestBuilder = Request.Builder()
            .url(fullUrl(path))
            .put(body)
            .header("Authorization", authHeader())
        if (sourceModifiedAt > 0L) {
            requestBuilder.header("X-OC-Mtime", (sourceModifiedAt / 1000L).toString())
        }
        val request = requestBuilder.build()

        val call = http.newCall(request)
        callRef = call
        activeCalls.add(call)
        val handle = CancellableIo {
            call.cancel()
            runCatching { input.close() }
        }
        ActiveIoRegistry.withIo(handle, ioScope) {
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException("WebDAV PUT failed: HTTP ${resp.code} ${resp.message}")
                    }
                }
            } finally {
                activeCalls.remove(call)
            }
        }
    }

    override suspend fun stat(path: String): FileItem? = withContext(Dispatchers.IO) {
        try {
            // Depth = 0 so stat() on a directory never fetches its entire child listing.
            val list = sardine.list(fullUrl(path), 0)
            val res = list.firstOrNull() ?: return@withContext null
            FileItem(
                name = path.trimEnd('/').substringAfterLast('/'),
                path = path,
                isDirectory = res.isDirectory,
                size = res.contentLength ?: 0L,
                modifiedAt = res.modified?.time ?: 0L,
                isRemote = true
            )
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun getStreamableUrl(path: String): String? = fullUrl(path)

    override suspend fun copy(
        srcPath: String, destPath: String, isDirectory: Boolean,
        onBytesWritten: (Long) -> Unit
    ) {
        withContext(Dispatchers.IO) {
            if (srcPath.trimEnd('/') == destPath.trimEnd('/')) return@withContext
            if (isDirectory) {
                mkdir(destPath)
                for (child in list(srcPath)) {
                    currentCoroutineContext().ensureActive()
                    copy(child.path, joinPath(destPath, child.name), child.isDirectory, onBytesWritten)
                }
            } else {
                sardine.copy(fullUrl(srcPath), fullUrl(destPath), true)
            }
        }
    }

    override suspend fun move(
        srcPath: String, destPath: String, isDirectory: Boolean,
        onBytesWritten: (Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        if (srcPath.trimEnd('/') == destPath.trimEnd('/')) return@withContext
        sardine.move(fullUrl(srcPath, isDirectory = isDirectory), fullUrl(destPath, isDirectory = isDirectory), true)
        Unit
    }

    fun basicAuthHeader(): String = authHeader()

    override fun close() {
        val snapshot = activeCalls.toList()
        activeCalls.clear()
        snapshot.forEach { runCatching { it.cancel() } }
    }
}

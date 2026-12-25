package com.cloudsync.backup.data.storage

import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.transfer.ActiveIoRegistry
import com.cloudsync.backup.transfer.CloseableIo
import com.cloudsync.backup.transfer.IoScope
import com.cloudsync.backup.transfer.StreamCopy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class LocalStorageClient : StorageClient {
    override val isRemote = false
    override val isServerSideCopyAtomic = false
    override val isServerSideMoveAtomic = true
    override val supportsAtomicDirectoryMove = true

    override suspend fun testConnection() { /* always available */ }

    override suspend fun list(path: String): List<FileItem> = withContext(Dispatchers.IO) {
        val dir = File(path)
        if (!dir.exists()) {
            throw FileNotFoundException("本地目录不存在：$path")
        }
        if (!dir.isDirectory) {
            throw IOException("路径不是文件夹：$path")
        }
        val files = dir.listFiles()
            ?: throw IOException("无法读取本地目录（请检查存储权限或外置存储状态）：$path")
        val result = ArrayList<FileItem>(files.size)
        for ((idx, f) in files.withIndex()) {
            if (idx and 0xFF == 0) currentCoroutineContext().ensureActive()
            val isDir = f.isDirectory
            result.add(
                FileItem(
                    name = f.name,
                    path = f.absolutePath,
                    isDirectory = isDir,
                    size = if (!isDir) f.length() else 0L,
                    modifiedAt = f.lastModified(),
                    isRemote = false
                )
            )
        }
        result.sortWith(compareByDescending<FileItem> { it.isDirectory }.thenBy { it.name.lowercase() })
        result
    }

    override suspend fun mkdir(path: String) = withContext(Dispatchers.IO) {
        val dir = File(path)
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("无法创建本地目录：$path")
        }
    }

    override suspend fun delete(path: String, isDirectory: Boolean) = withContext(Dispatchers.IO) {
        val f = File(path)
        if (f.exists() && !f.deleteRecursively()) {
            throw IOException("无法删除本地文件：$path")
        }
    }

    override suspend fun rename(path: String, newName: String): String = withContext(Dispatchers.IO) {
        val validName = StorageClient.validateSingleEntryName(newName)
        val src = File(path)
        if (!src.exists()) {
            throw FileNotFoundException("源文件不存在：$path")
        }
        val dst = File(src.parentFile, validName)
        if (src.canonicalPath == dst.canonicalPath) return@withContext dst.absolutePath
        if (dst.exists()) {
            throw IOException("目标名称已存在：$validName")
        }
        if (!src.renameTo(dst)) {
            throw IOException("重命名失败，请检查文件名是否包含非法字符或无写入权限")
        }
        dst.absolutePath
    }

    override suspend fun exists(path: String): Boolean = withContext(Dispatchers.IO) {
        File(path).exists()
    }

    override suspend fun readText(path: String): String = withContext(Dispatchers.IO) {
        File(path).readText()
    }

    override suspend fun writeText(path: String, content: String) = withContext(Dispatchers.IO) {
        val f = File(path)
        f.parentFile?.mkdirs()
        f.writeText(content)
    }

    override suspend fun openInputStream(path: String): InputStream = withContext(Dispatchers.IO) {
        FileInputStream(path)
    }

    override suspend fun openOutputStream(path: String): OutputStream = withContext(Dispatchers.IO) {
        val f = File(path)
        f.parentFile?.mkdirs()
        FileOutputStream(f)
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
            val f = File(path)
            f.parentFile?.mkdirs()
            FileOutputStream(f).use { output ->
                val handle = CloseableIo(input, output)
                ActiveIoRegistry.withIo(handle, ioScope) {
                    StreamCopy.copy(input, output, onBytesWritten)
                }
            }
            if (sourceModifiedAt > 0L) {
                try { f.setLastModified(sourceModifiedAt) } catch (_: Exception) { }
            }
        }
    }

    override suspend fun stat(path: String): FileItem? = withContext(Dispatchers.IO) {
        val f = File(path)
        if (!f.exists()) null else FileItem(
            name = f.name, path = f.absolutePath, isDirectory = f.isDirectory,
            size = if (f.isFile) f.length() else 0L, modifiedAt = f.lastModified(), isRemote = false
        )
    }

    override suspend fun getStreamableUrl(path: String): String? = null

    override suspend fun copy(
        srcPath: String, destPath: String, isDirectory: Boolean,
        onBytesWritten: (Long) -> Unit
    ) {
        val ioScope = ActiveIoRegistry.currentScope()
        copyTree(srcPath, destPath, ioScope, onBytesWritten)
    }

    override suspend fun move(
        srcPath: String, destPath: String, isDirectory: Boolean,
        onBytesWritten: (Long) -> Unit
    ) {
        val ioScope = ActiveIoRegistry.currentScope()
        withContext(Dispatchers.IO) {
            val src = File(srcPath)
            val dst = File(destPath)
            if (!src.exists()) throw FileNotFoundException("源文件不存在：$srcPath")
            if (src.canonicalPath == dst.canonicalPath) return@withContext
            dst.parentFile?.mkdirs()

            // Try atomic same-filesystem move/replace first without deleting existing destination upfront.
            val atomicMoved = try {
                if (!dst.exists() || (dst.isFile && src.isFile)) {
                    Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    true
                } else {
                    src.renameTo(dst)
                }
            } catch (_: Exception) {
                false
            }
            if (!atomicMoved) {
                copyTree(srcPath, destPath, ioScope, onBytesWritten)
                if (!src.deleteRecursively()) {
                    throw IOException("已复制到目标位置，但清理源文件失败：$srcPath")
                }
            }
        }
    }

    override fun close() { /* no-op */ }

    suspend fun copyTree(
        srcPath: String,
        destPath: String,
        ioScope: IoScope = IoScope.GENERAL,
        onBytesWritten: (Long) -> Unit = {},
        visitedCanonicalDirs: Set<String> = emptySet()
    ): Unit = withContext(Dispatchers.IO) {
        val src = File(srcPath)
        val dst = File(destPath)
        if (!src.exists()) throw FileNotFoundException("源文件不存在：$srcPath")
        val srcCanonical = src.canonicalPath
        if (srcCanonical == dst.canonicalPath) return@withContext
        if (src.isDirectory) {
            if (srcCanonical in visitedCanonicalDirs) {
                throw IOException("检测到符号链接循环目录：$srcPath")
            }
            if (dst.exists() && !dst.isDirectory) {
                throw IOException("目标路径已存在同名文件，无法创建目录：$destPath")
            }
            if (!dst.exists() && !dst.mkdirs() && !dst.isDirectory) {
                throw IOException("无法创建目标目录：$destPath")
            }
            val nextVisited = visitedCanonicalDirs + srcCanonical
            val children = src.listFiles()
                ?: throw IOException("无法读取源目录：$srcPath")
            for (child in children) {
                currentCoroutineContext().ensureActive()
                copyTree(child.absolutePath, File(dst, child.name).absolutePath, ioScope, onBytesWritten, nextVisited)
            }
        } else {
            if (dst.exists() && dst.isDirectory) {
                throw IOException("目标位置已存在同名文件夹，无法覆盖为文件：$destPath")
            }
            val parent = dst.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                throw IOException("无法创建目标父目录：${parent.absolutePath}")
            }
            val useStaging = dst.exists()
            val writeFile = if (useStaging) {
                File(parent, ".cloudsync_part_${System.nanoTime()}_${dst.name}")
            } else {
                dst
            }
            try {
                FileInputStream(src).use { input ->
                    FileOutputStream(writeFile).use { output ->
                        val handle = CloseableIo(input, output)
                        ActiveIoRegistry.withIo(handle, ioScope) {
                            StreamCopy.copy(input, output, onBytesWritten)
                        }
                    }
                }
                try { writeFile.setLastModified(src.lastModified()) } catch (_: Exception) { }
                if (useStaging) {
                    try {
                        Files.move(writeFile.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    } catch (_: Exception) {
                        if (dst.exists() && !dst.delete()) {
                            throw IOException("无法覆盖目标文件：$destPath")
                        }
                        if (!writeFile.renameTo(dst)) {
                            throw IOException("无法完成临时文件替换：$destPath")
                        }
                    }
                }
            } catch (t: Throwable) {
                runCatching { writeFile.delete() }
                throw t
            }
        }
    }
}

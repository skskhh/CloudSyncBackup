package com.cloudsync.backup.ui.browser

import com.cloudsync.backup.data.archive.ArchiveFormat
import com.cloudsync.backup.data.archive.ArchiveReader
import com.cloudsync.backup.data.archive.ArchiveSecurity
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.transfer.StreamCopy
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Extracted archive compression and Zip-Slip-protected extraction operations for the file browser.
 */
object ArchiveOperationsHelper {

    fun suggestExtractDir(archiveSrc: File, format: ArchiveFormat, parentDir: File? = archiveSrc.parentFile): File {
        val baseDirName = ArchiveSecurity.sanitizeFileName(format.stripExtension(archiveSrc.name))
        return File(parentDir, baseDirName)
    }

    fun nextUniqueExtractDir(baseDir: File): File {
        if (!baseDir.exists()) return baseDir
        val parent = baseDir.parentFile
        val baseName = baseDir.name
        var n = 2
        var candidate = File(parent, "$baseName ($n)")
        while (candidate.exists()) {
            n++
            candidate = File(parent, "$baseName ($n)")
        }
        return candidate
    }

    suspend fun extractArchive(
        archiveSrc: File,
        format: ArchiveFormat,
        explicitDestDir: File? = null,
        onEntryProgress: (entryName: String, count: Int) -> Unit = { _, _ -> }
    ): File {
        val destRoot = explicitDestDir ?: nextUniqueExtractDir(suggestExtractDir(archiveSrc, format))
        if (destRoot.exists() && !destRoot.isDirectory) {
            throw java.io.IOException("目标位置已存在同名文件：${destRoot.name}")
        }
        if (!destRoot.exists() && !destRoot.mkdirs() && !destRoot.isDirectory) {
            throw java.io.IOException("无法创建解压目录：${destRoot.absolutePath}")
        }
        var extractedCount = 0
        ArchiveReader.open(archiveSrc, format).use { reader ->
            reader.streamEntries { entry, stream ->
                currentCoroutineContext().ensureActive()
                val target = ArchiveSecurity.resolveSafeTarget(destRoot, entry.path)
                if (entry.isDirectory || stream == null) {
                    target.mkdirs()
                } else {
                    extractedCount++
                    onEntryProgress(target.name, extractedCount)
                    target.parentFile?.mkdirs()
                    target.outputStream().use { out ->
                        StreamCopy.copy(stream, out)
                    }
                }
            }
        }
        return destRoot
    }

    fun resolveUniqueZipTarget(destDirPath: String, requestedName: String?): File {
        val raw = requestedName?.trim()?.takeIf { it.isNotEmpty() }
            ?: "archive_${System.currentTimeMillis()}.zip"
        val sanitized = ArchiveSecurity.sanitizeFileName(raw)
        val withExt = if (sanitized.lowercase().endsWith(".zip")) sanitized else "$sanitized.zip"
        val stem = withExt.dropLast(4).ifBlank { "archive" }
        var candidate = File(destDirPath, "$stem.zip")
        var n = 2
        while (candidate.exists()) {
            candidate = File(destDirPath, "$stem ($n).zip")
            n++
        }
        return candidate
    }

    suspend fun compressToZip(
        items: List<FileItem>,
        destDirPath: String,
        requestedZipName: String? = null,
        onFileProgress: (fileName: String, count: Int) -> Unit = { _, _ -> }
    ): File {
        val zipFile = resolveUniqueZipTarget(destDirPath, requestedZipName)
        val zipCanonical = zipFile.canonicalPath
        var counter = 0
        try {
            ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
                for (item in items) {
                    counter = addToZipRecursive(
                        file = File(item.path),
                        entryName = item.name,
                        outputZipCanonical = zipCanonical,
                        zos = zos,
                        currentCount = counter,
                        onFileProgress = onFileProgress
                    )
                }
            }
            return zipFile
        } catch (t: Throwable) {
            runCatching { zipFile.delete() }
            throw t
        }
    }

    private suspend fun addToZipRecursive(
        file: File,
        entryName: String,
        outputZipCanonical: String,
        zos: ZipOutputStream,
        currentCount: Int,
        onFileProgress: (fileName: String, count: Int) -> Unit,
        visitedCanonicalDirs: Set<String> = emptySet()
    ): Int {
        currentCoroutineContext().ensureActive()
        if (!file.exists()) {
            throw java.io.FileNotFoundException("待压缩文件不存在：${file.absolutePath}")
        }
        val canonical = file.canonicalPath
        if (canonical == outputZipCanonical) return currentCount
        if (file.isDirectory) {
            if (canonical in visitedCanonicalDirs) {
                throw java.io.IOException("检测到循环目录引用：${file.absolutePath}")
            }
            val children = file.listFiles()
                ?: throw java.io.IOException("无法读取文件夹内容：${file.absolutePath}")
            if (children.isEmpty()) {
                zos.putNextEntry(ZipEntry("$entryName/"))
                zos.closeEntry()
                return currentCount
            } else {
                var acc = currentCount
                val nextVisited = visitedCanonicalDirs + canonical
                for (child in children) {
                    acc = addToZipRecursive(
                        file = child,
                        entryName = "$entryName/${child.name}",
                        outputZipCanonical = outputZipCanonical,
                        zos = zos,
                        currentCount = acc,
                        onFileProgress = onFileProgress,
                        visitedCanonicalDirs = nextVisited
                    )
                }
                return acc
            }
        } else {
            val nextCount = currentCount + 1
            onFileProgress(file.name, nextCount)
            zos.putNextEntry(ZipEntry(entryName))
            file.inputStream().use { input ->
                StreamCopy.copy(input, zos)
            }
            zos.closeEntry()
            return nextCount
        }
    }
}

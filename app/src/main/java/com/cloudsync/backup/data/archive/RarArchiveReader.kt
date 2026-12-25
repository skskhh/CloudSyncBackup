package com.cloudsync.backup.data.archive

import com.github.junrar.Archive
import com.github.junrar.exception.UnsupportedRarV5Exception
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

class RarArchiveReader(file: File) : ArchiveReader {
    private val archive: Archive = try {
        Archive(file)
    } catch (e: UnsupportedRarV5Exception) {
        throw IOException("暂不支持 RAR5 格式压缩包（仅支持 RAR4 及更早版本，建议转换为 zip 或 7z）", e)
    } catch (e: Exception) {
        if (e.javaClass.simpleName.contains("RarV5", ignoreCase = true)) {
            throw IOException("暂不支持 RAR5 格式压缩包（仅支持 RAR4 及更早版本，建议转换为 zip 或 7z）", e)
        }
        throw IOException("无法解析 RAR 压缩包：${e.message ?: e.javaClass.simpleName}", e)
    }

    override fun listEntries(): List<ArchiveEntryMeta> =
        archive.fileHeaders.mapNotNull {
            val norm = ArchiveReader.normalizeEntryPath(it.fileName, it.isDirectory)
            if (norm.isEmpty()) null else ArchiveEntryMeta(norm, it.isDirectory, it.fullUnpackSize)
        }

    @Synchronized
    override fun openEntryStream(path: String): InputStream {
        val header = archive.fileHeaders.firstOrNull {
            ArchiveReader.normalizeEntryPath(it.fileName, it.isDirectory) == path
        } ?: throw FileNotFoundException("压缩包内找不到：$path")
        return archive.getInputStream(header)
    }

    @Synchronized
    override fun close() = archive.close()
}

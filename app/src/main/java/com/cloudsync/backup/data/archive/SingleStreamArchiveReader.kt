package com.cloudsync.backup.data.archive

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.InputStream

/**
 * Wraps standalone single-file `.gz` or `.bz2` compressed streams (not `.tar.gz`/`.tar.bz2`)
 * behind [ArchiveReader] so users can preview and extract single compressed files seamlessly.
 */
class SingleStreamArchiveReader(
    private val file: File,
    private val format: ArchiveFormat
) : ArchiveReader {

    private val entryName: String = run {
        val stripped = format.stripExtension(file.name).trim()
        ArchiveSecurity.sanitizeFileName(stripped.ifEmpty { "decompressed_file" })
    }

    override fun listEntries(): List<ArchiveEntryMeta> =
        listOf(ArchiveEntryMeta(path = entryName, isDirectory = false, size = -1L))

    override fun openEntryStream(path: String): InputStream {
        if (ArchiveReader.normalizeEntryPath(path, false) != entryName) {
            throw FileNotFoundException("压缩包内找不到：$path")
        }
        val fileIn = FileInputStream(file)
        return try {
            when (format) {
                ArchiveFormat.GZIP -> GzipCompressorInputStream(fileIn, true)
                ArchiveFormat.BZIP2 -> BZip2CompressorInputStream(fileIn, true)
                else -> throw IllegalArgumentException("Unsupported single-stream format: $format")
            }
        } catch (t: Throwable) {
            runCatching { fileIn.close() }
            throw t
        }
    }

    override fun close() {}
}

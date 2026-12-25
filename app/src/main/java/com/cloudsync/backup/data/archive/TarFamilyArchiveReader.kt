package com.cloudsync.backup.data.archive

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.InputStream

/**
 * TAR (optionally gzip/bzip2-wrapped) is a *sequential* stream format with no index — unlike
 * zip/7z/rar, there's no table of contents to jump to. So this reads the archive once, up
 * front, just to collect entry metadata (name/size/isDirectory) for [listEntries]; each call
 * to [openEntryStream] re-opens the file from byte zero and streams forward until it reaches
 * the requested entry. That's more I/O than the random-access formats need for repeated
 * browsing, but tar archives handled on a phone aren't usually huge, and it's the only
 * correct way to support "extract just this one entry" without decompressing the whole
 * archive to a temp file first.
 */
class TarFamilyArchiveReader(
    private val file: File,
    private val compression: Compression
) : ArchiveReader {

    enum class Compression { NONE, GZIP, BZIP2 }

    private val cachedEntries: List<ArchiveEntryMeta> by lazy {
        openRawTarStream().use { tar ->
            val list = mutableListOf<ArchiveEntryMeta>()
            var entry = tar.nextEntry
            while (entry != null) {
                val name = normalizeName(entry.name, entry.isDirectory)
                if (name.isNotEmpty()) {
                    list.add(ArchiveEntryMeta(name, entry.isDirectory, entry.size))
                }
                entry = tar.nextEntry
            }
            list
        }
    }

    override fun listEntries(): List<ArchiveEntryMeta> = cachedEntries

    override fun openEntryStream(path: String): InputStream {
        val tar = openRawTarStream()
        try {
            var entry = tar.nextEntry
            while (entry != null) {
                if (normalizeName(entry.name, entry.isDirectory) == path) {
                    return tar
                }
                entry = tar.nextEntry
            }
        } catch (t: Throwable) {
            runCatching { tar.close() }
            throw t
        }
        runCatching { tar.close() }
        throw FileNotFoundException("压缩包内找不到：$path")
    }

    override suspend fun streamEntries(
        filterPaths: Set<String>?,
        onEntry: suspend (meta: ArchiveEntryMeta, stream: InputStream?) -> Unit
    ) {
        openRawTarStream().use { tar ->
            var entry = tar.nextEntry
            while (entry != null) {
                val name = normalizeName(entry.name, entry.isDirectory)
                if (name.isNotEmpty() && (filterPaths == null || name in filterPaths)) {
                    val meta = ArchiveEntryMeta(name, entry.isDirectory, entry.size)
                    if (entry.isDirectory) {
                        onEntry(meta, null)
                    } else {
                        // Do NOT close `tar` inside `onEntry`! Pass an non-closing wrapper so callers
                        // cannot accidentally close the underlying TarArchiveInputStream early.
                        val nonClosing = object : java.io.FilterInputStream(tar) {
                            override fun close() { /* outer use-block closes tar */ }
                        }
                        onEntry(meta, nonClosing)
                    }
                }
                entry = tar.nextEntry
            }
        }
    }

    private fun normalizeName(rawName: String, isDirectory: Boolean): String =
        ArchiveReader.normalizeEntryPath(rawName, isDirectory)

    private fun openRawTarStream(): TarArchiveInputStream {
        val fileIn = FileInputStream(file)
        return try {
            val decompressed: InputStream = when (compression) {
                Compression.NONE -> fileIn
                Compression.GZIP -> GzipCompressorInputStream(fileIn, true)
                Compression.BZIP2 -> BZip2CompressorInputStream(fileIn, true)
            }
            TarArchiveInputStream(decompressed)
        } catch (t: Throwable) {
            runCatching { fileIn.close() }
            throw t
        }
    }

    /** Nothing is kept persistently open between calls — each [listEntries]/[openEntryStream]
     *  call opens and (for listEntries) closes its own stream — so there's nothing to
     *  release here. Present only to satisfy the [ArchiveReader]/[Closeable] contract. */
    override fun close() {}
}

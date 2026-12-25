package com.cloudsync.backup.data.archive

import java.io.Closeable
import java.io.File
import java.io.InputStream

/** One entry inside an archive, in a shape all formats can be normalized into.
 *  [path] always uses '/' separators and is relative to the archive root, e.g.
 *  "photos/2024/img1.jpg" or "photos/2024/" for a directory entry. */
data class ArchiveEntryMeta(
    val path: String,
    val isDirectory: Boolean,
    val size: Long
)

/**
 * Normalizes zip/7z/rar/tar-family archives behind one small interface, so
 * [com.cloudsync.backup.ui.viewer.ArchiveViewerActivity] doesn't need a different code path
 * per library. Zip/7z/rar all support true random access (jump straight to one entry); the
 * tar family is a sequential stream format with no index, so [TarFamilyArchiveReader] instead
 * reads the whole thing once up front to build [listEntries], and re-streams from the start
 * for [openEntryStream] — slower for a big archive, but correct, and tar archives being
 * browsed on a phone are not usually huge.
 */
interface ArchiveReader : Closeable {
    fun listEntries(): List<ArchiveEntryMeta>

    /** Opens a stream of one entry's decompressed content. Caller must close it. */
    fun openEntryStream(path: String): InputStream

    /**
     * Streams every entry in the archive sequentially. Sequential formats (`TAR`, `TAR_GZ`,
     * `TAR_BZ2`) override this to perform a single O(N) pass instead of re-streaming from byte 0
     * per entry. For directory entries, [stream] is `null`.
     */
    suspend fun streamEntries(
        filterPaths: Set<String>? = null,
        onEntry: suspend (meta: ArchiveEntryMeta, stream: InputStream?) -> Unit
    ) {
        for (entry in listEntries()) {
            if (filterPaths != null && entry.path !in filterPaths) continue
            if (entry.isDirectory) {
                onEntry(entry, null)
            } else {
                openEntryStream(entry.path).use { input ->
                    onEntry(entry, input)
                }
            }
        }
    }

    companion object {
        /** Normalizes backslashes, leading `./`, and leading `/` across all archive formats. */
        fun normalizeEntryPath(rawPath: String, isDirectory: Boolean): String {
            var p = rawPath.replace('\\', '/')
            while (p.startsWith("./")) p = p.removePrefix("./")
            p = p.trimStart('/')
            if (p == ".") p = ""
            return if (isDirectory && p.isNotEmpty() && !p.endsWith("/")) "$p/" else p
        }

        fun open(file: File, format: ArchiveFormat): ArchiveReader = when (format) {
            ArchiveFormat.ZIP -> ZipArchiveReader(file)
            ArchiveFormat.SEVEN_Z -> SevenZArchiveReader(file)
            ArchiveFormat.RAR -> RarArchiveReader(file)
            ArchiveFormat.TAR -> TarFamilyArchiveReader(file, TarFamilyArchiveReader.Compression.NONE)
            ArchiveFormat.TAR_GZ -> TarFamilyArchiveReader(file, TarFamilyArchiveReader.Compression.GZIP)
            ArchiveFormat.TAR_BZ2 -> TarFamilyArchiveReader(file, TarFamilyArchiveReader.Compression.BZIP2)
            ArchiveFormat.GZIP, ArchiveFormat.BZIP2 -> SingleStreamArchiveReader(file, format)
        }
    }
}

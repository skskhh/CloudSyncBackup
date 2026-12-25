package com.cloudsync.backup.data.archive

/** Archive container formats the in-app archive viewer can browse/extract. */
enum class ArchiveFormat {
    ZIP,
    SEVEN_Z,
    RAR,
    TAR,
    TAR_GZ,
    TAR_BZ2,
    GZIP,
    BZIP2;

    /** Strips the full archive extension (including compound `.tar.gz` / `.tar.bz2`). */
    fun stripExtension(fileName: String): String {
        val lower = fileName.lowercase()
        val suffix = when (this) {
            TAR_GZ -> if (lower.endsWith(".tgz")) ".tgz" else ".tar.gz"
            TAR_BZ2 -> if (lower.endsWith(".tbz2")) ".tbz2" else ".tar.bz2"
            TAR -> ".tar"
            SEVEN_Z -> ".7z"
            RAR -> ".rar"
            ZIP -> ".zip"
            GZIP -> ".gz"
            BZIP2 -> ".bz2"
        }
        return if (fileName.length > suffix.length && lower.endsWith(suffix)) {
            fileName.dropLast(suffix.length)
        } else {
            fileName.substringBeforeLast('.', fileName)
        }
    }

    companion object {
        fun detect(fileName: String): ArchiveFormat? {
            val n = fileName.lowercase()
            return when {
                n.endsWith(".tar.gz") || n.endsWith(".tgz") -> TAR_GZ
                n.endsWith(".tar.bz2") || n.endsWith(".tbz2") -> TAR_BZ2
                n.endsWith(".tar") -> TAR
                n.endsWith(".7z") -> SEVEN_Z
                n.endsWith(".rar") -> RAR
                n.endsWith(".zip") -> ZIP
                n.endsWith(".gz") -> GZIP
                n.endsWith(".bz2") -> BZIP2
                else -> null
            }
        }
    }
}

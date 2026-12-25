package com.cloudsync.backup.data.archive

import java.io.File
import java.io.IOException

/**
 * Guards archive extraction and remote cache filename generation against Zip Slip / path
 * traversal (`../../`) attacks. Critical because this app holds `MANAGE_EXTERNAL_STORAGE`.
 */
object ArchiveSecurity {

    /**
     * Resolves [entryPath] inside [destRoot] and verifies that its canonical path remains
     * strictly within [destRoot]. Throws [IOException] if path traversal is detected.
     */
    fun resolveSafeTarget(destRoot: File, entryPath: String): File {
        val cleaned = entryPath.replace('\\', '/').trimStart('/')
        if (cleaned.isEmpty()) return destRoot
        val rootCanonical = destRoot.canonicalFile
        val target = File(rootCanonical, cleaned).canonicalFile
        val rootPrefix = rootCanonical.path.let {
            if (it.endsWith(File.separator)) it else it + File.separator
        }
        if (target != rootCanonical && !target.path.startsWith(rootPrefix)) {
            throw IOException("已拦截不安全的压缩包路径穿越条目：$entryPath")
        }
        return target
    }

    /**
     * Strips directory separators, NUL bytes, and parent-dir segments so a remote or archive
     * entry's display name can safely be embedded in a flat cache/temp filename.
     */
    fun sanitizeFileName(rawName: String): String {
        val cleaned = rawName
            .replace('/', '_')
            .replace('\\', '_')
            .replace('\u0000', '_')
            .trim()
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "unnamed" else cleaned
    }
}

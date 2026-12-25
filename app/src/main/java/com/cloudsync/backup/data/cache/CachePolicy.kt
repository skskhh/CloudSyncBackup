package com.cloudsync.backup.data.cache

import com.cloudsync.backup.data.db.RemoteConnectionEntity
import com.cloudsync.backup.data.model.FileKind

/** Per-connection cache policy, read from / written to [RemoteConnectionEntity]. Caching is
 *  off by default for every connection — [enabled] must be explicitly turned on by the person
 *  via the "缓存策略" dialog before anything gets persisted to disk. */
data class CachePolicy(
    val enabled: Boolean,
    val cachedKinds: Set<FileKind>,
    val maxSizeMb: Int,
    val thumbnailsOn: Boolean
) {
    fun isCacheable(kind: FileKind): Boolean = enabled && kind in cachedKinds

    /** Whether a thumbnail should be generated when the image viewer downloads a full image —
     *  never used to decide whether to fetch anything on its own, only ever a byproduct. */
    fun shouldCacheThumbnails(): Boolean = enabled && thumbnailsOn

    companion object {
        /** Kinds that make sense to keep around after viewing: skips FOLDER/OTHER, which
         *  are either not files or aren't handled by any of the built-in preview caches. */
        val CACHEABLE_KINDS = listOf(
            FileKind.IMAGE, FileKind.VIDEO, FileKind.AUDIO,
            FileKind.TEXT, FileKind.PDF, FileKind.ARCHIVE
        )

        fun from(entity: RemoteConnectionEntity): CachePolicy = CachePolicy(
            enabled = entity.cacheEnabled,
            cachedKinds = entity.cachedKinds.split(",")
                .mapNotNull { name -> runCatching { FileKind.valueOf(name.trim()) }.getOrNull() }
                .toSet(),
            maxSizeMb = entity.cacheMaxSizeMb,
            thumbnailsOn = entity.cacheThumbnails
        )

        fun toCachedKindsString(kinds: Set<FileKind>): String = kinds.joinToString(",") { it.name }
    }
}

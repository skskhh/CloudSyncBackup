package com.cloudsync.backup.data.db

import androidx.room.Entity

/**
 * One row per remote image that has a cached thumbnail (see
 * [com.cloudsync.backup.data.cache.RemoteFileCacheManager]). Deliberately separate from
 * [CachedFileEntity]: thumbnails are only ever created as a side effect of opening the full
 * image viewer (never by browsing a folder), so they have their own on/off switch in the
 * cache policy dialog and their own small on-disk footprint, independent of whether the full
 * "图片" file type itself is cached.
 */
@Entity(tableName = "cached_thumbnails", primaryKeys = ["connectionId", "remotePath"])
data class CachedThumbnailEntity(
    val connectionId: Long,
    val remotePath: String,
    val localFileName: String,
    val sizeBytes: Long,
    val remoteSize: Long,
    val remoteModifiedAt: Long,
    val lastAccessTime: Long
)

package com.cloudsync.backup.data.db

import androidx.room.Entity

/**
 * One row per remote file currently kept in the on-disk preview cache (see
 * [com.cloudsync.backup.data.cache.RemoteFileCacheManager]). [localFileName] is just the
 * file's name inside the manager's dedicated cache subdirectory, not a full path. [kind] is
 * the [com.cloudsync.backup.data.model.FileKind] name (e.g. "IMAGE") the file was cached
 * under, so a policy change that only turns off *some* types can clear just those rows
 * instead of wiping everything for the connection.
 *
 * [remoteSize] / [remoteModifiedAt] are a snapshot of the file's metadata *at the time it was
 * cached* — every time the cache is about to be reused, the caller compares these against the
 * remote item's current size/modifiedAt (already known from the last directory listing, no
 * extra network call needed) and drops the cache entry on any mismatch.
 */
@Entity(tableName = "cached_files", primaryKeys = ["connectionId", "remotePath"])
data class CachedFileEntity(
    val connectionId: Long,
    val remotePath: String,
    val localFileName: String,
    val kind: String,
    val sizeBytes: Long,
    val remoteSize: Long,
    val remoteModifiedAt: Long,
    val lastAccessTime: Long
)

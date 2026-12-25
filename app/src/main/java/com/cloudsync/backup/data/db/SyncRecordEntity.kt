package com.cloudsync.backup.data.db

import androidx.room.Entity

/**
 * Baseline snapshot of a single file's state (both sides) as of its last successful sync
 * under a given [taskId]. Shared by all four [com.cloudsync.backup.data.model.BackupDirection]
 * values — direction only decides which role (local/remote) plays "source" for a given run,
 * it does not change what needs to be recorded, so one table covers all four.
 *
 * Fields are keyed by **role** (local / remote), never by "src/dst", because src/dst flip
 * depending on direction while local/remote never do — using src/dst columns would silently
 * swap meaning the moment a task's direction changes.
 *
 * Why this table exists: none of the [com.cloudsync.backup.data.storage.StorageClient]
 * implementations preserve the source file's original mtime on the destination after a
 * write (see [com.cloudsync.backup.backup.BackupEngine]) — a remote file's reported
 * modifiedAt is always "whenever it was last written to that backend", not the original
 * local file's timestamp. Comparing live local mtime against live remote mtime therefore
 * never stabilizes and causes every already-synced file to be re-transferred on every run.
 * Instead, [com.cloudsync.backup.backup.BackupEngine] compares the *current* source-side
 * file against the source-side columns recorded here at the last successful sync — a
 * same-backend, same-clock comparison that is reliable — and only re-transfers when that
 * has actually changed.
 */
@Entity(tableName = "sync_records", primaryKeys = ["taskId", "relPath"])
data class SyncRecordEntity(
    val taskId: Long,
    /** Path relative to the task's local/remote root, '/'-separated — same key space as
     *  [com.cloudsync.backup.backup.BackupEngine]'s flattened file maps. */
    val relPath: String,
    val localSize: Long,
    val localModifiedAt: Long,
    val remoteSize: Long,
    val remoteModifiedAt: Long,
    val lastSyncedAt: Long
)

package com.cloudsync.backup.data.db

import androidx.room.Entity
import androidx.room.Index

/**
 * Persistent SQLite snapshot of a remote directory listing so reopening the app displays the
 * previous folder contents immediately while refreshing in the background.
 */
@Entity(
    tableName = "cached_directories",
    primaryKeys = ["connectionId", "dirPath"],
    indices = [Index(value = ["connectionId", "updatedAt"])]
)
data class CachedDirectoryEntity(
    val connectionId: Long,
    val dirPath: String,
    val itemsJson: String,
    val sizeBytes: Long,
    val updatedAt: Long
)

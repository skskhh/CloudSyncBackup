package com.cloudsync.backup.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * A user-pinned local or remote folder shortcut displayed in the Home "快速访问" section,
 * analogous to Windows File Explorer Quick Access.
 */
@Entity(
    tableName = "pinned_folders",
    indices = [Index(value = ["isRemote", "connectionId", "path"], unique = true)]
)
data class PinnedFolderEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val isRemote: Boolean,
    val connectionId: Long,
    val path: String,
    val sortOrder: Int = 0,
    val createdAt: Long = System.currentTimeMillis()
) {
    companion object {
        fun normalizePath(rawPath: String): String {
            val cleaned = rawPath.replace('\\', '/').trimEnd('/')
            return cleaned.ifEmpty { "/" }
        }

        fun defaultTitle(path: String): String {
            val norm = normalizePath(path)
            return norm.substringAfterLast('/').ifBlank { "根目录" }
        }
    }
}

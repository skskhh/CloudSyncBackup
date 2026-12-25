package com.cloudsync.backup.data.cache

import android.content.Context
import com.cloudsync.backup.data.db.AppDatabase
import com.cloudsync.backup.data.db.CachedDirectoryEntity
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.ui.browser.DirectoryListingCache

/**
 * Room-backed L2 persistent store for [DirectoryListingCache].
 * Stores up to [MAX_DIRS_PER_CONNECTION] most recently visited remote directories per connection.
 */
class RoomDirectoryCacheStore(context: Context) : DirectoryListingCache.PersistentStore {

    private val appContext = context.applicationContext

    private fun dao() = AppDatabase.get(appContext).cachedDirectoryDao()

    override suspend fun load(connectionId: Long, normPath: String): List<FileItem>? {
        val entity = try {
            dao().get(connectionId, normPath)
        } catch (_: Exception) {
            // Defensive recovery if a legacy oversized row ever hits SQLite CursorWindow limits.
            runCatching { dao().delete(connectionId, normPath) }
            return null
        } ?: return null
        val decoded = DirectoryListingCodec.decodeFromStorage(entity.itemsJson, isRemote = true)
        if (decoded == null) {
            runCatching { dao().delete(connectionId, normPath) }
        }
        return decoded
    }

    override suspend fun save(connectionId: Long, normPath: String, items: List<FileItem>) {
        val payload = DirectoryListingCodec.encodeForStorage(items)
        val sizeBytes = payload.toByteArray(Charsets.UTF_8).size.toLong()
        val d = dao()
        if (sizeBytes > MAX_SQLITE_PAYLOAD_BYTES) {
            // Even compressed, this single row would risk hitting Android SQLite's 2 MB CursorWindow
            // ceiling on read. Keep it in L1 RAM only and drop any stale disk copy.
            runCatching { d.delete(connectionId, normPath) }
            return
        }
        d.upsert(
            CachedDirectoryEntity(
                connectionId = connectionId,
                dirPath = normPath,
                itemsJson = payload,
                sizeBytes = sizeBytes,
                updatedAt = System.currentTimeMillis()
            )
        )
        d.trimForConnection(connectionId, MAX_DIRS_PER_CONNECTION)
    }

    override suspend fun deleteSingle(connectionId: Long, normPath: String) {
        dao().delete(connectionId, normPath)
    }

    override suspend fun deletePathAndDescendants(connectionId: Long, normPath: String) {
        val d = dao()
        if (normPath == "/") {
            d.deleteAllForConnection(connectionId)
            return
        }
        val escaped = escapeLike(normPath)
        d.deletePathAndDescendants(connectionId, normPath, "$escaped/%")
    }

    override suspend fun deleteRemote(connectionId: Long) {
        dao().deleteAllForConnection(connectionId)
    }

    companion object {
        const val MAX_DIRS_PER_CONNECTION = 150
        /**
         * Hard ceiling for a single compressed SQLite row (~1.5 MB), leaving safe headroom below
         * Android SQLite CursorWindow's 2 MB single-row read limit.
         */
        const val MAX_SQLITE_PAYLOAD_BYTES = 1536L * 1024L

        fun escapeLike(raw: String): String =
            raw.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_")
    }
}

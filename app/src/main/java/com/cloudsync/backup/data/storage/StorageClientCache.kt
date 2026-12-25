package com.cloudsync.backup.data.storage

import android.content.Context
import com.cloudsync.backup.data.db.AppDatabase
import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe process-wide cache of warm [StorageClient]s shared across [com.cloudsync.backup.ui.browser.FileBrowserActivity]
 * and quick previewers so opening files/folders doesn't repeat SSH/TLS handshakes.
 */
object StorageClientCache {
    private val cache = ConcurrentHashMap<String, StorageClient>()

    fun key(isRemote: Boolean, connectionId: Long): String =
        if (!isRemote) "local" else "remote_$connectionId"

    fun get(key: String): StorageClient? = cache[key]

    fun put(key: String, client: StorageClient) {
        val old = cache.put(key, client)
        if (old != null && old !== client) {
            runCatching { old.close() }
        }
    }

    suspend fun getOrCreate(context: Context, isRemote: Boolean, connectionId: Long): StorageClient {
        val k = key(isRemote, connectionId)
        cache[k]?.let { return it }
        val fresh = if (!isRemote) {
            LocalStorageClient()
        } else {
            val conn = AppDatabase.get(context).remoteConnectionDao().getById(connectionId)
                ?: throw IllegalStateException("远程连接不存在")
            StorageClientFactory.create(conn)
        }
        val prev = cache.putIfAbsent(k, fresh)
        return if (prev != null) {
            runCatching { fresh.close() }
            prev
        } else {
            fresh
        }
    }

    /** Drop and close one cached client — call when its underlying connection settings change. */
    fun invalidate(key: String) {
        cache.remove(key)?.let { runCatching { it.close() } }
    }

    fun invalidateRemote(connectionId: Long) = invalidate(key(true, connectionId))

    fun clear() {
        val entries = cache.values.toList()
        cache.clear()
        entries.forEach { runCatching { it.close() } }
    }
}

package com.cloudsync.backup.util

import android.content.Context
import com.cloudsync.backup.data.db.AppDatabase
import com.cloudsync.backup.data.storage.LocalStorageClient
import com.cloudsync.backup.data.storage.StorageClient
import com.cloudsync.backup.data.storage.StorageClientCache
import com.cloudsync.backup.data.storage.StorageClientFactory

object ViewerClientResolver {
    /**
     * Returns the warm, process-cached [StorageClient] for quick interactive viewers
     * (text/image/PDF/video/audio/archive/properties). Callers MUST NOT call `close()` on the
     * returned client — [StorageClientCache] owns its lifecycle and invalidates it when edited/deleted.
     */
    suspend fun resolveShared(context: Context, isRemote: Boolean, connectionId: Long): StorageClient =
        StorageClientCache.getOrCreate(context, isRemote, connectionId)

    /**
     * Creates a dedicated, caller-owned [StorageClient] for long-running background transfers
     * (clipboard paste, scheduled backups) so a multi-GB SFTP transfer never blocks interactive
     * folder browsing on the shared connection. Caller MUST call `close()` when finished.
     */
    suspend fun createDedicated(context: Context, isRemote: Boolean, connectionId: Long): StorageClient {
        return if (!isRemote) {
            LocalStorageClient()
        } else {
            val conn = AppDatabase.get(context).remoteConnectionDao().getById(connectionId)
                ?: throw IllegalStateException("远程连接不存在")
            StorageClientFactory.create(conn)
        }
    }

    @Deprecated("Prefer resolveShared (do not close) or createDedicated (caller closes)")
    suspend fun resolve(context: Context, isRemote: Boolean, connectionId: Long): StorageClient =
        resolveShared(context, isRemote, connectionId)
}

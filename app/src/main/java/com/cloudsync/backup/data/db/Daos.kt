package com.cloudsync.backup.data.db

import androidx.lifecycle.LiveData
import androidx.lifecycle.liveData
import androidx.lifecycle.switchMap
import androidx.room.*
import com.cloudsync.backup.util.decryptedFromDb
import com.cloudsync.backup.util.encryptedForDb
import kotlinx.coroutines.Dispatchers

@Dao
interface RemoteConnectionDao {
    @Query("SELECT * FROM remote_connections ORDER BY createdAt DESC")
    fun observeAllRaw(): LiveData<List<RemoteConnectionEntity>>

    /** Decrypts credentials off the UI thread so Android Keystore IPC never blocks frame rendering. */
    fun observeAll(): LiveData<List<RemoteConnectionEntity>> =
        observeAllRaw().switchMap { list ->
            liveData(Dispatchers.IO) {
                emit(list.map { it.decryptedFromDb() })
            }
        }

    @Query("SELECT * FROM remote_connections ORDER BY createdAt DESC")
    suspend fun getAllRaw(): List<RemoteConnectionEntity>

    suspend fun getAll(): List<RemoteConnectionEntity> =
        getAllRaw().map { it.decryptedFromDb() }

    @Query("SELECT * FROM remote_connections WHERE id = :id")
    suspend fun getByIdRaw(id: Long): RemoteConnectionEntity?

    suspend fun getById(id: Long): RemoteConnectionEntity? =
        getByIdRaw(id)?.decryptedFromDb()

    @Insert
    suspend fun insertRaw(entity: RemoteConnectionEntity): Long

    suspend fun insert(entity: RemoteConnectionEntity): Long =
        insertRaw(entity.encryptedForDb())

    @Update
    suspend fun updateRaw(entity: RemoteConnectionEntity)

    suspend fun update(entity: RemoteConnectionEntity) =
        updateRaw(entity.encryptedForDb())

    @Query("UPDATE remote_connections SET sftpKnownHostKey = :fingerprint WHERE id = :id")
    suspend fun updateSftpHostKey(id: Long, fingerprint: String)

    @Delete
    suspend fun delete(entity: RemoteConnectionEntity)
}

@Dao
interface BackupTaskDao {
    @Query("SELECT * FROM backup_tasks ORDER BY createdAt DESC")
    fun observeAll(): LiveData<List<BackupTaskEntity>>

    @Query("SELECT * FROM backup_tasks WHERE enabled = 1")
    suspend fun getAllEnabled(): List<BackupTaskEntity>

    @Query("SELECT * FROM backup_tasks WHERE id = :id")
    suspend fun getById(id: Long): BackupTaskEntity?

    @Query("SELECT * FROM backup_tasks WHERE remoteConnectionId = :connectionId")
    suspend fun getByRemoteConnection(connectionId: Long): List<BackupTaskEntity>

    @Query("UPDATE backup_tasks SET lastRunAt = :lastRunAt WHERE id = :id")
    suspend fun updateLastRunAt(id: Long, lastRunAt: Long)

    @Insert
    suspend fun insert(entity: BackupTaskEntity): Long

    @Update
    suspend fun update(entity: BackupTaskEntity)

    @Delete
    suspend fun delete(entity: BackupTaskEntity)
}

@Dao
interface BackupLogDao {
    @Query("SELECT * FROM backup_logs ORDER BY ranAt DESC LIMIT 5")
    fun observeRecent(): LiveData<List<BackupLogEntity>>

    @Query("SELECT * FROM backup_logs WHERE taskId = :taskId ORDER BY ranAt DESC LIMIT 200")
    fun observeByTask(taskId: Long): LiveData<List<BackupLogEntity>>

    @Insert
    suspend fun insert(entity: BackupLogEntity)

    /** Keeps only the most recent [keep] rows per task. */
    @Query(
        """
        DELETE FROM backup_logs WHERE taskId = :taskId AND id NOT IN (
            SELECT id FROM backup_logs WHERE taskId = :taskId ORDER BY ranAt DESC LIMIT :keep
        )
        """
    )
    suspend fun trimForTask(taskId: Long, keep: Int)

    @Query("DELETE FROM backup_logs WHERE taskId = :taskId")
    suspend fun deleteAllForTask(taskId: Long)
}

@Dao
interface CachedThumbnailDao {
    @Query("SELECT * FROM cached_thumbnails WHERE connectionId = :connectionId AND remotePath = :remotePath")
    suspend fun get(connectionId: Long, remotePath: String): CachedThumbnailEntity?

    @Query("SELECT * FROM cached_thumbnails WHERE connectionId = :connectionId")
    suspend fun getAllForConnection(connectionId: Long): List<CachedThumbnailEntity>

    @Query("SELECT * FROM cached_thumbnails WHERE connectionId = :connectionId ORDER BY lastAccessTime ASC")
    suspend fun getAllForConnectionByAge(connectionId: Long): List<CachedThumbnailEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: CachedThumbnailEntity)

    @Query("DELETE FROM cached_thumbnails WHERE connectionId = :connectionId AND remotePath = :remotePath")
    suspend fun delete(connectionId: Long, remotePath: String)

    @Query("DELETE FROM cached_thumbnails WHERE connectionId = :connectionId")
    suspend fun deleteAllForConnection(connectionId: Long): Int

    @Query("SELECT COALESCE(SUM(sizeBytes), 0) FROM cached_thumbnails WHERE connectionId = :connectionId")
    suspend fun totalSizeForConnection(connectionId: Long): Long
}

@Dao
interface SyncRecordDao {
    @Query("SELECT * FROM sync_records WHERE taskId = :taskId")
    suspend fun getAllForTask(taskId: Long): List<SyncRecordEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SyncRecordEntity)

    @Query("DELETE FROM sync_records WHERE taskId = :taskId AND relPath = :relPath")
    suspend fun delete(taskId: Long, relPath: String)

    @Query("DELETE FROM sync_records WHERE taskId = :taskId")
    suspend fun deleteAllForTask(taskId: Long)

    /**
     * Deletes specific stale relative paths in bounded batches (e.g. chunked(400)), avoiding
     * SQLite's 999 bind-variable limit and empty `NOT IN ()` syntax errors on large/empty folders.
     */
    @Query("DELETE FROM sync_records WHERE taskId = :taskId AND relPath IN (:relPaths)")
    suspend fun deleteByPaths(taskId: Long, relPaths: List<String>)
}

@Dao
interface CachedFileDao {
    @Query("SELECT * FROM cached_files WHERE connectionId = :connectionId AND remotePath = :remotePath")
    suspend fun get(connectionId: Long, remotePath: String): CachedFileEntity?

    @Query("SELECT * FROM cached_files WHERE connectionId = :connectionId")
    suspend fun getAllForConnection(connectionId: Long): List<CachedFileEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: CachedFileEntity)

    @Query("DELETE FROM cached_files WHERE connectionId = :connectionId AND remotePath = :remotePath")
    suspend fun delete(connectionId: Long, remotePath: String)

    @Query("DELETE FROM cached_files WHERE connectionId = :connectionId")
    suspend fun deleteAllForConnection(connectionId: Long): Int

    @Query("SELECT * FROM cached_files WHERE connectionId = :connectionId AND kind IN (:kinds)")
    suspend fun getByConnectionAndKinds(connectionId: Long, kinds: List<String>): List<CachedFileEntity>

    @Query("DELETE FROM cached_files WHERE connectionId = :connectionId AND kind IN (:kinds)")
    suspend fun deleteByConnectionAndKinds(connectionId: Long, kinds: List<String>): Int

    @Query("SELECT COALESCE(SUM(sizeBytes), 0) FROM cached_files WHERE connectionId = :connectionId")
    suspend fun totalSizeForConnection(connectionId: Long): Long

    /** Oldest-accessed first, for LRU eviction. */
    @Query("SELECT * FROM cached_files WHERE connectionId = :connectionId ORDER BY lastAccessTime ASC")
    suspend fun getAllForConnectionByAge(connectionId: Long): List<CachedFileEntity>
}

@Dao
interface PinnedFolderDao {
    @Query("SELECT * FROM pinned_folders ORDER BY sortOrder ASC, createdAt DESC")
    fun observeAll(): LiveData<List<PinnedFolderEntity>>

    @Query("SELECT * FROM pinned_folders ORDER BY sortOrder ASC, createdAt DESC")
    suspend fun getAll(): List<PinnedFolderEntity>

    @Query("SELECT * FROM pinned_folders WHERE isRemote = :isRemote AND connectionId = :connectionId AND path = :path LIMIT 1")
    suspend fun find(isRemote: Boolean, connectionId: Long, path: String): PinnedFolderEntity?

    @Query("SELECT MIN(sortOrder) FROM pinned_folders")
    suspend fun getMinSortOrder(): Int?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entity: PinnedFolderEntity): Long

    @Update
    suspend fun update(entity: PinnedFolderEntity)

    @Query("DELETE FROM pinned_folders WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM pinned_folders WHERE isRemote = 1 AND connectionId = :connectionId")
    suspend fun deleteByConnection(connectionId: Long)

    @Query("DELETE FROM pinned_folders WHERE isRemote = :isRemote AND connectionId = :connectionId AND path = :path")
    suspend fun deleteByLocation(isRemote: Boolean, connectionId: Long, path: String)
}

@Dao
interface CachedDirectoryDao {
    @Query("SELECT * FROM cached_directories WHERE connectionId = :connectionId AND dirPath = :dirPath LIMIT 1")
    suspend fun get(connectionId: Long, dirPath: String): CachedDirectoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: CachedDirectoryEntity)

    @Query("DELETE FROM cached_directories WHERE connectionId = :connectionId AND dirPath = :dirPath")
    suspend fun delete(connectionId: Long, dirPath: String)

    @Query("DELETE FROM cached_directories WHERE connectionId = :connectionId AND (dirPath = :normPath OR dirPath LIKE :prefixPattern ESCAPE '\\')")
    suspend fun deletePathAndDescendants(connectionId: Long, normPath: String, prefixPattern: String)

    @Query("DELETE FROM cached_directories WHERE connectionId = :connectionId")
    suspend fun deleteAllForConnection(connectionId: Long): Int

    @Query("SELECT COALESCE(SUM(sizeBytes), 0) FROM cached_directories WHERE connectionId = :connectionId")
    suspend fun totalSizeForConnection(connectionId: Long): Long

    @Query("SELECT COUNT(*) FROM cached_directories WHERE connectionId = :connectionId")
    suspend fun countForConnection(connectionId: Long): Int

    @Query(
        """
        DELETE FROM cached_directories WHERE connectionId = :connectionId AND dirPath NOT IN (
            SELECT dirPath FROM cached_directories WHERE connectionId = :connectionId
            ORDER BY updatedAt DESC LIMIT :keepCount
        )
        """
    )
    suspend fun trimForConnection(connectionId: Long, keepCount: Int)
}

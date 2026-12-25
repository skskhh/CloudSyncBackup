package com.cloudsync.backup.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.cloudsync.backup.util.encryptedForDb
import com.cloudsync.backup.util.hasUnencryptedSecrets

@Database(
    entities = [
        RemoteConnectionEntity::class,
        BackupTaskEntity::class,
        BackupLogEntity::class,
        CachedFileEntity::class,
        CachedThumbnailEntity::class,
        SyncRecordEntity::class,
        PinnedFolderEntity::class,
        CachedDirectoryEntity::class
    ],
    version = 7,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun remoteConnectionDao(): RemoteConnectionDao
    abstract fun backupTaskDao(): BackupTaskDao
    abstract fun backupLogDao(): BackupLogDao
    abstract fun cachedFileDao(): CachedFileDao
    abstract fun cachedThumbnailDao(): CachedThumbnailDao
    abstract fun syncRecordDao(): SyncRecordDao
    abstract fun pinnedFolderDao(): PinnedFolderDao
    abstract fun cachedDirectoryDao(): CachedDirectoryDao

    companion object {
        @Volatile private var INSTANCE: AppDatabase? = null

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE remote_connections ADD COLUMN sftpKnownHostKey TEXT NOT NULL DEFAULT ''"
                )
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `pinned_folders` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `title` TEXT NOT NULL,
                        `isRemote` INTEGER NOT NULL,
                        `connectionId` INTEGER NOT NULL,
                        `path` TEXT NOT NULL,
                        `sortOrder` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_pinned_folders_isRemote_connectionId_path` ON `pinned_folders` (`isRemote`, `connectionId`, `path`)"
                )
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `cached_directories` (
                        `connectionId` INTEGER NOT NULL,
                        `dirPath` TEXT NOT NULL,
                        `itemsJson` TEXT NOT NULL,
                        `sizeBytes` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`connectionId`, `dirPath`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_cached_directories_connectionId_updatedAt` ON `cached_directories` (`connectionId`, `updatedAt`)"
                )
            }
        }

        fun get(context: Context): AppDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "cloudsync.db"
                )
                    .addMigrations(MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
                    .fallbackToDestructiveMigrationFrom(1, 2, 3)
                    .build()
                    .also { INSTANCE = it }
            }

        /** One-shot upgrade for pre-v5 plaintext secret columns on disk. */
        suspend fun migratePlaintextSecretsIfNeeded(context: Context) {
            val dao = get(context).remoteConnectionDao()
            for (raw in dao.getAllRaw()) {
                if (raw.hasUnencryptedSecrets()) {
                    dao.updateRaw(raw.encryptedForDb())
                }
            }
        }
    }
}

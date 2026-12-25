package com.cloudsync.backup

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.cloudsync.backup.data.cache.RoomDirectoryCacheStore
import com.cloudsync.backup.data.db.AppDatabase
import com.cloudsync.backup.ui.browser.DirectoryListingCache
import com.cloudsync.backup.util.ThemePrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

class App : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        instance = this
        DirectoryListingCache.attachPersistentStore(RoomDirectoryCacheStore(this))
        ThemePrefs.applyPersisted(this)
        cleanupLeftoverTempFiles()
        appScope.launch {
            runCatching { AppDatabase.migratePlaintextSecretsIfNeeded(this@App) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_BACKUP,
                    "备份任务",
                    NotificationManager.IMPORTANCE_LOW
                ).apply { description = "多源云备份中心 - 后台备份进度通知" }
            )
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_BACKUP_RESULT,
                    "备份结果",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply { description = "每次备份计划运行完成后的结果通知" }
            )
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_TRANSFER,
                    "文件传输",
                    NotificationManager.IMPORTANCE_LOW
                ).apply { description = "文件复制/移动进度通知，最小化粘贴进度条后在此显示" }
            )
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_TRANSFER_RESULT,
                    "文件传输结果",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply { description = "文件复制/移动完成、取消或失败时的结果通知" }
            )
        }
    }

    /**
     * Sweeps leftover scratch/staging files from `cacheDir` and incomplete `.tmp_` downloads
     * inside `filesDir` cache folders in case the process was killed mid-transfer.
     */
    private fun cleanupLeftoverTempFiles() {
        appScope.launch {
            runCatching {
                val prefixes = listOf(
                    "preview_", "video_", "audio_", "pdf_preview_",
                    "archive_preview_", "archive_entry_", "scratch_",
                    "sftp_copy_", "webdav_put_", "s3_put_"
                )
                cacheDir?.listFiles()?.forEach { f ->
                    if (prefixes.any { f.name.startsWith(it) }) {
                        runCatching { f.delete() }
                    }
                }
                listOf("remote_file_cache", "remote_thumb_cache").forEach { dirName ->
                    File(filesDir, dirName).listFiles()?.forEach { f ->
                        if (f.name.contains(".tmp_")) {
                            runCatching { f.delete() }
                        }
                    }
                }
            }
        }
    }

    companion object {
        lateinit var instance: App
            private set

        const val CHANNEL_BACKUP = "backup_channel"
        const val CHANNEL_BACKUP_RESULT = "backup_result_channel"
        const val CHANNEL_TRANSFER = "transfer_channel"
        const val CHANNEL_TRANSFER_RESULT = "transfer_result_channel"
    }
}

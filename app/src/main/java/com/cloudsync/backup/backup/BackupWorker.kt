package com.cloudsync.backup.backup

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.cloudsync.backup.App
import com.cloudsync.backup.R
import com.cloudsync.backup.data.db.AppDatabase

/**
 * WorkManager execution path for scheduled backups when Android 12–14+ exact-alarm permission
 * is unavailable (preventing `ForegroundServiceStartNotAllowedException` from inexact alarms).
 */
class BackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val taskId = inputData.getLong(KEY_TASK_ID, -1L)
        if (!BackupTaskRunner.tryAcquireTask(taskId)) {
            return Result.success()
        }
        try {
            runCatching { setForeground(buildForegroundInfo("正在准备备份任务...")) }
            BackupTaskRunner.executeOwnedTask(applicationContext, taskId) { status ->
                runCatching { setForegroundAsync(buildForegroundInfo(status)) }
            }
            // Schedule next occurrence if this was a recurring scheduled trigger (not a one-off fallback).
            if (inputData.getBoolean(KEY_RESCHEDULE_NEXT, true)) {
                val freshTask = AppDatabase.get(applicationContext).backupTaskDao().getById(taskId)
                if (freshTask != null && freshTask.enabled) {
                    BackupScheduler.scheduleTask(applicationContext, freshTask)
                }
            }
            return Result.success()
        } finally {
            BackupTaskRunner.releaseTask(taskId)
        }
    }

    private fun buildForegroundInfo(text: String): ForegroundInfo {
        val cancelPi = androidx.work.WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)
        val notif = NotificationCompat.Builder(applicationContext, App.CHANNEL_BACKUP)
            .setContentTitle("多源云备份中心")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_sync)
            .setOngoing(true)
            .addAction(R.drawable.ic_close, "停止备份", cancelPi)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(WORKER_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(WORKER_NOTIF_ID, notif)
        }
    }

    companion object {
        const val KEY_TASK_ID = "taskId"
        const val KEY_RESCHEDULE_NEXT = "rescheduleNext"
        private const val WORKER_NOTIF_ID = 4202
    }
}

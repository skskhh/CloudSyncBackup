package com.cloudsync.backup.backup

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.cloudsync.backup.App
import com.cloudsync.backup.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class BackupForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeRuns = 0
    private var latestStartId = 0
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL_BACKUP) {
            val cancelId = intent.getLongExtra("taskId", -1L)
            if (cancelId >= 0) {
                BackupTaskRunner.cancelTaskRun(cancelId)
            } else {
                BackupTaskRunner.cancelAllRunningTasks()
            }
            Toast.makeText(applicationContext, "已停止备份任务", Toast.LENGTH_SHORT).show()
            if (activeRuns == 0) {
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelfResult(startId)
            }
            return START_NOT_STICKY
        }

        latestStartId = startId
        val taskId = intent?.getLongExtra("taskId", -1L) ?: -1L
        val manualRun = intent?.getBooleanExtra(EXTRA_MANUAL_RUN, false) ?: false
        startDataSyncForeground(buildNotification("正在准备备份任务...", taskId))

        if (!BackupTaskRunner.tryAcquireTask(taskId)) {
            if (activeRuns == 0) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelfResult(latestStartId)
            }
            return START_NOT_STICKY
        }
        activeRuns++
        acquireOrExtendWakeLock()

        scope.launch {
            try {
                BackupTaskRunner.executeOwnedTask(
                    context = this@BackupForegroundService,
                    taskId = taskId,
                    allowDisabled = manualRun
                ) { status ->
                    updateNotification(status, taskId)
                }
            } finally {
                BackupTaskRunner.releaseTask(taskId)
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    activeRuns = (activeRuns - 1).coerceAtLeast(0)
                    if (activeRuns == 0) {
                        releaseWakeLock()
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelfResult(latestStartId)
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        BackupTaskRunner.cancelAllRunningTasks()
        scope.cancel()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startDataSyncForeground(notification: Notification) {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notification, fgsType)
    }

    private fun acquireOrExtendWakeLock() {
        val wl = wakeLock ?: run {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cloudsync:backup-transfer").apply {
                setReferenceCounted(false)
            }.also { wakeLock = it }
        }
        wl.acquire(30 * 60 * 1000L)
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseWakeLock()
        scope.cancel()
    }

    private fun buildNotification(text: String, taskId: Long): Notification {
        val cancelIntent = Intent(this, BackupForegroundService::class.java).apply {
            action = ACTION_CANCEL_BACKUP
            putExtra("taskId", if (activeRuns > 1) -1L else taskId)
        }
        val cancelPi = PendingIntent.getService(
            this,
            0,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, App.CHANNEL_BACKUP)
            .setContentTitle("多源云备份中心")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_sync)
            .setOngoing(true)
            .addAction(R.drawable.ic_close, "停止备份", cancelPi)
            .build()
    }

    private fun updateNotification(text: String, taskId: Long) {
        val mgr = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        mgr.notify(NOTIF_ID, buildNotification(text, taskId))
    }

    companion object {
        const val EXTRA_MANUAL_RUN = "manualRun"
        const val ACTION_CANCEL_BACKUP = "com.cloudsync.backup.action.CANCEL_BACKUP"
        private const val NOTIF_ID = 4201
    }
}

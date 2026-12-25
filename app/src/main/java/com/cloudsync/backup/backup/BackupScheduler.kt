package com.cloudsync.backup.backup

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.cloudsync.backup.data.db.BackupTaskEntity
import java.util.Calendar
import java.util.concurrent.TimeUnit

object BackupScheduler {

    private fun uniqueWorkName(taskId: Long) = "cloudsync_scheduled_backup_$taskId"
    private fun immediateWorkName(taskId: Long) = "${uniqueWorkName(taskId)}_immediate"

    fun hasExactAlarmPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        return am.canScheduleExactAlarms()
    }

    /**
     * Uses `AlarmManager.setExactAndAllowWhileIdle` when exact-alarm permission is granted
     * (exempted to start a foreground service from background on Android 12–14+), and cleanly
     * falls back to [WorkManager] with network constraints when exact alarms are denied —
     * avoiding `ForegroundServiceStartNotAllowedException` crashes from inexact `setWindow`.
     */
    fun scheduleTask(context: Context, task: BackupTaskEntity) {
        if (!task.enabled) {
            cancelTask(context, task.id)
            return
        }
        val triggerAt = nextTriggerTime(task)
        if (hasExactAlarmPermission(context)) {
            WorkManager.getInstance(context).cancelUniqueWork(uniqueWorkName(task.id))
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, BackupAlarmReceiver::class.java).apply {
                putExtra("taskId", task.id)
            }
            val pi = PendingIntent.getBroadcast(
                context,
                task.id.toInt(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                return
            } catch (_: SecurityException) {
                // Fall through to WorkManager below if permission was revoked concurrently.
            }
        }

        // Exact alarm unavailable: cancel any stale alarm and schedule via WorkManager.
        cancelAlarmOnly(context, task.id)
        val delayMs = (triggerAt - System.currentTimeMillis()).coerceAtLeast(1000L)
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (task.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<BackupWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setConstraints(constraints)
            .setInputData(
                workDataOf(
                    BackupWorker.KEY_TASK_ID to task.id,
                    BackupWorker.KEY_RESCHEDULE_NEXT to true
                )
            )
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            uniqueWorkName(task.id),
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    /** Immediate WorkManager fallback if OS blocks `startForegroundService` from a receiver. */
    fun enqueueImmediateFallback(context: Context, task: BackupTaskEntity) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (task.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<BackupWorker>()
            .setConstraints(constraints)
            .setInputData(
                workDataOf(
                    BackupWorker.KEY_TASK_ID to task.id,
                    BackupWorker.KEY_RESCHEDULE_NEXT to false
                )
            )
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            immediateWorkName(task.id),
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    private fun cancelAlarmOnly(context: Context, taskId: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, BackupAlarmReceiver::class.java)
        val pi = PendingIntent.getBroadcast(
            context,
            taskId.toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        am.cancel(pi)
    }

    fun cancelTask(context: Context, taskId: Long) {
        cancelAlarmOnly(context, taskId)
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(uniqueWorkName(taskId))
        wm.cancelUniqueWork(immediateWorkName(taskId))
    }

    fun nextTriggerTime(task: BackupTaskEntity): Long {
        val now = Calendar.getInstance()
        val candidate = Calendar.getInstance()
        candidate.set(Calendar.HOUR_OF_DAY, task.hour)
        candidate.set(Calendar.MINUTE, task.minute)
        candidate.set(Calendar.SECOND, 0)
        candidate.set(Calendar.MILLISECOND, 0)

        val days = if (task.weekdays.isEmpty()) (1..7).toSet() else task.weekdays

        for (offset in 0..7) {
            val c = candidate.clone() as Calendar
            c.add(Calendar.DAY_OF_YEAR, offset)
            if (days.contains(c.get(Calendar.DAY_OF_WEEK)) && c.timeInMillis > now.timeInMillis) {
                return c.timeInMillis
            }
        }
        candidate.add(Calendar.DAY_OF_YEAR, 1)
        return candidate.timeInMillis
    }
}

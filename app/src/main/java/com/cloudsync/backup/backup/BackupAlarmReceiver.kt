package com.cloudsync.backup.backup

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.cloudsync.backup.data.db.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BackupAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val taskId = intent.getLongExtra("taskId", -1L)
        if (taskId < 0) return

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val task = AppDatabase.get(context).backupTaskDao().getById(taskId)
                if (task != null && task.enabled) {
                    try {
                        val svcIntent = Intent(context, BackupForegroundService::class.java)
                        svcIntent.putExtra("taskId", taskId)
                        ContextCompat.startForegroundService(context, svcIntent)
                    } catch (_: Exception) {
                        // Safety fallback on strict OEM / Android 12+ background FGS restrictions.
                        BackupScheduler.enqueueImmediateFallback(context, task)
                    }
                    BackupScheduler.scheduleTask(context, task)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}

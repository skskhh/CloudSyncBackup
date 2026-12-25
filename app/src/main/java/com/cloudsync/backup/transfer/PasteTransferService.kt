package com.cloudsync.backup.transfer

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.cloudsync.backup.App
import com.cloudsync.backup.R
import com.cloudsync.backup.ui.transfer.PasteProgressActivity
import com.cloudsync.backup.util.FileUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Keeps the paste's ongoing-progress notification alive by observing [PasteTransferManager.state].
 */
class PasteTransferService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.Main)
    private var collectJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            PasteTransferManager.cancel()
            if (!PasteTransferManager.isRunning) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelfResult(startId)
            }
            return START_NOT_STICKY
        }

        val initialNotif = buildOngoingNotification(PasteTransferManager.state.value)
        startDataSyncForeground(initialNotif)

        collectJob?.cancel()
        collectJob = serviceScope.launch {
            PasteTransferManager.state.collect { state ->
                when (state) {
                    is PasteState.Scanning, is PasteState.Running,
                    is PasteState.NeedsConflictResolution, is PasteState.Finalizing ->
                        updateOngoingNotification(state)

                    is PasteState.Success -> {
                        collectJob?.cancel()
                        if (state.failedCount > 0) {
                            stopForeground(STOP_FOREGROUND_DETACH)
                            postResultNotification(state)
                        } else {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            Toast.makeText(
                                applicationContext,
                                "${state.operationLabel}已完成",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        stopSelf()
                    }

                    PasteState.Cancelled -> {
                        collectJob?.cancel()
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        Toast.makeText(applicationContext, "已取消", Toast.LENGTH_SHORT).show()
                        stopSelf()
                    }

                    is PasteState.Failed -> {
                        collectJob?.cancel()
                        stopForeground(STOP_FOREGROUND_DETACH)
                        postResultNotification(state)
                        stopSelf()
                    }

                    PasteState.Idle -> {
                        collectJob?.cancel()
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startDataSyncForeground(notification: Notification) {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notification, fgsType)
    }

    override fun onTimeout(startId: Int) {
        PasteTransferManager.cancel()
        collectJob?.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        collectJob?.cancel()
        collectJob = null
    }

    private fun updateOngoingNotification(state: PasteState) {
        val mgr = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        mgr.notify(NOTIF_ID, buildOngoingNotification(state))
    }

    private fun postResultNotification(state: PasteState) {
        val mgr = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val intent = Intent(this, PasteProgressActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, App.CHANNEL_TRANSFER_RESULT)
            .setAutoCancel(true)
            .setOngoing(false)
            .setContentIntent(contentPendingIntent)

        when (state) {
            is PasteState.Success -> {
                val summary = buildString {
                    append("成功 ${state.successCount}")
                    if (state.skippedCount > 0) append("，跳过 ${state.skippedCount}")
                    if (state.failedCount > 0) append("，失败 ${state.failedCount}")
                    append(" / 共 ${state.fileCount}")
                }
                builder
                    .setSmallIcon(if (state.failedCount > 0) R.drawable.ic_close else R.drawable.ic_check_circle)
                    .setContentTitle(
                        if (state.failedCount > 0) "${state.operationLabel}完成（有失败）"
                        else "${state.operationLabel}完成"
                    )
                    .setContentText(summary)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(formatResults(state.results)))
            }

            is PasteState.Failed -> builder
                .setSmallIcon(R.drawable.ic_close)
                .setContentTitle("操作失败")
                .setContentText(state.message.ifBlank { "可能是网络连接中断，请点击查看详情" })

            else -> builder.setSmallIcon(R.drawable.ic_paste).setContentTitle("已结束")
        }
        mgr.notify(RESULT_NOTIF_ID, builder.build())
    }

    private fun formatResults(results: List<FileTransferResult>): String {
        if (results.isEmpty()) return ""
        return results.take(30).joinToString("\n") { r ->
            val tag = when (r.status) {
                FileTransferStatus.SUCCESS -> "✓"
                FileTransferStatus.SKIPPED -> "○"
                FileTransferStatus.FAILED -> "✗"
            }
            val msg = r.message?.let { " — $it" } ?: ""
            "$tag ${r.fileName}$msg"
        } + if (results.size > 30) "\n…共 ${results.size} 项" else ""
    }

    private fun buildOngoingNotification(state: PasteState): Notification {
        val intent = Intent(this, PasteProgressActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this, 1, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelPendingIntent = PendingIntent.getService(
            this, 0,
            Intent(this, PasteTransferService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, App.CHANNEL_TRANSFER)
            .setSmallIcon(R.drawable.ic_paste)
            .setOngoing(true)
            .setContentIntent(contentPendingIntent)

        when (state) {
            is PasteState.Scanning -> builder
                .setContentTitle("正在${state.operationLabel}")
                .setContentText("正在计算文件大小…")
                .setProgress(0, 0, true)
                .addAction(R.drawable.ic_close, "取消", cancelPendingIntent)

            is PasteState.Running -> {
                if (state.isAtomicServerOp) {
                    builder
                        .setContentTitle("正在${state.operationLabel} · 处理中")
                        .setContentText("${state.currentFileName}（${state.fileIndex}/${state.fileCount}，服务端处理）")
                        .setProgress(0, 0, true)
                        .addAction(R.drawable.ic_close, "取消", cancelPendingIntent)
                } else {
                    val speedText = if (state.bytesPerSecond > 0) " · ${FileUtils.formatSpeed(state.bytesPerSecond)}" else ""
                    val etaText = FileUtils.formatEta(state.etaSeconds).let { if (it.isNotEmpty()) " · $it" else "" }
                    builder
                        .setContentTitle("正在${state.operationLabel} · ${state.percent}%$speedText")
                        .setContentText(
                            "${state.currentFileName}（${state.fileIndex}/${state.fileCount}，" +
                                "${FileUtils.formatSize(state.bytesTransferred)}/${FileUtils.formatSize(state.totalBytes)}）$etaText"
                        )
                        .setProgress(100, state.percent, false)
                        .addAction(R.drawable.ic_close, "取消", cancelPendingIntent)
                }
            }

            is PasteState.Finalizing -> builder
                .setContentTitle("正在${state.operationLabel} · 收尾中")
                .setContentText("正在清理已移动的源文件夹…")
                .setProgress(0, 0, true)
                .addAction(R.drawable.ic_close, "取消", cancelPendingIntent)

            is PasteState.NeedsConflictResolution -> builder
                .setContentTitle("「${state.fileName}」已存在")
                .setContentText("点击返回应用选择处理方式（跳过/覆盖/保留两者）")
                .setProgress(0, 0, false)
                .addAction(R.drawable.ic_close, "取消", cancelPendingIntent)

            else -> builder.setContentTitle("准备中…")
        }
        return builder.build()
    }

    companion object {
        private const val NOTIF_ID = 4301
        private const val RESULT_NOTIF_ID = 4302
        const val ACTION_CANCEL = "com.cloudsync.backup.action.PASTE_CANCEL"
    }
}

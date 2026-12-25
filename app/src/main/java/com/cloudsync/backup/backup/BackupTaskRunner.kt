package com.cloudsync.backup.backup

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.app.NotificationCompat
import com.cloudsync.backup.App
import com.cloudsync.backup.R
import com.cloudsync.backup.data.cache.RemoteFileCacheManager
import com.cloudsync.backup.data.db.AppDatabase
import com.cloudsync.backup.data.db.BackupLogEntity
import com.cloudsync.backup.data.db.BackupTaskEntity
import com.cloudsync.backup.data.model.BackupDirection
import com.cloudsync.backup.data.storage.LocalStorageClient
import com.cloudsync.backup.data.storage.StorageClientFactory
import com.cloudsync.backup.transfer.ActiveIoRegistry
import com.cloudsync.backup.transfer.IoScope
import com.cloudsync.backup.transfer.IoScopeElement
import com.cloudsync.backup.ui.browser.DirectoryListingCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared execution pipeline for scheduled/manual backups, invoked by both [BackupForegroundService]
 * (exact alarms / manual "立即同步") and [BackupWorker] (WorkManager fallback on Android 12–14+
 * when `SCHEDULE_EXACT_ALARM` is not granted).
 */
object BackupTaskRunner {

    private const val RESULT_NOTIF_ID_BASE = 5000
    private const val LOG_RETENTION_PER_TASK = 200

    private val runningTaskIds = Collections.synchronizedSet(mutableSetOf<Long>())
    private val cancelledTaskIds = Collections.synchronizedSet(mutableSetOf<Long>())
    private val activeJobs = ConcurrentHashMap<Long, Job>()

    private val _runningTaskIdsFlow = MutableStateFlow<Set<Long>>(emptySet())
    val runningTaskIdsFlow: StateFlow<Set<Long>> = _runningTaskIdsFlow

    fun tryAcquireTask(taskId: Long): Boolean {
        if (taskId < 0) return false
        val added = runningTaskIds.add(taskId)
        if (added) {
            cancelledTaskIds.remove(taskId)
            _runningTaskIdsFlow.value = runningTaskIds.toSet()
        }
        return added
    }

    fun releaseTask(taskId: Long) {
        activeJobs.remove(taskId)
        cancelledTaskIds.remove(taskId)
        if (runningTaskIds.remove(taskId)) {
            _runningTaskIdsFlow.value = runningTaskIds.toSet()
        }
    }

    fun cancelTaskRun(taskId: Long) {
        if (taskId < 0) return
        cancelledTaskIds.add(taskId)
        activeJobs[taskId]?.cancel()
        // If every currently running backup task has been asked to cancel, force-abort blocking sockets too.
        val snapshot = runningTaskIds.toSet()
        if (snapshot.isEmpty() || snapshot.all { it in cancelledTaskIds }) {
            CoroutineScope(Dispatchers.IO).launch {
                ActiveIoRegistry.cancelScope(IoScope.BACKUP)
            }
        }
    }

    fun cancelAllRunningTasks() {
        val snapshot = runningTaskIds.toSet()
        cancelledTaskIds.addAll(snapshot)
        snapshot.forEach { id -> activeJobs[id]?.cancel() }
        CoroutineScope(Dispatchers.IO).launch {
            ActiveIoRegistry.cancelScope(IoScope.BACKUP)
        }
    }

    suspend fun executeOwnedTask(
        context: Context,
        taskId: Long,
        allowDisabled: Boolean = false,
        onStatusUpdate: (String) -> Unit = {}
    ) = withContext(Dispatchers.IO + IoScopeElement(IoScope.BACKUP)) {
        coroutineContext[Job]?.let { activeJobs[taskId] = it }
        val appCtx = context.applicationContext
        val db = AppDatabase.get(appCtx)
        val task = db.backupTaskDao().getById(taskId) ?: return@withContext
        if (!allowDisabled && !task.enabled) return@withContext

        val conn = db.remoteConnectionDao().getById(task.remoteConnectionId)
        if (conn == null) {
            val msg = "失败：远端连接配置不存在，可能已被删除"
            logResult(db, task, success = false, filesTransferred = 0, message = msg)
            notifyRunResult(appCtx, task, success = false, titleSuffix = "备份失败", bodyText = msg)
            return@withContext
        }

        onStatusUpdate("正在等待网络就绪...")
        awaitNetworkReady(appCtx, requireWifi = task.wifiOnly)

        if (task.wifiOnly && !isOnUnmeteredOrWifi(appCtx)) {
            val msg = "已跳过：当前不是 Wi-Fi 网络（任务限制为仅 Wi-Fi 执行）"
            logResult(db, task, success = false, filesTransferred = 0, message = msg)
            notifyRunResult(appCtx, task, success = false, titleSuffix = "已跳过", bodyText = msg)
            return@withContext
        }

        val local = LocalStorageClient()
        val remote = StorageClientFactory.create(conn)
        try {
            val result = runWithRetry(taskId = taskId, maxRetries = 2, onRetry = { attempt, max ->
                onStatusUpdate("同步失败，正在重试 ($attempt/$max)...")
            }) {
                BackupEngine.run(
                    task.id,
                    task.direction,
                    local,
                    task.localPath,
                    remote,
                    task.remotePath,
                    db.syncRecordDao()
                ) { fileName ->
                    if (taskId in cancelledTaskIds) throw CancellationException("User cancelled backup")
                    onStatusUpdate("正在同步：$fileName")
                }
            }

            if (taskId in cancelledTaskIds) {
                throw CancellationException("User cancelled backup")
            }

            logResult(db, task, success = result.success, filesTransferred = result.filesTransferred, message = result.message)
            db.backupTaskDao().updateLastRunAt(task.id, System.currentTimeMillis())

            invalidateCachesForTask(appCtx, task)

            if (result.success) {
                notifyRunResult(
                    appCtx,
                    task,
                    success = true,
                    titleSuffix = "备份成功",
                    bodyText = "共同步 ${result.filesTransferred} 个文件"
                )
            } else {
                notifyRunResult(
                    appCtx,
                    task,
                    success = false,
                    titleSuffix = "备份失败",
                    bodyText = result.message
                )
            }
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                invalidateCachesForTask(appCtx, task)
                if (taskId in cancelledTaskIds) {
                    logResult(db, task, success = false, filesTransferred = 0, message = "已手动停止备份任务")
                }
            }
            throw ce
        } catch (e: Exception) {
            if (taskId in cancelledTaskIds) {
                withContext(NonCancellable) {
                    invalidateCachesForTask(appCtx, task)
                    logResult(db, task, success = false, filesTransferred = 0, message = "已手动停止备份任务")
                }
                return@withContext
            }
            val msg = "失败：${e.message}"
            logResult(db, task, success = false, filesTransferred = 0, message = msg)
            notifyRunResult(appCtx, task, success = false, titleSuffix = "备份失败", bodyText = msg)
        } finally {
            runCatching { remote.close() }
        }
    }

    private suspend fun invalidateCachesForTask(appCtx: Context, task: BackupTaskEntity) {
        runCatching {
            DirectoryListingCache.invalidatePathAndDescendants(false, -1L, task.localPath)
            DirectoryListingCache.invalidatePathAndDescendants(true, task.remoteConnectionId, task.remotePath)
        }
        val modifiesRemote = task.direction == BackupDirection.COPY_LOCAL_TO_REMOTE ||
            task.direction == BackupDirection.SYNC_LOCAL_TO_REMOTE
        if (modifiesRemote) {
            runCatching {
                RemoteFileCacheManager.invalidate(appCtx, task.remoteConnectionId, task.remotePath, isDirectory = true)
            }
        }
    }

    private suspend fun logResult(
        db: AppDatabase,
        task: BackupTaskEntity,
        success: Boolean,
        filesTransferred: Int,
        message: String
    ) {
        db.backupLogDao().insert(
            BackupLogEntity(
                taskId = task.id,
                taskName = task.name,
                ranAt = System.currentTimeMillis(),
                success = success,
                filesTransferred = filesTransferred,
                message = message
            )
        )
        db.backupLogDao().trimForTask(task.id, LOG_RETENTION_PER_TASK)
    }

    private suspend fun awaitNetworkReady(
        context: Context,
        requireWifi: Boolean = false,
        timeoutMs: Long = 8000L,
        pollIntervalMs: Long = 500L
    ) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            val connected = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val wifiSatisfied = !requireWifi || isOnUnmeteredOrWifi(context)
            if (connected && wifiSatisfied) return
            delay(pollIntervalMs)
        }
    }

    private suspend fun runWithRetry(
        taskId: Long,
        maxRetries: Int,
        onRetry: (Int, Int) -> Unit,
        block: suspend () -> BackupResult
    ): BackupResult {
        var attempt = 0
        while (true) {
            if (taskId in cancelledTaskIds) throw CancellationException("User cancelled backup")
            val result = block()
            if (taskId in cancelledTaskIds) throw CancellationException("User cancelled backup")
            if (result.success || attempt >= maxRetries || result.message.contains("主机指纹")) {
                return result
            }
            attempt++
            onRetry(attempt, maxRetries)
            delay(attempt * 3000L)
        }
    }

    private fun isOnUnmeteredOrWifi(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun notifyRunResult(
        context: Context,
        task: BackupTaskEntity,
        success: Boolean,
        titleSuffix: String,
        bodyText: String
    ) {
        val openIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val pendingIntent = openIntent?.let {
            PendingIntent.getActivity(
                context,
                task.id.toInt(),
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        val notification = NotificationCompat.Builder(context, App.CHANNEL_BACKUP_RESULT)
            .setContentTitle("「${task.name}」$titleSuffix")
            .setContentText(bodyText)
            .setSmallIcon(if (success) R.drawable.ic_check_circle else R.drawable.ic_close)
            .setAutoCancel(true)
            .apply { if (pendingIntent != null) setContentIntent(pendingIntent) }
            .build()
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        mgr.notify(RESULT_NOTIF_ID_BASE + task.id.toInt(), notification)
    }
}

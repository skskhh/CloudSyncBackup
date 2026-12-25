package com.cloudsync.backup.transfer

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.cloudsync.backup.data.cache.RemoteFileCacheManager
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.data.storage.StorageClient
import com.cloudsync.backup.ui.browser.DirectoryListingCache
import com.cloudsync.backup.util.FileClipboard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns the single in-flight clipboard-paste coroutine for the whole process.
 *
 * Key safety & performance guarantees:
 * - Scoped I/O cancellation ([IoScope.PASTE]): cancelling a paste never kills a background backup.
 * - Self-move / self-copy / folder-into-own-subfolder guards prevent accidental file deletion or recursion.
 * - Cross-folder folder conflicts prompt the user (Merge / Keep Both `Folder (2)` / Skip), and
 *   file-vs-folder type mismatches hide impossible Overwrite options and avoid child cascade failures.
 * - Same-backend folder move to a non-existing destination uses O(1) atomic directory rename/MOVE
 *   on Local, SFTP, and WebDAV instead of O(N) per-file scanning and moving.
 * - Cross-backend overwrites stream into a temporary `.cloudsync_part_` path first (skipped when
 *   [StorageClient.isWriteAtomicOnOverwrite] is true, e.g. S3) so an interrupted transfer never corrupts
 *   the pre-existing destination file.
 * - Automatically invalidates [DirectoryListingCache] (both destination and cut-source directories)
 *   and [RemoteFileCacheManager] (overwritten or moved remote files).
 */
object PasteTransferManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val stateLock = Any()

    private val _state = MutableStateFlow<PasteState>(PasteState.Idle)
    val state: StateFlow<PasteState> = _state

    @Volatile
    var isMinimizedByUser: Boolean = false

    private val runCounter = AtomicLong(0L)
    @Volatile
    var currentRunId: Long = 0L
        private set

    private data class PendingConflict(
        val runId: Long,
        val deferred: CompletableDeferred<ConflictChoice>
    )

    private class RunSession(
        val runId: Long,
        val speedTracker: SpeedTracker,
        var applyToAllFileResolution: ConflictResolution? = null,
        var applyToAllFolderResolution: ConflictResolution? = null
    )

    @Volatile
    private var pendingConflict: PendingConflict? = null

    private fun updateStateIfCurrent(runId: Long, newState: PasteState) {
        synchronized(stateLock) {
            if (currentRunId == runId) {
                _state.value = newState
            }
        }
    }

    val isRunning: Boolean
        get() = when (_state.value) {
            is PasteState.Scanning, is PasteState.Running,
            is PasteState.NeedsConflictResolution, is PasteState.Finalizing -> true
            else -> false
        }

    fun start(
        appContext: Context,
        items: List<FileItem>,
        isCut: Boolean,
        destClient: StorageClient,
        destDir: String,
        sameBackend: Boolean,
        sourceClient: StorageClient?,
        ownsDestClient: Boolean = false,
        sourceIsRemote: Boolean = false,
        sourceConnectionId: Long = -1L,
        destIsRemote: Boolean = destClient.isRemote,
        destConnectionId: Long = -1L
    ) {
        if (isRunning || items.isEmpty()) {
            scope.launch(Dispatchers.IO) {
                if (!sameBackend) runCatching { sourceClient?.close() }
                if (ownsDestClient) runCatching { destClient.close() }
            }
            return
        }
        require(sameBackend || sourceClient != null) { "cross-backend paste needs a resolved source client" }

        val label = if (isCut) "移动" else "复制"
        val myRunId: Long
        synchronized(stateLock) {
            myRunId = runCounter.incrementAndGet()
            currentRunId = myRunId
            isMinimizedByUser = false
            pendingConflict = null
            _state.value = PasteState.Scanning(label)
        }

        ContextCompat.startForegroundService(appContext, Intent(appContext, PasteTransferService::class.java))

        job = scope.launch(IoScopeElement(IoScope.PASTE)) {
            val throttler = ProgressThrottler()
            val speedTracker = SpeedTracker()
            val session = RunSession(runId = myRunId, speedTracker = speedTracker)
            val results = mutableListOf<FileTransferResult>()
            var mutatedAny = false
            try {
                if (!destClient.canWriteFilesIn(destDir)) {
                    throw IOException("当前目录为只读容器视图（请先进入一个存储桶后再执行粘贴）")
                }

                val plan = mutableListOf<PlannedEntry>()
                var totalBytes = 0L
                var totalFiles = 0
                var skippedCount = 0

                val listClient = if (sameBackend) destClient else sourceClient!!
                for ((topIndex, item) in items.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val rawTarget = destClient.joinPath(destDir, item.name)
                    val normSrc = normalizePath(item.path)
                    val normTarget = normalizePath(rawTarget)

                    // Guard 1: Prevent moving/copying a folder into itself or its own descendant!
                    if (sameBackend && item.isDirectory && normTarget.startsWith("$normSrc/")) {
                        results.add(
                            FileTransferResult(
                                item.name,
                                FileTransferStatus.FAILED,
                                "不能将文件夹${label}到其自身子目录中"
                            )
                        )
                        continue
                    }

                    if (item.isDirectory) {
                        var targetAlreadyExistsAsDir = false
                        val effectiveTarget: String

                        if (sameBackend && normSrc == normTarget) {
                            if (isCut) {
                                skippedCount++
                                results.add(
                                    FileTransferResult(item.name, FileTransferStatus.SKIPPED, "源位置与目标位置相同")
                                )
                                continue
                            }
                            val res = promptConflict(
                                session = session,
                                label = label,
                                fileName = item.name,
                                fileIndex = topIndex + 1,
                                fileCount = items.size,
                                kind = ConflictKind.SAME_LOCATION,
                                isFolderScope = true
                            )
                            if (res == ConflictResolution.SKIP) {
                                skippedCount++
                                results.add(FileTransferResult(item.name, FileTransferStatus.SKIPPED))
                                continue
                            }
                            effectiveTarget = uniqueDestPath(destClient, rawTarget, isDirectory = true)
                        } else {
                            val existingStat = destClient.stat(rawTarget)
                            val existsAtDest = existingStat != null || destClient.exists(rawTarget)
                            if (!existsAtDest) {
                                effectiveTarget = rawTarget
                            } else if (existingStat != null && !existingStat.isDirectory) {
                                // Folder collided with an existing regular file of the same name!
                                val res = promptConflict(
                                    session = session,
                                    label = label,
                                    fileName = item.name,
                                    fileIndex = topIndex + 1,
                                    fileCount = items.size,
                                    kind = ConflictKind.TYPE_MISMATCH,
                                    isFolderScope = true
                                )
                                if (res == ConflictResolution.SKIP) {
                                    skippedCount++
                                    results.add(FileTransferResult(item.name, FileTransferStatus.SKIPPED))
                                    continue
                                }
                                effectiveTarget = uniqueDestPath(destClient, rawTarget, isDirectory = true)
                            } else {
                                // Folder collided with an existing folder in another directory!
                                val res = promptConflict(
                                    session = session,
                                    label = label,
                                    fileName = item.name,
                                    fileIndex = topIndex + 1,
                                    fileCount = items.size,
                                    kind = ConflictKind.FOLDER_EXISTS,
                                    isFolderScope = true
                                )
                                when (res) {
                                    ConflictResolution.SKIP -> {
                                        skippedCount++
                                        results.add(FileTransferResult(item.name, FileTransferStatus.SKIPPED))
                                        continue
                                    }
                                    ConflictResolution.KEEP_BOTH -> {
                                        effectiveTarget = uniqueDestPath(destClient, rawTarget, isDirectory = true)
                                    }
                                    ConflictResolution.OVERWRITE -> {
                                        effectiveTarget = rawTarget
                                        targetAlreadyExistsAsDir = true
                                    }
                                }
                            }
                        }

                        // Fast path: Same-backend folder move to a non-existing target directory
                        // executes an O(1) atomic directory rename/MOVE instead of O(N) per-file scan + move!
                        if (sameBackend && isCut && !targetAlreadyExistsAsDir && destClient.supportsAtomicDirectoryMove) {
                            plan.add(
                                PlannedEntry(
                                    name = item.name,
                                    srcPath = item.path,
                                    destPath = effectiveTarget,
                                    isDirectory = true,
                                    size = 0L,
                                    modifiedAt = item.modifiedAt,
                                    atomicDirMove = true
                                )
                            )
                            totalFiles++
                            continue
                        }

                        planTree(
                            listClient = listClient,
                            destClient = destClient,
                            item = item,
                            destPath = effectiveTarget,
                            onEach = { planned ->
                                plan.add(planned)
                                if (!planned.isDirectory) {
                                    totalBytes += planned.size
                                    totalFiles++
                                }
                            },
                            onScanFailure = { name, err ->
                                results.add(
                                    FileTransferResult(
                                        name,
                                        FileTransferStatus.FAILED,
                                        "扫描失败: ${err.message ?: err.javaClass.simpleName}"
                                    )
                                )
                            }
                        )
                    } else {
                        // Top-level regular file
                        if (sameBackend && normSrc == normTarget && isCut) {
                            skippedCount++
                            results.add(
                                FileTransferResult(item.name, FileTransferStatus.SKIPPED, "源位置与目标位置相同")
                            )
                            continue
                        }
                        plan.add(
                            PlannedEntry(
                                name = item.name,
                                srcPath = item.path,
                                destPath = rawTarget,
                                isDirectory = false,
                                size = item.size,
                                modifiedAt = item.modifiedAt
                            )
                        )
                        totalBytes += item.size
                        totalFiles++
                    }
                }

                var bytesDoneBeforeCurrentFile = 0L
                var fileIndex = 0
                var completedPlanFiles = 0
                var successCount = 0
                var failedCount = results.count { it.status == FileTransferStatus.FAILED }
                val failedDirPrefixes = mutableListOf<String>()

                for (planned in plan) {
                    currentCoroutineContext().ensureActive()

                    val normDest = normalizePath(planned.destPath)
                    val parentDirFailed = failedDirPrefixes.any { prefix ->
                        normDest == prefix || normDest.startsWith("$prefix/")
                    }
                    if (parentDirFailed) {
                        if (!planned.isDirectory || planned.atomicDirMove) {
                            fileIndex++
                            completedPlanFiles++
                            bytesDoneBeforeCurrentFile += planned.size
                        }
                        continue
                    }

                    // O(1) Atomic Directory Move
                    if (planned.atomicDirMove) {
                        fileIndex++
                        emitRunning(
                            myRunId, label, planned.name, fileIndex, totalFiles, completedPlanFiles,
                            bytesDoneBeforeCurrentFile, totalBytes,
                            throttler, speedTracker, force = true,
                            reportSpeed = false, atomic = true
                        )
                        try {
                            destClient.move(planned.srcPath, planned.destPath, true)
                            mutatedAny = true
                            if (sourceIsRemote && sourceConnectionId >= 0) {
                                runCatching {
                                    RemoteFileCacheManager.invalidate(appContext, sourceConnectionId, planned.srcPath, isDirectory = true)
                                }
                            }
                            successCount++
                            completedPlanFiles++
                            results.add(FileTransferResult(planned.name, FileTransferStatus.SUCCESS))
                            speedTracker.reset()
                            emitRunning(
                                myRunId, label, planned.name, fileIndex, totalFiles, completedPlanFiles,
                                bytesDoneBeforeCurrentFile, totalBytes,
                                throttler, speedTracker, force = true,
                                reportSpeed = false, atomic = false
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            failedCount++
                            completedPlanFiles++
                            results.add(
                                FileTransferResult(
                                    planned.name,
                                    FileTransferStatus.FAILED,
                                    "移动文件夹失败: ${e.message ?: e.javaClass.simpleName}"
                                )
                            )
                        }
                        continue
                    }

                    if (planned.isDirectory) {
                        try {
                            val dstStat = destClient.stat(planned.destPath)
                            if (dstStat != null && !dstStat.isDirectory) {
                                throw IOException("目标路径已存在同名普通文件：${planned.name}")
                            }
                            destClient.mkdir(planned.destPath)
                            mutatedAny = true
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            failedDirPrefixes.add(normDest)
                            results.add(
                                FileTransferResult(
                                    planned.name,
                                    FileTransferStatus.FAILED,
                                    "创建目录失败: ${e.message ?: e.javaClass.simpleName}"
                                )
                            )
                            failedCount++
                        }
                        continue
                    }

                    fileIndex++

                    val resolved = try {
                        resolveDestination(session, label, destClient, planned, fileIndex, totalFiles, sameBackend, isCut)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        results.add(
                            FileTransferResult(
                                planned.name,
                                FileTransferStatus.FAILED,
                                "冲突处理失败: ${e.message ?: e.javaClass.simpleName}"
                            )
                        )
                        failedCount++
                        completedPlanFiles++
                        bytesDoneBeforeCurrentFile += planned.size
                        continue
                    }

                    if (resolved == null) {
                        skippedCount++
                        completedPlanFiles++
                        results.add(FileTransferResult(planned.name, FileTransferStatus.SKIPPED))
                        bytesDoneBeforeCurrentFile += planned.size
                        emitRunning(
                            myRunId, label, planned.name, fileIndex, totalFiles, completedPlanFiles,
                            bytesDoneBeforeCurrentFile, totalBytes,
                            throttler, speedTracker, force = true, reportSpeed = false, atomic = false
                        )
                        continue
                    }

                    val actualDestPath = resolved.finalPath
                    val fileStartBytes = bytesDoneBeforeCurrentFile

                    val atomic = sameBackend && (
                        (!isCut && destClient.isServerSideCopyAtomic) ||
                            (isCut && destClient.isServerSideMoveAtomic)
                        )

                    emitRunning(
                        myRunId, label, planned.name, fileIndex, totalFiles, completedPlanFiles,
                        fileStartBytes, totalBytes,
                        throttler, speedTracker, force = true,
                        reportSpeed = false, atomic = atomic
                    )

                    val onBytes: (Long) -> Unit = { written ->
                        val clamped = if (planned.size > 0L) written.coerceIn(0L, planned.size) else written.coerceAtLeast(0L)
                        emitRunning(
                            myRunId, label, planned.name, fileIndex, totalFiles, completedPlanFiles,
                            fileStartBytes + clamped, totalBytes,
                            throttler, speedTracker, force = false,
                            reportSpeed = true, atomic = false
                        )
                    }

                    // Skip staging file overhead when backend PutObject is natively atomic (e.g. S3).
                    val useStagingWrite = !sameBackend && resolved.existedBefore && !destClient.isWriteAtomicOnOverwrite
                    val writeTargetPath = if (useStagingWrite) buildStagingPath(actualDestPath) else actualDestPath
                    var destCommitted = false

                    try {
                        if (sameBackend) {
                            if (isCut) {
                                destClient.move(planned.srcPath, actualDestPath, false, onBytes)
                            } else {
                                destClient.copy(planned.srcPath, actualDestPath, false, onBytes)
                            }
                            destCommitted = true
                        } else {
                            sourceClient!!.openInputStream(planned.srcPath).use { input ->
                                val handle = CloseableIo(input)
                                ActiveIoRegistry.withIo(handle, IoScope.PASTE) {
                                    destClient.writeStream(
                                        writeTargetPath,
                                        input,
                                        planned.size,
                                        planned.modifiedAt,
                                        onBytes
                                    )
                                }
                            }
                            if (useStagingWrite) {
                                destClient.move(writeTargetPath, actualDestPath, false)
                            }
                            destCommitted = true
                            if (isCut) sourceClient.delete(planned.srcPath, false)
                        }

                        mutatedAny = true
                        if (destIsRemote && destConnectionId >= 0 && resolved.existedBefore) {
                            runCatching {
                                RemoteFileCacheManager.invalidate(appContext, destConnectionId, actualDestPath, isDirectory = false)
                            }
                        }
                        if (isCut && sourceIsRemote && sourceConnectionId >= 0) {
                            runCatching {
                                RemoteFileCacheManager.invalidate(appContext, sourceConnectionId, planned.srcPath, isDirectory = false)
                            }
                        }

                        successCount++
                        completedPlanFiles++
                        results.add(FileTransferResult(planned.name, FileTransferStatus.SUCCESS))
                        bytesDoneBeforeCurrentFile += planned.size
                        if (atomic) speedTracker.reset()
                        emitRunning(
                            myRunId, label, planned.name, fileIndex, totalFiles, completedPlanFiles,
                            bytesDoneBeforeCurrentFile, totalBytes,
                            throttler, speedTracker, force = true,
                            reportSpeed = !atomic && planned.size > 0L, atomic = false
                        )
                    } catch (ce: CancellationException) {
                        if (!destCommitted && (!sameBackend || !resolved.existedBefore)) {
                            runCatching { destClient.delete(writeTargetPath, false) }
                        }
                        throw ce
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        if (!destCommitted && (!sameBackend || !resolved.existedBefore)) {
                            runCatching { destClient.delete(writeTargetPath, false) }
                        }
                        failedCount++
                        completedPlanFiles++
                        results.add(
                            FileTransferResult(
                                planned.name,
                                FileTransferStatus.FAILED,
                                e.message ?: e.javaClass.simpleName
                            )
                        )
                        bytesDoneBeforeCurrentFile += planned.size
                        speedTracker.reset()
                        emitRunning(
                            myRunId, label, planned.name, fileIndex, totalFiles, completedPlanFiles,
                            bytesDoneBeforeCurrentFile, totalBytes,
                            throttler, speedTracker, force = true,
                            reportSpeed = false, atomic = false
                        )
                    }
                }

                if (isCut) {
                    val mergedDirs = plan.filter { it.isDirectory && !it.atomicDirMove }
                    if (mergedDirs.isNotEmpty()) {
                        updateStateIfCurrent(myRunId, PasteState.Finalizing(label))
                        val dirCleanupClient = if (sameBackend) destClient else sourceClient!!
                        for (planned in mergedDirs.asReversed()) {
                            currentCoroutineContext().ensureActive()
                            try {
                                if (dirCleanupClient.list(planned.srcPath).isEmpty()) {
                                    dirCleanupClient.delete(planned.srcPath, true)
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Exception) {
                            }
                        }
                    }
                    FileClipboard.clear()
                }

                invalidateAffectedDirectoryCaches(
                    items = items,
                    isCut = isCut,
                    sourceIsRemote = sourceIsRemote,
                    sourceConnectionId = sourceConnectionId,
                    destIsRemote = destIsRemote,
                    destConnectionId = destConnectionId,
                    destDir = destDir
                )
                mutatedAny = false

                updateStateIfCurrent(
                    myRunId,
                    PasteState.Success(
                        operationLabel = label,
                        fileCount = totalFiles + skippedCount,
                        successCount = successCount,
                        skippedCount = skippedCount,
                        failedCount = failedCount,
                        results = results.toList()
                    )
                )
            } catch (ce: CancellationException) {
                updateStateIfCurrent(myRunId, PasteState.Cancelled)
            } catch (e: Exception) {
                updateStateIfCurrent(myRunId, PasteState.Failed(e.message ?: "未知错误"))
            } finally {
                if (mutatedAny) {
                    invalidateAffectedDirectoryCaches(
                        items = items,
                        isCut = isCut,
                        sourceIsRemote = sourceIsRemote,
                        sourceConnectionId = sourceConnectionId,
                        destIsRemote = destIsRemote,
                        destConnectionId = destConnectionId,
                        destDir = destDir
                    )
                }
                synchronized(stateLock) {
                    if (pendingConflict?.runId == myRunId) {
                        pendingConflict = null
                    }
                }
                scope.launch(Dispatchers.IO) {
                    if (!sameBackend) runCatching { sourceClient?.close() }
                    if (ownsDestClient) runCatching { destClient.close() }
                }
            }
        }
    }

    private fun invalidateAffectedDirectoryCaches(
        items: List<FileItem>,
        isCut: Boolean,
        sourceIsRemote: Boolean,
        sourceConnectionId: Long,
        destIsRemote: Boolean,
        destConnectionId: Long,
        destDir: String
    ) {
        DirectoryListingCache.invalidatePathAndDescendants(destIsRemote, destConnectionId, destDir)
        if (isCut) {
            for (item in items) {
                DirectoryListingCache.invalidateParentOf(sourceIsRemote, sourceConnectionId, item.path)
                if (item.isDirectory) {
                    DirectoryListingCache.invalidatePathAndDescendants(sourceIsRemote, sourceConnectionId, item.path)
                }
            }
        }
    }

    fun cancel() {
        val cancelledRunId: Long
        val conflictToCancel: PendingConflict?
        val jobToCancel: Job?
        synchronized(stateLock) {
            cancelledRunId = currentRunId
            conflictToCancel = pendingConflict
            pendingConflict = null
            jobToCancel = job
            if (isRunning) {
                _state.value = PasteState.Cancelled
            }
        }
        conflictToCancel?.deferred?.cancel()
        jobToCancel?.cancel()
        scope.launch(Dispatchers.IO) {
            if (currentRunId == cancelledRunId) {
                ActiveIoRegistry.cancelScope(IoScope.PASTE)
            }
        }
    }

    fun resolveConflict(choice: ConflictChoice) {
        val pending = synchronized(stateLock) {
            val current = pendingConflict
            pendingConflict = null
            current
        }
        pending?.deferred?.complete(choice)
    }

    fun acknowledge() {
        synchronized(stateLock) {
            if (!isRunning) {
                _state.value = PasteState.Idle
            }
        }
    }

    private suspend fun promptConflict(
        session: RunSession,
        label: String,
        fileName: String,
        fileIndex: Int,
        fileCount: Int,
        kind: ConflictKind,
        isFolderScope: Boolean
    ): ConflictResolution {
        val disallowOverwrite = kind == ConflictKind.SAME_LOCATION || kind == ConflictKind.TYPE_MISMATCH
        val saved = if (isFolderScope) session.applyToAllFolderResolution else session.applyToAllFileResolution
        val reusable = saved?.takeUnless { disallowOverwrite && it == ConflictResolution.OVERWRITE }
        if (reusable != null) return reusable

        val deferred = CompletableDeferred<ConflictChoice>()
        synchronized(stateLock) {
            if (currentRunId != session.runId) {
                throw CancellationException("Superseded paste run")
            }
            pendingConflict = PendingConflict(session.runId, deferred)
            _state.value = PasteState.NeedsConflictResolution(
                operationLabel = label,
                fileName = fileName,
                fileIndex = fileIndex,
                fileCount = fileCount,
                isSameLocation = kind == ConflictKind.SAME_LOCATION,
                conflictKind = kind
            )
        }
        val choice = deferred.await()
        // Reset rolling speed window after waiting on user confirmation so pause time never distorts ETA.
        session.speedTracker.reset()
        val effective = if (disallowOverwrite && choice.resolution == ConflictResolution.OVERWRITE) {
            ConflictResolution.KEEP_BOTH
        } else {
            choice.resolution
        }
        if (choice.applyToAll) {
            if (isFolderScope) {
                session.applyToAllFolderResolution = effective
            } else {
                session.applyToAllFileResolution = effective
            }
        }
        return effective
    }

    private data class ResolvedTarget(val finalPath: String, val existedBefore: Boolean)

    private suspend fun resolveDestination(
        session: RunSession,
        label: String,
        destClient: StorageClient,
        planned: PlannedEntry,
        fileIndex: Int,
        fileCount: Int,
        sameBackend: Boolean,
        isCut: Boolean
    ): ResolvedTarget? {
        val isSameLocation = sameBackend && normalizePath(planned.srcPath) == normalizePath(planned.destPath)
        if (isSameLocation && isCut) {
            return null
        }

        val existingStat = if (isSameLocation) null else destClient.stat(planned.destPath)
        if (!isSameLocation) {
            val existsAtDest = existingStat != null || destClient.exists(planned.destPath)
            if (!existsAtDest) return ResolvedTarget(planned.destPath, false)
        }

        val kind = when {
            isSameLocation -> ConflictKind.SAME_LOCATION
            existingStat?.isDirectory == true -> ConflictKind.TYPE_MISMATCH
            else -> ConflictKind.FILE_EXISTS
        }

        val resolution = promptConflict(
            session = session,
            label = label,
            fileName = planned.name,
            fileIndex = fileIndex,
            fileCount = fileCount,
            kind = kind,
            isFolderScope = false
        )

        return when (resolution) {
            ConflictResolution.SKIP -> null
            ConflictResolution.OVERWRITE -> {
                if (isSameLocation || existingStat?.isDirectory == true) {
                    ResolvedTarget(uniqueDestPath(destClient, planned.destPath, planned.isDirectory), false)
                } else {
                    ResolvedTarget(planned.destPath, true)
                }
            }
            ConflictResolution.KEEP_BOTH ->
                ResolvedTarget(uniqueDestPath(destClient, planned.destPath, planned.isDirectory), false)
        }
    }

    private fun normalizePath(path: String): String =
        path.replace('\\', '/').trimEnd('/').ifEmpty { "/" }

    private fun buildStagingPath(destPath: String): String {
        val parent = destPath.substringBeforeLast('/', "")
        val name = destPath.substringAfterLast('/')
        val partName = ".cloudsync_part_${System.nanoTime()}_$name"
        return if (parent.isEmpty()) partName else "$parent/$partName"
    }

    private suspend fun uniqueDestPath(
        client: StorageClient,
        destPath: String,
        isDirectory: Boolean = false
    ): String {
        val parent = destPath.substringBeforeLast('/', "")
        val name = destPath.substringAfterLast('/')
        val (base, ext) = splitBaseAndExtension(name, isDirectory)
        var n = 2
        var candidate = destPath
        while (client.exists(candidate)) {
            val newName = "$base ($n)$ext"
            candidate = if (parent.isEmpty()) newName else "$parent/$newName"
            n++
        }
        return candidate
    }

    private fun splitBaseAndExtension(name: String, isDirectory: Boolean): Pair<String, String> {
        if (isDirectory) return name to ""
        val lower = name.lowercase()
        val compoundSuffixes = listOf(".tar.gz", ".tar.bz2", ".tar.xz")
        for (suffix in compoundSuffixes) {
            if (name.length > suffix.length && lower.endsWith(suffix)) {
                return name.dropLast(suffix.length) to name.takeLast(suffix.length)
            }
        }
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) to name.substring(dot) else name to ""
    }

    private fun emitRunning(
        runId: Long,
        label: String,
        fileName: String,
        fileIndex: Int,
        fileCount: Int,
        completedFiles: Int,
        bytesTransferred: Long,
        totalBytes: Long,
        throttler: ProgressThrottler,
        speedTracker: SpeedTracker,
        force: Boolean,
        reportSpeed: Boolean,
        atomic: Boolean
    ) {
        val now = System.currentTimeMillis()
        val speed = when {
            atomic -> 0L
            reportSpeed -> speedTracker.sample(now, bytesTransferred)
            else -> speedTracker.currentSpeed()
        }
        val probe = PasteState.Running(
            operationLabel = label,
            currentFileName = fileName,
            fileIndex = fileIndex,
            fileCount = fileCount,
            bytesTransferred = bytesTransferred,
            totalBytes = totalBytes,
            bytesPerSecond = speed,
            isAtomicServerOp = atomic,
            completedFiles = completedFiles
        )
        if (!force && !throttler.shouldEmit(now, probe.percent)) return
        updateStateIfCurrent(runId, probe)
    }

    private data class PlannedEntry(
        val name: String,
        val srcPath: String,
        val destPath: String,
        val isDirectory: Boolean,
        val size: Long,
        val modifiedAt: Long,
        val atomicDirMove: Boolean = false
    )

    private suspend fun planTree(
        listClient: StorageClient,
        destClient: StorageClient,
        item: FileItem,
        destPath: String,
        onEach: (PlannedEntry) -> Unit,
        onScanFailure: (name: String, error: Exception) -> Unit
    ) {
        if (item.isDirectory) {
            onEach(PlannedEntry(item.name, item.path, destPath, true, 0L, item.modifiedAt))
            val children = try {
                listClient.list(item.path)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                onScanFailure(item.name, e)
                return
            }
            for (child in children) {
                try {
                    planTree(
                        listClient = listClient,
                        destClient = destClient,
                        item = child,
                        destPath = destClient.joinPath(destPath, child.name),
                        onEach = onEach,
                        onScanFailure = onScanFailure
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    onScanFailure(child.name, e)
                }
            }
        } else {
            onEach(PlannedEntry(item.name, item.path, destPath, false, item.size, item.modifiedAt))
        }
    }
}

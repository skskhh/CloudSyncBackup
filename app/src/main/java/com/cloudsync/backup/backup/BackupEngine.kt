package com.cloudsync.backup.backup

import com.cloudsync.backup.data.db.SyncRecordDao
import com.cloudsync.backup.data.db.SyncRecordEntity
import com.cloudsync.backup.data.model.BackupDirection
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.data.storage.SftpUntrustedHostException
import com.cloudsync.backup.data.storage.StorageClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import kotlin.math.abs

data class BackupResult(val success: Boolean, val filesTransferred: Int, val message: String)

/**
 * Differential (size + mtime + SyncRecord baseline) sync engine across Local / SFTP / WebDAV / S3.
 *
 * Hardened against:
 * - Large folders (>999 files): stale sync_records are pruned in 400-item chunks via `IN (:batch)`.
 * - Empty source folders: no empty `NOT IN ()` SQL syntax error.
 * - Missing destination root directory: automatically created before scanning.
 * - Mirror mode (`SYNC_*`): cleans up both removed destination files AND leftover empty directories.
 */
object BackupEngine {

    private const val MTIME_TOLERANCE_MS = 3000L
    private const val PRUNE_CHUNK_SIZE = 400
    const val STAGING_PREFIX = ".cloudsync_part_"
    private const val STALE_STAGING_MAX_AGE_MS = 3600_000L

    private data class FlattenedTree(
        val files: Map<String, FileItem>,
        val dirs: Map<String, FileItem>,
        val staleStagingFiles: List<FileItem> = emptyList()
    )

    suspend fun run(
        taskId: Long,
        direction: BackupDirection,
        local: StorageClient,
        localPath: String,
        remote: StorageClient,
        remotePath: String,
        syncRecordDao: SyncRecordDao,
        onProgress: (String) -> Unit = {}
    ): BackupResult {
        return try {
            val transferred = when (direction) {
                BackupDirection.COPY_LOCAL_TO_REMOTE ->
                    pushChanged(taskId, syncRecordDao, local, localPath, srcIsLocal = true, remote, remotePath, mirror = false, onProgress)
                BackupDirection.SYNC_LOCAL_TO_REMOTE ->
                    pushChanged(taskId, syncRecordDao, local, localPath, srcIsLocal = true, remote, remotePath, mirror = true, onProgress)
                BackupDirection.COPY_REMOTE_TO_LOCAL ->
                    pushChanged(taskId, syncRecordDao, remote, remotePath, srcIsLocal = false, local, localPath, mirror = false, onProgress)
                BackupDirection.SYNC_REMOTE_TO_LOCAL ->
                    pushChanged(taskId, syncRecordDao, remote, remotePath, srcIsLocal = false, local, localPath, mirror = true, onProgress)
            }
            BackupResult(true, transferred, "同步完成，共处理 $transferred 个文件")
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: SftpUntrustedHostException) {
            BackupResult(false, 0, "SFTP 主机指纹未确认或已变更，请打开应用进入该存储确认服务器指纹")
        } catch (e: Exception) {
            BackupResult(false, 0, "同步失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private suspend fun flattenTree(client: StorageClient, root: String, allowMissingRoot: Boolean): FlattenedTree {
        val files = LinkedHashMap<String, FileItem>()
        val dirs = LinkedHashMap<String, FileItem>()
        val staleStaging = ArrayList<FileItem>()
        val now = System.currentTimeMillis()
        suspend fun walk(path: String, relPrefix: String, isRoot: Boolean) {
            currentCoroutineContext().ensureActive()
            val listing = try {
                client.list(path)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (isRoot && allowMissingRoot) return
                throw e
            }
            for (item in listing) {
                if (item.name.startsWith(STAGING_PREFIX)) {
                    if (!item.isDirectory && item.modifiedAt > 0L && now - item.modifiedAt > STALE_STAGING_MAX_AGE_MS) {
                        staleStaging.add(item)
                    }
                    continue
                }
                val rel = if (relPrefix.isBlank()) item.name else "$relPrefix/${item.name}"
                if (item.isDirectory) {
                    dirs[rel] = item
                    walk(item.path, rel, isRoot = false)
                } else {
                    files[rel] = item
                }
            }
        }
        walk(root, "", isRoot = true)
        return FlattenedTree(files, dirs, staleStaging)
    }

    private suspend fun pushChanged(
        taskId: Long,
        syncRecordDao: SyncRecordDao,
        srcClient: StorageClient, srcRoot: String, srcIsLocal: Boolean,
        dstClient: StorageClient, dstRoot: String,
        mirror: Boolean,
        onProgress: (String) -> Unit
    ): Int {
        // Strictly verify source exists before scanning so an unmounted/missing local or remote folder
        // can NEVER appear empty and trigger mass deletion in mirror (`SYNC_*`) mode.
        if (!srcClient.exists(srcRoot)) {
            throw IOException("备份源目录不存在或无法访问：$srcRoot")
        }
        val srcTree = flattenTree(srcClient, srcRoot, allowMissingRoot = false)

        // Ensure destination root directory exists before scanning it so brand-new backup paths work.
        try {
            if (!dstClient.exists(dstRoot)) {
                dstClient.mkdir(dstRoot)
            }
        } catch (_: Exception) {
        }
        val dstTree = flattenTree(dstClient, dstRoot, allowMissingRoot = true)
        for (orphan in dstTree.staleStagingFiles) {
            runCatching { dstClient.delete(orphan.path, false) }
        }
        val srcFiles = srcTree.files
        val dstFiles = dstTree.files

        val baseline = syncRecordDao.getAllForTask(taskId).associateBy { it.relPath }
        val ensuredDirs = HashSet<String>()
        var count = 0

        for ((rel, srcItem) in srcFiles) {
            currentCoroutineContext().ensureActive()
            val dstItem = dstFiles[rel]
            val base = baseline[rel]

            val needsTransfer: Boolean = if (base != null) {
                val baseSrcSize = if (srcIsLocal) base.localSize else base.remoteSize
                val baseSrcMtime = if (srcIsLocal) base.localModifiedAt else base.remoteModifiedAt
                val baseDstSize = if (srcIsLocal) base.remoteSize else base.localSize
                val baseDstMtime = if (srcIsLocal) base.remoteModifiedAt else base.localModifiedAt
                val dstMtimeUnchanged = baseDstMtime <= 0L || (dstItem != null && dstItem.modifiedAt <= 0L) ||
                    (dstItem != null && abs(baseDstMtime - dstItem.modifiedAt) <= MTIME_TOLERANCE_MS)
                val dstSizeMatches = dstItem != null &&
                    dstItem.size == srcItem.size &&
                    (baseDstSize < 0L || dstItem.size == baseDstSize)
                val srcUnchangedSinceLastSync = dstSizeMatches &&
                    dstMtimeUnchanged &&
                    baseSrcSize == srcItem.size &&
                    abs(baseSrcMtime - srcItem.modifiedAt) <= MTIME_TOLERANCE_MS
                !srcUnchangedSinceLastSync
            } else if (dstItem != null &&
                dstItem.size == srcItem.size &&
                dstItem.modifiedAt > 0L &&
                srcItem.modifiedAt > 0L &&
                abs(dstItem.modifiedAt - srcItem.modifiedAt) <= MTIME_TOLERANCE_MS
            ) {
                false
            } else {
                true
            }

            if (needsTransfer) {
                onProgress(rel)
                val destPath = dstClient.joinPath(dstRoot, rel)
                ensureParentDirs(dstClient, dstRoot, rel, ensuredDirs)
                val useStaging = dstItem != null && !dstClient.isWriteAtomicOnOverwrite
                val writeTargetPath = if (useStaging) buildStagingPath(destPath) else destPath
                try {
                    srcClient.openInputStream(srcItem.path).use { input ->
                        dstClient.writeStream(writeTargetPath, input, srcItem.size, srcItem.modifiedAt)
                    }
                    if (useStaging) {
                        dstClient.move(writeTargetPath, destPath, false)
                    }
                } catch (t: Throwable) {
                    // Clean up incomplete target or staging file without destroying pre-existing backup.
                    runCatching { dstClient.delete(writeTargetPath, false) }
                    throw t
                }
                count++
                val freshDst = dstClient.stat(destPath)
                saveBaseline(syncRecordDao, taskId, rel, srcIsLocal, srcItem, freshDst)
            } else {
                saveBaseline(syncRecordDao, taskId, rel, srcIsLocal, srcItem, dstItem)
            }
        }

        // Replicate empty source directories onto destination (shallowest-first).
        val sortedSrcDirs = srcTree.dirs.keys.sortedBy { rel -> rel.count { it == '/' } }
        for (relDir in sortedSrcDirs) {
            currentCoroutineContext().ensureActive()
            if (!dstTree.dirs.containsKey(relDir)) {
                val dstDirPath = dstClient.joinPath(dstRoot, relDir)
                if (ensuredDirs.add(dstDirPath)) {
                    runCatching { dstClient.mkdir(dstDirPath) }
                }
            }
        }

        if (mirror) {
            for ((rel, dstItem) in dstFiles) {
                currentCoroutineContext().ensureActive()
                if (!srcFiles.containsKey(rel)) {
                    dstClient.delete(dstItem.path, false)
                    syncRecordDao.delete(taskId, rel)
                }
            }
            // Remove destination-only subdirectories deepest-first.
            val obsoleteDirs = dstTree.dirs.entries
                .filter { (rel, _) -> !srcTree.dirs.containsKey(rel) }
                .sortedByDescending { (rel, _) -> rel.count { it == '/' } }
            for ((_, dirItem) in obsoleteDirs) {
                currentCoroutineContext().ensureActive()
                runCatching { dstClient.delete(dirItem.path, true) }
            }
        }

        // Compute stale baseline keys in memory and delete in bounded SQLite chunks (safe for 0 or 100k+ files).
        val stalePaths = (baseline.keys - srcFiles.keys).toList()
        if (stalePaths.isNotEmpty()) {
            for (batch in stalePaths.chunked(PRUNE_CHUNK_SIZE)) {
                syncRecordDao.deleteByPaths(taskId, batch)
            }
        }
        return count
    }

    private fun buildStagingPath(destPath: String): String {
        val parent = destPath.substringBeforeLast('/', "")
        val name = destPath.substringAfterLast('/')
        val partName = ".cloudsync_part_${System.nanoTime()}_$name"
        return if (parent.isEmpty()) partName else "$parent/$partName"
    }

    private suspend fun saveBaseline(
        syncRecordDao: SyncRecordDao,
        taskId: Long,
        rel: String,
        srcIsLocal: Boolean,
        srcItem: FileItem,
        dstItem: FileItem?
    ) {
        val localItem = if (srcIsLocal) srcItem else dstItem
        val remoteItem = if (srcIsLocal) dstItem else srcItem
        syncRecordDao.upsert(
            SyncRecordEntity(
                taskId = taskId,
                relPath = rel,
                localSize = localItem?.size ?: -1L,
                localModifiedAt = localItem?.modifiedAt ?: -1L,
                remoteSize = remoteItem?.size ?: -1L,
                remoteModifiedAt = remoteItem?.modifiedAt ?: -1L,
                lastSyncedAt = System.currentTimeMillis()
            )
        )
    }

    private suspend fun ensureParentDirs(
        client: StorageClient,
        root: String,
        relPath: String,
        ensuredCache: MutableSet<String>
    ) {
        val parts = relPath.split("/").dropLast(1)
        var acc = root
        for (p in parts) {
            acc = client.joinPath(acc, p)
            if (ensuredCache.add(acc)) {
                try { client.mkdir(acc) } catch (_: Exception) { }
            }
        }
    }
}

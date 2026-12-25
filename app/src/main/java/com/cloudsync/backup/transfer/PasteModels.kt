package com.cloudsync.backup.transfer

import kotlin.math.abs

/**
 * Snapshot of an in-flight (or just-finished) clipboard paste operation, observed by both the
 * in-app progress dialog and the notification-tray progress notification. Both are pure
 * observers of [PasteTransferManager.state] — neither of them owns or drives the coroutine
 * that's actually moving bytes, which is what lets the dialog be dismissed ("最小化") without
 * interrupting the transfer.
 */
sealed class PasteState {
    object Idle : PasteState()

    /** Walking the clipboard tree to add up total size/file count, before any bytes move. */
    data class Scanning(val operationLabel: String) : PasteState()

    data class Running(
        val operationLabel: String, // "复制" / "移动"
        val currentFileName: String,
        val fileIndex: Int,         // 1-based index of the file currently in flight
        val fileCount: Int,
        val bytesTransferred: Long,
        val totalBytes: Long,
        /** Smoothed recent throughput in bytes/sec, 0 if not enough samples yet or atomic op. */
        val bytesPerSecond: Long = 0L,
        /**
         * True when the current file is a server-side atomic op (WebDAV COPY, S3 CopyObject,
         * same-volume rename). UI must show "处理中" without inventing intermediate % or speed.
         */
        val isAtomicServerOp: Boolean = false,
        /** Number of files already completed (succeeded/skipped/failed) in this batch. */
        val completedFiles: Int = 0
    ) : PasteState() {
        /**
         * 0..100 based strictly on transferred bytes when [totalBytes] > 0 (so a single 1 GB file
         * starts at 0% instead of jumping to 50%), falling back to completed file ratio for
         * zero-byte file batches or atomic directory moves.
         */
        val percent: Int
            get() {
                if (totalBytes > 0L) {
                    val ratio = (bytesTransferred.toDouble() / totalBytes.toDouble()).coerceIn(0.0, 1.0)
                    val pct = (ratio * 100.0).toInt()
                    return if (isAtomicServerOp) pct.coerceIn(0, 99) else pct.coerceIn(0, 100)
                }
                if (fileCount <= 0) return 0
                val done = completedFiles.coerceIn(0, fileCount)
                val pct = ((done.toDouble() / fileCount.toDouble()) * 100.0).toInt()
                return if (isAtomicServerOp) pct.coerceIn(0, 99) else pct.coerceIn(0, 100)
            }

        val etaSeconds: Long?
            get() {
                if (isAtomicServerOp || bytesPerSecond <= 0L) return null
                val remaining = totalBytes - bytesTransferred
                if (remaining <= 0L) return 0L
                return remaining / bytesPerSecond
            }
    }

    data class NeedsConflictResolution(
        val operationLabel: String,
        val fileName: String,
        val fileIndex: Int,
        val fileCount: Int,
        val isSameLocation: Boolean = false,
        val conflictKind: ConflictKind = if (isSameLocation) ConflictKind.SAME_LOCATION else ConflictKind.FILE_EXISTS,
        val conflictToken: Long = System.nanoTime()
    ) : PasteState()

    data class Finalizing(val operationLabel: String) : PasteState()

    /**
     * Batch finished (not cancelled). Individual files may have failed/skipped —
     * see [results]. The whole batch is NOT failed just because one file failed.
     */
    data class Success(
        val operationLabel: String,
        val fileCount: Int,
        val successCount: Int,
        val skippedCount: Int,
        val failedCount: Int,
        val results: List<FileTransferResult>
    ) : PasteState()

    object Cancelled : PasteState()

    /** Catastrophic failure before/outside per-file handling (e.g. cannot start). */
    data class Failed(val message: String) : PasteState()
}

/** Per-file outcome for batch paste — every file gets a row. */
data class FileTransferResult(
    val fileName: String,
    val status: FileTransferStatus,
    val message: String? = null
)

enum class FileTransferStatus {
    SUCCESS,
    SKIPPED,
    FAILED
}

enum class ConflictKind {
    /** File -> existing file in another folder (KeepBoth / Overwrite / Skip). */
    FILE_EXISTS,
    /** File or folder copied in place into the same parent folder (KeepBoth / Skip). */
    SAME_LOCATION,
    /** Folder -> existing folder in another folder (KeepBoth / Merge [OVERWRITE] / Skip). */
    FOLDER_EXISTS,
    /** File -> existing folder, or Folder -> existing file (KeepBoth / Skip; Overwrite impossible). */
    TYPE_MISMATCH
}

enum class ConflictResolution {
    SKIP,
    OVERWRITE,
    KEEP_BOTH
}

data class ConflictChoice(val resolution: ConflictResolution, val applyToAll: Boolean)

class ProgressThrottler(
    private val minIntervalMs: Long = 100L,
    private val minPercentDelta: Int = 1
) {
    private var lastEmitAtMs = 0L
    private var lastPercent = -1

    @Synchronized
    fun shouldEmit(nowMs: Long, percent: Int): Boolean {
        val intervalElapsed = nowMs - lastEmitAtMs >= minIntervalMs
        val percentJumped = abs(percent - lastPercent) >= minPercentDelta
        if (!intervalElapsed && !percentJumped) return false
        lastEmitAtMs = nowMs
        lastPercent = percent
        return true
    }
}

/**
 * Rolling-window throughput. Intentionally does **not** sample when the caller reports an
 * atomic jump (use [reset] after atomic ops) so a 2GB server-side COPY does not look like
 * "2000 MB/s".
 */
class SpeedTracker(private val windowMs: Long = 4000L) {
    private data class Sample(val atMs: Long, val bytes: Long)
    private val samples = ArrayDeque<Sample>()
    private var cachedSpeed: Long = 0L

    @Synchronized
    fun sample(nowMs: Long, bytesTransferred: Long): Long {
        samples.addLast(Sample(nowMs, bytesTransferred))
        while (samples.size > 1 && nowMs - samples.first().atMs > windowMs) samples.removeFirst()
        val oldest = samples.first()
        val elapsedMs = nowMs - oldest.atMs
        if (elapsedMs <= 0L) return cachedSpeed
        val deltaBytes = bytesTransferred - oldest.bytes
        if (deltaBytes < 0L) return cachedSpeed
        cachedSpeed = (deltaBytes * 1000L) / elapsedMs
        return cachedSpeed
    }

    @Synchronized
    fun currentSpeed(): Long = cachedSpeed

    @Synchronized
    fun reset() {
        samples.clear()
        cachedSpeed = 0L
    }
}

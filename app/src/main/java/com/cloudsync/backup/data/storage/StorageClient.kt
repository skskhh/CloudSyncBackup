package com.cloudsync.backup.data.storage

import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.transfer.StreamCopy
import kotlinx.coroutines.CancellationException
import java.io.InputStream
import java.io.OutputStream

/**
 * Thrown when a backgrounded multi-page directory listing (e.g. S3/MinIO) exceeds its safety
 * pagination cap after all foreground UI watchers have left. Callers must not persist partial data.
 */
class BackgroundPaginationLimitException(
    val scannedItems: Int,
    val limit: Int
) : CancellationException("Background directory listing exceeded pagination limit ($scannedItems >= $limit)")

/**
 * Unified file-operation contract implemented by [LocalStorageClient],
 * [SftpStorageClient], [WebDavStorageClient] and [S3StorageClient].
 * All paths are POSIX-style, '/'-separated, relative to whatever root the
 * concrete client was configured with (for local storage this is just the
 * absolute filesystem path).
 */
interface StorageClient {
    val isRemote: Boolean

    /**
     * True when same-backend [copy] of a single file is a server-side atomic op
     * (WebDAV COPY, S3 CopyObject) with **no** byte stream through this device.
     * Callers must NOT invent intermediate byte progress or instantaneous speed for these —
     * only "处理中 → 完成".
     */
    val isServerSideCopyAtomic: Boolean get() = false

    /**
     * True when same-backend [move] of a single file is a server-side atomic rename/move
     * (WebDAV MOVE, same-volume local rename, S3 copy+delete rename path).
     */
    val isServerSideMoveAtomic: Boolean get() = false

    /**
     * True when same-backend [move] of an entire directory to a non-existing target path is an
     * O(1) directory rename/MOVE (Local, SFTP, WebDAV) rather than an O(N) per-object copy+delete (S3).
     */
    val supportsAtomicDirectoryMove: Boolean get() = false

    /**
     * True when [writeStream] overwriting an existing path is inherently atomic on the backend
     * (e.g. S3 PutObject / Multipart commit), so an extra `.cloudsync_part_` staging object + rename
     * is unnecessary overhead.
     */
    val isWriteAtomicOnOverwrite: Boolean get() = false

    /**
     * True for concurrent HTTP backends (S3/MinIO, WebDAV) where an in-flight directory listing
     * can safely finish in the background after the user navigates away (with single-flight
     * deduplication and background pagination limits) and silently warm the SQLite directory cache.
     * False for single-channel backends like SFTP (which abort immediately to release channel locks)
     * and local storage.
     */
    val supportsBackgroundListingCache: Boolean get() = false

    /**
     * False only in virtual root views that list containers rather than writable directories
     * (e.g. S3 all-buckets root `/` before entering a specific Bucket).
     */
    fun canWriteFilesIn(dirPath: String): Boolean = true

    /** Verify the connection works (used by "测试连接" before saving). Throws on failure. */
    suspend fun testConnection()

    suspend fun list(path: String): List<FileItem>

    /**
     * Lists [path] for interactive browsing, exposing whether any foreground UI watcher is still
     * observing. Multi-page backends (e.g. S3) can abort via [BackgroundPaginationLimitException]
     * if [isForegroundWatched] turns false on a huge directory so partial lists are never cached.
     */
    suspend fun listForBrowser(
        path: String,
        isForegroundWatched: () -> Boolean
    ): List<FileItem> = list(path)

    suspend fun mkdir(path: String)

    suspend fun delete(path: String, isDirectory: Boolean)

    suspend fun rename(path: String, newName: String): String

    suspend fun exists(path: String): Boolean

    suspend fun readText(path: String): String

    suspend fun writeText(path: String, content: String)

    /** Open a stream to read the raw bytes of a remote/local file. Caller must close it. */
    suspend fun openInputStream(path: String): InputStream

    /**
     * Open a stream to write raw bytes. Prefer [writeStream] for transfers: some backends
     * cannot expose a true network OutputStream and must buffer to a temp file first.
     * Caller must close the stream.
     */
    suspend fun openOutputStream(path: String): OutputStream

    /**
     * Stream [input] to [path], reporting progress only after bytes are accepted by the real
     * write path (disk or network), never from a local [java.io.PipedOutputStream] or an
     * in-memory [ByteArray] of the whole file.
     *
     * **Memory:** must not read the entire file into a byte[] / ByteArrayOutputStream.
     * Only a small fixed buffer (or multipart part size) may be held at once — so a 5GB
     * file is never fully resident in phone RAM.
     *
     * **Progress:** [onBytesWritten] receives cumulative bytes that have been handed to the
     * real send/write API successfully for that chunk. Implementations must not fire progress
     * merely for stuffing a local pipe.
     *
     * **Cancel:** implementations must register any background Call/stream with
     * [com.cloudsync.backup.transfer.ActiveIoRegistry] so [com.cloudsync.backup.transfer.PasteTransferManager.cancel]
     * can abort them.
     *
     * @param contentLength known size, or -1 if unknown (chunked / multipart)
     * @param sourceModifiedAt the source file's own mtime (epoch millis), or -1 if unknown.
     *   Best-effort: implementations try to make the destination report this same mtime
     *   afterwards (local: [java.io.File.setLastModified]; SFTP: `setMtime`; S3: stored as
     *   user metadata since S3 has no client-settable Last-Modified; WebDAV: sent as a
     *   best-effort `X-OC-Mtime` header, honored by ownCloud/Nextcloud, harmlessly ignored by
     *   servers that don't recognize it). Never throws if the backend can't honor it — this
     *   is a nice-to-have for preserving a file's true history, not something callers should
     *   rely on for diffing (see [com.cloudsync.backup.data.db.SyncRecordEntity] for why the
     *   backup engine doesn't).
     */
    suspend fun writeStream(
        path: String,
        input: InputStream,
        contentLength: Long = -1L,
        sourceModifiedAt: Long = -1L,
        onBytesWritten: (Long) -> Unit = {}
    ) {
        // Default: real OutputStream (local / SFTP). Remote backends that only had a fake
        // pipe-based openOutputStream must override this with a true streaming upload.
        openOutputStream(path).use { output ->
            StreamCopy.copy(input, output, onBytesWritten)
        }
    }

    /** File size + mtime lookup for a single path, used by diff-sync. Returns null if missing. */
    suspend fun stat(path: String): FileItem?

    /**
     * Returns a direct HTTP(S) URL that can be streamed by ExoPlayer without going through
     * this app (e.g. a WebDAV URL with basic-auth query, or an S3 presigned URL).
     * Returns null when the protocol has no such capability (local, SFTP) — in that case the
     * caller should buffer via [openInputStream] instead.
     */
    suspend fun getStreamableUrl(path: String): String?

    fun joinPath(parent: String, child: String): String {
        if (parent.isEmpty()) return child
        val p = if (parent.endsWith("/")) parent else "$parent/"
        return p + child
    }

    companion object {
        /** Rejects empty names, `.` / `..`, NUL bytes, and path separators to prevent path traversal. */
        fun validateSingleEntryName(rawName: String): String {
            val trimmed = rawName.trim()
            if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") {
                throw java.io.IOException("无效的名称：$rawName")
            }
            if (trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains('\u0000')) {
                throw java.io.IOException("名称不能包含路径分隔符（/ 或 \\）：$trimmed")
            }
            return trimmed
        }
    }

    /**
     * Generic recursive copy via list/mkdir/[writeStream]. Concrete clients override with
     * server-side COPY where available (and set [isServerSideCopyAtomic] accordingly).
     */
    suspend fun copy(
        srcPath: String,
        destPath: String,
        isDirectory: Boolean,
        onBytesWritten: (Long) -> Unit = {}
    ) {
        if (isDirectory) {
            mkdir(destPath)
            for (child in list(srcPath)) {
                copy(child.path, joinPath(destPath, child.name), child.isDirectory, onBytesWritten)
            }
        } else {
            val srcStat = stat(srcPath)
            openInputStream(srcPath).use { input ->
                writeStream(destPath, input, srcStat?.size ?: -1L, srcStat?.modifiedAt ?: -1L, onBytesWritten)
            }
        }
    }

    /** Default move = copy then delete source. Local / WebDAV override with fast rename. */
    suspend fun move(
        srcPath: String,
        destPath: String,
        isDirectory: Boolean,
        onBytesWritten: (Long) -> Unit = {}
    ) {
        copy(srcPath, destPath, isDirectory, onBytesWritten)
        delete(srcPath, isDirectory)
    }

    fun close()
}

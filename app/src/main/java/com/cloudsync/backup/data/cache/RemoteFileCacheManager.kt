package com.cloudsync.backup.data.cache

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import com.cloudsync.backup.data.archive.ArchiveSecurity
import com.cloudsync.backup.data.db.AppDatabase
import com.cloudsync.backup.data.db.CachedFileEntity
import com.cloudsync.backup.data.db.CachedThumbnailEntity
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.data.model.FileKind
import com.cloudsync.backup.data.storage.StorageClient
import com.cloudsync.backup.transfer.StreamCopy
import com.cloudsync.backup.ui.browser.DirectoryListingCache
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Central manager for persistent remote preview & thumbnail caches under [Context.getFilesDir].
 *
 * Key guarantees:
 * - Collision-free SHA-256 cache filenames + sanitized item names (no Zip Slip / hash collisions).
 * - Atomic `.tmp_` staging writes so cancelled/interrupted downloads never leave corrupt cache hits.
 * - Combined LRU eviction across both full files and thumbnails within `maxSizeMb`.
 */
object RemoteFileCacheManager {

    data class Result(val file: File, val isPersistentCache: Boolean)

    private val _thumbnailUpdates = MutableSharedFlow<Pair<Long, String>>(extraBufferCapacity = 64)
    val thumbnailUpdates: SharedFlow<Pair<Long, String>> = _thumbnailUpdates.asSharedFlow()

    private fun cacheDir(context: Context): File =
        File(context.filesDir, "remote_file_cache").apply { mkdirs() }

    private fun thumbnailDir(context: Context): File =
        File(context.filesDir, "remote_thumb_cache").apply { mkdirs() }

    suspend fun isCacheable(context: Context, connectionId: Long, kind: FileKind): Boolean {
        val policy = AppDatabase.get(context).remoteConnectionDao().getById(connectionId)?.let { CachePolicy.from(it) }
        return policy != null && policy.isCacheable(kind)
    }

    /** Returns an already-cached local file if present and up-to-date (size + mtime match). */
    suspend fun getExistingCachedFile(context: Context, connectionId: Long, item: FileItem): File? =
        reuseIfValid(context, connectionId, item)

    /** True when [item] is enabled in cache policy AND fits within the connection's `maxSizeMb` cap. */
    suspend fun shouldPersistInCache(context: Context, connectionId: Long, item: FileItem): Boolean {
        val policy = AppDatabase.get(context).remoteConnectionDao().getById(connectionId)?.let { CachePolicy.from(it) }
            ?: return false
        if (!policy.isCacheable(item.kind)) return false
        val capBytes = policy.maxSizeMb.toLong() * 1024L * 1024L
        return item.size <= 0L || item.size <= capBytes
    }

    /**
     * Returns the per-connection byte cap when chunked stream caching is enabled for [kind]
     * ([FileKind.VIDEO] or [FileKind.AUDIO]), or `null` when disabled. Unlike whole-file caching,
     * oversized media files (e.g. 2 GB video or lossless audio) are still eligible because
     * [MediaStreamCache] only persists watched/listened chunks within the LRU cap.
     */
    suspend fun getStreamCacheCapBytes(context: Context, connectionId: Long, kind: FileKind): Long? {
        if (kind !in MediaStreamCache.STREAM_KINDS) return null
        val policy = AppDatabase.get(context).remoteConnectionDao().getById(connectionId)?.let { CachePolicy.from(it) }
            ?: return null
        if (!policy.isCacheable(kind)) return null
        return policy.maxSizeMb.toLong().coerceAtLeast(1L) * 1024L * 1024L
    }

    /** Re-enforces the connection's configured cache cap if caching is currently enabled. */
    suspend fun enforceCurrentCap(context: Context, connectionId: Long) {
        val policy = AppDatabase.get(context).remoteConnectionDao().getById(connectionId)?.let { CachePolicy.from(it) }
            ?: return
        if (policy.enabled) {
            evictIfOverCap(context, connectionId, policy.maxSizeMb)
        }
    }

    suspend fun getOrDownloadFile(
        context: Context,
        connectionId: Long,
        item: FileItem,
        client: StorageClient,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result {
        val db = AppDatabase.get(context)
        val policy = db.remoteConnectionDao().getById(connectionId)?.let { CachePolicy.from(it) }
        val cacheable = policy != null && policy.isCacheable(item.kind)

        reuseIfValid(context, connectionId, item)?.let { return Result(it, true) }

        val safeName = ArchiveSecurity.sanitizeFileName(item.name)
        val capBytes = (policy?.maxSizeMb ?: 0).toLong() * 1024L * 1024L
        val fitsCap = item.size <= 0L || item.size <= capBytes
        val shouldPersist = cacheable && fitsCap
        val dest = if (shouldPersist) {
            File(cacheDir(context), cacheFileName(connectionId, item.path, safeName))
        } else {
            File(context.cacheDir, "scratch_${System.nanoTime()}_$safeName")
        }
        val tmp = File(dest.parentFile, "${dest.name}.tmp_${System.nanoTime()}")
        try {
            client.openInputStream(item.path).use { input ->
                tmp.outputStream().use { out ->
                    StreamCopy.copy(input, out) { written ->
                        onProgress(written, item.size)
                    }
                }
            }
            // If item.size was unknown (-1/0) before download and actual size exceeds total cache cap,
            // fall back to a temporary scratch file rather than permanently overflowing internal storage.
            if (shouldPersist && tmp.length() > capBytes) {
                val scratch = File(context.cacheDir, "scratch_${System.nanoTime()}_$safeName")
                moveAtomically(tmp, scratch)
                return Result(scratch, false)
            }
            moveAtomically(tmp, dest)
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }

        if (shouldPersist) {
            recordCached(context, connectionId, item, dest)
            evictIfOverCap(context, connectionId, policy!!.maxSizeMb)
        }
        return Result(dest, shouldPersist)
    }

    suspend fun getOrDownloadText(
        context: Context,
        connectionId: Long,
        item: FileItem,
        client: StorageClient
    ): String {
        val db = AppDatabase.get(context)
        val policy = db.remoteConnectionDao().getById(connectionId)?.let { CachePolicy.from(it) }
        val cacheable = policy != null && policy.isCacheable(FileKind.TEXT)

        // Reuse valid on-disk cache even on cellular when wifiOnly is enabled!
        if (cacheable) {
            reuseIfValid(context, connectionId, item)?.let { return it.readText() }
        }

        val content = client.readText(item.path)
        val capBytes = (policy?.maxSizeMb ?: 0).toLong() * 1024L * 1024L
        if (cacheable) {
            val bytesEstimate = content.length.toLong() * 2L
            if (bytesEstimate <= capBytes) {
                val safeName = ArchiveSecurity.sanitizeFileName(item.name)
                val dest = File(cacheDir(context), cacheFileName(connectionId, item.path, safeName))
                val tmp = File(dest.parentFile, "${dest.name}.tmp_${System.nanoTime()}")
                try {
                    tmp.writeText(content)
                    if (tmp.length() <= capBytes) {
                        moveAtomically(tmp, dest)
                        recordCached(context, connectionId, item, dest)
                        evictIfOverCap(context, connectionId, policy!!.maxSizeMb)
                    } else {
                        runCatching { tmp.delete() }
                    }
                } catch (t: Throwable) {
                    runCatching { tmp.delete() }
                    throw t
                }
            }
        }
        return content
    }

    suspend fun cacheThumbnailIfEnabled(context: Context, connectionId: Long, item: FileItem, fullResFile: File) {
        val appCtx = context.applicationContext
        val policy = AppDatabase.get(appCtx).remoteConnectionDao().getById(connectionId)?.let { CachePolicy.from(it) }
            ?: return
        if (!policy.shouldCacheThumbnails()) return
        val dest = File(thumbnailDir(appCtx), thumbnailFileName(connectionId, item.path))
        val tmp = File(dest.parentFile, "${dest.name}.tmp_${System.nanoTime()}")
        val ok = runCatching {
            generateThumbnail(fullResFile, tmp)
            if (tmp.exists() && tmp.length() > 0L) moveAtomically(tmp, dest) else throw IOException("decode failed")
        }.isSuccess
        if (!ok) {
            runCatching { tmp.delete() }
            return
        }
        AppDatabase.get(appCtx).cachedThumbnailDao().upsert(
            CachedThumbnailEntity(
                connectionId = connectionId,
                remotePath = item.path,
                localFileName = dest.name,
                sizeBytes = dest.length(),
                remoteSize = item.size,
                remoteModifiedAt = item.modifiedAt,
                lastAccessTime = System.currentTimeMillis()
            )
        )
        _thumbnailUpdates.tryEmit(connectionId to item.path)
        evictIfOverCap(appCtx, connectionId, policy.maxSizeMb)
    }

    fun existingThumbnail(context: Context, connectionId: Long, path: String): File? {
        val f = File(thumbnailDir(context), thumbnailFileName(connectionId, path))
        return if (f.exists()) f else null
    }

    suspend fun invalidate(context: Context, connectionId: Long, remotePath: String, isDirectory: Boolean = false) {
        val db = AppDatabase.get(context)
        val fileDao = db.cachedFileDao()
        val thumbDao = db.cachedThumbnailDao()
        if (!isDirectory) {
            fileDao.get(connectionId, remotePath)?.let { existing ->
                runCatching { File(cacheDir(context), existing.localFileName).delete() }
                fileDao.delete(connectionId, remotePath)
            }
            val thumb = thumbDao.get(connectionId, remotePath)
            if (thumb != null) {
                runCatching { File(thumbnailDir(context), thumb.localFileName).delete() }
                thumbDao.delete(connectionId, remotePath)
            } else {
                // Clean up deterministic thumbnail file if present on disk.
                runCatching { File(thumbnailDir(context), thumbnailFileName(connectionId, remotePath)).delete() }
            }
        } else {
            val prefix = if (remotePath.endsWith("/")) remotePath else "$remotePath/"
            for (entry in fileDao.getAllForConnection(connectionId)) {
                if (entry.remotePath == remotePath || entry.remotePath.startsWith(prefix)) {
                    runCatching { File(cacheDir(context), entry.localFileName).delete() }
                    fileDao.delete(connectionId, entry.remotePath)
                }
            }
            for (thumb in thumbDao.getAllForConnection(connectionId)) {
                if (thumb.remotePath == remotePath || thumb.remotePath.startsWith(prefix)) {
                    runCatching { File(thumbnailDir(context), thumb.localFileName).delete() }
                    thumbDao.delete(connectionId, thumb.remotePath)
                }
            }
        }
        MediaStreamCache.invalidate(context, connectionId, remotePath, isDirectory)
    }

    suspend fun enforceCap(context: Context, connectionId: Long, maxSizeMb: Int) {
        evictIfOverCap(context, connectionId, maxSizeMb)
    }

    suspend fun invalidateStaleEntries(context: Context, connectionId: Long, freshItems: List<FileItem>) {
        if (freshItems.isEmpty()) return
        val db = AppDatabase.get(context)
        val byPath = freshItems.associateBy { it.path }

        val fileDao = db.cachedFileDao()
        for (cached in fileDao.getAllForConnection(connectionId)) {
            val fresh = byPath[cached.remotePath] ?: continue
            if (fresh.size != cached.remoteSize || fresh.modifiedAt != cached.remoteModifiedAt) {
                runCatching { File(cacheDir(context), cached.localFileName).delete() }
                fileDao.delete(connectionId, cached.remotePath)
            }
        }

        val thumbDao = db.cachedThumbnailDao()
        for (cached in thumbDao.getAllForConnection(connectionId)) {
            val fresh = byPath[cached.remotePath] ?: continue
            if (fresh.size != cached.remoteSize || fresh.modifiedAt != cached.remoteModifiedAt) {
                runCatching { File(thumbnailDir(context), cached.localFileName).delete() }
                thumbDao.delete(connectionId, cached.remotePath)
            }
        }

        MediaStreamCache.invalidateStaleEntries(context, connectionId, freshItems)
    }

    suspend fun currentSizeBytes(context: Context, connectionId: Long): Long {
        val db = AppDatabase.get(context)
        return db.cachedFileDao().totalSizeForConnection(connectionId) +
            db.cachedThumbnailDao().totalSizeForConnection(connectionId) +
            db.cachedDirectoryDao().totalSizeForConnection(connectionId) +
            MediaStreamCache.totalSizeBytes(context, connectionId)
    }

    suspend fun cachedDirectoryCount(context: Context, connectionId: Long): Int =
        AppDatabase.get(context).cachedDirectoryDao().countForConnection(connectionId)

    suspend fun sizeForConnectionAndKinds(context: Context, connectionId: Long, kinds: Set<FileKind>): Long {
        if (kinds.isEmpty()) return 0L
        val fileBytes = AppDatabase.get(context).cachedFileDao()
            .getByConnectionAndKinds(connectionId, kinds.map { it.name })
            .sumOf { it.sizeBytes }
        val streamBytes = MediaStreamCache.sizeBytesForKinds(context, connectionId, kinds)
        return fileBytes + streamBytes
    }

    suspend fun thumbnailSizeBytes(context: Context, connectionId: Long): Long =
        AppDatabase.get(context).cachedThumbnailDao().totalSizeForConnection(connectionId)

    suspend fun clearForConnection(context: Context, connectionId: Long) {
        val db = AppDatabase.get(context)
        for (entry in db.cachedFileDao().getAllForConnection(connectionId)) {
            runCatching { File(cacheDir(context), entry.localFileName).delete() }
        }
        db.cachedFileDao().deleteAllForConnection(connectionId)
        for (entry in db.cachedThumbnailDao().getAllForConnection(connectionId)) {
            runCatching { File(thumbnailDir(context), entry.localFileName).delete() }
        }
        db.cachedThumbnailDao().deleteAllForConnection(connectionId)
        MediaStreamCache.clearConnection(context, connectionId, deleteDirectory = true)
        DirectoryListingCache.clearRemoteAndAwaitDisk(connectionId)
        db.cachedDirectoryDao().deleteAllForConnection(connectionId)
    }

    suspend fun clearForConnectionAndKinds(context: Context, connectionId: Long, kinds: Set<FileKind>): Long {
        if (kinds.isEmpty()) return 0L
        val dao = AppDatabase.get(context).cachedFileDao()
        val kindNames = kinds.map { it.name }
        val toRemove = dao.getByConnectionAndKinds(connectionId, kindNames)
        for (entry in toRemove) {
            runCatching { File(cacheDir(context), entry.localFileName).delete() }
        }
        dao.deleteByConnectionAndKinds(connectionId, kindNames)
        val streamFreed = MediaStreamCache.clearConnection(
            context = context,
            connectionId = connectionId,
            kinds = kinds,
            deleteDirectory = false
        )
        return toRemove.sumOf { it.sizeBytes } + streamFreed
    }

    suspend fun clearThumbnailsForConnection(context: Context, connectionId: Long): Long {
        val dao = AppDatabase.get(context).cachedThumbnailDao()
        val toRemove = dao.getAllForConnection(connectionId)
        for (entry in toRemove) {
            runCatching { File(thumbnailDir(context), entry.localFileName).delete() }
        }
        dao.deleteAllForConnection(connectionId)
        return toRemove.sumOf { it.sizeBytes }
    }

    private suspend fun reuseIfValid(context: Context, connectionId: Long, item: FileItem): File? {
        val dao = AppDatabase.get(context).cachedFileDao()
        val existing = dao.get(connectionId, item.path) ?: return null
        val local = File(cacheDir(context), existing.localFileName)
        if (local.exists() && existing.remoteSize == item.size && existing.remoteModifiedAt == item.modifiedAt) {
            dao.upsert(existing.copy(lastAccessTime = System.currentTimeMillis()))
            return local
        }
        runCatching { local.delete() }
        dao.delete(connectionId, item.path)
        return null
    }

    private suspend fun recordCached(context: Context, connectionId: Long, item: FileItem, dest: File) {
        AppDatabase.get(context).cachedFileDao().upsert(
            CachedFileEntity(
                connectionId = connectionId,
                remotePath = item.path,
                localFileName = dest.name,
                kind = item.kind.name,
                sizeBytes = dest.length(),
                remoteSize = item.size,
                remoteModifiedAt = item.modifiedAt,
                lastAccessTime = System.currentTimeMillis()
            )
        )
    }

    private fun moveAtomically(tmp: File, dest: File) {
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
    }

    private fun sha256Prefix(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(24)
        for (i in 0 until 12) {
            sb.append(String.format("%02x", bytes[i]))
        }
        return sb.toString()
    }

    private fun cacheFileName(connectionId: Long, remotePath: String, safeName: String): String =
        "c_${connectionId}_${sha256Prefix(remotePath)}_${safeName.takeLast(80)}"

    private fun thumbnailFileName(connectionId: Long, path: String): String =
        "t_${connectionId}_${sha256Prefix(path)}.jpg"

    private fun generateThumbnail(source: File, dest: File, maxDim: Int = 200) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        var inSample = 1
        while (bounds.outWidth / (inSample * 2) >= maxDim && bounds.outHeight / (inSample * 2) >= maxDim) {
            inSample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = inSample }
        val decoded = BitmapFactory.decodeFile(source.absolutePath, decodeOpts) ?: return
        val oriented = applyExifOrientation(source, decoded)
        try {
            dest.outputStream().use { out -> oriented.compress(Bitmap.CompressFormat.JPEG, 80, out) }
        } finally {
            if (oriented !== decoded) decoded.recycle()
            oriented.recycle()
        }
    }

    private fun applyExifOrientation(source: File, bitmap: Bitmap): Bitmap {
        val orientation = runCatching {
            ExifInterface(source.absolutePath)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.preScale(-1f, 1f)
            }
            7 /* TIFF ORIENTATION_TRANSVERSE */ -> {
                matrix.postRotate(270f)
                matrix.preScale(-1f, 1f)
            }
            else -> return bitmap
        }
        return runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrDefault(bitmap)
    }

    private suspend fun evictIfOverCap(context: Context, connectionId: Long, maxSizeMb: Int) {
        val db = AppDatabase.get(context)
        val fileDao = db.cachedFileDao()
        val thumbDao = db.cachedThumbnailDao()
        val capBytes = maxSizeMb.toLong().coerceAtLeast(1L) * 1024L * 1024L

        // Keep progressive video/audio stream cache evictors synchronized with the connection cap.
        MediaStreamCache.enforceCap(context, connectionId, capBytes)

        val files = fileDao.getAllForConnectionByAge(connectionId)
        val thumbs = thumbDao.getAllForConnectionByAge(connectionId)
        val streamBytes = MediaStreamCache.totalSizeBytes(context, connectionId)
        var total = files.sumOf { it.sizeBytes } + thumbs.sumOf { it.sizeBytes } + streamBytes
        if (total <= capBytes) return

        // Evict oldest cached full files first, then oldest thumbnails, then trim stream chunks if still over capBytes.
        var i = 0
        while (total > capBytes && i < files.size) {
            val victim = files[i]
            runCatching { File(cacheDir(context), victim.localFileName).delete() }
            fileDao.delete(victim.connectionId, victim.remotePath)
            total -= victim.sizeBytes
            i++
        }
        var t = 0
        while (total > capBytes && t < thumbs.size) {
            val victim = thumbs[t]
            runCatching { File(thumbnailDir(context), victim.localFileName).delete() }
            thumbDao.delete(victim.connectionId, victim.remotePath)
            total -= victim.sizeBytes
            t++
        }
        if (total > capBytes && streamBytes > 0L) {
            val remainingNonStream = (total - streamBytes).coerceAtLeast(0L)
            val allowedStreamBytes = (capBytes - remainingNonStream).coerceAtLeast(0L)
            MediaStreamCache.trimToBytes(context, connectionId, allowedStreamBytes)
        }
    }
}

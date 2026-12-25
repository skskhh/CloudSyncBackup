package com.cloudsync.backup.data.cache

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.SimpleCache
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.data.model.FileKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.TreeSet
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Per-connection, per-media-kind ([FileKind.VIDEO] / [FileKind.AUDIO]) ExoPlayer [SimpleCache]
 * manager for progressive chunked streaming.
 *
 * Key guarantees:
 * - **Zero background over-downloading**: ExoPlayer only caches the byte ranges actually fetched
 *   during playback; backing out immediately stops upstream HTTP reads.
 * - **Stable S3 / WebDAV cache keys**: keyed by `(connectionId, remoteSize, remoteModifiedAt, normPath)`
 *   instead of rotating S3 presigned URLs, so reopening media hits cached segments immediately
 *   and remote file edits automatically miss & invalidate stale spans.
 * - **Per-kind accounting & clearing**: video and audio live in isolated directories so disabling
 *   or measuring either kind in "缓存策略" affects only that kind.
 * - **Dynamic per-connection LRU cap**: honors each connection's `cacheMaxSizeMb` setting without
 *   needing to reopen or tear down active [SimpleCache] instances.
 */
@OptIn(UnstableApi::class)
object MediaStreamCache {

    /** 2 MB chunks for video; 512 KB chunks for audio. */
    const val VIDEO_FRAGMENT_SIZE_BYTES = 2L * 1024L * 1024L
    const val AUDIO_FRAGMENT_SIZE_BYTES = 512L * 1024L
    const val FRAGMENT_SIZE_BYTES = VIDEO_FRAGMENT_SIZE_BYTES

    val STREAM_KINDS: Set<FileKind> = setOf(FileKind.VIDEO, FileKind.AUDIO)

    private const val VIDEO_CACHE_ROOT_DIR = "remote_video_stream_cache"
    private const val AUDIO_CACHE_ROOT_DIR = "remote_audio_stream_cache"
    private const val KEY_VERSION = "v1"
    private const val DEFAULT_CAP_BYTES = 200L * 1024L * 1024L

    fun fragmentSizeFor(kind: FileKind): Long = when (kind) {
        FileKind.AUDIO -> AUDIO_FRAGMENT_SIZE_BYTES
        else -> VIDEO_FRAGMENT_SIZE_BYTES
    }

    data class ParsedCacheKey(
        val connectionId: Long,
        val remoteSize: Long,
        val remoteModifiedAt: Long,
        val normPath: String
    )

    /**
     * Thread-safe LRU [CacheEvictor] whose capacity cap can be updated dynamically without
     * closing the underlying [SimpleCache]. Never invokes [Cache.removeSpan] while holding
     * [lock], preventing lock-order inversion with [SimpleCache]'s internal monitor.
     */
    internal class MutableLruCacheEvictor(initialMaxBytes: Long) : CacheEvictor {
        private val maxBytesRef = AtomicLong(initialMaxBytes.coerceAtLeast(1L))
        private val lock = Any()
        private val leastRecentlyUsed = TreeSet<CacheSpan> { first, second ->
            val diff = first.lastTouchTimestamp.compareTo(second.lastTouchTimestamp)
            if (diff != 0) diff else first.compareTo(second)
        }
        private var currentSize = 0L

        val maxBytes: Long get() = maxBytesRef.get()
        val trackedSizeBytes: Long get() = synchronized(lock) { currentSize }

        override fun requiresCacheSpanTouches(): Boolean = true

        override fun onCacheInitialized() = Unit

        override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
            if (length != C.LENGTH_UNSET.toLong()) {
                evictToLimit(cache, maxBytesRef.get(), extraBytes = length)
            }
        }

        override fun onSpanAdded(cache: Cache, span: CacheSpan) {
            synchronized(lock) {
                if (leastRecentlyUsed.add(span)) {
                    currentSize += span.length
                }
            }
            evictToLimit(cache, maxBytesRef.get(), extraBytes = 0L)
        }

        override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
            synchronized(lock) {
                if (leastRecentlyUsed.remove(span)) {
                    currentSize = (currentSize - span.length).coerceAtLeast(0L)
                }
            }
        }

        override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
            onSpanRemoved(cache, oldSpan)
            onSpanAdded(cache, newSpan)
        }

        fun setMaxBytes(newMaxBytes: Long) {
            maxBytesRef.set(newMaxBytes.coerceAtLeast(1L))
        }

        fun enforceMaxBytes(cache: Cache, targetMaxBytes: Long, persistLimit: Boolean = true) {
            val clamped = targetMaxBytes.coerceAtLeast(0L)
            if (persistLimit) {
                maxBytesRef.set(clamped.coerceAtLeast(1L))
            }
            evictToLimit(cache, clamped, extraBytes = 0L)
        }

        private fun evictToLimit(cache: Cache, targetMaxBytes: Long, extraBytes: Long) {
            val snapshot: List<CacheSpan> = synchronized(lock) {
                if (currentSize + extraBytes <= targetMaxBytes || leastRecentlyUsed.isEmpty()) {
                    return
                }
                leastRecentlyUsed.toList()
            }
            for (span in snapshot) {
                val stillOver = synchronized(lock) { currentSize + extraBytes > targetMaxBytes }
                if (!stillOver) break
                cache.removeSpan(span)
            }
        }
    }

    private data class SlotKey(val connectionId: Long, val kind: FileKind)

    private class CacheSlot(
        val dir: File,
        val evictor: MutableLruCacheEvictor,
        val cache: SimpleCache,
        val activePlaybacks: AtomicInteger = AtomicInteger(0)
    )

    private val slotsLock = Any()
    private val slots = HashMap<SlotKey, CacheSlot>()
    @Volatile
    private var sharedDbProvider: StandaloneDatabaseProvider? = null

    fun normalizePath(rawPath: String): String =
        rawPath.replace('\\', '/').trimEnd('/').ifEmpty { "/" }

    /**
     * Builds a stable cache key independent of ephemeral S3 presigned URL signatures.
     * Any change in [remoteSize] or [remoteModifiedAt] automatically produces a new key.
     */
    fun buildCacheKey(
        connectionId: Long,
        remotePath: String,
        remoteSize: Long,
        remoteModifiedAt: Long
    ): String = "$KEY_VERSION|$connectionId|$remoteSize|$remoteModifiedAt|${normalizePath(remotePath)}"

    fun parseCacheKey(key: String): ParsedCacheKey? {
        val parts = key.split('|', limit = 5)
        if (parts.size != 5 || parts[0] != KEY_VERSION) return null
        val connId = parts[1].toLongOrNull() ?: return null
        val size = parts[2].toLongOrNull() ?: return null
        val modAt = parts[3].toLongOrNull() ?: return null
        return ParsedCacheKey(connId, size, modAt, parts[4])
    }

    internal fun matchesPathOrDescendant(
        candidateNormPath: String,
        targetRawPath: String,
        isDirectory: Boolean
    ): Boolean {
        val target = normalizePath(targetRawPath)
        if (!isDirectory) return candidateNormPath == target
        if (target == "/") return true
        return candidateNormPath == target || candidateNormPath.startsWith("$target/")
    }

    private fun dbProvider(appContext: Context): StandaloneDatabaseProvider {
        sharedDbProvider?.let { return it }
        return synchronized(slotsLock) {
            sharedDbProvider ?: StandaloneDatabaseProvider(appContext).also { sharedDbProvider = it }
        }
    }

    internal fun rootDirNameFor(kind: FileKind): String = when (kind) {
        FileKind.AUDIO -> AUDIO_CACHE_ROOT_DIR
        else -> VIDEO_CACHE_ROOT_DIR
    }

    private fun connectionDir(appContext: Context, connectionId: Long, kind: FileKind): File =
        File(File(appContext.filesDir, rootDirNameFor(kind)), "conn_$connectionId")

    internal fun hasPersistedChunkFiles(dir: File): Boolean {
        if (!dir.isDirectory) return false
        // SimpleCache stores .v3.exo spans inside numbered bucket subdirs ("0".."9").
        return dir.walkTopDown().any { it.isFile && it.name.endsWith(".exo") }
    }

    internal fun sumPersistedChunkBytes(dir: File): Long {
        if (!dir.isDirectory) return 0L
        var total = 0L
        for (f in dir.walkTopDown()) {
            if (f.isFile && f.name.endsWith(".exo")) {
                total += f.length()
            }
        }
        return total
    }

    private fun getOrOpenSlotLocked(
        appContext: Context,
        connectionId: Long,
        kind: FileKind,
        maxBytes: Long
    ): CacheSlot {
        val key = SlotKey(connectionId, kind)
        slots[key]?.let { existing ->
            existing.evictor.setMaxBytes(maxBytes)
            return existing
        }
        val dir = connectionDir(appContext, connectionId, kind).apply { mkdirs() }
        val evictor = MutableLruCacheEvictor(maxBytes)
        val cache = SimpleCache(dir, evictor, dbProvider(appContext))
        return CacheSlot(dir, evictor, cache).also { slots[key] = it }
    }

    private fun sizeBytesLocked(appContext: Context, connectionId: Long, kind: FileKind): Long {
        val slot = slots[SlotKey(connectionId, kind)]
        return if (slot != null) {
            runCatching { slot.cache.cacheSpace }.getOrDefault(0L)
        } else {
            sumPersistedChunkBytes(connectionDir(appContext, connectionId, kind))
        }
    }

    /** Acquires the per-connection, per-kind [SimpleCache] for an active player session and updates its LRU cap. */
    suspend fun acquireForPlayback(
        context: Context,
        connectionId: Long,
        kind: FileKind,
        maxBytes: Long
    ): Cache = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        synchronized(slotsLock) {
            val slot = getOrOpenSlotLocked(appCtx, connectionId, kind, maxBytes.coerceAtLeast(1L))
            slot.activePlaybacks.incrementAndGet()
            slot.cache
        }
    }

    fun releasePlaybackRef(connectionId: Long, kind: FileKind) {
        synchronized(slotsLock) {
            slots[SlotKey(connectionId, kind)]?.activePlaybacks?.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
        }
    }

    suspend fun sizeBytes(context: Context, connectionId: Long, kind: FileKind): Long = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        synchronized(slotsLock) { sizeBytesLocked(appCtx, connectionId, kind) }
    }

    suspend fun sizeBytesForKinds(context: Context, connectionId: Long, kinds: Set<FileKind>): Long =
        withContext(Dispatchers.IO) {
            val targetKinds = kinds.filter { it in STREAM_KINDS }
            if (targetKinds.isEmpty()) return@withContext 0L
            val appCtx = context.applicationContext
            synchronized(slotsLock) {
                targetKinds.sumOf { sizeBytesLocked(appCtx, connectionId, it) }
            }
        }

    suspend fun totalSizeBytes(context: Context, connectionId: Long): Long =
        sizeBytesForKinds(context, connectionId, STREAM_KINDS)

    suspend fun clearConnection(
        context: Context,
        connectionId: Long,
        kinds: Set<FileKind> = STREAM_KINDS,
        deleteDirectory: Boolean = false
    ): Long = withContext(Dispatchers.IO) {
        val targetKinds = kinds.filter { it in STREAM_KINDS }
        if (targetKinds.isEmpty()) return@withContext 0L
        val appCtx = context.applicationContext
        synchronized(slotsLock) {
            var totalFreed = 0L
            for (kind in targetKinds) {
                val key = SlotKey(connectionId, kind)
                val slot = slots[key]
                if (slot != null) {
                    totalFreed += runCatching { slot.cache.cacheSpace }.getOrDefault(0L)
                    runCatching {
                        for (cacheKey in slot.cache.keys.toList()) {
                            slot.cache.removeResource(cacheKey)
                        }
                    }
                    if (deleteDirectory && slot.activePlaybacks.get() == 0) {
                        slots.remove(key)
                        runCatching { slot.cache.release() }
                        runCatching { SimpleCache.delete(slot.dir, dbProvider(appCtx)) }
                        runCatching { slot.dir.deleteRecursively() }
                    }
                } else {
                    val dir = connectionDir(appCtx, connectionId, kind)
                    totalFreed += sumPersistedChunkBytes(dir)
                    if (dir.exists()) {
                        runCatching { SimpleCache.delete(dir, dbProvider(appCtx)) }
                        runCatching { dir.deleteRecursively() }
                    }
                }
            }
            totalFreed
        }
    }

    suspend fun invalidate(
        context: Context,
        connectionId: Long,
        remotePath: String,
        isDirectory: Boolean = false
    ) = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        synchronized(slotsLock) {
            for (kind in STREAM_KINDS) {
                val existing = slots[SlotKey(connectionId, kind)]
                val dir = connectionDir(appCtx, connectionId, kind)
                if (existing == null && !hasPersistedChunkFiles(dir)) continue
                val slot = existing ?: getOrOpenSlotLocked(appCtx, connectionId, kind, DEFAULT_CAP_BYTES)
                runCatching {
                    for (key in slot.cache.keys.toList()) {
                        val parsed = parseCacheKey(key) ?: continue
                        if (matchesPathOrDescendant(parsed.normPath, remotePath, isDirectory)) {
                            slot.cache.removeResource(key)
                        }
                    }
                }
            }
        }
    }

    suspend fun invalidateStaleEntries(
        context: Context,
        connectionId: Long,
        freshItems: List<FileItem>
    ) = withContext(Dispatchers.IO) {
        if (freshItems.isEmpty()) return@withContext
        val appCtx = context.applicationContext
        val byPath = freshItems.associateBy { normalizePath(it.path) }
        synchronized(slotsLock) {
            for (kind in STREAM_KINDS) {
                val existing = slots[SlotKey(connectionId, kind)]
                val dir = connectionDir(appCtx, connectionId, kind)
                if (existing == null && !hasPersistedChunkFiles(dir)) continue
                val slot = existing ?: getOrOpenSlotLocked(appCtx, connectionId, kind, DEFAULT_CAP_BYTES)
                runCatching {
                    for (key in slot.cache.keys.toList()) {
                        val parsed = parseCacheKey(key) ?: continue
                        val fresh = byPath[parsed.normPath] ?: continue
                        if (fresh.size != parsed.remoteSize || fresh.modifiedAt != parsed.remoteModifiedAt) {
                            slot.cache.removeResource(key)
                        }
                    }
                }
            }
        }
    }

    suspend fun enforceCap(context: Context, connectionId: Long, maxBytes: Long) =
        withContext(Dispatchers.IO) {
            val clampedCap = maxBytes.coerceAtLeast(1L)
            val appCtx = context.applicationContext
            synchronized(slotsLock) {
                for (kind in STREAM_KINDS) {
                    val existing = slots[SlotKey(connectionId, kind)]
                    val dir = connectionDir(appCtx, connectionId, kind)
                    if (existing == null && !hasPersistedChunkFiles(dir)) continue
                    val slot = existing ?: getOrOpenSlotLocked(appCtx, connectionId, kind, clampedCap)
                    runCatching {
                        slot.evictor.enforceMaxBytes(slot.cache, clampedCap, persistLimit = true)
                    }
                }
                trimCombinedLocked(appCtx, connectionId, clampedCap)
            }
        }

    suspend fun trimToBytes(
        context: Context,
        connectionId: Long,
        targetBytes: Long
    ) = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        synchronized(slotsLock) {
            trimCombinedLocked(appCtx, connectionId, targetBytes.coerceAtLeast(0L))
        }
    }

    private fun trimCombinedLocked(appContext: Context, connectionId: Long, targetBytes: Long) {
        val videoSize = sizeBytesLocked(appContext, connectionId, FileKind.VIDEO)
        val audioSize = sizeBytesLocked(appContext, connectionId, FileKind.AUDIO)
        val combined = videoSize + audioSize
        if (combined <= targetBytes) return

        val videoTarget = if (combined > 0L) (targetBytes * videoSize) / combined else 0L
        val audioTarget = (targetBytes - videoTarget).coerceAtLeast(0L)

        if (videoSize > videoTarget) {
            val existing = slots[SlotKey(connectionId, FileKind.VIDEO)]
            val dir = connectionDir(appContext, connectionId, FileKind.VIDEO)
            if (existing != null || hasPersistedChunkFiles(dir)) {
                val slot = existing ?: getOrOpenSlotLocked(appContext, connectionId, FileKind.VIDEO, DEFAULT_CAP_BYTES)
                runCatching { slot.evictor.enforceMaxBytes(slot.cache, videoTarget, persistLimit = false) }
            }
        }
        if (audioSize > audioTarget) {
            val existing = slots[SlotKey(connectionId, FileKind.AUDIO)]
            val dir = connectionDir(appContext, connectionId, FileKind.AUDIO)
            if (existing != null || hasPersistedChunkFiles(dir)) {
                val slot = existing ?: getOrOpenSlotLocked(appContext, connectionId, FileKind.AUDIO, DEFAULT_CAP_BYTES)
                runCatching { slot.evictor.enforceMaxBytes(slot.cache, audioTarget, persistLimit = false) }
            }
        }
    }
}

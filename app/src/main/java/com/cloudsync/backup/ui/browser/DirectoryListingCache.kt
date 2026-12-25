package com.cloudsync.backup.ui.browser

import com.cloudsync.backup.data.model.FileItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Two-level directory listing cache:
 * - **L1 (in-memory LRU, 40 dirs):** instant synchronous lookup for same-session navigation, search, and scroll anchor restoration.
 * - **L2 (SQLite via [PersistentStore]):** persisted remote directory snapshots so cold-restarting the app renders the previous listing immediately while refreshing silently in the background.
 *
 * Each backend `(isRemote, connectionId)` maintains a monotonic invalidation epoch so an in-flight
 * background listing started before a delete/rename/paste/clear can never overwrite newer state.
 */
object DirectoryListingCache {
    interface PersistentStore {
        suspend fun load(connectionId: Long, normPath: String): List<FileItem>?
        suspend fun save(connectionId: Long, normPath: String, items: List<FileItem>)
        suspend fun deleteSingle(connectionId: Long, normPath: String)
        suspend fun deletePathAndDescendants(connectionId: Long, normPath: String)
        suspend fun deleteRemote(connectionId: Long)
    }

    private data class Key(val isRemote: Boolean, val connectionId: Long, val path: String)
    private data class BackendKey(val isRemote: Boolean, val connectionId: Long)

    data class ScrollAnchor(val anchorPath: String, val offsetPx: Int)

    private const val MAX_CACHED_DIRS = 40

    private val backendEpochs = ConcurrentHashMap<BackendKey, AtomicLong>()
    private val cacheLock = Any()
    private val listingCache = object : LinkedHashMap<Key, List<FileItem>>(MAX_CACHED_DIRS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, List<FileItem>>?): Boolean =
            size > MAX_CACHED_DIRS
    }
    private val scrollAnchors = ConcurrentHashMap<Key, ScrollAnchor>()

    @Volatile
    private var persistentStore: PersistentStore? = null

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val diskDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val diskScope = CoroutineScope(SupervisorJob() + diskDispatcher)

    fun attachPersistentStore(store: PersistentStore?) {
        persistentStore = store
    }

    private fun normalizePath(path: String): String =
        path.replace('\\', '/').trimEnd('/').ifEmpty { "/" }

    private fun backendKeyOf(isRemote: Boolean, connectionId: Long): BackendKey =
        BackendKey(isRemote, if (isRemote) connectionId else -1L)

    private fun keyOf(isRemote: Boolean, connectionId: Long, path: String): Key =
        Key(isRemote, if (isRemote) connectionId else -1L, normalizePath(path))

    private fun epochCounter(isRemote: Boolean, connectionId: Long): AtomicLong =
        backendEpochs.computeIfAbsent(backendKeyOf(isRemote, connectionId)) { AtomicLong(0L) }

    fun currentEpoch(isRemote: Boolean, connectionId: Long): Long =
        epochCounter(isRemote, connectionId).get()

    private fun bumpEpoch(isRemote: Boolean, connectionId: Long): Long =
        epochCounter(isRemote, connectionId).incrementAndGet()

    fun get(isRemote: Boolean, connectionId: Long, path: String): List<FileItem>? =
        synchronized(cacheLock) { listingCache[keyOf(isRemote, connectionId, path)] }

    /**
     * Checks L1 memory cache first; on miss for remote directories, loads from L2 SQLite
     * (serialized behind any pending disk writes/invalidations) and backfills L1 if no invalidation
     * occurred during the disk read.
     */
    suspend fun getOrLoadFromDisk(isRemote: Boolean, connectionId: Long, path: String): List<FileItem>? {
        val key = keyOf(isRemote, connectionId, path)
        synchronized(cacheLock) { listingCache[key] }?.let { return it }
        if (!isRemote || connectionId < 0L) return null
        val store = persistentStore ?: return null
        val startEpoch = currentEpoch(true, connectionId)
        val loaded = withContext(diskDispatcher) {
            runCatching { store.load(connectionId, key.path) }.getOrNull()
        } ?: return null
        synchronized(cacheLock) {
            if (!listingCache.containsKey(key) && currentEpoch(true, connectionId) == startEpoch) {
                listingCache[key] = loaded
            }
        }
        return loaded
    }

    fun put(isRemote: Boolean, connectionId: Long, path: String, items: List<FileItem>) {
        val key = keyOf(isRemote, connectionId, path)
        val snapshot = items.toList()
        synchronized(cacheLock) { listingCache[key] = snapshot }
        if (isRemote && connectionId >= 0L) {
            val store = persistentStore ?: return
            val writeEpoch = currentEpoch(true, connectionId)
            diskScope.launch {
                if (currentEpoch(true, connectionId) == writeEpoch) {
                    runCatching { store.save(connectionId, key.path, snapshot) }
                }
            }
        }
    }

    /**
     * Writes [items] to L1 and SQLite L2 ONLY if no invalidation occurred for `(isRemote, connectionId)`
     * since [expectedEpoch] was captured before the network fetch started.
     *
     * @return true if the snapshot was committed, false if discarded as stale.
     */
    fun putIfUnchanged(
        isRemote: Boolean,
        connectionId: Long,
        path: String,
        items: List<FileItem>,
        expectedEpoch: Long
    ): Boolean {
        val key = keyOf(isRemote, connectionId, path)
        val snapshot = items.toList()
        synchronized(cacheLock) {
            if (currentEpoch(isRemote, connectionId) != expectedEpoch) {
                return false
            }
            listingCache[key] = snapshot
        }
        if (isRemote && connectionId >= 0L) {
            val store = persistentStore
            if (store != null) {
                diskScope.launch {
                    if (currentEpoch(true, connectionId) == expectedEpoch) {
                        runCatching { store.save(connectionId, key.path, snapshot) }
                    }
                }
            }
        }
        return true
    }

    fun getScrollAnchor(isRemote: Boolean, connectionId: Long, path: String): ScrollAnchor? =
        scrollAnchors[keyOf(isRemote, connectionId, path)]

    fun putScrollAnchor(isRemote: Boolean, connectionId: Long, path: String, anchorPath: String, offsetPx: Int) {
        scrollAnchors[keyOf(isRemote, connectionId, path)] = ScrollAnchor(anchorPath, offsetPx)
    }

    fun removeScrollAnchor(isRemote: Boolean, connectionId: Long, path: String) {
        scrollAnchors.remove(keyOf(isRemote, connectionId, path))
    }

    /** Invalidates cached listings for [path] and any cached subdirectories beneath it (L1 + L2). */
    fun invalidatePathAndDescendants(isRemote: Boolean, connectionId: Long, path: String) {
        val norm = normalizePath(path)
        val prefix = if (norm == "/") "/" else "$norm/"
        val targetConn = if (isRemote) connectionId else -1L
        synchronized(cacheLock) {
            bumpEpoch(isRemote, targetConn)
            val iter = listingCache.keys.iterator()
            while (iter.hasNext()) {
                val key = iter.next()
                if (key.isRemote != isRemote) continue
                if (isRemote && key.connectionId != targetConn) continue
                if (key.path == norm || key.path.startsWith(prefix)) {
                    iter.remove()
                }
            }
        }
        if (isRemote && connectionId >= 0L) {
            val store = persistentStore ?: return
            diskScope.launch {
                runCatching { store.deletePathAndDescendants(connectionId, norm) }
            }
        }
    }

    /** Invalidates the parent directory listing that contains [itemPath] (L1 + L2). */
    fun invalidateParentOf(isRemote: Boolean, connectionId: Long, itemPath: String) {
        val norm = itemPath.replace('\\', '/').trimEnd('/')
        val slash = norm.lastIndexOf('/')
        val parent = when {
            slash <= 0 -> "/"
            else -> norm.substring(0, slash)
        }
        val targetConn = if (isRemote) connectionId else -1L
        synchronized(cacheLock) {
            bumpEpoch(isRemote, targetConn)
            listingCache.remove(Key(isRemote, targetConn, parent))
        }
        if (isRemote && connectionId >= 0L) {
            val store = persistentStore ?: return
            diskScope.launch {
                runCatching { store.deleteSingle(connectionId, parent) }
            }
        }
    }

    fun invalidateRemote(connectionId: Long) {
        synchronized(cacheLock) {
            bumpEpoch(true, connectionId)
            listingCache.keys.removeIf { it.isRemote && it.connectionId == connectionId }
        }
        scrollAnchors.keys.removeIf { it.isRemote && it.connectionId == connectionId }
        DirectoryListingLoader.cancelForConnection(connectionId)
        if (connectionId >= 0L) {
            val store = persistentStore ?: return
            diskScope.launch {
                runCatching { store.deleteRemote(connectionId) }
            }
        }
    }

    /** Suspends until both L1 memory and L2 SQLite entries for [connectionId] are removed. */
    suspend fun clearRemoteAndAwaitDisk(connectionId: Long) {
        synchronized(cacheLock) {
            bumpEpoch(true, connectionId)
            listingCache.keys.removeIf { it.isRemote && it.connectionId == connectionId }
        }
        scrollAnchors.keys.removeIf { it.isRemote && it.connectionId == connectionId }
        DirectoryListingLoader.cancelForConnection(connectionId)
        if (connectionId >= 0L) {
            val store = persistentStore ?: return
            withContext(diskDispatcher) {
                runCatching { store.deleteRemote(connectionId) }
            }
        }
    }

    /** Clears only L1 memory listings (useful for simulating a cold restart in unit tests). */
    fun clearMemoryOnly() {
        synchronized(cacheLock) {
            listingCache.clear()
        }
    }

    /** Waits for all queued L2 disk mutations to drain (useful in deterministic tests). */
    suspend fun awaitPendingDiskOps() {
        withContext(diskDispatcher) { Unit }
    }
}

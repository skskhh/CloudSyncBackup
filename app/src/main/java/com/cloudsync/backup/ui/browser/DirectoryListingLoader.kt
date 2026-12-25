package com.cloudsync.backup.ui.browser

import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.data.storage.BackgroundPaginationLimitException
import com.cloudsync.backup.data.storage.StorageClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates interactive directory listings across protocols:
 * - **Concurrent HTTP backends (S3/MinIO, WebDAV — [StorageClient.supportsBackgroundListingCache] == true):**
 *   - Single-flight deduplication per `(connectionId, path)` so quick back-and-reenter reuses the in-flight request.
 *   - Detaching the UI coroutine lets reasonable folders finish silently in the background and warm L1 + SQLite L2,
 *     while oversized S3 directories abort cleanly via [BackgroundPaginationLimitException] without caching partial data.
 *   - Epoch-guarded commits ([DirectoryListingCache.putIfUnchanged]) prevent stale snapshots from overwriting newer
 *     deletes/renames/pastes/cache clears.
 * - **Single-channel / local backends (SFTP, Local — [StorageClient.supportsBackgroundListingCache] == false):**
 *   - Runs directly in the caller's coroutine so backing out cancels immediately (e.g. SFTP `LsEntrySelector.BREAK`)
 *     and releases the channel lock for the next directory.
 */
object DirectoryListingLoader {

    private data class Key(val isRemote: Boolean, val connectionId: Long, val path: String)

    private class InFlightRequest(
        val key: Key,
        val startEpoch: Long,
        val watchers: AtomicInteger = AtomicInteger(0),
        val result: CompletableDeferred<List<FileItem>> = CompletableDeferred()
    ) {
        @Volatile
        var job: Job? = null
    }

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<Key, InFlightRequest>()

    private fun normalizePath(path: String): String =
        path.replace('\\', '/').trimEnd('/').ifEmpty { "/" }

    suspend fun fetch(
        isRemote: Boolean,
        connectionId: Long,
        path: String,
        client: StorageClient,
        onFreshSaved: (suspend (List<FileItem>) -> Unit)? = null
    ): List<FileItem> {
        currentCoroutineContext().ensureActive()
        val connId = if (isRemote) connectionId else -1L
        val normPath = normalizePath(path)

        if (!isRemote || !client.supportsBackgroundListingCache) {
            val startEpoch = DirectoryListingCache.currentEpoch(isRemote, connId)
            val list = withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                client.list(path)
            }
            val committed = DirectoryListingCache.putIfUnchanged(isRemote, connId, normPath, list, startEpoch)
            if (committed && onFreshSaved != null) {
                runCatching { onFreshSaved(list) }
            }
            return list
        }

        val key = Key(true, connId, normPath)
        var attempts = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val req = acquireOrStartBackground(key, path, client, onFreshSaved)
            try {
                return req.result.await()
            } catch (e: BackgroundPaginationLimitException) {
                // If an earlier detached background fetch hit the pagination cap right as the user
                // returned to this folder, retry once in foreground-watched mode.
                if (attempts == 0 && currentCoroutineContext().isActive) {
                    attempts++
                    continue
                }
                throw e
            } finally {
                req.watchers.decrementAndGet()
            }
        }
    }

    private fun acquireOrStartBackground(
        key: Key,
        rawPath: String,
        client: StorageClient,
        onFreshSaved: (suspend (List<FileItem>) -> Unit)?
    ): InFlightRequest {
        while (true) {
            val currentEpoch = DirectoryListingCache.currentEpoch(key.isRemote, key.connectionId)
            val existing = inFlight[key]
            if (existing != null &&
                !existing.result.isCompleted &&
                existing.startEpoch == currentEpoch
            ) {
                existing.watchers.incrementAndGet()
                if (!existing.result.isCompleted && inFlight[key] === existing) {
                    return existing
                }
                existing.watchers.decrementAndGet()
                continue
            }

            val created = InFlightRequest(key = key, startEpoch = currentEpoch)
            created.watchers.incrementAndGet()

            val installed = if (existing == null) {
                inFlight.putIfAbsent(key, created) == null
            } else {
                inFlight.replace(key, existing, created)
            }
            if (!installed) {
                created.watchers.decrementAndGet()
                continue
            }

            created.job = bgScope.launch {
                try {
                    val list = client.listForBrowser(rawPath) { created.watchers.get() > 0 }
                    val committed = DirectoryListingCache.putIfUnchanged(
                        isRemote = key.isRemote,
                        connectionId = key.connectionId,
                        path = key.path,
                        items = list,
                        expectedEpoch = created.startEpoch
                    )
                    if (committed && onFreshSaved != null) {
                        runCatching { onFreshSaved(list) }
                    }
                    created.result.complete(list)
                } catch (t: Throwable) {
                    created.result.completeExceptionally(t)
                } finally {
                    inFlight.remove(key, created)
                }
            }
            return created
        }
    }

    fun cancelForConnection(connectionId: Long) {
        val snapshot = inFlight.entries.filter { it.key.isRemote && it.key.connectionId == connectionId }
        for ((k, req) in snapshot) {
            if (inFlight.remove(k, req)) {
                req.job?.cancel()
                req.result.cancel()
            }
        }
    }

    /** Waits for all active background requests to settle (for deterministic unit tests). */
    suspend fun awaitAllInFlight() {
        val jobs = inFlight.values.mapNotNull { it.job }
        for (j in jobs) {
            runCatching { j.join() }
        }
    }
}

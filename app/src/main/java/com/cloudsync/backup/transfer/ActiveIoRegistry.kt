package com.cloudsync.backup.transfer

import kotlinx.coroutines.currentCoroutineContext
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Identifies who owns a registered in-flight I/O handle so cancelling a paste never kills a backup. */
enum class IoScope {
    PASTE,
    BACKUP,
    GENERAL
}

/** CoroutineContext element propagated automatically across child `withContext(Dispatchers.IO)` calls. */
class IoScopeElement(val scope: IoScope) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<IoScopeElement>
}

/**
 * Registry of in-flight blocking I/O handles, partitioned by [IoScope].
 *
 * Calling [cancelScope] with [IoScope.PASTE] aborts only clipboard-paste streams/HTTP calls and
 * leaves any concurrent scheduled backup in [IoScope.BACKUP] completely untouched.
 */
object ActiveIoRegistry {
    private data class Entry(val handle: CancellableIo, val scope: IoScope)

    private val active = CopyOnWriteArrayList<Entry>()

    suspend fun currentScope(): IoScope =
        currentCoroutineContext()[IoScopeElement]?.scope ?: IoScope.GENERAL

    fun register(handle: CancellableIo, scope: IoScope = IoScope.GENERAL) {
        active.add(Entry(handle, scope))
    }

    fun unregister(handle: CancellableIo) {
        active.removeIf { it.handle === handle || it.handle == handle }
    }

    /** Force-aborts only I/O handles belonging to [scope]. */
    fun cancelScope(scope: IoScope) {
        val snapshot = active.filter { it.scope == scope }
        for (entry in snapshot) {
            try {
                entry.handle.cancelIo()
            } catch (_: Exception) {
            }
        }
    }

    /** Force-aborts every registered I/O handle across all scopes. */
    fun cancelAll() {
        val snapshot = active.toList()
        for (entry in snapshot) {
            try {
                entry.handle.cancelIo()
            } catch (_: Exception) {
            }
        }
    }

    inline fun <T> withIo(handle: CancellableIo, scope: IoScope = IoScope.GENERAL, block: () -> T): T {
        register(handle, scope)
        try {
            return block()
        } finally {
            unregister(handle)
        }
    }
}

/** Something that can be force-closed mid-transfer (HTTP Call, SFTP stream, etc.). */
fun interface CancellableIo {
    fun cancelIo()
}

/** Closes one or more [Closeable]s at most once. */
class CloseableIo(private vararg val closeables: Closeable) : CancellableIo {
    private val cancelled = AtomicBoolean(false)
    override fun cancelIo() {
        if (!cancelled.compareAndSet(false, true)) return
        for (c in closeables) {
            runCatching { c.close() }
        }
    }
}

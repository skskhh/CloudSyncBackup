package com.cloudsync.backup.ui.browser

import java.util.concurrent.ConcurrentHashMap

object BrowsingSessionState {
    private data class Key(val isRemote: Boolean, val connectionId: Long)

    private val lastPath = ConcurrentHashMap<Key, String>()

    fun save(isRemote: Boolean, connectionId: Long, path: String) {
        lastPath[Key(isRemote, connectionId)] = path
    }

    fun restore(isRemote: Boolean, connectionId: Long): String? =
        lastPath[Key(isRemote, connectionId)]

    fun clearRemote(connectionId: Long) {
        lastPath.remove(Key(true, connectionId))
    }
}

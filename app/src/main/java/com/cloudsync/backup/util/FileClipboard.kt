package com.cloudsync.backup.util

import com.cloudsync.backup.data.model.FileItem

/**
 * Copy/cut clipboard shared across FileBrowserActivity instances.
 *
 * FileBrowserActivity is launched as a brand-new Activity instance per storage
 * target (see FileBrowserActivity.startLocal / startRemote), so a plain instance
 * field can't carry a selection from "本地" over to "远程" (or between two
 * different remote connections) — the paste-target Activity never sees it.
 * This object lives for the process lifetime instead, and also remembers which
 * storage the items came from so pasteClipboard() can tell whether it's a
 * same-backend move/copy (fast path) or a cross-backend one (stream via
 * openInputStream/openOutputStream between two different StorageClients).
 */
object FileClipboard {
    var items: List<FileItem> = emptyList()
        private set
    var isCut: Boolean = false
        private set
    var sourceIsRemote: Boolean = false
        private set
    var sourceConnectionId: Long = -1L
        private set

    val isEmpty: Boolean get() = items.isEmpty()

    fun set(items: List<FileItem>, isCut: Boolean, sourceIsRemote: Boolean, sourceConnectionId: Long) {
        this.items = items
        this.isCut = isCut
        this.sourceIsRemote = sourceIsRemote
        this.sourceConnectionId = sourceConnectionId
    }

    fun clear() {
        items = emptyList()
    }

    /** True when the clipboard's source is the exact same storage backend as [isRemote]/[connectionId]. */
    fun isSameBackendAs(isRemote: Boolean, connectionId: Long): Boolean =
        sourceIsRemote == isRemote && (!isRemote || sourceConnectionId == connectionId)
}

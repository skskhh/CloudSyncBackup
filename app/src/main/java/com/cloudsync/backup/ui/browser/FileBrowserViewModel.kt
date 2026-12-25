package com.cloudsync.backup.ui.browser

import androidx.lifecycle.ViewModel

enum class SortMode { NONE, NAME, DATE, SIZE, TYPE }

/**
 * Retains [FileBrowserActivity] navigation, filter, sort, view mode, and multi-selection state
 * across configuration changes (screen rotation, dark/light theme toggle).
 */
class FileBrowserViewModel : ViewModel() {
    var initialized = false
    var viewModeLoaded = false

    var isRemote = false
    var connectionId = -1L
    var rootPath = "/"
    var currentPath = "/"
    var pickerMode = false
    var launchPinnedId = -1L
    var pinnedEntryPath: String? = null

    var isGridMode = false
    var searchBarOpen = false

    var sortMode = SortMode.NAME
    var sortAsc = true
    var searchQuery: String? = null

    var selectionMode = false
    val selectedPaths = LinkedHashSet<String>()

    var lastDisplayedKey: Triple<Boolean, Long, String>? = null
    var pendingScrollRestoreKey: Triple<Boolean, Long, String>? = null
    var lastObservedPasteRunId: Long = 0L

    fun initIfNeeded(
        initialIsRemote: Boolean,
        initialConnectionId: Long,
        initialRootPath: String,
        initialPickerMode: Boolean,
        initialTargetPath: String? = null,
        initialPinnedId: Long = -1L
    ) {
        if (initialized) return
        initialized = true
        isRemote = initialIsRemote
        connectionId = initialConnectionId
        rootPath = initialRootPath
        pickerMode = initialPickerMode
        launchPinnedId = initialPinnedId
        val normRoot = initialRootPath.replace('\\', '/').trimEnd('/')
        val explicit = initialTargetPath?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null) {
            val normExplicit = explicit.replace('\\', '/').trimEnd('/')
            if (normRoot.isEmpty() || normExplicit == normRoot || normExplicit.startsWith("$normRoot/")) {
                currentPath = explicit
                if (initialPinnedId > 0L) {
                    pinnedEntryPath = normExplicit.ifEmpty { "/" }
                }
                return
            }
        }
        // Entry from Home "本机存储" or "远程存储" list always lands on the storage root;
        // BrowsingSessionState restoration is reserved for in-browser storage source switching.
        currentPath = initialRootPath
    }

    fun isAtPinnedEntry(): Boolean {
        val entry = pinnedEntryPath ?: return false
        val normCurrent = currentPath.replace('\\', '/').trimEnd('/').ifEmpty { "/" }
        return normCurrent == entry
    }

    fun shouldNavigateUpOnBack(): Boolean {
        if (isAtPinnedEntry()) return false
        val normCurrent = currentPath.replace('\\', '/').trimEnd('/')
        val normRoot = rootPath.replace('\\', '/').trimEnd('/')
        return normCurrent.isNotEmpty() && normCurrent != normRoot && currentPath != rootPath
    }

    fun clearPinnedEntryIfOutside(newPath: String) {
        val entry = pinnedEntryPath ?: return
        val normNew = newPath.replace('\\', '/').trimEnd('/').ifEmpty { "/" }
        val inside = normNew == entry ||
            (entry == "/" && normNew.startsWith("/")) ||
            normNew.startsWith("$entry/")
        if (!inside) {
            pinnedEntryPath = null
        }
    }

    /**
     * Pinned shortcut sessions (and folder picker sessions) must not overwrite [BrowsingSessionState],
     * otherwise tapping "本机存储" or the remote connection card on Home later would land inside the
     * pinned subfolder instead of the storage root / last normal browsing path.
     */
    fun shouldPersistBrowsingSession(): Boolean = !pickerMode && pinnedEntryPath == null

    /**
     * Identifies the independent sort-preference scope for the current file-list entry:
     * - While inside a Home pinned shortcut ([pinnedEntryPath] != null): isolated per pinned folder.
     * - Normal local storage entry: `"local"`.
     * - Normal remote connection entry: `"remote_<connectionId>"`.
     */
    fun sortScopeKey(): String = FolderSortPrefs.scopeKey(
        isRemote = isRemote,
        connectionId = connectionId,
        pinnedEntryPath = pinnedEntryPath
    )
}

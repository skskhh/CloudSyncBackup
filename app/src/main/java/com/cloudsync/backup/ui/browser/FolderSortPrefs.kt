package com.cloudsync.backup.ui.browser

import android.content.Context
import android.content.SharedPreferences
import com.cloudsync.backup.data.db.PinnedFolderEntity

/**
 * Persistently stores sort mode and direction isolated per browsing entry point:
 * - Local storage entry (`"local"`): shared across all folders browsed from "本机存储".
 * - Each remote connection (`"remote_<id>"`): isolated per remote source, shared across its folders.
 * - Each pinned Home folder (`"pinned_<base>_<normPath>"`): isolated per pinned shortcut, shared
 *   across that shortcut and its subfolders without affecting the normal local/remote entries.
 */
object FolderSortPrefs {
    private const val PREF_NAME = "folder_sort_prefs"

    private fun getPrefs(context: Context): SharedPreferences {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    }

    fun scopeKey(isRemote: Boolean, connectionId: Long, pinnedEntryPath: String? = null): String {
        val base = if (isRemote) "remote_$connectionId" else "local"
        val pinned = pinnedEntryPath?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { PinnedFolderEntity.normalizePath(it) }
        return if (pinned != null) "pinned_${base}_$pinned" else base
    }

    fun save(context: Context, scopeKey: String, mode: SortMode, asc: Boolean) {
        getPrefs(context).edit()
            .putString("scope_${scopeKey}_mode", mode.name)
            .putBoolean("scope_${scopeKey}_asc", asc)
            .apply()
    }

    fun restore(context: Context, scopeKey: String): Pair<SortMode, Boolean> {
        val prefs = getPrefs(context)
        val modeName = prefs.getString("scope_${scopeKey}_mode", null)
        val mode = modeName?.let { runCatching { SortMode.valueOf(it) }.getOrNull() } ?: SortMode.NAME
        val asc = prefs.getBoolean("scope_${scopeKey}_asc", true)
        return mode to asc
    }

    fun clearScope(context: Context, scopeKey: String) {
        getPrefs(context).edit()
            .remove("scope_${scopeKey}_mode")
            .remove("scope_${scopeKey}_asc")
            .apply()
    }

    fun clearRemote(context: Context, connectionId: Long) {
        val prefs = getPrefs(context)
        val directPrefix = "scope_remote_${connectionId}_"
        val pinnedPrefix = "scope_pinned_remote_${connectionId}_"
        val editor = prefs.edit()
        var changed = false
        for (key in prefs.all.keys) {
            if (key.startsWith(directPrefix) || key.startsWith(pinnedPrefix)) {
                editor.remove(key)
                changed = true
            }
        }
        if (changed) editor.apply()
    }
}

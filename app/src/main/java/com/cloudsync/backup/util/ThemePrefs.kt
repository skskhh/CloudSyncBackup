package com.cloudsync.backup.util

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

/**
 * Persists the user's manual dark/light theme choice and applies it.
 * Defaults to following the system setting until the user explicitly picks one
 * via the toggle button in the top header.
 */
object ThemePrefs {
    private const val PREFS_NAME = "theme_prefs"
    private const val KEY_DARK_MODE = "dark_mode" // "system" | "dark" | "light"

    fun applyPersisted(context: Context) {
        when (getMode(context)) {
            "dark" -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
            "light" -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
            else -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        }
    }

    fun isDarkActive(context: Context): Boolean {
        val nightModeFlags = context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK
        return nightModeFlags == android.content.res.Configuration.UI_MODE_NIGHT_YES
    }

    fun toggle(context: Context) {
        val next = if (isDarkActive(context)) "light" else "dark"
        setMode(context, next)
        applyPersisted(context)
    }

    private fun getMode(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_DARK_MODE, "system") ?: "system"
    }

    private fun setMode(context: Context, mode: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_DARK_MODE, mode).apply()
    }
}

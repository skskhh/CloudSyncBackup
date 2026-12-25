package com.cloudsync.backup.util

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.util.concurrent.Executors

/**
 * Extracts the real launcher icon embedded inside a local `.apk` file, for display in the file
 * browser list. Only meaningful for local storage — a remote `.apk` has no bytes on this device
 * to parse, so callers should keep showing the generic Android-bugdroid icon for those instead
 * of calling this at all.
 *
 * Decoding a package archive touches disk and inflates resources, so it always runs off the
 * main thread. Results are cached (keyed by path + last-modified, so a rebuilt/reinstalled APK
 * at the same path doesn't serve a stale icon) and delivered back via [loadAsync]'s callback.
 */
object ApkIconLoader {

    private val executor = Executors.newFixedThreadPool(2)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cache = LruCache<String, Drawable>(64)

    /**
     * Looks up (or decodes) the icon for the APK at [path].
     *
     * [currentPath] should return whatever path the target view is bound to *at the moment the
     * decode finishes* (e.g. a tag on the ImageView) — since this is a RecyclerView row, it may
     * have been recycled for a different file by the time a background decode completes.
     * [onReady] is only invoked on the main thread if [currentPath] still matches [path] then.
     */
    fun loadAsync(
        context: Context,
        path: String,
        lastModified: Long,
        currentPath: () -> String?,
        onReady: (Drawable) -> Unit
    ) {
        val key = "$path:$lastModified"
        val appContext = context.applicationContext
        cache.get(key)?.let { cached ->
            onReady(cached.constantState?.newDrawable(appContext.resources)?.mutate() ?: cached.mutate())
            return
        }

        executor.execute {
            val icon = runCatching {
                val pm = appContext.packageManager
                val info = pm.getPackageArchiveInfo(path, PackageManager.GET_ACTIVITIES)
                val appInfo = info?.applicationInfo ?: return@runCatching null
                // getPackageArchiveInfo doesn't set these, but they're required for
                // ApplicationInfo.loadIcon() to actually find the resource inside the archive.
                appInfo.sourceDir = path
                appInfo.publicSourceDir = path
                appInfo.loadIcon(pm)
            }.getOrNull() ?: return@execute

            cache.put(key, icon)
            mainHandler.post {
                if (currentPath() == path) {
                    onReady(icon.constantState?.newDrawable(appContext.resources)?.mutate() ?: icon.mutate())
                }
            }
        }
    }
}

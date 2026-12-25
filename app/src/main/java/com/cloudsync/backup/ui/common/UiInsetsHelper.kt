package com.cloudsync.backup.ui.common

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.cloudsync.backup.util.ThemePrefs

/**
 * Applies modern Edge-to-Edge system bar transparency, automatic status/nav bar icon contrast,
 * safe WindowInsets padding, and transparent dialog window backgrounds (preventing white corners
 * from bleeding outside custom rounded dialog cards in dark mode).
 */
object UiInsetsHelper {

    fun enableEdgeToEdge(
        activity: AppCompatActivity,
        topInsetTarget: View? = null,
        bottomInsetTarget: View? = null,
        forceLightBarsOff: Boolean = false
    ) {
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        val isDark = forceLightBarsOff || ThemePrefs.isDarkActive(activity)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !isDark
        controller.isAppearanceLightNavigationBars = !isDark

        if (topInsetTarget != null) {
            val baseTop = topInsetTarget.paddingTop
            val baseLeft = topInsetTarget.paddingLeft
            val baseRight = topInsetTarget.paddingRight
            val baseBottom = topInsetTarget.paddingBottom
            val baseHeight = topInsetTarget.layoutParams?.height ?: ViewGroup.LayoutParams.WRAP_CONTENT
            ViewCompat.setOnApplyWindowInsetsListener(topInsetTarget) { v, insets ->
                val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                v.setPadding(baseLeft, baseTop + sys.top, baseRight, baseBottom)
                if (baseHeight > 0) {
                    val lp = v.layoutParams
                    if (lp != null && lp.height != baseHeight + sys.top) {
                        lp.height = baseHeight + sys.top
                        v.layoutParams = lp
                    }
                }
                insets
            }
        }

        if (bottomInsetTarget != null) {
            val baseTop = bottomInsetTarget.paddingTop
            val baseLeft = bottomInsetTarget.paddingLeft
            val baseRight = bottomInsetTarget.paddingRight
            val baseBottom = bottomInsetTarget.paddingBottom
            val lpMarginBottom = (bottomInsetTarget.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0
            val useMargin = bottomInsetTarget is com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton ||
                bottomInsetTarget is com.google.android.material.floatingactionbutton.FloatingActionButton
            ViewCompat.setOnApplyWindowInsetsListener(bottomInsetTarget) { v, insets ->
                val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
                if (useMargin) {
                    val mlp = v.layoutParams as? ViewGroup.MarginLayoutParams
                    if (mlp != null) {
                        mlp.bottomMargin = lpMarginBottom + sys.bottom
                        v.layoutParams = mlp
                    }
                } else {
                    v.setPadding(baseLeft, baseTop, baseRight, baseBottom + sys.bottom)
                }
                insets
            }
        }
    }

    /** Eliminates default rectangular dialog window corners behind custom rounded card views. */
    fun makeDialogWindowTransparent(dialog: Dialog) {
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    }
}

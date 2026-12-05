package com.ytloader.app.ui

import android.app.Activity
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.ytloader.app.Prefs

/**
 * Purple Glass 2.0 motion, edge-to-edge inset, and adaptive window metrics helpers (§8.2, §8.5, §8.6, U-21).
 */
internal object Motion {
    val EASE: Interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)

    fun reduced(ctx: Context): Boolean {
        val pref = runCatching { Prefs.reduceMotion }.getOrDefault(false)
        if (pref) return true
        val scale = runCatching {
            Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }.getOrDefault(1f)
        return scale == 0f
    }

    fun duration(ctx: Context, ms: Long): Long = if (reduced(ctx)) 0L else ms
}

internal object WindowBounds {
    fun widthDp(activity: Activity): Int {
        val density = activity.resources.displayMetrics.density.coerceAtLeast(1f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = activity.getSystemService(WindowManager::class.java)
            val bounds = runCatching { wm?.currentWindowMetrics?.bounds }.getOrNull()
            if (bounds != null && bounds.width() > 0) {
                return (bounds.width() / density).toInt()
            }
        }
        return activity.resources.configuration.screenWidthDp
    }

    fun heightDp(activity: Activity): Int {
        val density = activity.resources.displayMetrics.density.coerceAtLeast(1f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = activity.getSystemService(WindowManager::class.java)
            val bounds = runCatching { wm?.currentWindowMetrics?.bounds }.getOrNull()
            if (bounds != null && bounds.height() > 0) {
                return (bounds.height() / density).toInt()
            }
        }
        return activity.resources.configuration.screenHeightDp
    }
}

internal object EdgeToEdgeHelper {
    fun enable(activity: ComponentActivity) {
        runCatching { activity.enableEdgeToEdge() }
    }

    fun applyPaddingInsets(
        view: View,
        top: Boolean = false,
        bottom: Boolean = false,
        horizontal: Boolean = false,
        includeIme: Boolean = false,
        onInsets: ((WindowInsetsCompat, Insets) -> Unit)? = null,
    ) {
        val initL = view.paddingLeft
        val initT = view.paddingTop
        val initR = view.paddingRight
        val initB = view.paddingBottom
        val mask = WindowInsetsCompat.Type.systemBars() or
            WindowInsetsCompat.Type.displayCutout() or
            if (includeIme) WindowInsetsCompat.Type.ime() else 0
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(mask)
            v.setPadding(
                initL + if (horizontal) bars.left else 0,
                initT + if (top) bars.top else 0,
                initR + if (horizontal) bars.right else 0,
                initB + if (bottom) bars.bottom else 0,
            )
            onInsets?.invoke(insets, bars)
            insets
        }
        ViewCompat.requestApplyInsets(view)
    }

    fun applyBottomMargin(view: View, extraBottomPx: Int = 0) {
        val lp = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val initB = lp.bottomMargin
        val initL = lp.leftMargin
        val initR = lp.rightMargin
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            (v.layoutParams as? ViewGroup.MarginLayoutParams)?.let { mlp ->
                mlp.bottomMargin = initB + bars.bottom + extraBottomPx
                mlp.leftMargin = initL + bars.left
                mlp.rightMargin = initR + bars.right
                v.layoutParams = mlp
            }
            insets
        }
        ViewCompat.requestApplyInsets(view)
    }
}

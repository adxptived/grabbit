package com.ytloader.app.ui

import android.content.Context
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.content.ContextCompat
import com.google.android.material.R as M
import com.google.android.material.snackbar.Snackbar
import com.ytloader.app.R

/**
 * Единый координатор Snackbar: единый внешний вид Purple Glass и корректная
 * привязка, не перекрывающая CTA и клавиатуру (§8.3).
 */
internal object SnackbarHost {

    fun make(
        ctx: Context,
        container: View,
        text: CharSequence,
        length: Int = Snackbar.LENGTH_SHORT,
        anchor: View? = null,
        imeVisible: Boolean = false,
        bottomInsetPx: Int = 0,
    ): Snackbar {
        val sb = Snackbar.make(container, text, length)
            .setAnimationMode(Snackbar.ANIMATION_MODE_FADE)
            .setTextColor(ContextCompat.getColor(ctx, R.color.toast_text))
            .setActionTextColor(ContextCompat.getColor(ctx, R.color.toast_action))
        val anchorReady = anchor != null && anchor.isAttachedToWindow && anchor.visibility == View.VISIBLE
        if (!imeVisible && anchorReady) {
            sb.setAnchorView(anchor)
        }
        val d = ctx.resources.displayMetrics.density
        val side = (16 * d).toInt()
        val v = sb.view
        v.background = ContextCompat.getDrawable(ctx, R.drawable.bg_toast_pill)
        v.backgroundTintList = null
        v.elevation = 0f
        (v.layoutParams as? CoordinatorLayout.LayoutParams)?.let { lp ->
            lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
            lp.gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
            lp.marginStart = side
            lp.marginEnd = side
            lp.bottomMargin = when {
                !imeVisible && anchorReady -> (10 * d).toInt()
                !imeVisible -> (12 * d).toInt() + bottomInsetPx
                else -> (8 * d).toInt()
            }
            v.layoutParams = lp
        }
        v.findViewById<TextView>(M.id.snackbar_text)?.apply {
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            maxLines = 4
        }
        return sb
    }
}

package com.ytloader.app.ui

import android.text.TextPaint
import android.util.TypedValue
import android.widget.TextView

/**
 * Доступность 200% шрифта (U-14, §8.6): подписи больше НЕ сжимаются до 8sp — вместо этого
 * разрешаем перенос строк, сохраняя читаемый базовый кегль при крупном системном шрифте.
 */
internal fun fitTextRow(views: List<TextView>, maxSp: Float, @Suppress("UNUSED_PARAMETER") minSp: Float = maxSp) {
    if (views.isEmpty()) return
    val targetSp = computeReadableFloorSp(maxSp, views[0].resources.configuration.fontScale)
    views.forEach { tv ->
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, targetSp)
        if (tv.resources.configuration.fontScale > 1.15f) {
            tv.isSingleLine = false
            tv.maxLines = 2
        }
    }
}

/**
 * Значение в плитке: не мельчим ниже читаемого порога (при увеличенном шрифте допускаем перенос на 2 строки).
 */
internal fun TextView.fitToWidth(maxSp: Float, minSp: Float) {
    val fontScale = resources.configuration.fontScale
    val floorSp = computeReadableFloorSp(maxSp, fontScale, minSp)
    if (fontScale > 1.15f || width == 0) {
        if (fontScale > 1.15f) {
            isSingleLine = false
            maxLines = 2
        }
        setTextSize(TypedValue.COMPLEX_UNIT_SP, floorSp)
        return
    }
    val dm = resources.displayMetrics
    val maxPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, maxSp, dm)
    val minPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, floorSp, dm)
    val step = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 0.5f, dm).coerceAtLeast(1f)
    val avail = width - totalPaddingLeft - totalPaddingRight
    val p = TextPaint(paint)
    var size = maxPx
    while (size > minPx) {
        p.textSize = size
        if (p.measureText(text.toString()) <= avail) break
        size -= step
    }
    size = size.coerceAtLeast(minPx)
    if (kotlin.math.abs(textSize - size) > 0.5f) setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
}

internal fun computeReadableFloorSp(
    baseSp: Float,
    fontScale: Float,
    requestedMinSp: Float = baseSp,
): Float = if (fontScale > 1.05f) baseSp else requestedMinSp.coerceAtLeast(11f)

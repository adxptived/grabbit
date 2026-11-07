package com.ytloader.app.ui

import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Подписи в одном ряду («Обложка / Фрагмент / Браузер», «Лучшее / Экономно / Звук», «Видео / Только звук»)
 * всегда целиком и одного кегля. Пока самая длинная помещается при [maxSp] — все при [maxSp];
 * не помещается (узкий экран, крупный шрифт в системе) — весь ряд чуть мельче, но не меньше [minSp].
 * Пересчёт — после каждой раскладки ряда: поворот, смена шрифта, скрытая кнопка.
 */
internal fun fitTextRow(views: List<TextView>, maxSp: Float, minSp: Float = 8f) {
    if (views.isEmpty()) return
    val res = views[0].resources
    fun px(sp: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, res.displayMetrics)
    val maxPx = px(maxSp)
    val minPx = px(minSp)
    val step = px(0.5f).coerceAtLeast(1f)
    val paint = TextPaint()
    var pending = false

    fun fits(size: Float, shown: List<TextView>) = shown.all { tv ->
        paint.set(tv.paint)
        paint.textSize = size
        paint.measureText(tv.text.toString()) <= tv.availableTextWidth()
    }

    fun fit() {
        pending = false
        val shown = views.filter { it.visibility == View.VISIBLE && it.width > 0 }
        if (shown.isEmpty()) return
        var size = maxPx
        while (size > minPx && !fits(size, shown)) size -= step
        size = size.coerceAtLeast(minPx)
        shown.forEach { if (kotlin.math.abs(it.textSize - size) > 0.5f) it.setTextSize(TypedValue.COMPLEX_UNIT_PX, size) }
    }

    val listener = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
        if (!pending) { pending = true; v.post { fit() } }
    }
    views.mapNotNull { it.parent as? View }.distinct().forEach { it.addOnLayoutChangeListener(listener) }
}

/**
 * Сколько места у подписи. Подпись «по содержимому» рядом с иконкой (как «Только звук») занимает
 * ровно свой текст — считаем всё свободное место строки, иначе ряд никогда не вернётся к крупному кеглю.
 */
private fun TextView.availableTextWidth(): Int {
    val p = parent as? LinearLayout
    if (layoutParams?.width == ViewGroup.LayoutParams.WRAP_CONTENT && p != null && p.orientation == LinearLayout.HORIZONTAL) {
        var used = p.paddingLeft + p.paddingRight
        for (i in 0 until p.childCount) {
            val c = p.getChildAt(i)
            if (c.visibility == View.GONE) continue
            (c.layoutParams as? ViewGroup.MarginLayoutParams)?.let { used += it.leftMargin + it.rightMargin }
            if (c !== this) used += c.width
        }
        // по 8 dp воздуха с боков: подпись по центру не должна упираться в край кнопки
        val air = (16 * resources.displayMetrics.density).toInt()
        return p.width - used - air - totalPaddingLeft - totalPaddingRight
    }
    return width - totalPaddingLeft - totalPaddingRight
}

/**
 * Значение в плитке («75.0 МБ из 180.0 МБ») — целиком: крупно, пока помещается, иначе мельче,
 * но не меньше [minSp]. Вызывать после смены текста.
 */
internal fun TextView.fitToWidth(maxSp: Float, minSp: Float) {
    if (width == 0) {
        addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                if (v.width == 0) return
                v.removeOnLayoutChangeListener(this)
                v.post { fitToWidth(maxSp, minSp) }
            }
        })
        return
    }
    val dm = resources.displayMetrics
    val maxPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, maxSp, dm)
    val minPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, minSp, dm)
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

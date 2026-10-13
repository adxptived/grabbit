package com.ytloader.app.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.View
import com.google.android.material.R as M
import com.google.android.material.color.MaterialColors
import com.ytloader.app.DownloadTask
import com.ytloader.app.Stage
import com.ytloader.app.Status

/**
 * Пошаговый прогресс: сегменты «Старт → Видео → Звук → Обработка → Готово».
 * Готовые сегменты залиты, текущий заполняется по проценту (или пульсирует),
 * под сегментами — подписи этапов.
 */
class StepProgressView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null,
) : View(ctx, attrs) {

    enum class Mode { IDLE, RUNNING, PAUSED, ERROR, DONE }

    private var labels: List<String> = emptyList()
    private var current = -1
    private var fraction = 0f          // 0..1, <0 — неизвестно (пульсация)
    private var mode = Mode.IDLE

    private val dp = resources.displayMetrics.density
    private val barH = 6 * dp
    private val gap = 4 * dp
    private val radius = 3 * dp

    private val cActive = MaterialColors.getColor(this, M.attr.colorPrimary)
    private val cError = MaterialColors.getColor(this, M.attr.colorError)
    private val cPaused = MaterialColors.getColor(this, M.attr.colorOnSurfaceVariant)
    private val cTrack = MaterialColors.getColor(this, M.attr.colorSurfaceVariant)
    private val cText = MaterialColors.getColor(this, M.attr.colorOnSurfaceVariant)
    private val cTextNow = MaterialColors.getColor(this, M.attr.colorOnSurface)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10.5f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()
    private var pulse = 1f
    private var animator: ValueAnimator? = null

    var showLabels = true
        set(v) { field = v; requestLayout() }

    fun set(labels: List<String>, current: Int, fraction: Float, mode: Mode) {
        val changed = labels != this.labels
        this.labels = labels
        this.current = current
        this.fraction = fraction
        this.mode = mode
        if (changed) requestLayout()
        val needPulse = mode == Mode.RUNNING && fraction < 0f
        if (needPulse) startPulse() else stopPulse()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val textH = if (showLabels) (text.fontMetrics.let { it.descent - it.ascent } + 4 * dp) else 0f
        val h = (barH + textH + paddingTop + paddingBottom).toInt()
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), resolveSize(h, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val n = labels.size.coerceAtLeast(1)
        val left = paddingLeft.toFloat()
        val w = width - paddingLeft - paddingRight
        val seg = (w - gap * (n - 1)) / n
        val top = paddingTop.toFloat()
        val color = when (mode) {
            Mode.ERROR -> cError
            Mode.PAUSED -> cPaused
            else -> cActive
        }

        for (i in 0 until n) {
            val x = left + i * (seg + gap)
            // дорожка
            fill.color = cTrack
            fill.alpha = 255
            rect.set(x, top, x + seg, top + barH)
            canvas.drawRoundRect(rect, radius, radius, fill)

            // заливка
            val part = when {
                mode == Mode.DONE -> 1f
                i < current -> 1f
                i == current -> when {
                    mode == Mode.ERROR -> 1f
                    fraction < 0f -> 1f
                    else -> fraction.coerceIn(0.04f, 1f)
                }
                else -> 0f
            }
            if (part > 0f) {
                fill.color = if (i < current || mode == Mode.DONE) cActive else color
                fill.alpha = if (i == current && mode == Mode.RUNNING && fraction < 0f) (90 + 165 * pulse).toInt() else 255
                rect.set(x, top, x + seg * part, top + barH)
                canvas.drawRoundRect(rect, radius, radius, fill)
            }

            // подпись
            if (showLabels) {
                val now = i == current && mode != Mode.DONE
                text.color = when {
                    now && mode == Mode.ERROR -> cError
                    now -> cTextNow
                    i < current || mode == Mode.DONE -> cActive
                    else -> cText
                }
                text.typeface = if (now) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                val label = TextUtils.ellipsize(labels.getOrElse(i) { "" }, text, seg, TextUtils.TruncateAt.END).toString()
                canvas.drawText(label, x + seg / 2, top + barH + 4 * dp - text.fontMetrics.ascent, text)
            }
        }
    }

    private fun startPulse() {
        if (animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0.25f, 1f).apply {
            duration = 800
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { pulse = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private fun stopPulse() {
        animator?.cancel()
        animator = null
        pulse = 1f
    }

    override fun onDetachedFromWindow() {
        stopPulse()
        super.onDetachedFromWindow()
    }
}

/** Этапы загрузки для пошагового прогресса. */
object TaskSteps {

    private fun keys(t: DownloadTask): List<Pair<Stage, String>> = buildList {
        add(Stage.CONNECTING to "Старт")
        when {
            t.audioOnly -> add(Stage.AUDIO to "Звук")
            t.section != null -> add(Stage.VIDEO to "Фрагмент")
            t.parts > 1 -> { add(Stage.VIDEO to "Видео"); add(Stage.AUDIO to "Звук") }
            else -> add(Stage.VIDEO to "Загрузка")
        }
        add(Stage.POSTPROCESS to "Обработка")
        add(Stage.SAVING to "Готово")
    }

    fun apply(v: StepProgressView, t: DownloadTask) {
        val steps = keys(t)
        val key = when (t.stage) {
            Stage.MERGING -> Stage.POSTPROCESS
            Stage.AUDIO -> if (!t.audioOnly && t.parts <= 1) Stage.VIDEO else Stage.AUDIO
            else -> t.stage
        }
        val idx = when {
            t.status == Status.DONE || t.stage == Stage.FINISHED -> steps.size
            t.stage == Stage.WAITING -> -1
            else -> steps.indexOfFirst { it.first == key }.coerceAtLeast(0)
        }
        val downloading = key == Stage.VIDEO || key == Stage.AUDIO
        val fraction = if (downloading && t.partProgress > 0f) t.partProgress / 100f else -1f
        val mode = when (t.status) {
            Status.DONE -> StepProgressView.Mode.DONE
            Status.RUNNING -> StepProgressView.Mode.RUNNING
            Status.PAUSED -> StepProgressView.Mode.PAUSED
            Status.ERROR, Status.CANCELED -> StepProgressView.Mode.ERROR
            Status.QUEUED -> StepProgressView.Mode.IDLE
        }
        v.set(steps.map { it.second }, idx, if (mode == StepProgressView.Mode.PAUSED) t.partProgress / 100f else fraction, mode)
    }
}

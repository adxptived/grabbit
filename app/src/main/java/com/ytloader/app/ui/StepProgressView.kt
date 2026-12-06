package com.ytloader.app.ui

import com.ytloader.app.R

import com.ytloader.app.str

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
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
    private val barH = 7 * dp
    private val gap = 4 * dp
    private val radius = 3.5f * dp

    private val cActive = MaterialColors.getColor(this, M.attr.colorPrimary)
    private val cError = MaterialColors.getColor(this, M.attr.colorError)
    private val cPaused = MaterialColors.getColor(this, M.attr.colorOnSurfaceVariant)
    private val cTrack = ContextCompat.getColor(ctx, R.color.step_track)
    private val cText = MaterialColors.getColor(this, M.attr.colorOnSurfaceVariant)
    private val cTextNow = MaterialColors.getColor(this, M.attr.colorOnSurface)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, resources.displayMetrics)
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()
    private var pulse = 1f
    private var animator: ValueAnimator? = null

    // всё, что нужно для отрисовки, считаем заранее — в onDraw ничего не создаём
    private val ascent = text.fontMetrics.ascent
    private val labelH = text.fontMetrics.let { it.descent - it.ascent }
    private val boldText = TextPaint(text).apply { typeface = Typeface.DEFAULT_BOLD }
    private var cut: Array<String> = emptyArray()
    private var cutWidth = -1f

    /** Показанная доля текущего этапа — плавно догоняет настоящую */
    private var shown = 0f
    private var fillAnim: ValueAnimator? = null
    private var key: Any? = null

    var showLabels = true
        set(v) { field = v; requestLayout() }

    /**
     * @param key что показывается (id загрузки): у переиспользованной строки списка
     *            прогресс не «доезжает» от чужого значения, а встаёт сразу
     */
    fun set(labels: List<String>, current: Int, fraction: Float, mode: Mode, key: Any? = null) {
        val changed = labels != this.labels
        val sameStep = key == this.key && current == this.current && mode == this.mode
        this.labels = labels
        this.key = key
        this.current = current
        this.fraction = fraction
        this.mode = mode
        if (changed) { cutWidth = -1f; requestLayout() }
        // TalkBack: «Этап 2 из 5: Видео · 45%» вместо безымянного View
        val d = describe()
        if (d != contentDescription?.toString()) contentDescription = d
        val needPulse = mode == Mode.RUNNING && fraction < 0f && !Motion.reduced(context)
        if (needPulse) startPulse() else stopPulse()
        // проценты растут — заливка плавно доезжает (быстро, без пружин); с reduce motion или новой строкой — сразу
        val animateFill = fraction >= 0f && sameStep && fraction > shown
        if (animateFill && isAttachedToWindow && !Motion.reduced(context)) {
            fillAnim?.cancel()
            fillAnim = ValueAnimator.ofFloat(shown, fraction).apply {
                duration = Motion.duration(context, 180L)
                interpolator = Motion.EASE
                addUpdateListener { shown = it.animatedValue as Float; invalidate() }
                start()
            }
        } else {
            fillAnim?.cancel()
            shown = fraction
        }
        invalidate()
    }

    private fun describe(): String {
        if (labels.isEmpty() || current < 0) return ""
        val step = labels.getOrNull(current.coerceAtMost(labels.size - 1)).orEmpty()
        val pct = if (fraction >= 0f && mode != Mode.DONE) " · ${(fraction * 100).toInt()}%" else ""
        return when (mode) {
            Mode.DONE -> labels.last()
            Mode.ERROR -> str(R.string.step_a11y_error, step)
            Mode.PAUSED -> str(R.string.step_a11y_paused, step) + pct
            else -> str(R.string.step_a11y_step, current + 1, labels.size, step) + pct
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.ProgressBar"
        if (fraction >= 0f && mode != Mode.DONE) {
            @Suppress("DEPRECATION")
            info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
                AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT, 0f, 100f, (fraction * 100f).coerceIn(0f, 100f))
        }
    }

    private fun labelsFor(seg: Float): Array<String> {
        if (seg != cutWidth) {
            cutWidth = seg
            cut = Array(labels.size) { i ->
                TextUtils.ellipsize(labels[i], boldText, seg, TextUtils.TruncateAt.END).toString()
            }
        }
        return cut
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val textH = if (showLabels) (labelH + 4 * dp) else 0f
        val h = (barH + textH + paddingTop + paddingBottom).toInt()
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), resolveSize(h, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val n = labels.size.coerceAtLeast(1)
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val left = paddingLeft.toFloat()
        val rightEdge = (width - paddingRight).toFloat()
        val w = (width - paddingLeft - paddingRight).toFloat()
        val seg = ((w - gap * (n - 1)) / n).coerceAtLeast(0f)
        val top = paddingTop.toFloat()
        val names = if (showLabels) labelsFor(seg) else cut
        val activeColor = when (mode) {
            Mode.ERROR -> cError
            Mode.PAUSED -> cPaused
            else -> cActive
        }

        for (i in 0 until n) {
            val x = if (rtl) rightEdge - seg - i * (seg + gap) else left + i * (seg + gap)
            fill.color = cTrack
            fill.alpha = 255
            rect.set(x, top, x + seg, top + barH)
            canvas.drawRoundRect(rect, radius, radius, fill)

            val part = segmentFraction(i)
            if (part > 0f) {
                fill.color = if (i < current || mode == Mode.DONE) cActive else activeColor
                fill.alpha = if (i == current && mode == Mode.RUNNING && fraction < 0f) (90 + 165 * pulse).toInt() else 255
                val fillLeft = if (rtl) x + seg * (1f - part) else x
                val fillRight = if (rtl) x + seg else x + seg * part
                rect.set(fillLeft, top, fillRight, top + barH)
                canvas.drawRoundRect(rect, radius, radius, fill)
            }

            if (showLabels) {
                drawStepLabel(canvas, names.getOrElse(i) { "" }, i, x, seg, top)
            }
        }
    }

    private fun segmentFraction(index: Int): Float = when {
        mode == Mode.DONE -> 1f
        index < current -> 1f
        index == current -> when {
            mode == Mode.ERROR -> 1f
            fraction < 0f -> 1f
            else -> shown.coerceIn(0.04f, 1f)
        }
        else -> 0f
    }

    private fun drawStepLabel(canvas: Canvas, label: String, index: Int, x: Float, seg: Float, top: Float) {
        val now = index == current && mode != Mode.DONE
        val p = if (now) boldText else text
        p.color = when {
            now && mode == Mode.ERROR -> cError
            now -> cTextNow
            index < current || mode == Mode.DONE -> cActive
            else -> cText
        }
        canvas.drawText(label, x + seg / 2, top + barH + 4 * dp - ascent, p)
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
        fillAnim?.cancel()
        shown = fraction
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (mode == Mode.RUNNING && fraction < 0f) startPulse()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        // скрытая строка не должна перерисовываться 60 раз в секунду
        if (visibility != VISIBLE) stopPulse()
        else if (isAttachedToWindow && mode == Mode.RUNNING && fraction < 0f) startPulse()
    }
}

/** Этапы загрузки для пошагового прогресса. */
object TaskSteps {

    private fun keys(t: DownloadTask): List<Pair<Stage, String>> = buildList {
        add(Stage.CONNECTING to str(R.string.adapter_start))
        // 5.15: файл, субтитры и обработка файла с телефона — свои короткие этапы
        val short = when {
            t.isFileJob -> Stage.VIDEO to str(R.string.settings_zagruzka)
            t.isSubsJob -> Stage.VIDEO to str(R.string.subs_tile)
            t.isLocalJob -> Stage.POSTPROCESS to str(R.string.adapter_obrabotka)
            else -> null
        }
        if (short != null) {
            add(short)
            add(Stage.SAVING to str(R.string.adapter_gotovo))
            return@buildList
        }
        when {
            t.audioOnly -> add(Stage.AUDIO to str(R.string.adapter_zvuk_2))
            t.section != null -> add(Stage.VIDEO to str(R.string.step_fragment))
            t.parts > 1 -> { add(Stage.VIDEO to str(R.string.home_video)); add(Stage.AUDIO to str(R.string.adapter_zvuk_2)) }
            else -> add(Stage.VIDEO to str(R.string.settings_zagruzka))
        }
        add(Stage.POSTPROCESS to str(R.string.adapter_obrabotka))
        add(Stage.SAVING to str(R.string.adapter_gotovo))
    }

    fun apply(v: StepProgressView, t: DownloadTask) {
        applyKeyed(v, t)
    }

    private fun applyKeyed(v: StepProgressView, t: DownloadTask) {
        val steps = keys(t)
        val key = when {
            // субтитры: перевод в SRT/текст — часть этапа «Субтитры»
            t.isSubsJob && t.stage == Stage.POSTPROCESS -> Stage.VIDEO
            t.stage == Stage.MERGING -> Stage.POSTPROCESS
            t.stage == Stage.AUDIO -> if (!t.audioOnly && t.parts <= 1) Stage.VIDEO else Stage.AUDIO
            else -> t.stage
        }
        val idx = when {
            t.status == Status.DONE || t.stage == Stage.FINISHED -> steps.size
            t.stage == Stage.WAITING -> -1
            else -> steps.indexOfFirst { it.first == key }.coerceAtLeast(0)
        }
        // у обработки файла с телефона прогресс ffmpeg — тоже доля этапа
        val downloading = key == Stage.VIDEO || key == Stage.AUDIO || (t.isLocalJob && key == Stage.POSTPROCESS)
        val fraction = if (key == Stage.SAVING ||
            (downloading && t.partProgress > 0f && !(t.isFileJob && t.total <= 0))) t.partProgress / 100f else -1f
        val mode = when (t.status) {
            Status.DONE -> StepProgressView.Mode.DONE
            Status.RUNNING -> StepProgressView.Mode.RUNNING
            Status.PAUSED -> StepProgressView.Mode.PAUSED
            Status.ERROR, Status.CANCELED -> StepProgressView.Mode.ERROR
            Status.QUEUED -> StepProgressView.Mode.IDLE
        }
        v.set(steps.map { it.second }, idx, if (mode == StepProgressView.Mode.PAUSED) t.partProgress / 100f else fraction, mode, t.id)
    }
}

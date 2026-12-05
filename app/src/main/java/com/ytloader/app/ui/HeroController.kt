package com.ytloader.app.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.LayoutTransition
import android.animation.ValueAnimator
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.PathInterpolator
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * «Стартовый экран» главной вкладки.
 *
 * Пока ничего не открыто, блок «логотип + заголовок + поле + кнопка + сайты» стоит
 * по центру свободной области. Когда появляется видео или результаты поиска,
 * заголовок и сайты плавно схлопываются, а блок уезжает наверх; при очистке поля —
 * обратная анимация. Положение по центру пересчитывается само (клавиатура,
 * поворот, плашка «Найдена ссылка»), без рывков.
 *
 * @param spacer пустой отступ над блоком: его высота и задаёт смещение к центру
 * @param collapsible части блока, которые видны только по центру (заголовок, сайты)
 * @param anchor элемент блока, который должен оставаться на месте при появлении
 *               соседей (поле ввода)
 * @param blockEnd нижние элементы блока: учитывается самый нижний видимый
 * @param bottomReserve сколько снизу закрыто плавающими элементами (нижнее меню)
 */
class HeroController(
    private val scroll: View,
    private val content: ViewGroup,
    private val spacer: View,
    private val collapsible: List<View>,
    private val anchor: View,
    private val blockEnd: List<View>,
    private val bottomReserve: () -> Int,
) {
    /** 1 — по центру, 0 — наверху */
    private var progress = 1f
    private var target = 0
    private var centered = true
    private var anim: ValueAnimator? = null
    private var initialized = false
    private var prevAnchorOffset = -1
    private val fullHeights = IntArray(collapsible.size)
    /** Части, которым сейчас нечего показать (например, «Недавние» пусты) */
    private val hidden = HashSet<View>()
    private val density = scroll.resources.displayMetrics.density

    /** Мягкий старт и долгий плавный «доезд» — как у системных переходов */
    private val easing = PathInterpolator(0.2f, 0f, 0f, 1f)

    private val preDraw = ViewTreeObserver.OnPreDrawListener { onPreDraw() }

    init {
        scroll.viewTreeObserver.addOnPreDrawListener(preDraw)
        updateTransitions()
    }

    val isCentered get() = centered

    /**
     * Скрыть или показать одну из частей стартового блока. Показанная часть плавно
     * проявляется, а блок мягко доезжает до нового центра.
     */
    fun setHidden(v: View, value: Boolean) {
        if (value == (v in hidden)) return
        if (value) hidden += v else hidden -= v
        measureFull()
        apply()
        if (!value && centered && anim == null) {
            val dur = Motion.duration(scroll.context, 320L)
            if (dur == 0L) {
                v.alpha = 1f
            } else {
                v.alpha = 0f
                v.animate().alpha(1f).setStartDelay(80).setDuration(dur).setInterpolator(easing).start()
            }
        }
    }

    /** Перейти в центр или наверх. */
    fun setCentered(value: Boolean, animate: Boolean = true) {
        if (value == centered && initialized) return
        centered = value
        val dur = Motion.duration(scroll.context, if (value) 520L else 480L)
        val noAnim = !initialized || !animate || dur == 0L
        if (noAnim || scroll.height == 0) {
            anim?.cancel()
            progress = if (value) 1f else 0f
            if (value && scroll.height > 0) target = computeTarget()
            apply()
            updateTransitions()
            return
        }
        if (!value) scroll.scrollTo(0, 0)
        measureFull()
        animateTo(
            toProgress = if (value) 1f else 0f,
            toTarget = if (value) computeTarget() else target,
            duration = dur,
        )
    }

    fun release() {
        anim?.cancel()
        if (scroll.viewTreeObserver.isAlive) scroll.viewTreeObserver.removeOnPreDrawListener(preDraw)
    }

    // ---------- расчёт ----------

    private fun measureFull() {
        val w = content.width - content.paddingLeft - content.paddingRight
        if (w <= 0) return
        collapsible.forEachIndexed { i, v ->
            if (v in hidden) { fullHeights[i] = 0; return@forEachIndexed }
            val lp = v.layoutParams
            val old = lp.height
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
            v.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            lp.height = old
            val mlp = lp as? ViewGroup.MarginLayoutParams
            fullHeights[i] = v.measuredHeight + (mlp?.topMargin ?: 0) + (mlp?.bottomMargin ?: 0)
        }
    }

    private fun currentHeight(i: Int): Int {
        val v = collapsible[i]
        if (v.visibility == View.GONE) return 0
        val mlp = v.layoutParams as? ViewGroup.MarginLayoutParams
        return v.height + (mlp?.topMargin ?: 0) + (mlp?.bottomMargin ?: 0)
    }

    private fun bottomInContent(v: View): Int {
        var y = v.bottom
        var p = v.parent
        while (p is View && p !== content) {
            y += p.top
            p = p.parent
        }
        return y
    }

    private fun topInContent(v: View): Int {
        var y = v.top
        var p = v.parent
        while (p is View && p !== content) {
            y += p.top
            p = p.parent
        }
        return y
    }

    /** Отступ сверху, при котором полностью раскрытый блок стоит чуть выше центра. */
    private fun computeTarget(): Int {
        val bottom = blockEnd.filter { it.visibility == View.VISIBLE }.maxOfOrNull { bottomInContent(it) } ?: return 0
        var block = bottom - spacer.bottom
        collapsible.indices.forEach { i -> block += fullHeights[i] - currentHeight(i) }
        val avail = scroll.height - scroll.paddingTop - scroll.paddingBottom - bottomReserve()
        // 0.42 вместо 0.5: оптически центр выглядит чуть выше геометрического
        return ((avail - block) * 0.42f).roundToInt().coerceAtLeast(0)
    }

    private fun apply() {
        val p = progress
        spacer.layoutParams = spacer.layoutParams.apply { height = (target * p).roundToInt() }
        val e = 1f - p
        collapsible.forEachIndexed { i, v ->
            val lp = v.layoutParams
            if (v in hidden) {
                v.visibility = View.GONE
                return@forEachIndexed
            }
            when {
                p >= 1f -> {
                    lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                    v.visibility = View.VISIBLE
                }
                p <= 0f -> v.visibility = View.GONE
                else -> {
                    lp.height = (fullHeights[i] * p).roundToInt().coerceAtLeast(1)
                    v.visibility = View.VISIBLE
                }
            }
            v.layoutParams = lp
            // заголовок гаснет быстрее, чем схлопывается, и чуть уменьшается;
            // в покое прозрачность не трогаем — её может анимировать setHidden
            if (p < 1f || anim != null) v.alpha = (p * p).coerceIn(0f, 1f)
            val s = 0.94f + 0.06f * p
            v.scaleX = s; v.scaleY = s
            v.translationY = -e * 14 * density
        }
    }

    private fun animateTo(toProgress: Float, toTarget: Int, duration: Long) {
        anim?.cancel()
        val fromP = progress
        val fromT = target
        prevAnchorOffset = -1
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            interpolator = easing
            addUpdateListener {
                val f = it.animatedValue as Float
                progress = fromP + (toProgress - fromP) * f
                target = (fromT + (toTarget - fromT) * f).roundToInt()
                apply()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var canceled = false
                override fun onAnimationCancel(animation: Animator) { canceled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (anim === animation) anim = null
                    if (!canceled) { progress = toProgress; target = toTarget; apply() }
                    prevAnchorOffset = -1
                    updateTransitions()
                }
            })
        }
        updateTransitions()
        anim?.start()
    }

    /**
     * Встроенные анимации LayoutTransition сдвигают соседей сами и спорят с нашей:
     * пока блок по центру или едет, двигаем всё только мы.
     */
    private fun updateTransitions() {
        val lt = content.layoutTransition ?: return
        val ours = centered || anim != null
        listOf(LayoutTransition.CHANGE_APPEARING, LayoutTransition.CHANGE_DISAPPEARING).forEach {
            if (ours) lt.disableTransitionType(it) else lt.enableTransitionType(it)
        }
    }

    /** Перед каждым кадром: держим блок по центру, компенсируя появление соседей. */
    private fun onPreDraw(): Boolean {
        if (scroll.height == 0 || content.width == 0) return true
        if (!initialized) {
            measureFull()
            initialized = true
            if (centered) {
                target = computeTarget()
                progress = 1f
                apply()
                return false
            }
        }
        if (anim != null || !centered) { prevAnchorOffset = -1; return true }

        var changed = false
        // сосед появился выше поля (например, «Найдена ссылка»): сначала оставляем поле
        // на месте, а затем плавно доводим блок до нового центра
        val offset = topInContent(anchor) - spacer.bottom
        if (prevAnchorOffset >= 0 && offset != prevAnchorOffset) {
            target = (target - (offset - prevAnchorOffset)).coerceAtLeast(0)
            apply()
            changed = true
        }
        prevAnchorOffset = offset

        val nt = computeTarget()
        if (abs(nt - target) > 2 * density) {
            val dur = Motion.duration(scroll.context, 320L)
            if (dur == 0L) {
                target = nt
                apply()
            } else {
                animateTo(1f, nt, dur)
            }
        }
        return !changed
    }
}

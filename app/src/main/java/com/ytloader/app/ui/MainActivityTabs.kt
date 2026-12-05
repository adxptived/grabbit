package com.ytloader.app.ui

import android.graphics.Rect
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.widget.TooltipCompat
import androidx.fragment.app.DialogFragment
import com.google.android.material.slider.RangeSlider
import com.ytloader.app.DownloadRepo
import com.ytloader.app.Prefs
import com.ytloader.app.R
import com.ytloader.app.Status
import com.ytloader.app.str
import kotlin.math.abs

internal fun MainActivity.createTabSwipeDetector(): GestureDetector =
    GestureDetector(
        this,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                val start = e1 ?: return false
                val targetTab = resolveSwipeTargetTab(start, e2, vx) ?: return false
                openTab(targetTab)
                return true
            }
        },
    )

private fun MainActivity.resolveSwipeTargetTab(start: MotionEvent, end: MotionEvent, vx: Float): Int? {
    val d = resources.displayMetrics.density
    val dx = end.x - start.x
    val dy = end.y - start.y
    val fastHorizontal = abs(dx) >= 90 * d && abs(dx) >= abs(dy) * 1.8f
    if (!fastHorizontal || abs(vx) < 500 || startedInHorizontalScroller(start)) return null
    val rtl = resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
    val toDownloads = if (rtl) dx > 0 else dx < 0
    return when {
        toDownloads && currentTab == R.id.nav_home -> R.id.nav_downloads
        !toDownloads && currentTab != R.id.nav_home -> R.id.nav_home
        else -> null
    }
}

private fun MainActivity.startedInHorizontalScroller(e: MotionEvent): Boolean {
    val activePane = if (currentTab == R.id.nav_home) b.scroll else b.downloadsPane
    return findHorizontalScrollerAt(activePane, e.rawX.toInt(), e.rawY.toInt())
}

private fun findHorizontalScrollerAt(view: View, rx: Int, ry: Int): Boolean {
    val rect = Rect()
    val visibleHit = view.visibility == View.VISIBLE && view.getGlobalVisibleRect(rect) && rect.contains(rx, ry)
    val matchesSelf = visibleHit && isHorizontalScroller(view)
    val matchesChild = visibleHit && view is ViewGroup &&
        (0 until view.childCount).any { idx -> findHorizontalScrollerAt(view.getChildAt(idx), rx, ry) }
    return matchesSelf || matchesChild
}

private fun isHorizontalScroller(view: View): Boolean {
    val scrollableWidget = view is HorizontalScrollView || view is RangeSlider
    return scrollableWidget || view.canScrollHorizontally(-1) || view.canScrollHorizontally(1)
}

internal fun MainActivity.canHandleTabSwipe(ev: MotionEvent): Boolean {
    if (vm.isSelectionMode) return false
    if (supportFragmentManager.fragments.any { it is DialogFragment && it.isVisible }) return false
    val edgePx = 24 * resources.displayMetrics.density
    val width = b.root.width
    val inSideEdge = ev.actionMasked == MotionEvent.ACTION_DOWN && width > 0 &&
        (ev.rawX < edgePx || ev.rawX > width - edgePx)
    return !inSideEdge
}

internal fun MainActivity.setupTabs() {
    b.headerBack.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
    b.navHome.isSelected = true
    b.navHome.setOnClickListener { pressBounce(it); openTab(R.id.nav_home) }
    b.navDownloads.setOnClickListener { pressBounce(it); openTab(R.id.nav_downloads) }
    b.navRail.setOnItemSelectedListener { item ->
        openTab(item.itemId)
        true
    }
    TooltipCompat.setTooltipText(b.navHome, str(R.string.browser_skachat))
    TooltipCompat.setTooltipText(b.navDownloads, str(R.string.dl_zagruzki))
    onBackPressedDispatcher.addCallback(
        this,
        object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    isPlaylistScreen() -> {
                        hideKeyboard()
                        vm.clear()
                        b.scroll.scrollTo(0, 0)
                    }
                    vm.isSelectionMode -> vm.clearTaskSelection()
                    currentTab != R.id.nav_home -> openTab(R.id.nav_home)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        },
    )
}

internal fun MainActivity.openTab(id: Int) {
    if (currentTab == id) {
        if (id == R.id.nav_home) b.scroll.smoothScrollTo(0, 0)
        else if (tasksAdapter.itemCount > 0 || gridAdapter.itemCount > 0) b.tasksList.smoothScrollToPosition(0)
        b.navHome.isSelected = id == R.id.nav_home
        b.navDownloads.isSelected = id != R.id.nav_home
        return
    }
    showTab(id)
}

internal fun MainActivity.showTab(id: Int) {
    val home = id == R.id.nav_home
    currentTab = id
    updateAdaptiveLayout()
    if (!home) {
        renderTasks(DownloadRepo.tasks.value)
        if (!Prefs.swipeHintShown && DownloadRepo.tasks.value.any { it.status == Status.DONE }) {
            Prefs.swipeHintShown = true
            b.root.postDelayed({ if (!isFinishing) snack(str(R.string.del_svaypom)) }, 600)
        }
    } else if (vm.isSelectionMode) {
        vm.clearTaskSelection()
    }
    b.navHome.isSelected = home
    b.navDownloads.isSelected = !home
    if (b.navRail.selectedItemId != id) b.navRail.selectedItemId = id
    updateNavFade(animate = true)
    val show = if (home) b.scroll else b.downloadsPane
    val hide = if (home) b.downloadsPane else b.scroll
    b.navCard.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    animateTabSwitch(show, hide, home)
    if (!home) hideKeyboard()
    renderMiniBar(DownloadRepo.tasks.value)
}

private fun MainActivity.animateTabSwitch(show: View, hide: View, toHome: Boolean) {
    val outDur = Motion.duration(this, 140L)
    val inDur = Motion.duration(this, 260L)
    show.animate().cancel()
    hide.animate().cancel()
    if (outDur == 0L || inDur == 0L) {
        hide.visibility = View.GONE
        hide.alpha = 1f
        hide.translationX = 0f
        show.alpha = 1f
        show.translationX = 0f
        show.visibility = View.VISIBLE
        return
    }
    val dx = (if (toHome) -1 else 1) * 24 * resources.displayMetrics.density
    if (hide.visibility == View.VISIBLE) {
        hide.animate().alpha(0f).translationX(-dx).setStartDelay(0).setDuration(outDur)
            .setInterpolator(MainActivity.EASE).withLayer().withEndAction {
                hide.visibility = View.GONE
                hide.translationX = 0f
                hide.alpha = 1f
            }.start()
    }
    if (show.visibility != View.VISIBLE) {
        show.alpha = 0f
        show.translationX = dx
        show.visibility = View.VISIBLE
    }
    show.animate().alpha(1f).translationX(0f).setStartDelay(50).setDuration(inDur)
        .setInterpolator(MainActivity.EASE).withLayer().start()
}

internal fun MainActivity.updateNavFade(animate: Boolean = false) {
    val f = b.navFade
    val show = currentTab != R.id.nav_home && b.navCard.visibility == View.VISIBLE
    val dur = Motion.duration(this, 260L)
    val hideDur = Motion.duration(this, 140L)
    f.animate().cancel()
    if (show) {
        if (f.visibility != View.VISIBLE) {
            f.alpha = 0f
            f.visibility = View.VISIBLE
        }
        if (animate && dur > 0L) f.animate().alpha(1f).setDuration(dur).start() else f.alpha = 1f
    } else if (f.visibility == View.VISIBLE) {
        if (animate && hideDur > 0L) f.animate().alpha(0f).setDuration(hideDur).withEndAction { f.visibility = View.GONE }.start()
        else f.visibility = View.GONE
    }
}

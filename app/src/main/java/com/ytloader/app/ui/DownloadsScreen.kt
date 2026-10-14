package com.ytloader.app.ui

import android.Manifest
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.appcompat.widget.PopupMenu
import coil.load
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.ytloader.app.AppLog
import com.ytloader.app.AppUpdater
import com.ytloader.app.BuildConfig
import com.ytloader.app.Saver
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.Engine
import com.ytloader.app.Formats
import com.ytloader.app.InfoFetcher
import com.ytloader.app.MediaInfo
import com.ytloader.app.Prefs
import com.ytloader.app.QualityOption
import com.ytloader.app.R
import com.ytloader.app.Status
import com.ytloader.app.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Вкладка «Загрузки»: список с поиском и сортировкой, общая панель, мини-панель,
// меню действий с загрузкой.

internal fun MainActivity.onTaskSecondary(t: DownloadTask, anchor: View) {
    if (t.isActive || t.status == Status.PAUSED) {
        DownloadRepo.cancel(t.id)
        return
    }
    val pm = PopupMenu(this, anchor)
    val m = pm.menu
    if (t.status == Status.DONE) {
        m.add(0, 1, 0, "Открыть")
        m.add(0, 8, 0, "Открыть в другом приложении")
        m.add(0, 2, 0, "Поделиться")
    }
    m.add(0, 3, 0, "Подробнее")
    m.add(0, 4, 0, "Скопировать ссылку")
    m.add(0, 5, 0, "Скачать снова")
    m.add(0, 6, 0, "Убрать из списка")
    if (t.status == Status.DONE) m.add(0, 7, 0, "Удалить файл с телефона")
    pm.setOnMenuItemClickListener {
        when (it.itemId) {
            1 -> TaskActions.open(this, t)
            8 -> TaskActions.openExternal(this, t)
            2 -> TaskActions.share(this, t)
            3 -> TaskSheet.newInstance(t.id).show(supportFragmentManager, "task")
            4 -> TaskActions.copyLink(this, t)
            5 -> {
                DownloadRepo.add(listOf(t.copy(
                    id = java.util.UUID.randomUUID().toString(), status = Status.QUEUED, stage = com.ytloader.app.Stage.WAITING,
                    progress = 0f, partProgress = 0f, part = 0, message = "В очереди", error = null,
                    createdAt = System.currentTimeMillis(), startedAt = 0, finishedAt = 0,
                    resultUri = null, savedPath = null, fileSize = 0, downloaded = 0, total = 0,
                )))
                DownloadService.start(this)
            }
            6 -> DownloadRepo.remove(t.id)
            7 -> MaterialAlertDialogBuilder(this)
                .setTitle("Удалить файл?")
                .setMessage(t.savedPath)
                .setPositiveButton("Удалить") { _, _ -> TaskActions.deleteFile(this, t) }
                .setNegativeButton("Отмена", null)
                .show()
        }
        true
    }
    pm.show()
}

internal fun MainActivity.showListMenu(anchor: View) {
    val list = DownloadRepo.tasks.value
    val pm = PopupMenu(this, anchor)
    val m = pm.menu
    if (list.any { it.isActive }) m.add(0, 1, 0, "Поставить всё на паузу")
    if (list.any { it.status == Status.PAUSED }) m.add(0, 2, 0, "Продолжить все")
    if (list.any { it.status == Status.ERROR }) m.add(0, 3, 0, "Повторить с ошибками")
    if (list.any { it.isFinished }) m.add(0, 4, 0, "Очистить завершённые")
    if (list.any { it.isActive || it.status == Status.PAUSED }) m.add(0, 5, 0, "Отменить всё")
    if (m.size() == 0) m.add(0, 0, 0, "Список пуст").isEnabled = false
    pm.setOnMenuItemClickListener {
        when (it.itemId) {
            1 -> DownloadRepo.pauseAll()
            2 -> { DownloadRepo.resumeAll(); DownloadService.start(this) }
            3 -> { DownloadRepo.retryFailed(); DownloadService.start(this) }
            4 -> DownloadRepo.clearFinished()
            5 -> DownloadRepo.cancelAll()
        }
        true
    }
    pm.show()
}

internal fun MainActivity.renderTasks(list: List<DownloadTask>) {
    val active = list.count { it.isActive || it.status == Status.PAUSED }
    val done = list.count { it.status == Status.DONE }
    val failed = list.count { it.status == Status.ERROR || it.status == Status.CANCELED }
    b.fActive.text = if (active > 0) "Активные · $active" else "Активные"
    b.fDone.text = if (done > 0) "Готовые · $done" else "Готовые"
    b.fFailed.text = if (failed > 0) "Ошибки · $failed" else "Ошибки"
    b.filterGroup.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE

    val q = historyQuery
    val filtered = when (b.filterGroup.checkedChipId) {
        R.id.fActive -> list.filter { it.isActive || it.status == Status.PAUSED }
        R.id.fDone -> list.filter { it.status == Status.DONE }
        R.id.fFailed -> list.filter { it.status == Status.ERROR || it.status == Status.CANCELED }
        else -> list
    }.let { l ->
        if (q.isEmpty()) l
        else l.filter { it.title.contains(q, true) || it.platform.contains(q, true) || it.quality.contains(q, true) }
    }
    // активные всегда сверху, дальше — по выбранной сортировке
    val byActive = compareBy<DownloadTask> { order(it.status) }
    val cmp = when (Prefs.historySort) {
        "old" -> byActive.thenBy { it.createdAt }
        "name" -> byActive.thenBy(String.CASE_INSENSITIVE_ORDER) { it.title }
        "size" -> byActive.thenByDescending { it.fileSize.takeIf { s -> s > 0 } ?: it.total }
        else -> byActive.thenByDescending { it.createdAt }
    }
    tasksAdapter.submitList(filtered.sortedWith(cmp))
    b.emptyBox.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
    b.emptyText.text = if (list.isNotEmpty() && q.isNotEmpty()) "По запросу «$q» ничего нет"
    else if (list.isEmpty())
        "Здесь появятся ваши загрузки. В YouTube или Twitch нажмите «Поделиться» → Grabbit"
    else "В этой категории ничего нет"
}

// ---------- Поиск и сортировка истории ----------

internal fun MainActivity.setupHistoryTools() {
    b.searchBtn.setOnClickListener {
        val open = b.historySearchLayout.visibility != View.VISIBLE
        if (open) {
            b.historySearchLayout.reveal()
            b.historySearch.requestFocus()
            (getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(b.historySearch, 0)
        } else {
            b.historySearch.setText("")
            b.historySearchLayout.visibility = View.GONE
            hideKeyboard()
        }
    }
    b.historySearch.addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
        override fun afterTextChanged(e: android.text.Editable?) {
            historyQuery = e?.toString()?.trim().orEmpty()
            renderTasks(DownloadRepo.tasks.value)
        }
    })
    b.historySearch.setOnEditorActionListener { _, _, _ -> hideKeyboard(); true }
    b.sortBtn.setOnClickListener { v ->
        val items = listOf("new" to "Сначала новые", "old" to "Сначала старые", "name" to "По названию", "size" to "По размеру")
        val pm = PopupMenu(this, v)
        items.forEachIndexed { i, (key, title) ->
            pm.menu.add(0, i, i, title).apply { isCheckable = true; isChecked = Prefs.historySort == key }
        }
        pm.menu.setGroupCheckable(0, true, true)
        pm.setOnMenuItemClickListener {
            Prefs.historySort = items[it.itemId].first
            renderTasks(DownloadRepo.tasks.value)
            b.tasksList.scrollToPosition(0)
            true
        }
        pm.show()
    }
}

internal fun MainActivity.order(s: Status) = when (s) {
    Status.RUNNING -> 0; Status.QUEUED -> 1; Status.PAUSED -> 2; else -> 3
}

internal fun MainActivity.renderPanel(list: List<DownloadTask>) {
    renderMiniBar(list)
    val activeNow = list.count { it.isActive }
    b.navBadge.text = if (activeNow > 9) "9+" else activeNow.toString()
    b.navBadge.visibility = if (activeNow > 0) View.VISIBLE else View.GONE
    val running = list.filter { it.status == Status.RUNNING }
    val queued = list.count { it.status == Status.QUEUED }
    val paused = list.count { it.status == Status.PAUSED }
    val active = running.size + queued
    if (active == 0 && paused == 0) {
        b.statusPanel.visibility = View.GONE
        b.downloadsTitle.text = "Загрузки"
        return
    }
    b.statusPanel.visibility = View.VISIBLE
    b.downloadsTitle.text = if (active > 0) "Загрузки · активно $active" else "Загрузки"

    if (active == 0) {
        b.panelTitle.text = "На паузе: $paused"
        b.panelSub.text = "Нажмите «Продолжить», чтобы докачать"
        b.panelPercent.text = ""
        b.panelProgress.setMode(false)
        b.panelProgress.setProgressCompat(list.filter { it.status == Status.PAUSED }.map { it.progress }.average().toInt(), false)
        b.panelPauseBtn.text = "Продолжить"
        b.panelPauseBtn.setIconResource(R.drawable.ic_play)
        b.panelPauseBtn.setOnClickListener { DownloadRepo.resumeAll(); DownloadService.start(this) }
        return
    }

    val avg = if (running.isEmpty()) 0f else running.map { it.progress }.average().toFloat()
    val speed = running.sumOf { it.speedBps }
    val eta = running.maxOfOrNull { it.eta } ?: 0L
    b.panelTitle.text = buildString {
        append(if (running.size == 1) running[0].title.take(40) else "Загружается: ${running.size}")
        if (queued > 0) append(" · ещё $queued")
    }
    b.panelSub.text = when {
        running.isEmpty() -> if (Engine.state.value is Engine.State.Ready) "Запуск…" else "Жду запуска движка…"
        running.size == 1 -> listOfNotNull(
            running[0].stage.title + if (running[0].parts > 1 && running[0].part > 0) " ${running[0].part}/${running[0].parts}" else "",
            DownloadService.speedText(speed).ifEmpty { null },
            DownloadService.etaText(eta).ifEmpty { null }?.let { "осталось ~$it" },
        ).joinToString(" · ")
        else -> listOfNotNull(
            DownloadService.speedText(speed).ifEmpty { null },
            DownloadService.etaText(eta).ifEmpty { null }?.let { "осталось ~$it" },
        ).joinToString(" · ").ifEmpty { "Подключение…" }
    }
    b.panelPercent.text = if (avg > 0) "%.0f%%".format(avg) else ""
    val busy = avg <= 0f
    b.panelProgress.setMode(busy)
    if (!busy) b.panelProgress.setProgressCompat(avg.toInt(), true)
    b.panelPauseBtn.text = "Пауза"
    b.panelPauseBtn.setIconResource(R.drawable.ic_pause)
    b.panelPauseBtn.setOnClickListener { DownloadRepo.pauseAll() }
}

// ---------- Ссылка из буфера ----------

/** «Скачано: … — Открыть», когда загрузка завершилась, пока приложение открыто. */
internal fun MainActivity.announceFinished(list: List<DownloadTask>) {
    // история ещё читается с диска — её «готовые» не новые
    if (!DownloadRepo.loaded.value) return
    val done = list.filter { it.status == Status.DONE }.map { it.id }.toSet()
    val prev = knownDone
    knownDone = done
    if (prev == null) return
    val fresh = list.filter { it.id in done && it.id !in prev }
    fresh.lastOrNull()?.let { t ->
        snackbar("Скачано: ${t.title.take(40)}", Snackbar.LENGTH_LONG)
            .setAction("Открыть") { TaskActions.open(this, t) }
            .show()
    }
}

internal fun MainActivity.renderMiniBar(list: List<DownloadTask>) {
    val running = list.filter { it.status == Status.RUNNING }
    val queued = list.count { it.status == Status.QUEUED }
    val onHome = currentTab == R.id.nav_home
    val show = onHome && (running.isNotEmpty() || queued > 0)
    if (show && b.miniBar.visibility != View.VISIBLE) {
        b.miniBar.translationY = 40 * resources.displayMetrics.density
        b.miniBar.alpha = 0f
        b.miniBar.visibility = View.VISIBLE
        b.miniBar.animate().translationY(0f).alpha(1f).setDuration(260)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.8f)).start()
    } else if (!show) b.miniBar.visibility = View.GONE
    if (!show) return
    val t = running.firstOrNull() ?: list.first { it.status == Status.QUEUED }
    val thumb = com.ytloader.app.ThumbCache.model(t)
    if (miniThumbUrl != thumb) {
        miniThumbUrl = thumb
        b.miniThumb.load(thumb) { crossfade(true) }
    }
    b.miniTitle.text = if (running.size > 1) "Загружается: ${running.size}" else t.title
    val extra = (running.size - 1 + queued).takeIf { it > 0 && running.size <= 1 }?.let { " · ещё $it" }.orEmpty()
    b.miniSub.text = com.ytloader.app.Notifications.taskLine(t) + extra
    val avg = if (running.isEmpty()) 0f else running.map { it.progress }.average().toFloat()
    b.miniPercent.text = if (avg > 0) "%.0f%%".format(avg) else ""
    val busy = avg <= 0f
    b.miniProgress.setMode(busy)
    if (!busy) b.miniProgress.setProgressCompat(avg.toInt(), true)
}

// ---------- Свайп между экранами ----------

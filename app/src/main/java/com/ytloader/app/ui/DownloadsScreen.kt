package com.ytloader.app.ui

import com.ytloader.app.str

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
    val hasFile = t.hasSavedFile
    if (hasFile) {
        m.add(0, 1, 0, str(R.string.adapter_otkryt))
        m.add(0, 2, 0, str(R.string.dl_podelitsya))
    }
    m.add(0, 3, 0, str(R.string.dl_podrobnee))
    val sourceScheme = Uri.parse(t.url).scheme
    if (sourceScheme == "http" || sourceScheme == "https") m.add(0, 4, 0, str(R.string.dl_skopirovat_ssylku))
    if (t.status != Status.DONE || !t.isLocalJob || sourceScheme != "file") m.add(0, 5, 0, str(R.string.dl_skachat_snova))
    m.add(0, 6, 0, str(R.string.dl_ubrat_iz_spiska))
    if (hasFile) {
        val ext = downloadExtension(t)
        // 5.15: обработка — только у видео и звука (архив или документ в MP3 не превратить)
        val kind = downloadKind(t)
        val isVideo = kind == 1
        val isAudio = kind == 2
        if (isVideo || isAudio) {
            if (ext != "mp3") m.add(0, 8, 0, str(R.string.conv_v_mp3))
            if (ext != "m4a" && ext != "mp3") m.add(0, 9, 0, str(R.string.conv_v_m4a))
            m.add(0, 10, 0, str(R.string.conv_vyrezat))
        }
        if (isVideo) m.add(0, 11, 0, str(R.string.conv_compress))
    }
    if (hasFile) m.add(0, 7, 0, str(R.string.dl_udalit_fayl_s_telefona))
    pm.setOnMenuItemClickListener {
        when (it.itemId) {
            1 -> TaskActions.open(this, t)
            2 -> TaskActions.share(this, t)
            3 -> TaskSheet.newInstance(t.id).show(supportFragmentManager, "task")
            4 -> TaskActions.copyLink(this, t)
            5 -> {
                DownloadRepo.add(listOf(t.copy(
                    id = java.util.UUID.randomUUID().toString(), status = Status.QUEUED, stage = com.ytloader.app.Stage.WAITING,
                    progress = 0f, partProgress = 0f, part = 0, parts = 1, message = str(R.string.dl_v_ocheredi), error = null,
                    createdAt = System.currentTimeMillis(), startedAt = 0, finishedAt = 0,
                    resultUri = null, savedPath = null, fileSize = 0, downloaded = 0, total = 0,
                    actual = null, mime = null, allowMetered = false, startAt = 0, wait = com.ytloader.app.Wait.QUEUE,
                    speed = "", speedBps = 0, eta = 0, fragment = "", connections = 0,
                    sequentialBatch = null, noSubs = false, availableHeights = emptyList(),
                )))
                DownloadService.start(this)
            }
            6 -> DownloadRepo.remove(t.id)
            8 -> addJob(t, "mp3", null)
            9 -> addJob(t, "m4a", null)
            10 -> askTrim(t)
            11 -> askCompress(t)
            7 -> TaskActions.confirmDelete(this, t)
        }
        true
    }
    pm.show()
}

private val VIDEO_EXT = setOf("mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v", "ts", "flv", "wmv", "mpg", "mpeg")
private val AUDIO_EXT = setOf("mp3", "m4a", "aac", "ogg", "oga", "opus", "flac", "wav", "wma")
private val VIDEO_QUALITY = Regex("\\b\\d{3,4}p\\b", RegexOption.IGNORE_CASE)
private val GENERIC_MIME = setOf("application/octet-stream", "binary/octet-stream", "*/*")

internal val DownloadTask.savedContentUri: Uri?
    get() = resultUri?.let(Uri::parse)?.takeIf { it.scheme == "content" && !it.authority.isNullOrBlank() }

internal val DownloadTask.hasSavedFile get() = status == Status.DONE && savedContentUri != null

internal fun downloadExtension(t: DownloadTask) = java.io.File(t.savedPath.orEmpty()).extension.lowercase()

internal fun downloadMime(t: DownloadTask): String? = t.mime?.substringBefore(';')?.trim()?.lowercase()
    ?.takeIf { '/' in it && it !in GENERIC_MIME }

/** Тип готовой загрузки: 1 — видео, 2 — звук, 3 — файл. Для активных честного ответа нет, фильтр применяется только к готовым. */
internal fun downloadKind(t: DownloadTask): Int {
    val ext = downloadExtension(t)
    val mime = downloadMime(t)
    return when {
        mime?.startsWith("video/") == true -> 1
        mime?.startsWith("audio/") == true -> 2
        mime != null -> 3
        ext in VIDEO_EXT -> 1
        ext in AUDIO_EXT -> 2
        t.isFileJob || t.isSubsJob -> 3
        t.audioOnly -> 2
        VIDEO_QUALITY.containsMatchIn(t.actual ?: t.quality) -> 1
        else -> 3
    }
}

/** Обработка готового файла (конвертация, обрезка, сжатие) — отдельной строкой в очереди. */
internal fun MainActivity.addJob(t: DownloadTask, job: String, section: String?, selector: String = "") {
    val (a, b2) = section?.let { DownloadService.sectionBounds(it) } ?: (0L to 0L)
    val quality = when (job) {
        "trim" -> str(R.string.conv_fragment, formatDuration(a).ifEmpty { "0:00" }, formatDuration(b2))
        else -> jobQuality(job, selector)
    }
    val task = DownloadTask(
        url = t.resultUri ?: return, title = t.title, thumbnail = t.thumbnail, platform = t.platform,
        quality = quality, selector = selector, audioOnly = job == "mp3" || job == "m4a" || (job == "trim" && downloadKind(t) == 2),
        section = section, job = job, folder = t.folder,
    )
    DownloadRepo.add(listOf(task))
    localPreviews(listOf(task))
    DownloadService.start(this)
    snack(str(R.string.conv_v_ocheredi))
}

/** «Вырезать фрагмент…»: начало и конец в формате м:сс. */
internal fun MainActivity.askTrim(t: DownloadTask) {
    val pad = (20 * resources.displayMetrics.density).toInt()
    fun field(hintRes: Int) = com.google.android.material.textfield.TextInputLayout(this).apply {
        hint = str(hintRes)
        addView(com.google.android.material.textfield.TextInputEditText(context).apply {
            inputType = android.text.InputType.TYPE_CLASS_DATETIME or android.text.InputType.TYPE_DATETIME_VARIATION_TIME
            isSingleLine = true
        })
    }
    val start = field(R.string.conv_nachalo)
    val end = field(R.string.conv_konec)
    val box = android.widget.LinearLayout(this).apply {
        orientation = android.widget.LinearLayout.VERTICAL
        setPadding(pad, pad / 2, pad, 0)
        addView(start)
        addView(end, android.widget.LinearLayout.LayoutParams(-1, -2).apply { topMargin = pad / 2 })
    }
    val dlg = MaterialAlertDialogBuilder(this)
        .setTitle(str(R.string.conv_vyrezat).removeSuffix("…"))
        .setMessage(str(R.string.conv_vyrezat_text))
        .setView(box)
        .setPositiveButton(str(R.string.conv_vyrezat_btn), null)
        .setNegativeButton(str(R.string.dl_otmena), null)
        .create()
    dlg.setOnShowListener {
        dlg.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val st = parseTime(start.editText?.text?.toString().orEmpty())
            val en = parseTime(end.editText?.text?.toString().orEmpty())
            start.error = if (st == null) str(R.string.home_format_mm_ss) else null
            end.error = if (en == null || (st != null && en <= st)) str(R.string.home_pozzhe_nachala) else null
            if (st != null && en != null && en > st) {
                addJob(t, "trim", "*$st-$en")
                dlg.dismiss()
            }
        }
    }
    dlg.show()
}

internal fun MainActivity.showListMenu(anchor: View) {
    val list = DownloadRepo.tasks.value
    val pm = PopupMenu(this, anchor)
    val m = pm.menu
    if (list.any { it.isActive }) m.add(0, 1, 0, str(R.string.dl_postavit_vse_na_pauzu))
    if (list.any { it.status == Status.PAUSED }) m.add(0, 2, 0, str(R.string.dl_prodolzhit_vse))
    if (list.any { it.status == Status.ERROR }) m.add(0, 3, 0, str(R.string.dl_povtorit_s_oshibkami))
    if (list.any { it.isFinished }) m.add(0, 4, 0, str(R.string.dl_ochistit_zavershennye))
    if (list.any { it.isActive || it.status == Status.PAUSED }) m.add(0, 5, 0, str(R.string.dl_otmenit_vse))
    val done = list.filter { it.hasSavedFile }
    if (done.isNotEmpty()) m.add(0, 6, 0, str(R.string.del_udalit_vse_menu, done.size, Formats.bytes(done.sumOf { it.fileSize })))
    // 5.15: видео и звук с телефона — в MP3, сжатие, фрагмент
    m.add(0, 7, 0, str(R.string.local_menu))
    pm.setOnMenuItemClickListener {
        when (it.itemId) {
            1 -> DownloadRepo.pauseAll()
            2 -> { DownloadRepo.resumeAll(); DownloadService.start(this) }
            3 -> { DownloadRepo.retryFailed(); DownloadService.start(this) }
            4 -> DownloadRepo.clearFinished()
            5 -> DownloadRepo.cancelAll()
            6 -> TaskActions.confirmDeleteAll(this, done)
            7 -> runCatching { localPicker.launch(arrayOf("video/*", "audio/*")) }
                .onFailure { snack(str(R.string.local_err_picker)) }
        }
        true
    }
    pm.show()
}

internal fun MainActivity.renderTasks(list: List<DownloadTask>) {
    val active = list.count { it.isActive || it.status == Status.PAUSED }
    val done = list.count { it.status == Status.DONE }
    val failed = list.count { it.status == Status.ERROR || it.status == Status.CANCELED }
    b.fActive.text = if (active > 0) str(R.string.dl_aktivnye, active) else str(R.string.dl_aktivnye_2)
    b.fDone.text = if (done > 0) str(R.string.dl_gotovye, done) else str(R.string.dl_gotovye_2)
    b.fFailed.text = if (failed > 0) str(R.string.dl_oshibki, failed) else str(R.string.dl_oshibki_2)
    b.filterGroup.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE

    val statusFilter = b.filterGroup.checkedChipId
    val canShowGallery = statusFilter != R.id.fActive && statusFilter != R.id.fFailed
    val hasGallery = canShowGallery && list.any { it.hasSavedFile }
    val gallery = hasGallery && Prefs.downloadsGrid
    b.viewBtn.visibility = if (hasGallery) View.VISIBLE else View.GONE

    val doneList = list.filter { it.status == Status.DONE && (!gallery || it.hasSavedFile) }
    val kinds = doneList.groupingBy { downloadKind(it) }.eachCount()
    val showKinds = canShowGallery && kinds.size > 1
    b.kindGroup.visibility = if (showKinds) View.VISIBLE else View.GONE
    b.kVideo.visibility = if (1 in kinds) View.VISIBLE else View.GONE
    b.kAudio.visibility = if (2 in kinds) View.VISIBLE else View.GONE
    b.kFile.visibility = if (3 in kinds) View.VISIBLE else View.GONE
    b.kVideo.text = if ((kinds[1] ?: 0) > 0) str(R.string.dl_vid, kinds[1]) else str(R.string.dl_vid_2)
    b.kAudio.text = if ((kinds[2] ?: 0) > 0) str(R.string.dl_zvuk_f, kinds[2]) else str(R.string.dl_zvuk_f_2)
    b.kFile.text = if ((kinds[3] ?: 0) > 0) str(R.string.dl_fayly, kinds[3]) else str(R.string.dl_fayly_2)

    val q = historyQuery
    val kindPick = when (b.kindGroup.checkedChipId) {
        R.id.kVideo -> 1
        R.id.kAudio -> 2
        R.id.kFile -> 3
        else -> 0
    }
    // Если удалить последний файл выбранного типа, возвращаемся к общему набору.
    if (canShowGallery && doneList.isNotEmpty() && kindPick != 0 && (!showKinds || kindPick !in kinds)) {
        b.kindGroup.check(R.id.kAny)
    }
    val filtered = when (statusFilter) {
        R.id.fActive -> list.filter { it.isActive || it.status == Status.PAUSED }
        R.id.fDone -> list.filter { it.status == Status.DONE }
        R.id.fFailed -> list.filter { it.status == Status.ERROR || it.status == Status.CANCELED }
        else -> list
    }.let { l ->
        val visible = if (gallery) l.filter { it.hasSavedFile } else l
        val byKind = if (showKinds && kindPick in kinds) visible.filter { it.status == Status.DONE && downloadKind(it) == kindPick } else visible
        if (q.isEmpty()) byKind
        else byKind.filter {
            it.title.contains(q, true) || it.platform.contains(q, true) || it.quality.contains(q, true) ||
                it.actual?.contains(q, true) == true || it.savedPath?.substringAfterLast('/')?.contains(q, true) == true
        }
    }
    // активные всегда сверху, дальше — по выбранной сортировке
    val byActive = compareBy<DownloadTask> { order(it.status) }
    val cmp = when (Prefs.historySort) {
        "old" -> byActive.thenBy { it.createdAt }
        "name" -> byActive.thenBy(String.CASE_INSENSITIVE_ORDER) { it.title }
        "size" -> byActive.thenByDescending { it.fileSize.takeIf { s -> s > 0 } ?: it.total }
        else -> byActive.thenByDescending { it.createdAt }
    }
    val sorted = filtered.sortedWith(cmp)
    // Сетка — галерея готовых файлов: только то, что можно открыть
    if (gallery) {
        if (b.tasksList.adapter !== gridAdapter) {
            b.tasksList.adapter = gridAdapter
            val columns = ((resources.configuration.screenWidthDp - 32) / 145).coerceIn(1, 5)
            b.tasksList.layoutManager = androidx.recyclerview.widget.GridLayoutManager(this, columns)
        }
        // прогресс активных задач не должен перерисовывать статичную галерею
        gridAdapter.submit(sorted)
    } else {
        if (b.tasksList.adapter !== tasksAdapter) {
            b.tasksList.adapter = tasksAdapter
            b.tasksList.layoutManager = LinearLayoutManager(this)
        }
        tasksAdapter.submitList(sorted.ifEmpty { null })
    }
    b.emptyBox.visibility = if (sorted.isEmpty()) View.VISIBLE else View.GONE
    val canReset = list.isNotEmpty() && (q.isNotEmpty() || statusFilter != R.id.fAll || showKinds && kindPick in kinds)
    b.emptyFindBtn.visibility = if (list.isEmpty() || canReset) View.VISIBLE else View.GONE
    b.emptyFindBtn.text = str(if (canReset) R.string.dl_reset_filters else R.string.ui_main_nayti_video)
    b.emptyFindBtn.setIconResource(if (canReset) R.drawable.ic_close else R.drawable.ic_search)
    b.emptyTitle.text = when {
        list.isEmpty() -> str(R.string.ui_main_poka_pusto)
        q.isNotEmpty() -> str(R.string.dl_po_zaprosu_nichego_net, q)
        else -> str(R.string.dl_v_etoy_kategorii_nichego)
    }
    b.viewBtn.setIconResource(if (gallery) R.drawable.ic_view_list else R.drawable.ic_view_grid)
    b.viewBtn.contentDescription = str(if (gallery) R.string.dl_vid_spisok else R.string.dl_vid_setka)
    b.emptyText.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
}

// ---------- Поиск и сортировка истории ----------

internal fun MainActivity.setupHistoryTools() {
    b.viewBtn.setOnClickListener {
        Prefs.downloadsGrid = !Prefs.downloadsGrid
        renderTasks(DownloadRepo.tasks.value)
    }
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
        val items = listOf("new" to str(R.string.dl_snachala_novye), "old" to str(R.string.dl_snachala_starye), "name" to str(R.string.dl_po_nazvaniyu), "size" to str(R.string.dl_po_razmeru))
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
    // TalkBack: «Загрузки · активно 3», а не просто «кнопка»
    b.navDownloads.contentDescription = if (activeNow > 0) str(R.string.dl_zagruzki_aktivno, activeNow) else str(R.string.dl_zagruzki)
    val running = list.filter { it.status == Status.RUNNING }
    val queued = list.count { it.status == Status.QUEUED }
    val paused = list.count { it.status == Status.PAUSED }
    val active = running.size + queued
    if (active == 0 && paused == 0) {
        b.statusPanel.visibility = View.GONE
        b.downloadsTitle.text = str(R.string.dl_zagruzki)
        return
    }
    b.statusPanel.visibility = View.VISIBLE
    // сколько активно — видно в панели и на фильтре «Активные», заголовок не дублирует (и не спорит с ним)
    b.downloadsTitle.text = str(R.string.dl_zagruzki)

    if (active == 0) {
        b.panelTitle.text = str(R.string.dl_na_pauze, paused)
        b.panelSub.text = str(R.string.dl_nazhmite_prodolzhit_chtoby_dokachat)
        b.panelPercent.text = ""
        b.panelProgress.setMode(false)
        b.panelProgress.setProgressCompat(list.filter { it.status == Status.PAUSED }.map { it.progress }.average().toInt(), false)
        b.panelPauseBtn.text = str(R.string.adapter_prodolzhit)
        b.panelPauseBtn.setIconResource(R.drawable.ic_play)
        b.panelPauseBtn.setOnClickListener { DownloadRepo.resumeAll(); DownloadService.start(this) }
        return
    }

    val avg = DownloadService.summaryProgress(running)
    val speed = running.sumOf { it.speedBps }
    val eta = if (running.all { it.eta > 0 }) running.maxOfOrNull { it.eta } ?: 0L else 0L
    b.panelTitle.text = buildString {
        append(if (running.size == 1) running[0].title.take(40) else str(R.string.dl_zagruzhaetsya, running.size))
        if (queued > 0) append(str(R.string.dl_esche, queued))
    }
    b.panelSub.text = when {
        running.isEmpty() -> if (Engine.state.value is Engine.State.Ready) str(R.string.dl_zapusk) else str(R.string.dl_zhdu_zapuska_dvizhka)
        running.size == 1 -> listOfNotNull(
            running[0].stageTitle + if (running[0].parts > 1 && running[0].part > 0) " ${running[0].part}/${running[0].parts}" else "",
            DownloadService.speedText(speed).ifEmpty { null },
            DownloadService.etaText(eta).ifEmpty { null }?.let { str(R.string.dl_ostalos, it) },
        ).joinToString(" · ")
        else -> listOfNotNull(
            DownloadService.speedText(speed).ifEmpty { null },
            DownloadService.etaText(eta).ifEmpty { null }?.let { str(R.string.dl_ostalos, it) },
        ).joinToString(" · ").ifEmpty { str(R.string.dl_podklyuchenie) }
    }
    b.panelPercent.text = avg?.let { "%.0f%%".format(it) }.orEmpty()
    b.panelProgress.setMode(avg == null)
    if (avg != null) b.panelProgress.setProgressCompat(avg.toInt(), true)
    b.panelPauseBtn.text = str(R.string.adapter_pauza)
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
        snackbar(str(R.string.dl_skachano, t.title.take(40)), Snackbar.LENGTH_LONG)
            .setAction(str(R.string.adapter_otkryt)) { TaskActions.open(this, t) }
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
    b.miniThumb.showThumb(com.ytloader.app.ThumbCache.model(t), t.id)
    b.miniTitle.text = if (running.size > 1) str(R.string.dl_zagruzhaetsya, running.size) else t.title
    val extra = (running.size - 1 + queued).takeIf { it > 0 && running.size <= 1 }?.let { str(R.string.dl_esche, it) }.orEmpty()
    // Процент уже крупно справа — в строке под названием его не повторяем.
    b.miniSub.text = com.ytloader.app.Notifications.taskLine(t, withPercent = false).ifEmpty { t.message }
        .replaceFirstChar { it.titlecase() } + extra
    val avg = DownloadService.summaryProgress(running)
    b.miniPercent.text = avg?.let { "%.0f%%".format(it) }.orEmpty()
    b.miniProgress.setMode(avg == null)
    if (avg != null) b.miniProgress.setProgressCompat(avg.toInt(), true)
}

// ---------- Свайп между экранами ----------

/**
 * Свайп влево по карточке: готовое видео — удалить с телефона (с подтверждением),
 * ошибка/отмена — убрать из списка (с «Вернуть»). Идущие загрузки не смахиваются.
 */
internal fun MainActivity.setupSwipe() {
    val d = resources.displayMetrics.density
    val bg = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    val icon = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_delete)!!.mutate()
    val errColor = com.google.android.material.color.MaterialColors.getColor(b.tasksList, com.google.android.material.R.attr.colorError)
    val onErr = com.google.android.material.color.MaterialColors.getColor(b.tasksList, com.google.android.material.R.attr.colorOnError)
    val dimColor = com.google.android.material.color.MaterialColors.getColor(b.tasksList, com.google.android.material.R.attr.colorSurfaceVariant)
    val onDim = com.google.android.material.color.MaterialColors.getColor(b.tasksList, com.google.android.material.R.attr.colorOnSurfaceVariant)

    fun taskAt(holder: androidx.recyclerview.widget.RecyclerView.ViewHolder): DownloadTask? {
        val pos = holder.bindingAdapterPosition
        return when (val adapter = holder.bindingAdapter) {
            is GridAdapter -> adapter.currentList.getOrNull(pos)
            is TasksAdapter -> adapter.currentList.getOrNull(pos)
            else -> null
        }
    }
    fun deletable(t: DownloadTask?) = t?.hasSavedFile == true
    fun removable(t: DownloadTask?) = t != null && (t.status == Status.ERROR || t.status == Status.CANCELED)

    val cb = object : androidx.recyclerview.widget.ItemTouchHelper.SimpleCallback(0, androidx.recyclerview.widget.ItemTouchHelper.LEFT) {
        override fun onMove(rv: androidx.recyclerview.widget.RecyclerView, a: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                            t: androidx.recyclerview.widget.RecyclerView.ViewHolder) = false

        override fun getSwipeDirs(rv: androidx.recyclerview.widget.RecyclerView, vh: androidx.recyclerview.widget.RecyclerView.ViewHolder): Int {
            val t = taskAt(vh)
            return if (deletable(t) || removable(t)) super.getSwipeDirs(rv, vh) else 0
        }

        override fun getSwipeThreshold(vh: androidx.recyclerview.widget.RecyclerView.ViewHolder) = 0.4f

        override fun onSwiped(vh: androidx.recyclerview.widget.RecyclerView.ViewHolder, dir: Int) {
            val item = taskAt(vh) ?: return
            // Восстанавливаем именно смахнутую карточку сразу, до диалога и возможной смены сортировки.
            vh.bindingAdapter?.notifyItemChanged(vh.bindingAdapterPosition)
            val t = DownloadRepo.get(item.id) ?: return
            b.tasksList.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (deletable(t)) {
                TaskActions.confirmDelete(this@setupSwipe, t)
            } else if (removable(t)) {
                DownloadRepo.remove(t.id)
                snackbar(str(R.string.del_ubrano_iz_spiska), Snackbar.LENGTH_LONG)
                    .setAction(str(R.string.del_vernut)) { DownloadRepo.restore(t) }
                    .show()
            }
        }

        override fun onChildDraw(
            c: android.graphics.Canvas, rv: androidx.recyclerview.widget.RecyclerView,
            vh: androidx.recyclerview.widget.RecyclerView.ViewHolder, dX: Float, dY: Float, state: Int, active: Boolean,
        ) {
            val v = vh.itemView
            if (dX < 0) {
                val del = deletable(taskAt(vh))
                // под карточкой — красная (удалить файл) или серая (убрать из списка) подложка с корзиной
                bg.color = if (del) errColor else dimColor
                val top = v.top.toFloat()
                val r = android.graphics.RectF(v.right + dX, top, v.right.toFloat(), v.bottom.toFloat())
                c.drawRoundRect(r, 24 * d, 24 * d, bg)
                val s = (24 * d).toInt()
                val cy = ((top + v.bottom) / 2).toInt()
                val right = v.right - (24 * d).toInt()
                if (-dX > 48 * d + s) {
                    icon.setTint(if (del) onErr else onDim)
                    icon.setBounds(right - s, cy - s / 2, right, cy + s / 2)
                    icon.draw(c)
                }
            }
            super.onChildDraw(c, rv, vh, dX, dY, state, active)
        }
    }
    androidx.recyclerview.widget.ItemTouchHelper(cb).attachToRecyclerView(b.tasksList)
}

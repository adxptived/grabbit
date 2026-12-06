@file:Suppress("TooManyFunctions")

package com.ytloader.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.R as M
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.ytloader.app.AttentionCenter
import com.ytloader.app.ChaptersHelper
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.Engine
import com.ytloader.app.Formats
import com.ytloader.app.Notifications
import com.ytloader.app.Prefs
import com.ytloader.app.R
import com.ytloader.app.Scheduler
import com.ytloader.app.Stage
import com.ytloader.app.Status
import com.ytloader.app.TaskOps
import com.ytloader.app.ThumbCache
import com.ytloader.app.Wait
import com.ytloader.app.databinding.IncludeSelectionBarBinding
import com.ytloader.app.str
import java.io.File
import java.util.UUID

internal fun MainActivity.onTaskSecondary(t: DownloadTask, anchor: View) {
    if (t.isActive || t.status == Status.PAUSED) {
        val navAnchor = if (b.navCard.visibility == View.VISIBLE) b.navCard else null
        TaskActions.cancelWithUndo(this, b.root, t, navAnchor, navBottomInset.bottom)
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
    // A phone-file conversion must never be presented as a network download.
    if (!t.isLocalJob) m.add(0, 5, 0, str(R.string.dl_skachat_snova))
    m.add(0, 6, 0, str(R.string.dl_ubrat_iz_spiska))
    if (hasFile) {
        val ext = downloadExtension(t)
        val kind = downloadKind(t)
        val isVideo = kind == 1
        val isAudio = kind == 2
        if (isVideo || isAudio) {
            if (ext != "mp3") m.add(0, 8, 0, str(R.string.conv_v_mp3))
            if (ext != "m4a" && ext != "mp3") m.add(0, 9, 0, str(R.string.conv_v_m4a))
            m.add(0, 10, 0, str(R.string.conv_vyrezat))
        }
        if (isVideo) m.add(0, 11, 0, str(R.string.conv_compress))
        if (ChaptersHelper.parseFromInfoJson(t.infoJson).isNotEmpty()) {
            m.add(0, 12, 0, str(R.string.chapters_split_menu))
        }
        if (t.isSubsJob || ext == "srt" || ext == "vtt") {
            m.add(0, 13, 0, str(R.string.subs_search_menu))
        }
        if (t.fileMissing) {
            m.add(0, 14, 0, str(R.string.integrity_relink_btn))
        }
        m.add(0, 7, 0, str(R.string.dl_udalit_fayl_s_telefona))
    }
    pm.setOnMenuItemClickListener { item ->
        handleTaskPopupAction(item.itemId, t)
        true
    }
    pm.show()
}

private fun MainActivity.handleTaskPopupAction(id: Int, t: DownloadTask) {
    when (id) {
        1 -> TaskActions.open(this, t)
        2 -> TaskActions.share(this, t)
        3 -> openTaskDetails(t.id)
        4 -> TaskActions.copyLink(this, t)
        5 -> {
            DownloadRepo.add(listOf(downloadAgain(t)), allowDuplicate = true)
            DownloadService.start(this)
        }
        6 -> DownloadRepo.remove(t.id)
        7 -> TaskActions.confirmDelete(this, t)
        else -> handleTaskPostAction(id, t)
    }
}

private fun MainActivity.handleTaskPostAction(id: Int, t: DownloadTask) {
    when (id) {
        8 -> addJob(t, "mp3", null)
        9 -> addJob(t, "m4a", null)
        10 -> askTrim(t)
        11 -> askCompress(t)
        12 -> if (!supportFragmentManager.isStateSaved) ChaptersBottomSheet.forTask(t.id).show(supportFragmentManager, "chapters_split")
        13 -> if (!supportFragmentManager.isStateSaved) {
            SubtitleSearchSheet.forSubsTask(t.id, t.resultUri).show(supportFragmentManager, "subs_search")
        }
        14 -> launchRelinkPicker(t.id)
    }
}

internal fun MainActivity.openTaskDetails(taskId: String) {
    if (isTabletMasterDetail()) {
        showDownloadsDetailPane(taskId)
        return
    }
    if (!supportFragmentManager.isStateSaved && supportFragmentManager.findFragmentByTag("task") == null) {
        TaskSheet.newInstance(taskId).show(supportFragmentManager, "task")
    }
}

private val VIDEO_EXT = setOf("mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v", "ts", "flv", "wmv", "mpg", "mpeg")
private val AUDIO_EXT = setOf("mp3", "m4a", "aac", "ogg", "oga", "opus", "flac", "wav", "wma")
private val VIDEO_QUALITY = Regex("\\b\\d{3,4}p\\b", RegexOption.IGNORE_CASE)
private val GENERIC_MIME = setOf("application/octet-stream", "binary/octet-stream", "*/*")

internal val DownloadTask.savedContentUri: Uri?
    get() = resultUri?.let(Uri::parse)?.takeIf { it.scheme == "content" && !it.authority.isNullOrBlank() }

internal val DownloadTask.hasSavedFile get() = status == Status.DONE && savedContentUri != null

internal fun downloadExtension(t: DownloadTask): String {
    val saved = File(t.savedPath.orEmpty()).extension.lowercase()
    if (saved.isNotEmpty()) return saved
    // Local jobs keep the original content URI as their source and may not have
    // savedPath populated until the post-process output is committed.
    return File(Uri.parse(t.resultUri ?: t.url).path.orEmpty()).extension.lowercase()
}

internal fun downloadMime(t: DownloadTask): String? = t.mime?.substringBefore(';')?.trim()?.lowercase()
    ?.takeIf { '/' in it && it !in GENERIC_MIME }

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

internal fun MainActivity.addJob(
    t: DownloadTask,
    job: String,
    section: String?,
    selector: String = "",
    preciseCut: Boolean = false,
) {
    val (a, b2) = section?.let { DownloadService.sectionBounds(it) } ?: (0L to 0L)
    val quality = when (job) {
        "trim" -> str(R.string.conv_fragment, formatDuration(a).ifEmpty { str(R.string.clip_default_start) }, formatDuration(b2))
        else -> jobQuality(job, selector)
    }
    val task = DownloadTask(
        url = t.resultUri ?: return,
        title = t.title,
        thumbnail = t.thumbnail,
        platform = t.platform,
        quality = quality,
        selector = selector,
        audioOnly = job == "mp3" || job == "m4a" || (job == "trim" && downloadKind(t) == 2),
        section = section,
        job = job,
        folder = t.folder,
        preciseCut = job == "trim" && preciseCut,
    )
    DownloadRepo.add(listOf(task))
    localPreviews(listOf(task))
    DownloadService.start(this)
    snack(str(R.string.conv_v_ocheredi))
}

internal fun MainActivity.askTrim(t: DownloadTask) {
    if (!supportFragmentManager.isStateSaved && supportFragmentManager.findFragmentByTag("trim_dialog") == null) {
        TrimDialogFragment.newInstance(t, durationSec = 0L).show(supportFragmentManager, "trim_dialog")
    }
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
    m.add(0, 7, 0, str(R.string.local_menu))
    m.add(0, 8, 0, str(R.string.stats_menu))
    m.add(0, 11, 0, str(R.string.subs_search_menu))
    if (list.any { it.status == Status.DONE && !it.resultUri.isNullOrBlank() }) {
        m.add(0, 9, 0, str(R.string.integrity_check_menu))
    }
    if (list.any { it.status == Status.DONE && it.fileMissing }) {
        m.add(0, 10, 0, str(R.string.integrity_clean_menu))
    }
    pm.setOnMenuItemClickListener {
        handleListMenuSelection(it.itemId, done)
        true
    }
    pm.show()
}

private fun MainActivity.handleListMenuSelection(itemId: Int, done: List<DownloadTask>) {
    when (itemId) {
        1 -> DownloadRepo.pauseAll()
        2 -> { DownloadRepo.resumeAll(); DownloadService.start(this) }
        3 -> { DownloadRepo.retryFailed(); DownloadService.start(this) }
        4 -> DownloadRepo.clearFinished()
        5 -> DownloadRepo.cancelAll()
        6 -> TaskActions.confirmDeleteAll(this, done)
        7 -> launchLocalPicker()
        8 -> openStatsSheet()
        9 -> runIntegrityScan()
        10 -> cleanMissingFilesAction()
        11 -> openSubtitleSearchSheet()
    }
}

internal fun MainActivity.switchDownloadsSection(section: String) {
    vm.downloadsSection = section
    if (section == MainViewModel.DL_SECTION_QUEUE && b.filterGroup.checkedChipId == R.id.fDone) {
        b.filterGroup.check(R.id.fAll)
    } else if (section == MainViewModel.DL_SECTION_LIBRARY && b.filterGroup.checkedChipId != R.id.fAll) {
        b.filterGroup.check(R.id.fAll)
    }
    if (section == MainViewModel.DL_SECTION_QUEUE && b.kindGroup.checkedChipId != R.id.kAny) {
        b.kindGroup.check(R.id.kAny)
    }
    renderTasks(DownloadRepo.tasks.value)
}

internal fun MainActivity.currentDownloadsFilterParams(): DownloadsFilter.Params = DownloadsFilter.Params(
    requestedSection = vm.downloadsSection,
    statusFilterId = b.filterGroup.checkedChipId,
    kindChipId = b.kindGroup.checkedChipId,
    query = historyQuery,
    historySort = Prefs.historySort,
    downloadsGrid = Prefs.downloadsGrid,
)

internal fun MainActivity.renderTasks(list: List<DownloadTask>) {
    val visible = visibleDownloadTasks(list)
    applyDownloadsModel(DownloadsFilter.compute(visible, currentDownloadsFilterParams()), visible)
}

/**
 * Список без строки, спрятанной свайпом: пока открыта шторка удаления, её не должно
 * быть в адаптере, иначе ItemTouchHelper оставит её сдвинутой с красной плашкой.
 */
internal fun MainActivity.visibleDownloadTasks(list: List<DownloadTask>): List<DownloadTask> {
    val hidden = swipedAwayTaskId ?: return list
    return list.filterNot { it.id == hidden }
}

/** Шторка после свайпа закрылась: вернуть строку на место. */
internal fun MainActivity.finishSwipeDelete() {
    swipedAwayTaskId = null
    renderTasks(DownloadRepo.tasks.value)
}

internal fun MainActivity.applyDownloadsModel(model: DownloadsFilter.Model, all: List<DownloadTask>) {
    bindSectionTabs(model, all.isEmpty())
    bindAttentionBanner(all)
    bindQueueFilterChips(model, all.isEmpty())
    bindLibraryKindChips(model)
    submitDownloadsAdapter(model)
    bindDownloadsEmptyState(model, all)
    syncDownloadsMasterDetail(model.items)
    if (vm.isSelectionMode) onTaskSelectionChanged(vm.selectedTaskIds.value)
}

private fun MainActivity.bindAttentionBanner(all: List<DownloadTask>) {
    val count = AttentionCenter.summarize(all).totalCount
    if (count <= 0) {
        b.attentionBanner.visibility = View.GONE
        return
    }
    b.attentionBanner.visibility = View.VISIBLE
    b.attentionBannerText.text = resources.getQuantityString(R.plurals.attention_banner_title, count, count)
}

private fun MainActivity.bindSectionTabs(model: DownloadsFilter.Model, empty: Boolean) {
    val inQueue = model.section == DownloadsFilter.Section.QUEUE
    b.dlSectionBar.visibility = if (empty) View.GONE else View.VISIBLE
    b.dlTabQueue.isSelected = inQueue
    b.dlTabLibrary.isSelected = !inQueue
    b.dlTabQueue.text = if (model.queueCount > 0) "${str(R.string.downloads_tab_queue)} (${model.queueCount})"
    else str(R.string.downloads_tab_queue)
    b.dlTabLibrary.text = if (model.doneCount > 0) "${str(R.string.downloads_tab_library)} (${model.doneCount})"
    else str(R.string.downloads_tab_library)
}

private fun com.google.android.material.chip.Chip.showIfCountOrChecked(count: Int, checkedId: Int) {
    visibility = if (count > 0 || id == checkedId) View.VISIBLE else View.GONE
}

private fun MainActivity.bindQueueFilterChips(model: DownloadsFilter.Model, empty: Boolean) {
    val inQueue = model.section == DownloadsFilter.Section.QUEUE
    val checkedId = b.filterGroup.checkedChipId
    b.fActive.text = countChipLabel(model.activeCount, R.string.dl_aktivnye, R.string.dl_aktivnye_2)
    b.fScheduled.text = countChipLabel(model.scheduledCount, R.string.downloads_filter_scheduled, R.string.downloads_filter_scheduled_2)
    b.fDone.text = countChipLabel(model.doneCount, R.string.dl_gotovye, R.string.dl_gotovye_2)
    b.fFailed.text = countChipLabel(model.failedCount, R.string.downloads_stopped_count, R.string.downloads_stopped)
    b.fDone.visibility = View.GONE
    b.fActive.showIfCountOrChecked(model.activeCount, checkedId)
    b.fScheduled.showIfCountOrChecked(model.scheduledCount, checkedId)
    b.fFailed.showIfCountOrChecked(model.failedCount, checkedId)
    val categories = listOf(model.activeCount, model.scheduledCount, model.failedCount).count { it > 0 }
    val showChips = !empty && inQueue && (categories >= 2 || checkedId != R.id.fAll)
    b.filterScroll.visibility = if (showChips) View.VISIBLE else View.GONE
    b.filterGroup.visibility = if (showChips) View.VISIBLE else View.GONE
}

private fun MainActivity.bindLibraryKindChips(model: DownloadsFilter.Model) {
    b.viewBtn.visibility = if (model.hasGallery) View.VISIBLE else View.GONE
    b.kindGroup.visibility = if (model.showKinds) View.VISIBLE else View.GONE
    b.kVideo.visibility = if (1 in model.kinds) View.VISIBLE else View.GONE
    b.kAudio.visibility = if (2 in model.kinds) View.VISIBLE else View.GONE
    b.kFile.visibility = if (3 in model.kinds) View.VISIBLE else View.GONE
    b.kVideo.text = countChipLabel(model.kinds[1] ?: 0, R.string.dl_vid, R.string.dl_vid_2)
    b.kAudio.text = countChipLabel(model.kinds[2] ?: 0, R.string.dl_zvuk_f, R.string.dl_zvuk_f_2)
    b.kFile.text = countChipLabel(model.kinds[3] ?: 0, R.string.dl_fayly, R.string.dl_fayly_2)
    if (model.resetKindToAny) b.kindGroup.check(R.id.kAny)
}

private fun MainActivity.countChipLabel(count: Int, countRes: Int, plainRes: Int): String =
    if (count > 0) str(countRes, count) else str(plainRes)

private fun MainActivity.submitDownloadsAdapter(model: DownloadsFilter.Model) {
    if (model.gallery) {
        if (b.tasksList.adapter !== gridAdapter) {
            b.tasksList.adapter = gridAdapter
            val columns = ((WindowBounds.widthDp(this) - 32) / 145).coerceIn(1, 5)
            b.tasksList.layoutManager = GridLayoutManager(this, columns)
        }
        gridAdapter.submit(model.items)
    } else {
        if (b.tasksList.adapter !== tasksAdapter) {
            b.tasksList.adapter = tasksAdapter
            b.tasksList.layoutManager = LinearLayoutManager(this)
        }
        tasksAdapter.submitList(model.items.ifEmpty { null }) {
            pendingListState?.let { st ->
                if (tasksAdapter.itemCount > 0) {
                    b.tasksList.layoutManager?.onRestoreInstanceState(st)
                    pendingListState = null
                }
            }
        }
    }
    b.viewBtn.setIconResource(if (model.gallery) R.drawable.ic_view_list else R.drawable.ic_view_grid)
    b.viewBtn.contentDescription = str(if (model.gallery) R.string.dl_vid_spisok else R.string.dl_vid_setka)
}

private fun MainActivity.bindDownloadsEmptyState(model: DownloadsFilter.Model, all: List<DownloadTask>) {
    val q = historyQuery
    val isEmpty = model.items.isEmpty()
    b.emptyBox.visibility = if (isEmpty) View.VISIBLE else View.GONE
    b.downloadsBody.visibility = if (isEmpty) View.GONE else View.VISIBLE
    b.emptyFindBtn.visibility = if (all.isEmpty() || model.canReset) View.VISIBLE else View.GONE
    b.emptyFindBtn.text = str(if (model.canReset) R.string.dl_reset_filters else R.string.ui_main_nayti_video)
    b.emptyFindBtn.setIconResource(if (model.canReset) R.drawable.ic_close else R.drawable.ic_search)
    b.emptyTitle.text = when {
        all.isEmpty() -> str(R.string.ui_main_poka_pusto)
        q.isNotEmpty() -> str(R.string.dl_po_zaprosu_nichego_net, q)
        else -> str(R.string.dl_v_etoy_kategorii_nichego)
    }
    b.emptyText.visibility = if (all.isEmpty()) View.VISIBLE else View.GONE
}

// ---------- Мультивыбор и контекстная панель (X-09) ----------

internal fun MainActivity.onTaskSelectionChanged(ids: Set<String>) {
    tasksAdapter.updateSelection(ids)
    gridAdapter.updateSelection(ids)
    if (ids.isEmpty()) {
        selectionBarB?.selectionBar?.visibility = View.GONE
        return
    }
    val sb = selectionBar()
    sb.selectionBar.visibility = View.VISIBLE
    sb.selCount.text = str(R.string.downloads_selected_n, ids.size)
    val chosen = DownloadRepo.tasks.value.filter { it.id in ids }
    sb.selPauseBtn.visibility = if (chosen.any { it.isActive }) View.VISIBLE else View.GONE
    sb.selResumeBtn.visibility = if (chosen.any { it.status == Status.PAUSED }) View.VISIBLE else View.GONE
    sb.selRetryBtn.visibility = if (chosen.any { it.status == Status.ERROR || it.status == Status.CANCELED }) View.VISIBLE else View.GONE
    sb.selShareBtn.visibility = if (chosen.any { it.hasSavedFile }) View.VISIBLE else View.GONE
    sb.selDeleteBtn.visibility = if (chosen.isNotEmpty()) View.VISIBLE else View.GONE
}

internal fun MainActivity.setupSelectionBarActions(sb: IncludeSelectionBarBinding) {
    sb.selCloseBtn.setOnClickListener { vm.clearTaskSelection() }
    sb.selAllBtn.setOnClickListener {
        val visible = if (b.tasksList.adapter === gridAdapter) gridAdapter.currentList else tasksAdapter.currentList
        val visibleIds = visible.mapTo(LinkedHashSet()) { it.id }
        val cur = vm.selectedTaskIds.value
        val next = if (visibleIds.isNotEmpty() && visibleIds.all { it in cur }) cur - visibleIds else cur + visibleIds
        vm.setSelectedTasks(next)
    }
    sb.selPauseBtn.setOnClickListener {
        selectedTasksFromRepo().filter { it.isActive }.forEach { DownloadRepo.pause(it.id) }
        vm.clearTaskSelection()
    }
    sb.selResumeBtn.setOnClickListener {
        selectedTasksFromRepo().filter { it.status == Status.PAUSED }.forEach { DownloadRepo.resume(it.id) }
        DownloadService.start(this)
        vm.clearTaskSelection()
    }
    sb.selRetryBtn.setOnClickListener {
        selectedTasksFromRepo().filter { it.status == Status.ERROR || it.status == Status.CANCELED }
            .forEach { DownloadRepo.resume(it.id) }
        DownloadService.start(this)
        vm.clearTaskSelection()
    }
    sb.selShareBtn.setOnClickListener {
        TaskActions.shareMultiple(this, selectedTasksFromRepo())
    }
    sb.selDeleteBtn.setOnClickListener {
        val chosen = selectedTasksFromRepo()
        val withFiles = chosen.filter { it.hasSavedFile }
        val nonFiles = chosen.filter { !it.hasSavedFile }
        nonFiles.forEach { DownloadRepo.remove(it.id) }
        if (withFiles.isNotEmpty()) TaskActions.confirmDeleteAll(this, withFiles)
        vm.clearTaskSelection()
    }
}

private fun MainActivity.selectedTasksFromRepo(): List<DownloadTask> {
    val ids = vm.selectedTaskIds.value
    return DownloadRepo.tasks.value.filter { it.id in ids }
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
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(b.historySearch, 0)
        } else {
            b.historySearch.setText("")
            b.historySearchLayout.visibility = View.GONE
            hideKeyboard()
        }
    }
    b.historySearch.addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
        override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
        override fun afterTextChanged(e: android.text.Editable?) {
            historyQuery = e?.toString()?.trim().orEmpty()
            renderTasks(DownloadRepo.tasks.value)
        }
    })
    b.historySearch.setOnEditorActionListener { _, _, _ -> hideKeyboard(); true }
    b.sortBtn.setOnClickListener { showDownloadsSort(it) }
}

private fun MainActivity.showDownloadsSort(v: View) {
        val items = listOf(
            "new" to str(R.string.dl_snachala_novye),
            "old" to str(R.string.dl_snachala_starye),
            "name" to str(R.string.dl_po_nazvaniyu),
            "size" to str(R.string.dl_po_razmeru),
        )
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

internal fun MainActivity.order(s: Status) = when (s) {
    Status.RUNNING -> 0
    Status.QUEUED -> 1
    Status.PAUSED -> 2
    else -> 3
}

internal fun MainActivity.renderPanel(list: List<DownloadTask>) {
    renderMiniBar(list)
    val activeNow = list.count { it.isActive || it.status == Status.ERROR }
    b.navBadge.text = if (activeNow > 9) "9+" else activeNow.toString()
    b.navBadge.visibility = if (activeNow > 0) View.VISIBLE else View.GONE
    b.navDownloads.contentDescription = if (activeNow > 0) str(R.string.downloads_badge_description, activeNow) else str(R.string.dl_zagruzki)
    if (activeNow > 0) {
        b.navRail.getOrCreateBadge(R.id.nav_downloads).apply {
            isVisible = true
            number = activeNow
            maxCharacterCount = 2
        }
    } else {
        b.navRail.removeBadge(R.id.nav_downloads)
    }

    val running = list.filter { it.status == Status.RUNNING }
    val queued = list.count { it.status == Status.QUEUED }
    val paused = list.count { it.status == Status.PAUSED }
    val active = running.size + queued
    if (active + paused <= 1) {
        b.statusPanel.visibility = View.GONE
        return
    }
    b.statusPanel.visibility = View.VISIBLE
    if (active == 0) {
        renderPausedPanel(list, paused)
        return
    }
    val avg = DownloadService.summaryProgress(running)
    val speed = running.sumOf { it.speedBps }
    val eta = if (running.all { it.eta > 0 }) running.maxOfOrNull { it.eta } ?: 0L else 0L
    b.panelTitle.text = buildString {
        append(when {
            running.isEmpty() -> str(R.string.downloads_queued_count, queued)
            running.size == 1 -> running[0].title
            running.any { it.isLocalJob } -> str(R.string.downloads_running_count, running.size)
            else -> str(R.string.dl_zagruzhaetsya, running.size)
        })
        if (queued > 0 && running.isNotEmpty()) append(str(R.string.dl_esche, queued))
    }
    b.panelSub.text = when {
        running.isEmpty() -> if (list.any { it.status == Status.QUEUED && it.isLocalJob } || Engine.state.value is Engine.State.Ready) str(R.string.dl_zapusk) else str(R.string.dl_zhdu_zapuska_dvizhka)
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

private fun MainActivity.renderPausedPanel(list: List<DownloadTask>, paused: Int) {
    b.panelTitle.text = str(R.string.dl_na_pauze, paused)
    b.panelSub.text = str(R.string.dl_nazhmite_prodolzhit_chtoby_dokachat)
    b.panelPercent.text = ""
    b.panelProgress.setMode(false)
    b.panelProgress.setProgressCompat(list.filter { it.status == Status.PAUSED }.map { it.progress }.average().toInt(), false)
    b.panelPauseBtn.text = str(R.string.adapter_prodolzhit)
    b.panelPauseBtn.setIconResource(R.drawable.ic_play)
    b.panelPauseBtn.setOnClickListener { DownloadRepo.resumeAll(); DownloadService.start(this) }
}

internal fun MainActivity.announceFinished(list: List<DownloadTask>) {
    if (!DownloadRepo.loaded.value) return
    val done = list.filter { it.status == Status.DONE }.map { it.id }.toSet()
    val prev = knownDone
    knownDone = done
    if (prev == null) return
    val fresh = list.filter { it.id in done && it.id !in prev }
    fresh.lastOrNull()?.let { t ->
        snackbar(str(if (t.isLocalJob) R.string.downloads_processed else R.string.dl_skachano, t.title.take(40)), Snackbar.LENGTH_LONG)
            .setAction(str(R.string.adapter_otkryt)) { TaskActions.open(this, t) }
            .show()
    }
}

internal fun MainActivity.renderMiniBar(list: List<DownloadTask>) {
    val running = list.filter { it.status == Status.RUNNING }
    val queued = list.count { it.status == Status.QUEUED }
    val onHome = currentTab == R.id.nav_home && !isPlaylistScreen()
    val show = onHome && !imeVisible && (running.isNotEmpty() || queued > 0)
    if (!show) {
        b.miniBar.visibility = View.GONE
        updateHomeBottomPadding()
        syncActiveSnackbarAnchor()
        return
    }
    animateMiniBarIn()
    val t = running.firstOrNull() ?: list.firstOrNull { it.status == Status.QUEUED } ?: return
    b.miniThumb.showThumb(ThumbCache.model(t), t.id)
    b.miniTitle.text = if (running.size > 1) str(if (running.any { it.isLocalJob }) R.string.downloads_running_count else R.string.dl_zagruzhaetsya, running.size) else t.title
    val extraCount = running.size - 1 + queued
    val extra = if (extraCount > 0 && running.size <= 1) str(R.string.dl_esche, extraCount) else ""
    b.miniSub.text = Notifications.taskLine(t, withPercent = false).ifEmpty { t.message }
        .replaceFirstChar { it.titlecase() } + extra
    val avg = DownloadService.summaryProgress(running)
    b.miniPercent.text = avg?.let { "%.0f%%".format(it) }.orEmpty()
    b.miniProgress.setMode(avg == null)
    if (avg != null) b.miniProgress.setProgressCompat(avg.toInt(), true)
    updateHomeBottomPadding()
    syncActiveSnackbarAnchor()
}

private fun MainActivity.animateMiniBarIn() {
    if (b.miniBar.visibility == View.VISIBLE) return
    val dur = Motion.duration(this, 240L)
    b.miniBar.visibility = View.VISIBLE
    if (dur <= 0L) {
        b.miniBar.translationY = 0f
        b.miniBar.scaleX = 1f
        b.miniBar.scaleY = 1f
        b.miniBar.alpha = 1f
        return
    }
    b.miniBar.translationY = 0f
    b.miniBar.scaleX = 0.96f
    b.miniBar.scaleY = 0.96f
    b.miniBar.alpha = 0f
    b.miniBar.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(dur)
        .setInterpolator(DecelerateInterpolator(1.8f)).start()
}

internal fun MainActivity.setupSwipe() {
    val d = resources.displayMetrics.density
    val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    val icon = ContextCompat.getDrawable(this, R.drawable.ic_delete)!!.mutate()
    val errColor = MaterialColors.getColor(b.tasksList, M.attr.colorError)
    val onErr = MaterialColors.getColor(b.tasksList, M.attr.colorOnError)
    val dimColor = MaterialColors.getColor(b.tasksList, M.attr.colorSurfaceVariant)
    val onDim = MaterialColors.getColor(b.tasksList, M.attr.colorOnSurfaceVariant)

    fun taskAt(holder: RecyclerView.ViewHolder): DownloadTask? {
        val pos = holder.bindingAdapterPosition
        return when (val adapter = holder.bindingAdapter) {
            is GridAdapter -> adapter.currentList.getOrNull(pos)
            is TasksAdapter -> adapter.currentList.getOrNull(pos)
            else -> null
        }
    }
    fun deletable(t: DownloadTask?) = t?.hasSavedFile == true
    fun removable(t: DownloadTask?) = t != null && (t.status == Status.ERROR || t.status == Status.CANCELED)
    fun reorderable(t: DownloadTask?) = t != null && t.status == Status.QUEUED && !t.isScheduled

    val cb = object : ItemTouchHelper.SimpleCallback(
        ItemTouchHelper.UP or ItemTouchHelper.DOWN,
        ItemTouchHelper.START,
    ) {
        override fun getMovementFlags(rv: RecyclerView, vh: RecyclerView.ViewHolder): Int {
            if (vm.isSelectionMode) return 0
            val t = taskAt(vh)
            val drag = if (rv.adapter === tasksAdapter && reorderable(t)) ItemTouchHelper.UP or ItemTouchHelper.DOWN else 0
            val swipe = if (deletable(t) || removable(t)) ItemTouchHelper.START else 0
            return makeMovementFlags(drag, swipe)
        }

        override fun onMove(rv: RecyclerView, a: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
            val from = taskAt(a) ?: return false
            val to = taskAt(target) ?: return false
            if (!reorderable(from) || !reorderable(to)) return false
            return DownloadRepo.reorderQueued(from.id, to.id)
        }

        override fun getSwipeThreshold(vh: RecyclerView.ViewHolder) = 0.4f

        override fun onSwiped(vh: RecyclerView.ViewHolder, dir: Int) {
            val item = taskAt(vh) ?: return
            val t = DownloadRepo.get(item.id) ?: run {
                // Строки уже нет — список обновится сам, ItemTouchHelper снимет плашку,
                // когда элемент отвяжется от RecyclerView.
                return
            }
            b.tasksList.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (deletable(t)) {
                // Свайп уже увёл строку за край: ItemTouchHelper держит её как pending cleanup,
                // пока адаптер не уберёт элемент (иначе красная плашка залипает навсегда).
                // Прячем строку из списка, а при отмене шторки возвращаем на место.
                swipedAwayTaskId = t.id
                renderTasks(DownloadRepo.tasks.value)
                TaskActions.confirmDeleteSwiped(this@setupSwipe, t)
            } else if (removable(t)) {
                DownloadRepo.remove(t.id)
                snackbar(str(R.string.del_ubrano_iz_spiska), Snackbar.LENGTH_LONG)
                    .setAction(str(R.string.del_vernut)) { DownloadRepo.restore(t) }
                    .show()
            } else {
                // Свайп не должен был сработать, но на всякий случай возвращаем карточку.
                vh.itemView.translationX = 0f
            }
        }

        override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
            super.clearView(recyclerView, viewHolder)
            // Страховка: после свайпа/перетаскивания не оставляем строку сдвинутой.
            viewHolder.itemView.translationX = 0f
            viewHolder.itemView.translationY = 0f
        }

        override fun onChildDraw(
            c: Canvas,
            rv: RecyclerView,
            vh: RecyclerView.ViewHolder,
            dX: Float,
            dY: Float,
            state: Int,
            active: Boolean,
        ) {
            val v = vh.itemView
            if (dX != 0f) {
                val del = deletable(taskAt(vh))
                bg.color = if (del) errColor else dimColor
                val top = v.top.toFloat()
                val bottom = v.bottom.toFloat()
                val r = if (dX < 0) RectF(v.right + dX, top, v.right.toFloat(), bottom)
                else RectF(v.left.toFloat(), top, v.left + dX, bottom)
                c.drawRoundRect(r, 24 * d, 24 * d, bg)
                val s = (24 * d).toInt()
                val cy = ((top + bottom) / 2).toInt()
                if (kotlin.math.abs(dX) > 48 * d + s) {
                    icon.setTint(if (del) onErr else onDim)
                    if (dX < 0) {
                        val right = v.right - (24 * d).toInt()
                        icon.setBounds(right - s, cy - s / 2, right, cy + s / 2)
                    } else {
                        val left = v.left + (24 * d).toInt()
                        icon.setBounds(left, cy - s / 2, left + s, cy + s / 2)
                    }
                    icon.draw(c)
                }
            }
            super.onChildDraw(c, rv, vh, dX, dY, state, active)
        }
    }
    ItemTouchHelper(cb).attachToRecyclerView(b.tasksList)
}

internal fun MainActivity.moveQueuedByStep(task: DownloadTask, step: Int) {
    val queued = tasksAdapter.currentList.filter { it.status == Status.QUEUED && !it.isScheduled }
    val idx = queued.indexOfFirst { it.id == task.id }
    val target = queued.getOrNull(idx + step) ?: return
    DownloadRepo.reorderQueued(task.id, target.id)
}

internal fun downloadAgain(t: DownloadTask): DownloadTask = t.copy(
    id = UUID.randomUUID().toString(),
    status = Status.QUEUED,
    stage = Stage.WAITING,
    progress = 0f,
    partProgress = 0f,
    part = 0,
    parts = 1,
    message = str(R.string.dl_v_ocheredi),
    error = null,
    createdAt = System.currentTimeMillis(),
    startedAt = 0,
    finishedAt = 0,
    resultUri = null,
    savedPath = null,
    fileSize = 0,
    downloaded = 0,
    total = 0,
    actual = null,
    mime = null,
    allowMetered = false,
    startAt = 0,
    wait = Wait.QUEUE,
    speed = "",
    speedBps = 0,
    eta = 0,
    fragment = "",
    connections = 0,
    sequentialBatch = null,
    noSubs = false,
    availableHeights = emptyList(),
    attempt = 0,
    pendingDest = null,
    savingSource = null,
    interruptedResume = false,
)

internal fun MainActivity.setupDownloadsInputs() {
    b.downloadsTools.setOnClickListener { anchor ->
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, R.string.ui_main_poisk_po_zagruzkam)
            menu.add(0, 2, 1, R.string.ui_main_sortirovka)
            if (b.viewBtn.visibility == View.VISIBLE) menu.add(0, 3, 2, b.viewBtn.contentDescription)
            menu.add(0, 4, 3, R.string.ui_main_deystviya)
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> b.searchBtn.performClick()
                    2 -> showDownloadsSort(anchor)
                    3 -> b.viewBtn.performClick()
                    4 -> showListMenu(anchor)
                }
                true
            }
            show()
        }
    }
    b.attentionBanner.setOnClickListener { openAttentionCenterSheet() }
    b.attentionBannerBtn.setOnClickListener { openAttentionCenterSheet() }
    setupHistoryTools()
    b.dlTabQueue.setOnClickListener { switchDownloadsSection(MainViewModel.DL_SECTION_QUEUE) }
    b.dlTabLibrary.setOnClickListener { switchDownloadsSection(MainViewModel.DL_SECTION_LIBRARY) }
    b.filterGroup.setOnCheckedStateChangeListener { _, _ -> renderTasks(DownloadRepo.tasks.value) }
    b.kindGroup.setOnCheckedStateChangeListener { _, _ -> renderTasks(DownloadRepo.tasks.value) }
    b.statusPanel.setOnClickListener { openActiveTaskSheet() }
    b.miniBar.setOnClickListener { openTab(R.id.nav_downloads) }
    b.emptyFindBtn.setOnClickListener { onEmptyActionClick() }
    b.panelCancelBtn.setOnClickListener { confirmCancelAll() }
}

private fun MainActivity.openActiveTaskSheet() {
    val list = DownloadRepo.tasks.value
    val target = list.firstOrNull { it.status == Status.RUNNING }
        ?: list.firstOrNull { it.status == Status.QUEUED }
        ?: list.firstOrNull { it.status == Status.PAUSED }
    if (target != null) openTaskDetails(target.id)
}

private fun MainActivity.onEmptyActionClick() {
    if (DownloadRepo.tasks.value.isEmpty()) {
        openTab(R.id.nav_home)
        b.urlInput.requestFocus()
        return
    }
    b.historySearch.setText("")
    b.filterGroup.check(R.id.fAll)
    b.kindGroup.check(R.id.kAny)
    hideKeyboard()
    renderTasks(DownloadRepo.tasks.value)
}

private fun MainActivity.confirmCancelAll() {
    MaterialAlertDialogBuilder(this)
        .setTitle(str(R.string.main_otmenit_vse_zagruzki))
        .setPositiveButton(str(R.string.dl_otmenit_vse)) { _, _ -> DownloadRepo.cancelAll() }
        .setNegativeButton(str(R.string.main_net), null)
        .show()
}

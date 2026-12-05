package com.ytloader.app.ui

import com.ytloader.app.DownloadTask
import com.ytloader.app.R
import com.ytloader.app.Status

/**
 * Чистая фильтрация, разделение «Очередь / Библиотека» и сортировка загрузок (P-04, X-05, X-08).
 * Вычисляется на Dispatchers.Default для плавной прокрутки при частых тиках прогресса.
 */
internal object DownloadsFilter {

    enum class Section { QUEUE, LIBRARY }

    data class Params(
        val requestedSection: String,
        val statusFilterId: Int,
        val kindChipId: Int,
        val query: String,
        val historySort: String,
        val downloadsGrid: Boolean,
    )

    data class Model(
        val section: Section,
        val activeCount: Int,
        val scheduledCount: Int,
        val doneCount: Int,
        val failedCount: Int,
        val queueCount: Int,
        val hasGallery: Boolean,
        val gallery: Boolean,
        val kinds: Map<Int, Int>,
        val showKinds: Boolean,
        val resetKindToAny: Boolean,
        val items: List<DownloadTask>,
        val canReset: Boolean,
    )

    fun compute(list: List<DownloadTask>, p: Params): Model {
        val queueList = list.filter { it.status != Status.DONE }
        val doneListAll = list.filter { it.status == Status.DONE }
        val section = resolveSection(p, queueList.isNotEmpty(), doneListAll.isNotEmpty())
        val allowLibrary = allowsLibraryFilters(section, p.statusFilterId)
        val gallery = allowLibrary && p.downloadsGrid && doneListAll.any { it.hasSavedFile }
        val doneForKinds = if (gallery) doneListAll.filter { it.hasSavedFile } else doneListAll
        val kinds = doneForKinds.groupingBy { downloadKind(it) }.eachCount()
        val showKinds = allowLibrary && kinds.size > 1
        val kindPick = kindCode(p.kindChipId)
        val sorted = applyFilters(list, p, section, gallery, showKinds, kindPick, kinds)

        return Model(
            section = section,
            activeCount = list.count { (it.isActive && !it.isScheduled) || it.status == Status.PAUSED },
            scheduledCount = list.count { it.isScheduled },
            doneCount = doneListAll.size,
            failedCount = list.count { it.status == Status.ERROR || it.status == Status.CANCELED },
            queueCount = queueList.size,
            hasGallery = allowLibrary && doneListAll.any { it.hasSavedFile },
            gallery = gallery,
            kinds = kinds,
            showKinds = showKinds,
            resetKindToAny = allowLibrary && doneForKinds.isNotEmpty() && kindPick != 0 && (!showKinds || kindPick !in kinds),
            items = sorted,
            canReset = computeCanReset(list.isNotEmpty(), p, section, showKinds, kindPick, kinds),
        )
    }

    private fun allowsLibraryFilters(section: Section, statusFilterId: Int): Boolean =
        section == Section.LIBRARY && statusFilterId != R.id.fActive &&
            statusFilterId != R.id.fFailed && statusFilterId != R.id.fScheduled

    private fun kindCode(chipId: Int): Int = when (chipId) {
        R.id.kVideo -> 1
        R.id.kAudio -> 2
        R.id.kFile -> 3
        else -> 0
    }

    private fun applyFilters(
        list: List<DownloadTask>,
        p: Params,
        section: Section,
        gallery: Boolean,
        showKinds: Boolean,
        kindPick: Int,
        kinds: Map<Int, Int>,
    ): List<DownloadTask> {
        val base = filterByStatus(list, section, p.statusFilterId)
        val visible = if (gallery) base.filter { it.hasSavedFile } else base
        val byKind = if (showKinds && kindPick in kinds) {
            visible.filter { it.status == Status.DONE && downloadKind(it) == kindPick }
        } else {
            visible
        }
        val searched = if (p.query.isEmpty()) byKind else byKind.filter { matchesQuery(it, p.query) }
        return searched.sortedWith(comparator(p.historySort))
    }

    private fun computeCanReset(
        hasItems: Boolean,
        p: Params,
        section: Section,
        showKinds: Boolean,
        kindPick: Int,
        kinds: Map<Int, Int>,
    ): Boolean {
        if (!hasItems) return false
        val statusFiltered = p.statusFilterId != R.id.fAll && !(section == Section.LIBRARY && p.statusFilterId == R.id.fDone)
        return p.query.isNotEmpty() || statusFiltered || (showKinds && kindPick in kinds)
    }

    private fun resolveSection(p: Params, hasQueue: Boolean, hasDone: Boolean): Section = when (p.statusFilterId) {
        R.id.fActive, R.id.fScheduled, R.id.fFailed -> Section.QUEUE
        R.id.fDone -> Section.LIBRARY
        else -> when (p.requestedSection) {
            MainViewModel.DL_SECTION_QUEUE -> Section.QUEUE
            MainViewModel.DL_SECTION_LIBRARY -> Section.LIBRARY
            else -> if (!hasQueue && hasDone) Section.LIBRARY else Section.QUEUE
        }
    }

    private fun filterByStatus(list: List<DownloadTask>, section: Section, statusFilterId: Int): List<DownloadTask> = when (statusFilterId) {
        R.id.fActive -> list.filter { (it.isActive && !it.isScheduled) || it.status == Status.PAUSED }
        R.id.fScheduled -> list.filter { it.isScheduled }
        R.id.fDone -> list.filter { it.status == Status.DONE }
        R.id.fFailed -> list.filter { it.status == Status.ERROR || it.status == Status.CANCELED }
        else -> if (section == Section.LIBRARY) list.filter { it.status == Status.DONE }
        else list.filter { it.status != Status.DONE }
    }

    private fun matchesQuery(t: DownloadTask, q: String): Boolean =
        t.title.contains(q, true) ||
            t.platform.contains(q, true) ||
            t.quality.contains(q, true) ||
            t.actual?.contains(q, true) == true ||
            t.savedPath?.substringAfterLast('/')?.contains(q, true) == true

    private fun comparator(historySort: String): Comparator<DownloadTask> {
        val byActive = compareBy<DownloadTask> { taskOrder(it.status) }
        return when (historySort) {
            "old" -> byActive.thenBy { it.createdAt }
            "name" -> byActive.thenBy(String.CASE_INSENSITIVE_ORDER) { it.title }
            "size" -> byActive.thenByDescending { it.fileSize.takeIf { s -> s > 0 } ?: it.total }
            else -> byActive.thenByDescending { it.createdAt }
        }
    }

    private fun taskOrder(s: Status): Int = when (s) {
        Status.RUNNING -> 0
        Status.QUEUED -> 1
        Status.PAUSED -> 2
        else -> 3
    }
}

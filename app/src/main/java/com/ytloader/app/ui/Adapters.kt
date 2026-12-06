package com.ytloader.app.ui

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.google.android.material.R as M
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.Entry
import com.ytloader.app.Formats
import com.ytloader.app.R
import com.ytloader.app.Stage
import com.ytloader.app.Status
import com.ytloader.app.databinding.ItemEntryBinding
import com.ytloader.app.databinding.ItemGridBinding
import com.ytloader.app.databinding.ItemTaskActiveBinding
import com.ytloader.app.databinding.ItemTaskBinding
import com.ytloader.app.str

fun formatDuration(sec: Long): String {
    if (sec <= 0) return ""
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/**
 * Список эпизодов плейлиста / сериала с неизменяемым состоянием (N-06, N-20, N-21):
 * отметки хранятся отдельно в Set<String> (ViewModel), а не в кэшируемом объекте Entry.
 */
class EntriesAdapter(
    private var items: List<Entry>,
    private var selectedUrls: Set<String> = emptySet(),
    private val onToggle: (Entry) -> Unit,
    private val onRetrySeason: (Entry) -> Unit = {},
) : RecyclerView.Adapter<EntriesAdapter.VH>() {

    class VH(val b: ItemEntryBinding) : RecyclerView.ViewHolder(b.root)

    fun update(newItems: List<Entry>, newSelectedUrls: Set<String>) {
        val oldItems = items
        val oldSelected = selectedUrls
        items = newItems
        selectedUrls = newSelectedUrls
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = oldItems.size
            override fun getNewListSize() = newItems.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int) = oldItems[oldPos].url == newItems[newPos].url
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean {
                val old = oldItems[oldPos]
                val new = newItems[newPos]
                return old == new && (old.url in oldSelected) == (new.url in newSelectedUrls)
            }
        })
        diff.dispatchUpdatesTo(this)
    }

    fun updateSelection(newSelectedUrls: Set<String>) {
        val oldSelected = selectedUrls
        if (oldSelected == newSelectedUrls) return
        selectedUrls = newSelectedUrls
        items.forEachIndexed { idx, entry ->
            if ((entry.url in oldSelected) != (entry.url in newSelectedUrls)) {
                notifyItemChanged(idx)
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemEntryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val e = items[position]
        h.b.title.text = when {
            e.failedSeason -> e.title
            e.seasonNo > 0 -> str(R.string.home_sezon_seriya, e.seasonNo, e.episodeNo, e.title)
            e.episodeNo > 0 -> "${e.episodeNo}. ${e.title}"
            else -> "${position + 1}. ${e.title}"
        }
        bindSubtitleAndAvailability(h, e)
        if (e.failedSeason) {
            h.b.check.visibility = View.INVISIBLE
            h.b.duration.visibility = View.GONE
            h.b.entryRetryBtn.visibility = View.VISIBLE
            h.b.entryRetryBtn.setOnClickListener { onRetrySeason(e) }
            h.b.root.setOnClickListener { onRetrySeason(e) }
        } else {
            h.b.check.visibility = View.VISIBLE
            h.b.check.isChecked = e.url in selectedUrls
            h.b.entryRetryBtn.visibility = View.GONE
            val d = formatDuration(e.duration)
            h.b.duration.text = d
            h.b.duration.visibility = if (d.isEmpty()) View.GONE else View.VISIBLE
            h.b.thumb.showThumb(e.thumbnail, e.url)
            h.b.root.setOnClickListener { onToggle(e) }
        }
    }

    private fun bindSubtitleAndAvailability(h: VH, e: Entry) {
        val sub = when {
            e.failedSeason -> e.seasonError ?: str(R.string.playlist_season_failed)
            e.availability == "subscriber_only" -> str(R.string.entry_restricted_subs)
            e.availability == "premium_only" -> str(R.string.entry_restricted_premium)
            e.availability == "needs_auth" -> str(R.string.entry_restricted_auth)
            else -> null
        }
        h.b.entrySub.text = sub
        h.b.entrySub.visibility = if (sub.isNullOrEmpty()) View.GONE else View.VISIBLE
        if (sub != null) {
            val ctx = h.b.entrySub.context
            h.b.entrySub.setTextColor(
                ContextCompat.getColor(ctx, if (e.failedSeason) R.color.c_error else R.color.c_warning),
            )
        }
    }
}

/** Список загрузок с поддержкой мультивыбора (X-09) и контекстных описаний доступности (§8.3). */
class TasksAdapter(
    private val onPrimary: (DownloadTask) -> Unit,
    private val onSecondary: (DownloadTask, View) -> Unit,
    private val onClick: (DownloadTask) -> Unit,
    private val onToggleSelect: (DownloadTask) -> Unit = {},
    private val onMoveQueued: (DownloadTask, Int) -> Unit = { _, _ -> },
) : ListAdapter<DownloadTask, TasksAdapter.VH>(DIFF) {

    sealed class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        var upActionId = View.NO_ID
        var downActionId = View.NO_ID
    }

    class CompactVH(val b: ItemTaskBinding) : VH(b.root)
    class ActiveVH(val b: ItemTaskActiveBinding) : VH(b.root)

    var selectionMode: Boolean = false
        private set
    var selectedIds: Set<String> = emptySet()
        private set

    fun updateSelection(ids: Set<String>) {
        val oldMode = selectionMode
        val oldIds = selectedIds
        selectionMode = ids.isNotEmpty()
        selectedIds = ids
        if ((oldMode != selectionMode || oldIds != ids) && itemCount > 0) {
            notifyItemRangeChanged(0, itemCount)
        }
    }

    private var queueSource: List<DownloadTask>? = null
    private var queuePositions: Map<String, Int> = emptyMap()
    private var queueSize = 0

    private fun queuePosition(t: DownloadTask): Pair<Int, Int> {
        val list = currentList
        if (queueSource !== list) {
            val queue = list.filter { it.status == Status.QUEUED && !it.isScheduled && it.wait == com.ytloader.app.Wait.QUEUE }
                .sortedBy { it.createdAt }
            queueSource = list
            queuePositions = queue.withIndex().associate { (i, task) -> task.id to i }
            queueSize = queue.size
        }
        return (queuePositions[t.id] ?: -1) to queueSize
    }

    override fun getItemViewType(position: Int): Int = if (isHeroCard(getItem(position))) TYPE_ACTIVE else TYPE_COMPACT

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_ACTIVE) {
            ActiveVH(ItemTaskActiveBinding.inflate(inflater, parent, false))
        } else {
            CompactVH(ItemTaskBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(h: VH, position: Int, payloads: MutableList<Any>) {
        val t = getItem(position)
        if (payloads.isNotEmpty() && payloads.all { it === PROGRESS }) {
            when (h) {
                is ActiveVH -> bindActiveProgress(h.b, t)
                is CompactVH -> bindCompactProgress(h.b, t)
            }
        } else {
            onBindViewHolder(h, position)
        }
    }

    private fun bindActiveProgress(b: ItemTaskActiveBinding, t: DownloadTask) {
        b.stateBadge.text = activeStageBadge(t)
        val pct = if (t.progress > 0f) "%.0f%%".format(t.progress) else ""
        b.activePercent.text = pct
        b.activePercent.visibility = if (pct.isEmpty()) View.GONE else View.VISIBLE
        TaskSteps.apply(b.steps, t)
        val (status, details) = statusPair(t)
        b.status.text = status
        b.details.text = details
        b.details.visibility = if (details.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun bindCompactProgress(b: ItemTaskBinding, t: DownloadTask) {
        b.stateBadge.visibility = if (t.status == Status.CANCELED) View.GONE else View.VISIBLE
        b.stateBadge.text = stateBadgeLabel(t)
        val (status, details) = statusPair(t)
        b.status.text = status
        b.details.text = details
        b.details.visibility = if (details.isEmpty()) View.GONE else View.VISIBLE
        b.status.setTextColor(
            MaterialColors.getColor(
                b.status,
                when (t.status) {
                    Status.ERROR -> M.attr.colorError
                    Status.DONE -> M.attr.colorPrimary
                    else -> M.attr.colorOnSurfaceVariant
                },
            ),
        )
    }

    private fun activeStageBadge(t: DownloadTask): String {
        val shortQ = t.quality.replace(" ✂", str(R.string.xc_quality_fragment)).substringBefore('·').trim().takeIf { it.isNotBlank() }
        val stagePart = when {
            t.status == Status.PAUSED -> str(R.string.adapter_pauza)
            t.stage == Stage.VIDEO && t.parts <= 1 -> t.stageTitle
            else -> runningBadgeLabel(t)
        }
        return listOfNotNull(shortQ, stagePart).joinToString(" · ")
    }

    private fun stateBadgeLabel(t: DownloadTask): String = when (t.status) {
        Status.RUNNING -> runningBadgeLabel(t)
        Status.QUEUED -> if (t.isScheduled) str(R.string.sched_badge) else str(R.string.adapter_ochered)
        Status.PAUSED -> str(R.string.adapter_pauza)
        Status.DONE -> t.savedPath?.substringAfterLast('.')?.uppercase()?.takeIf { it.length in 2..4 } ?: str(R.string.adapter_gotovo)
        Status.ERROR -> str(R.string.adapter_oshibka)
        Status.CANCELED -> str(R.string.adapter_otmeneno)
    }

    private fun runningBadgeLabel(t: DownloadTask): String = when (t.stage) {
        Stage.VIDEO -> when {
            t.parts > 1 -> str(R.string.adapter_video, t.part.coerceAtLeast(1), t.parts)
            t.isFileJob && t.total <= 0 -> Formats.bytes(t.downloaded)
            else -> "%.0f%%".format(t.progress)
        }
        Stage.AUDIO -> if (t.parts > 1) str(R.string.adapter_zvuk, t.part, t.parts) else str(R.string.adapter_zvuk_2)
        Stage.MERGING -> str(R.string.adapter_skleyka)
        Stage.POSTPROCESS -> str(R.string.adapter_obrabotka)
        Stage.SAVING -> str(R.string.adapter_sohranenie)
        else -> str(R.string.adapter_start)
    }

    private fun statusPair(t: DownloadTask): Pair<String, String> = when (t.status) {
        Status.RUNNING -> runningStatusPair(t)
        Status.QUEUED -> queuedStatusPair(t)
        Status.PAUSED -> t.message.ifEmpty { str(R.string.adapter_pauza) } to (if (t.progress > 0) "%.0f%%".format(t.progress) else "")
        Status.DONE -> doneStatusPair(t)
        Status.ERROR -> t.message to ""
        Status.CANCELED -> str(R.string.adapter_otmeneno) to ""
    }

    private fun runningStatusPair(t: DownloadTask): Pair<String, String> {
        if (t.stage != Stage.VIDEO && t.stage != Stage.AUDIO) return t.message to ""
        val sizes = when {
            t.total > 0 -> "${Formats.bytes(t.downloaded)} / ${Formats.bytes(t.total)}"
            t.isFileJob || t.downloaded > 0 -> Formats.bytes(t.downloaded)
            else -> "%.1f%%".format(t.progress)
        }
        val right = listOfNotNull(
            DownloadService.speedText(t.speedBps).ifEmpty { null },
            DownloadService.etaText(t.eta).ifEmpty { null }?.let { "~$it" },
        ).joinToString(" · ")
        return sizes to right
    }

    private fun queuedStatusPair(t: DownloadTask): Pair<String, String> = when {
        t.isScheduled -> str(R.string.sched_nachnetsya_v, com.ytloader.app.Scheduler.timeText(t.startAt)) to ""
        t.wait != com.ytloader.app.Wait.QUEUE && t.message.isNotBlank() -> t.message to ""
        else -> {
            val (index, size) = queuePosition(t)
            val label = if (index >= 0 && size > 1) str(R.string.adapter_ochered_pozitsiya, index + 1, size)
            else str(R.string.adapter_zhdet_svoey_ocheredi)
            label to ""
        }
    }

    private fun doneStatusPair(t: DownloadTask): Pair<String, String> {
        if (t.fileMissing) return str(R.string.integrity_missing_badge) to ""
        val left = listOfNotNull(str(R.string.adapter_gotovo), t.fileSize.takeIf { it > 0 }?.let { Formats.bytes(it) })
            .joinToString(" · ")
        val took = if (t.startedAt > 0 && t.finishedAt > t.startedAt) {
            str(R.string.adapter_za) + DownloadService.durationText((t.finishedAt - t.startedAt) / 1000)
        } else ""
        return left to took
    }

    override fun onBindViewHolder(h: VH, position: Int) {
        val t = getItem(position)
        when (h) {
            is ActiveVH -> bindActiveFull(h, t)
            is CompactVH -> bindCompactFull(h, t)
        }
        bindCardInteractions(h, t)
    }

    private fun bindActiveFull(h: ActiveVH, t: DownloadTask) {
        val b = h.b
        val ctx = b.root.context
        b.title.text = t.title
        b.quality.text = str(R.string.adapter_meta_line, t.platform, t.quality.replace(" ✂", str(R.string.xc_quality_fragment)))
        b.thumb.showThumb(com.ytloader.app.ThumbCache.model(t), t.id)
        b.platformBadge.text = t.platform
        val badgeColor = when (t.platform) {
            "Twitch" -> R.color.twitch
            "YouTube" -> R.color.youtube
            else -> R.color.badge_bg
        }
        b.platformBadge.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, badgeColor))
        bindActiveProgress(b, t)
        bindSelectionHighlight(b.cardRoot, t.id in selectedIds, R.color.dl_active_stroke, 1.25f)

        val (icon, label) = primaryIconAndLabel(t)
        b.actionBtn.setIconResource(icon)
        b.actionBtn.text = label
        b.actionBtn.contentDescription = "$label: ${t.title}"
        b.actionBtn.setOnClickListener { onPrimary(current(h, t)) }

        val cancelLabel = str(R.string.adapter_otmenit)
        b.secondBtn.setIconResource(R.drawable.ic_close)
        b.secondBtn.text = cancelLabel
        b.secondBtn.contentDescription = "$cancelLabel: ${t.title}"
        b.secondBtn.setOnClickListener { v -> onSecondary(current(h, t), v) }
        b.activeActionsRow.visibility = if (selectionMode) View.GONE else View.VISIBLE
    }

    private fun bindCompactFull(h: CompactVH, t: DownloadTask) {
        val b = h.b
        b.title.text = t.title
        b.quality.text = str(R.string.adapter_meta_line, t.platform, t.quality.replace(" ✂", str(R.string.xc_quality_fragment)))
        b.thumb.showThumb(com.ytloader.app.ThumbCache.model(t), t.id)
        bindCompactProgress(b, t)
        bindSelectionHighlight(b.cardRoot, t.id in selectedIds, R.color.dl_card_stroke, 1f)
        bindRowButtons(h, b, t)
    }

    private fun bindSelectionHighlight(
        card: MaterialCardView,
        selected: Boolean,
        defaultStroke: Int,
        defaultWidthDp: Float,
    ) {
        val dp = card.resources.displayMetrics.density
        card.strokeWidth = ((if (selected) 2f else defaultWidthDp) * dp).toInt()
        card.strokeColor = ContextCompat.getColor(card.context, if (selected) R.color.c_primary else defaultStroke)
        card.setCardBackgroundColor(ContextCompat.getColor(card.context, if (selected) R.color.nav_pill else R.color.dl_card_bg))
    }

    private fun bindRowButtons(h: VH, b: ItemTaskBinding, t: DownloadTask) {
        val (icon, desc) = primaryIconAndLabel(t)
        b.actionBtn.setIconResource(icon)
        b.actionBtn.contentDescription = "$desc: ${t.title}"
        b.actionBtn.visibility = if (!selectionMode && (t.status != Status.DONE || t.hasSavedFile)) View.VISIBLE else View.GONE
        b.actionBtn.setOnClickListener { onPrimary(current(h, t)) }

        val cancelable = t.isActive || t.status == Status.PAUSED
        val deletable = t.hasSavedFile
        val stopped = t.status == Status.CANCELED || t.status == Status.ERROR
        b.secondBtn.visibility = if (!selectionMode && (cancelable || deletable || stopped)) View.VISIBLE else View.GONE
        b.secondBtn.setIconResource(if (deletable) R.drawable.ic_delete else if (stopped) R.drawable.ic_more else R.drawable.ic_close)
        val secondDesc = when {
            deletable -> str(R.string.del_udalit_video_korotko)
            stopped -> str(R.string.ui_main_deystviya)
            else -> str(R.string.adapter_otmenit)
        }
        b.secondBtn.contentDescription = "$secondDesc: ${t.title}"
        b.secondBtn.setOnClickListener { v ->
            val cur = current(h, t)
            if (deletable) TaskActions.confirmDelete(v.context, cur) else onSecondary(cur, v)
        }
    }

    private fun bindCardInteractions(h: VH, t: DownloadTask) {
        h.itemView.setOnClickListener {
            val cur = current(h, t)
            if (selectionMode) onToggleSelect(cur) else onClick(cur)
        }
        h.itemView.setOnLongClickListener {
            onToggleSelect(current(h, t))
            true
        }
        bindMoveAccessibilityActions(h, h.itemView, t)
    }

    private fun primaryIconAndLabel(t: DownloadTask): Pair<Int, String> = when {
        t.isScheduled -> R.drawable.ic_play to str(R.string.sched_nachat_seychas)
        t.status == Status.QUEUED || t.status == Status.RUNNING -> R.drawable.ic_pause to str(R.string.adapter_pauza)
        t.status == Status.PAUSED -> R.drawable.ic_play to str(R.string.adapter_prodolzhit)
        t.status == Status.DONE -> (if (downloadKind(t) != 3) R.drawable.ic_play else R.drawable.ic_open) to str(R.string.adapter_otkryt)
        else -> R.drawable.ic_retry to str(R.string.adapter_povtorit)
    }

    private fun bindMoveAccessibilityActions(h: VH, root: View, t: DownloadTask) {
        if (h.upActionId != View.NO_ID) {
            androidx.core.view.ViewCompat.removeAccessibilityAction(root, h.upActionId)
            h.upActionId = View.NO_ID
        }
        if (h.downActionId != View.NO_ID) {
            androidx.core.view.ViewCompat.removeAccessibilityAction(root, h.downActionId)
            h.downActionId = View.NO_ID
        }
        if (!selectionMode && t.status == Status.QUEUED && !t.isScheduled) {
            val (qIdx, qSize) = queuePosition(t)
            if (qIdx > 0) {
                h.upActionId = androidx.core.view.ViewCompat.addAccessibilityAction(root, str(R.string.downloads_move_up)) { _, _ ->
                    onMoveQueued(current(h, t), -1)
                    true
                }
            }
            if (qIdx in 0 until qSize - 1) {
                h.downActionId = androidx.core.view.ViewCompat.addAccessibilityAction(root, str(R.string.downloads_move_down)) { _, _ ->
                    onMoveQueued(current(h, t), 1)
                    true
                }
            }
        }
    }

    private fun current(h: VH, fallback: DownloadTask): DownloadTask =
        h.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION && it < itemCount }?.let { getItem(it) }
            ?.takeIf { it.id == fallback.id } ?: fallback

    companion object {
        private const val TYPE_COMPACT = 0
        private const val TYPE_ACTIVE = 1
        private val PROGRESS = Any()

        internal fun isHeroCard(t: DownloadTask): Boolean =
            t.status == Status.RUNNING || (t.status == Status.PAUSED && (t.progress > 0f || t.stage != Stage.WAITING))

        private fun DownloadTask.withoutProgress() = copy(
            progress = 0f, partProgress = 0f, downloaded = 0, total = 0, speed = "", speedBps = 0, eta = 0,
            fragment = "", connections = 0, message = "", stage = Stage.WAITING, part = 0, parts = 0,
        )

        val DIFF = object : DiffUtil.ItemCallback<DownloadTask>() {
            override fun areItemsTheSame(a: DownloadTask, b: DownloadTask) = a.id == b.id
            override fun areContentsTheSame(a: DownloadTask, b: DownloadTask) = a == b
            override fun getChangePayload(a: DownloadTask, b: DownloadTask): Any? =
                if (isHeroCard(a) == isHeroCard(b) && a.status == b.status && a.withoutProgress() == b.withoutProgress()) {
                    PROGRESS
                } else {
                    null
                }
        }
    }
}

fun LinearProgressIndicator.setMode(indeterminate: Boolean) {
    if (isIndeterminate == indeterminate) return
    val v = visibility
    visibility = View.INVISIBLE
    isIndeterminate = indeterminate
    visibility = v
}

/** Результаты поиска по YouTube. */
class SearchAdapter(
    private val items: List<Entry>,
    private val onClick: (Entry) -> Unit,
    private val onDownload: (Entry) -> Unit,
) : RecyclerView.Adapter<SearchAdapter.VH>() {

    class VH(val b: com.ytloader.app.databinding.ItemSearchBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(com.ytloader.app.databinding.ItemSearchBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val e = items[position]
        h.b.title.text = e.title
        h.b.meta.text = listOfNotNull(
            e.uploader,
            e.views.takeIf { it > 0 }?.let { shortViews(it) },
        ).joinToString(" · ")
        val d = if (e.nested) e.count.takeIf { it > 0 }?.let { str(R.string.home_n_video, it) }.orEmpty() else formatDuration(e.duration)
        h.b.duration.text = d
        h.b.duration.visibility = if (d.isEmpty()) View.GONE else View.VISIBLE
        h.b.thumb.load(e.thumbnail) { crossfade(true) }
        h.b.root.setOnClickListener { onClick(e) }
        h.b.quickDownload.visibility = if (e.nested) View.GONE else View.VISIBLE
        h.b.quickDownload.contentDescription = "${str(R.string.browser_skachat)}: ${e.title}"
        h.b.quickDownload.setOnClickListener { onDownload(e) }
    }
}

fun shortViews(v: Long): String = when {
    v >= 1_000_000_000 -> str(R.string.adapter_1f_mlrd_prosm).format(v / 1e9)
    v >= 1_000_000 -> str(R.string.adapter_1f_mln_prosm).format(v / 1e6)
    v >= 1_000 -> str(R.string.adapter_0f_tys_prosm).format(v / 1e3)
    else -> str(R.string.adapter_prosm, v)
}

/** Готовые загрузки сеткой-галереей с поддержкой мультивыбора (X-09). */
class GridAdapter(
    private val onClick: (DownloadTask) -> Unit,
    private val onSecondary: (DownloadTask, View) -> Unit,
    private val onToggleSelect: (DownloadTask) -> Unit = {},
) : ListAdapter<DownloadTask, GridAdapter.VH>(DIFF) {

    class VH(val b: ItemGridBinding) : RecyclerView.ViewHolder(b.root)

    private var submitted = emptyList<DownloadTask>()
    var selectionMode: Boolean = false
        private set
    var selectedIds: Set<String> = emptySet()
        private set

    fun updateSelection(ids: Set<String>) {
        val oldMode = selectionMode
        val oldIds = selectedIds
        selectionMode = ids.isNotEmpty()
        selectedIds = ids
        if ((oldMode != selectionMode || oldIds != ids) && itemCount > 0) {
            notifyItemRangeChanged(0, itemCount)
        }
    }

    fun submit(list: List<DownloadTask>) {
        if (list == submitted) return
        submitted = list
        submitList(list.ifEmpty { null })
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemGridBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(h: VH, position: Int) {
        val t = getItem(position)
        h.b.gridThumb.showThumb(com.ytloader.app.ThumbCache.model(t), t.id)
        val ext = downloadExtension(t).uppercase().takeIf { it.length in 2..5 }
            ?: downloadMime(t)?.substringAfter('/')?.uppercase()?.take(5).orEmpty()
        h.b.gridBadge.text = ext
        h.b.gridBadge.visibility = if (ext.isEmpty()) View.GONE else View.VISIBLE
        h.b.gridTitle.text = t.title
        h.b.gridSize.text = t.fileSize.takeIf { it > 0 }?.let(Formats::bytes)
        h.b.gridSize.visibility = if (t.fileSize > 0) View.VISIBLE else View.GONE
        h.b.gridActions.contentDescription = str(R.string.dl_actions_for_file, t.title)
        h.b.gridActions.visibility = if (selectionMode) View.GONE else View.VISIBLE
        h.b.gridActions.setOnClickListener { v -> onSecondary(t, v) }

        val selected = t.id in selectedIds
        val card = h.b.root as com.google.android.material.card.MaterialCardView
        val dp = card.resources.displayMetrics.density
        card.strokeWidth = ((if (selected) 2f else 1f) * dp).toInt()
        card.strokeColor = ContextCompat.getColor(
            card.context,
            if (selected) R.color.c_primary else R.color.glass_stroke,
        )

        h.b.root.setOnClickListener { if (selectionMode) onToggleSelect(t) else onClick(t) }
        h.b.root.setOnLongClickListener { onToggleSelect(t); true }
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<DownloadTask>() {
            override fun areItemsTheSame(old: DownloadTask, new: DownloadTask) = old.id == new.id
            override fun areContentsTheSame(old: DownloadTask, new: DownloadTask) = old == new
        }
    }
}

package com.ytloader.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.google.android.material.R as M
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
import com.ytloader.app.databinding.ItemTaskBinding

fun formatDuration(sec: Long): String {
    if (sec <= 0) return ""
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/** Список эпизодов плейлиста / сериала с галочками. */
class EntriesAdapter(
    private val items: List<Entry>,
    private val onChanged: () -> Unit,
) : RecyclerView.Adapter<EntriesAdapter.VH>() {

    class VH(val b: ItemEntryBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemEntryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val e = items[position]
        h.b.title.text = "${position + 1}. ${e.title}"
        h.b.check.isChecked = e.checked
        val d = formatDuration(e.duration)
        h.b.duration.text = d
        h.b.duration.visibility = if (d.isEmpty()) View.GONE else View.VISIBLE
        h.b.thumb.load(e.thumbnail) { crossfade(true) }
        h.b.root.setOnClickListener {
            e.checked = !e.checked
            h.b.check.isChecked = e.checked
            onChanged()
        }
    }

    fun setAll(checked: Boolean) {
        items.forEach { it.checked = checked }
        notifyDataSetChanged()
        onChanged()
    }
}

/** Список загрузок с подробным статусом. */
class TasksAdapter(
    private val onPrimary: (DownloadTask) -> Unit,
    private val onSecondary: (DownloadTask, View) -> Unit,
    private val onClick: (DownloadTask) -> Unit,
) : ListAdapter<DownloadTask, TasksAdapter.VH>(DIFF) {

    class VH(val b: ItemTaskBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemTaskBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(h: VH, position: Int) {
        val t = getItem(position)
        val b = h.b
        b.title.text = t.title
        b.quality.text = "${t.platform} · ${t.quality}"
        if (b.thumb.tag != t.thumbnail) {
            b.thumb.tag = t.thumbnail
            b.thumb.load(t.thumbnail) { crossfade(true) }
        }

        // Значок на превью
        b.stateBadge.text = when (t.status) {
            Status.RUNNING -> when (t.stage) {
                Stage.VIDEO -> if (t.parts > 1) "Видео ${t.part.coerceAtLeast(1)}/${t.parts}" else "%.0f%%".format(t.progress)
                Stage.AUDIO -> if (t.parts > 1) "Звук ${t.part}/${t.parts}" else "Звук"
                Stage.MERGING -> "Склейка"
                Stage.POSTPROCESS -> "Обработка"
                Stage.SAVING -> "Сохранение"
                else -> "Старт"
            }
            Status.QUEUED -> "Очередь"
            Status.PAUSED -> "Пауза"
            Status.DONE -> Formats.bytes(t.fileSize)
            Status.ERROR -> "Ошибка"
            Status.CANCELED -> "Отменено"
        }

        // Строка статуса + детали справа
        val (status, details) = when (t.status) {
            Status.RUNNING -> when (t.stage) {
                Stage.VIDEO, Stage.AUDIO -> {
                    val sizes = if (t.total > 0) "${Formats.bytes(t.downloaded)} / ${Formats.bytes(t.total)}" else "%.1f%%".format(t.progress)
                    val right = listOfNotNull(
                        DownloadService.speedText(t.speedBps).ifEmpty { null },
                        DownloadService.etaText(t.eta).ifEmpty { null }?.let { "~$it" },
                    ).joinToString(" · ")
                    sizes to right
                }
                else -> t.message to ""
            }
            Status.QUEUED -> "Ждёт своей очереди" to ""
            Status.PAUSED -> t.message.ifEmpty { "Пауза" } to (if (t.progress > 0) "%.0f%%".format(t.progress) else "")
            Status.DONE -> "Готово" to listOfNotNull(
                t.savedPath?.substringBeforeLast('/')?.substringAfterLast('/'),
                if (t.finishedAt > 0 && t.startedAt > 0) "за " + DownloadService.durationText((t.finishedAt - t.startedAt) / 1000) else null,
            ).joinToString(" · ")
            Status.ERROR -> t.message to ""
            Status.CANCELED -> "Отменено" to ""
        }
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
                }
            )
        )

        // Прогресс
        when (t.status) {
            Status.QUEUED -> { b.progress.visibility = View.VISIBLE; b.progress.setMode(true) }
            Status.RUNNING -> {
                b.progress.visibility = View.VISIBLE
                val busy = t.progress <= 0f || t.stage == Stage.CONNECTING || t.stage == Stage.MERGING ||
                    t.stage == Stage.POSTPROCESS || t.stage == Stage.SAVING
                b.progress.setMode(busy)
                if (!busy) b.progress.setProgressCompat(t.progress.toInt(), true)
            }
            Status.PAUSED -> {
                b.progress.visibility = View.VISIBLE
                b.progress.setMode(false)
                b.progress.setProgressCompat(t.progress.toInt(), false)
            }
            else -> b.progress.visibility = View.GONE
        }

        // Кнопки
        val (icon, desc) = when (t.status) {
            Status.QUEUED, Status.RUNNING -> R.drawable.ic_pause to "Пауза"
            Status.PAUSED -> R.drawable.ic_play to "Продолжить"
            Status.DONE -> R.drawable.ic_play to "Открыть"
            Status.ERROR, Status.CANCELED -> R.drawable.ic_retry to "Повторить"
        }
        b.actionBtn.setIconResource(icon)
        b.actionBtn.contentDescription = desc
        b.actionBtn.setOnClickListener { onPrimary(t) }

        val cancelable = t.isActive || t.status == Status.PAUSED
        b.secondBtn.setIconResource(if (cancelable) R.drawable.ic_close else R.drawable.ic_more)
        b.secondBtn.contentDescription = if (cancelable) "Отменить" else "Ещё"
        b.secondBtn.setOnClickListener { v -> onSecondary(t, v) }

        b.root.setOnClickListener { onClick(t) }
        b.root.setOnLongClickListener { onSecondary(t, b.secondBtn); true }
    }

    companion object {
        val DIFF = object : DiffUtil.ItemCallback<DownloadTask>() {
            override fun areItemsTheSame(a: DownloadTask, b: DownloadTask) = a.id == b.id
            override fun areContentsTheSame(a: DownloadTask, b: DownloadTask) = a == b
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
        val d = formatDuration(e.duration)
        h.b.duration.text = d
        h.b.duration.visibility = if (d.isEmpty()) View.GONE else View.VISIBLE
        h.b.thumb.load(e.thumbnail) { crossfade(true) }
        h.b.root.setOnClickListener { onClick(e) }
    }
}

fun shortViews(v: Long): String = when {
    v >= 1_000_000_000 -> "%.1f млрд просм.".format(v / 1e9)
    v >= 1_000_000 -> "%.1f млн просм.".format(v / 1e6)
    v >= 1_000 -> "%.0f тыс. просм.".format(v / 1e3)
    else -> "$v просм."
}

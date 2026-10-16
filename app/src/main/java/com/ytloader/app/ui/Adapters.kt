package com.ytloader.app.ui

import com.ytloader.app.str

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
        h.b.title.text = if (e.seasonNo > 0) str(R.string.home_sezon_seriya, e.seasonNo, e.episodeNo, e.title)
        else "${position + 1}. ${e.title}"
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
        b.quality.text = "${t.platform} · ${t.quality.replace(" ✂", " · фрагмент")}"
        val thumb = com.ytloader.app.ThumbCache.model(t)
        if (b.thumb.tag != thumb) {
            b.thumb.tag = thumb
            b.thumb.load(thumb) { crossfade(true) }
        }

        // Значок на превью
        b.stateBadge.text = when (t.status) {
            Status.RUNNING -> when (t.stage) {
                Stage.VIDEO -> if (t.parts > 1) str(R.string.adapter_video, t.part.coerceAtLeast(1), t.parts) else "%.0f%%".format(t.progress)
                Stage.AUDIO -> if (t.parts > 1) str(R.string.adapter_zvuk, t.part, t.parts) else str(R.string.adapter_zvuk_2)
                Stage.MERGING -> str(R.string.adapter_skleyka)
                Stage.POSTPROCESS -> str(R.string.adapter_obrabotka)
                Stage.SAVING -> str(R.string.adapter_sohranenie)
                else -> str(R.string.adapter_start)
            }
            Status.QUEUED -> if (t.isScheduled) str(R.string.sched_badge) else str(R.string.adapter_ochered)
            Status.PAUSED -> str(R.string.adapter_pauza)
            Status.DONE -> (t.savedPath?.substringAfterLast('.')?.uppercase()?.takeIf { it.length in 2..4 } ?: str(R.string.adapter_gotovo))
            Status.ERROR -> str(R.string.adapter_oshibka)
            Status.CANCELED -> str(R.string.adapter_otmeneno)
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
            Status.QUEUED -> when {
                // запланировано — показываем, когда начнётся (раньше было «Ждёт своей очереди»)
                t.isScheduled -> str(R.string.sched_nachnetsya_v, com.ytloader.app.Scheduler.timeText(t.startAt)) to ""
                // «Жду Wi-Fi», «Нет сети» и т. п. — причина ожидания важнее общего текста
                t.message.isNotBlank() && t.message != "В очереди" && !t.message.startsWith("Начнётся") -> t.message to ""
                else -> str(R.string.adapter_zhdet_svoey_ocheredi) to ""
            }
            Status.PAUSED -> t.message.ifEmpty { str(R.string.adapter_pauza) } to (if (t.progress > 0) "%.0f%%".format(t.progress) else "")
            Status.DONE -> listOfNotNull(str(R.string.adapter_gotovo), t.fileSize.takeIf { it > 0 }?.let { Formats.bytes(it) }).joinToString(" · ") to
                (if (t.finishedAt > 0 && t.startedAt > 0) str(R.string.adapter_za) + DownloadService.durationText((t.finishedAt - t.startedAt) / 1000) else "")
            Status.ERROR -> t.message to ""
            Status.CANCELED -> str(R.string.adapter_otmeneno) to ""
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

        // Пошаговый прогресс
        b.steps.visibility = if (t.status == Status.CANCELED || t.status == Status.DONE) View.GONE else View.VISIBLE
        TaskSteps.apply(b.steps, t)

        // Кнопки
        val (icon, desc) = when {
            t.isScheduled -> R.drawable.ic_play to str(R.string.sched_nachat_seychas)
            else -> when (t.status) {
            Status.QUEUED, Status.RUNNING -> R.drawable.ic_pause to str(R.string.adapter_pauza)
            Status.PAUSED -> R.drawable.ic_play to str(R.string.adapter_prodolzhit)
            Status.DONE -> R.drawable.ic_play to str(R.string.adapter_otkryt)
            Status.ERROR, Status.CANCELED -> R.drawable.ic_retry to str(R.string.adapter_povtorit)
            }
        }
        b.actionBtn.setIconResource(icon)
        b.actionBtn.contentDescription = desc
        b.actionBtn.setOnClickListener { onPrimary(t) }

        val cancelable = t.isActive || t.status == Status.PAUSED
        val deletable = t.status == Status.DONE && t.resultUri != null
        // активные — «Отменить», готовые — «Удалить видео», остальное — по долгому нажатию
        b.secondBtn.visibility = if (cancelable || deletable) View.VISIBLE else View.GONE
        b.secondBtn.setIconResource(if (deletable) R.drawable.ic_delete else R.drawable.ic_close)
        b.secondBtn.contentDescription = if (deletable) str(R.string.del_udalit_video_korotko) else str(R.string.adapter_otmenit)
        b.secondBtn.setOnClickListener { v ->
            if (deletable) TaskActions.confirmDelete(v.context, t) else onSecondary(t, v)
        }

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
        // у плейлиста (сериала) вместо длительности — сколько в нём видео
        val d = if (e.nested) e.count.takeIf { it > 0 }?.let { str(R.string.home_n_video, it) }.orEmpty() else formatDuration(e.duration)
        h.b.duration.text = d
        h.b.duration.visibility = if (d.isEmpty()) View.GONE else View.VISIBLE
        h.b.thumb.load(e.thumbnail) { crossfade(true) }
        h.b.root.setOnClickListener { onClick(e) }
    }
}

fun shortViews(v: Long): String = when {
    v >= 1_000_000_000 -> str(R.string.adapter_1f_mlrd_prosm).format(v / 1e9)
    v >= 1_000_000 -> str(R.string.adapter_1f_mln_prosm).format(v / 1e6)
    v >= 1_000 -> str(R.string.adapter_0f_tys_prosm).format(v / 1e3)
    else -> str(R.string.adapter_prosm, v)
}

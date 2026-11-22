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
import com.ytloader.app.databinding.ItemGridBinding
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
        // «Выбрать все» перерисовывает список — картинки не перезагружаются
        h.b.thumb.showThumb(e.thumbnail, e.url)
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

    /** Изменился только прогресс — обновляем строку на месте: без мерцания, без перепривязки превью и кнопок. */
    override fun onBindViewHolder(h: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it === PROGRESS }) bindProgress(h.b, getItem(position))
        else onBindViewHolder(h, position)
    }

    private fun bindProgress(b: ItemTaskBinding, t: DownloadTask) {
        // Значок на превью
        b.stateBadge.text = when (t.status) {
            Status.RUNNING -> when (t.stage) {
                Stage.VIDEO -> when {
                    t.parts > 1 -> str(R.string.adapter_video, t.part.coerceAtLeast(1), t.parts)
                    // 5.15: файл без известного размера — сколько уже скачано
                    t.isFileJob && t.total <= 0 -> Formats.bytes(t.downloaded)
                    else -> "%.0f%%".format(t.progress)
                }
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
                    val sizes = when {
                        t.total > 0 -> "${Formats.bytes(t.downloaded)} / ${Formats.bytes(t.total)}"
                        t.isFileJob || t.downloaded > 0 -> Formats.bytes(t.downloaded)
                        else -> "%.1f%%".format(t.progress)
                    }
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
                t.wait != com.ytloader.app.Wait.QUEUE && t.message.isNotBlank() -> t.message to ""
                else -> {
                    // место в очереди: по нему видно, когда дойдёт до этой задачи
                    val queue = currentList.filter {
                        it.status == Status.QUEUED && !it.isScheduled && it.wait == com.ytloader.app.Wait.QUEUE
                    }.sortedBy { it.createdAt }
                    val index = queue.indexOfFirst { it.id == t.id }
                    if (index >= 0 && queue.size > 1) str(R.string.adapter_ochered_pozitsiya, index + 1, queue.size) to ""
                    else str(R.string.adapter_zhdet_svoey_ocheredi) to ""
                }
            }
            Status.PAUSED -> t.message.ifEmpty { str(R.string.adapter_pauza) } to (if (t.progress > 0) "%.0f%%".format(t.progress) else "")
            Status.DONE -> listOfNotNull(str(R.string.adapter_gotovo), t.fileSize.takeIf { it > 0 }?.let { Formats.bytes(it) }).joinToString(" · ") to
                (if (t.startedAt > 0 && t.finishedAt > t.startedAt) str(R.string.adapter_za) + DownloadService.durationText((t.finishedAt - t.startedAt) / 1000) else "")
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

        // Пошаговый прогресс — только у начатых загрузок: у ждущих, ошибок и готовых пустые полосы ничего не говорят
        val started = t.status == Status.RUNNING ||
            (t.status == Status.PAUSED && (t.progress > 0f || t.stage != Stage.WAITING))
        b.steps.visibility = if (started) View.VISIBLE else View.GONE
        if (started) TaskSteps.apply(b.steps, t)
        (b.statusRow.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val top = ((if (started) 4 else 8) * b.root.resources.displayMetrics.density).toInt()
            if (lp.topMargin != top) { lp.topMargin = top; b.statusRow.layoutParams = lp }
        }
    }

    override fun onBindViewHolder(h: VH, position: Int) {
        val t = getItem(position)
        val b = h.b
        b.title.text = t.title
        b.quality.text = "${t.platform} · ${t.quality.replace(" ✂", str(R.string.xc_quality_fragment))}"
        // сохранённая копия сменяет ссылку без перезагрузки — превью не мигает
        b.thumb.showThumb(com.ytloader.app.ThumbCache.model(t), t.id)

        bindProgress(b, t)

        // Кнопки
        val (icon, desc) = when {
            t.isScheduled -> R.drawable.ic_play to str(R.string.sched_nachat_seychas)
            else -> when (t.status) {
            Status.QUEUED, Status.RUNNING -> R.drawable.ic_pause to str(R.string.adapter_pauza)
            Status.PAUSED -> R.drawable.ic_play to str(R.string.adapter_prodolzhit)
            Status.DONE -> (if (downloadKind(t) != 3) R.drawable.ic_play else R.drawable.ic_open) to str(R.string.adapter_otkryt)
            Status.ERROR, Status.CANCELED -> R.drawable.ic_retry to str(R.string.adapter_povtorit)
            }
        }
        b.actionBtn.setIconResource(icon)
        b.actionBtn.contentDescription = desc
        b.actionBtn.visibility = if (t.status != Status.DONE || t.hasSavedFile) View.VISIBLE else View.GONE
        b.actionBtn.setOnClickListener { onPrimary(current(h, t)) }

        val cancelable = t.isActive || t.status == Status.PAUSED
        val deletable = t.hasSavedFile
        // активные — «Отменить», готовые — «Удалить видео», остальное — по долгому нажатию
        b.secondBtn.visibility = if (cancelable || deletable) View.VISIBLE else View.GONE
        b.secondBtn.setIconResource(if (deletable) R.drawable.ic_delete else R.drawable.ic_close)
        b.secondBtn.contentDescription = if (deletable) str(R.string.del_udalit_video_korotko) else str(R.string.adapter_otmenit)
        b.secondBtn.setOnClickListener { v ->
            if (deletable) TaskActions.confirmDelete(v.context, current(h, t)) else onSecondary(current(h, t), v)
        }

        b.root.setOnClickListener { onClick(current(h, t)) }
        b.root.setOnLongClickListener { anchor ->
            val task = current(h, t)
            if (task.isActive || task.status == Status.PAUSED) onClick(task) else onSecondary(task, anchor)
            true
        }
    }

    /** После обновлений «только прогресс» в обработчиках — свежая копия задачи, а не та, что была при привязке. */
    private fun current(h: VH, fallback: DownloadTask): DownloadTask =
        h.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION && it < itemCount }?.let { getItem(it) }
            ?.takeIf { it.id == fallback.id } ?: fallback

    companion object {
        private val PROGRESS = Any()

        /** Поля, которые меняются при каждом шаге загрузки и показываются в [bindProgress]. */
        private fun DownloadTask.withoutProgress() = copy(
            progress = 0f, partProgress = 0f, downloaded = 0, total = 0, speed = "", speedBps = 0, eta = 0,
            fragment = "", connections = 0, message = "", stage = Stage.WAITING, part = 0, parts = 0,
        )

        val DIFF = object : DiffUtil.ItemCallback<DownloadTask>() {
            override fun areItemsTheSame(a: DownloadTask, b: DownloadTask) = a.id == b.id
            override fun areContentsTheSame(a: DownloadTask, b: DownloadTask) = a == b
            override fun getChangePayload(a: DownloadTask, b: DownloadTask): Any? =
                if (a.status == b.status && a.withoutProgress() == b.withoutProgress()) PROGRESS else null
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
        // у плейлиста (сериала) вместо длительности — сколько в нём видео
        val d = if (e.nested) e.count.takeIf { it > 0 }?.let { str(R.string.home_n_video, it) }.orEmpty() else formatDuration(e.duration)
        h.b.duration.text = d
        h.b.duration.visibility = if (d.isEmpty()) View.GONE else View.VISIBLE
        h.b.thumb.load(e.thumbnail) { crossfade(true) }
        h.b.root.setOnClickListener { onClick(e) }
        // плейлист нельзя скачать одной кнопкой — сначала нужно выбрать серии
        h.b.quickDownload.visibility = if (e.nested) View.GONE else View.VISIBLE
        h.b.quickDownload.setOnClickListener { onDownload(e) }
    }
}

fun shortViews(v: Long): String = when {
    v >= 1_000_000_000 -> str(R.string.adapter_1f_mlrd_prosm).format(v / 1e9)
    v >= 1_000_000 -> str(R.string.adapter_1f_mln_prosm).format(v / 1e6)
    v >= 1_000 -> str(R.string.adapter_0f_tys_prosm).format(v / 1e3)
    else -> str(R.string.adapter_prosm, v)
}

/** Готовые загрузки сеткой-галереей: крупная обложка, тип файла, открытие тапом. */
class GridAdapter(
    private val onClick: (DownloadTask) -> Unit,
    private val onSecondary: (DownloadTask, View) -> Unit,
) : ListAdapter<DownloadTask, GridAdapter.VH>(DIFF) {

    class VH(val b: ItemGridBinding) : RecyclerView.ViewHolder(b.root)

    private var submitted = emptyList<DownloadTask>()

    fun submit(list: List<DownloadTask>) {
        if (list == submitted) return
        submitted = list
        submitList(list.ifEmpty { null })
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemGridBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(h: VH, position: Int) {
        val t = getItem(position)
        // та же обложка, что и в списке: из кэша на диске, без повторной загрузки
        h.b.gridThumb.showThumb(com.ytloader.app.ThumbCache.model(t), t.id)
        val ext = downloadExtension(t).uppercase().takeIf { it.length in 2..5 }
            ?: downloadMime(t)?.substringAfter('/')?.uppercase()?.take(5).orEmpty()
        h.b.gridBadge.text = ext
        h.b.gridBadge.visibility = if (ext.isEmpty()) View.GONE else View.VISIBLE
        h.b.gridTitle.text = t.title
        h.b.gridSize.text = t.fileSize.takeIf { it > 0 }?.let(Formats::bytes)
        h.b.gridSize.visibility = if (t.fileSize > 0) View.VISIBLE else View.GONE
        h.b.gridActions.contentDescription = str(R.string.dl_actions_for_file, t.title)
        h.b.gridActions.setOnClickListener { v -> onSecondary(t, v) }
        h.b.root.setOnClickListener { onClick(t) }
        h.b.root.setOnLongClickListener { v -> onSecondary(t, v); true }
    }

    private companion object {
        val DIFF = object : androidx.recyclerview.widget.DiffUtil.ItemCallback<DownloadTask>() {
            override fun areItemsTheSame(old: DownloadTask, new: DownloadTask) = old.id == new.id
            override fun areContentsTheSame(old: DownloadTask, new: DownloadTask) = old == new
        }
    }
}

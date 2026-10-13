package com.ytloader.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import coil.load
import com.google.android.material.R as M
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.Formats
import com.ytloader.app.R
import com.ytloader.app.Stage
import com.ytloader.app.Status
import com.ytloader.app.databinding.SheetTaskBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Подробный статус одной загрузки: этапы, скорость, размер, время, ошибка. */
class TaskSheet : BottomSheetDialogFragment() {

    private var _b: SheetTaskBinding? = null
    private val b get() = _b!!
    private val taskId get() = requireArguments().getString(ARG_ID)!!
    private var lastThumb: String? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetTaskBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        b.logsBtn.setOnClickListener { startActivity(Intent(requireContext(), LogsActivity::class.java)) }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { DownloadRepo.tasks.collect { render() } }
                launch { while (true) { delay(1000); render() } } // обновляем «прошло времени»
            }
        }
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

    private fun render() {
        val t = DownloadRepo.get(taskId) ?: run { dismissAllowingStateLoss(); return }
        val ctx = requireContext()

        if (lastThumb != t.thumbnail) {
            lastThumb = t.thumbnail
            b.thumb.load(t.thumbnail) { crossfade(true) }
        }
        b.title.text = t.title
        b.meta.text = listOf(t.platform, t.quality, DATE.format(Date(t.createdAt))).joinToString(" · ")

        // Заголовок статуса
        b.stage.text = when (t.status) {
            Status.RUNNING -> t.stage.title + partSuffix(t)
            Status.QUEUED -> "В очереди"
            Status.PAUSED -> "На паузе"
            Status.DONE -> "Готово ✓"
            Status.ERROR -> "Ошибка"
            Status.CANCELED -> "Отменено"
        }
        b.percent.text = if (t.status == Status.DONE) "100%" else "%.0f%%".format(t.progress)

        val busy = t.status == Status.QUEUED || (t.status == Status.RUNNING &&
            (t.stage == Stage.CONNECTING || t.stage == Stage.MERGING || t.stage == Stage.POSTPROCESS || t.stage == Stage.SAVING || t.progress <= 0f))
        b.progress.setMode(busy)
        if (!busy) b.progress.setProgressCompat(if (t.status == Status.DONE) 100 else t.progress.toInt(), true)

        TaskSteps.apply(b.stepBar, t)
        renderStats(ctx, t)
        renderSteps(ctx, t)

        // Ошибка
        if (t.status == Status.ERROR) {
            b.errorCard.visibility = View.VISIBLE
            b.errorTitle.text = t.message
            b.errorText.text = t.error.orEmpty().lines().filter { it.isNotBlank() }.takeLast(8).joinToString("\n")
            b.copyErrorBtn.setOnClickListener {
                (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("error", "${t.url}\n${t.error}"))
                android.widget.Toast.makeText(ctx, "Скопировано", android.widget.Toast.LENGTH_SHORT).show()
            }
        } else b.errorCard.visibility = View.GONE

        b.path.text = t.savedPath ?: t.url
        b.path.visibility = View.VISIBLE

        // Кнопки
        when (t.status) {
            Status.RUNNING, Status.QUEUED -> {
                b.primaryBtn.set("Пауза", R.drawable.ic_pause) { TaskActions.primary(ctx, t) }
                b.secondaryBtn.set("Отменить", R.drawable.ic_close) { DownloadRepo.cancel(t.id) }
            }
            Status.PAUSED -> {
                b.primaryBtn.set("Продолжить", R.drawable.ic_play) { TaskActions.primary(ctx, t) }
                b.secondaryBtn.set("Отменить", R.drawable.ic_close) { DownloadRepo.cancel(t.id) }
            }
            Status.DONE -> {
                b.primaryBtn.set("Открыть", R.drawable.ic_play) { TaskActions.open(ctx, t) }
                b.secondaryBtn.set("Поделиться", R.drawable.ic_share) { TaskActions.share(ctx, t) }
            }
            Status.ERROR, Status.CANCELED -> {
                b.primaryBtn.set("Повторить", R.drawable.ic_retry) { TaskActions.primary(ctx, t) }
                b.secondaryBtn.set("Убрать", R.drawable.ic_delete) { DownloadRepo.remove(t.id); dismiss() }
            }
        }
    }

    private fun partSuffix(t: DownloadTask) =
        if (t.parts > 1 && (t.stage == Stage.VIDEO || t.stage == Stage.AUDIO)) " (${t.part.coerceAtLeast(1)} из ${t.parts})" else ""

    private fun renderStats(ctx: Context, t: DownloadTask) {
        val rows = mutableListOf<Pair<String, String>>()
        val now = System.currentTimeMillis()
        val elapsed = when {
            t.startedAt == 0L -> 0L
            t.finishedAt > 0 && !t.isActive -> (t.finishedAt - t.startedAt) / 1000
            else -> (now - t.startedAt) / 1000
        }
        when (t.status) {
            Status.RUNNING -> {
                if (t.total > 0) rows += "Скачано" to "${Formats.bytes(t.downloaded)} из ${Formats.bytes(t.total)}"
                if (t.parts > 1) rows += "Поток" to (if (t.stage == Stage.AUDIO) "звук" else "видео") + " · %.0f%%".format(t.partProgress)
                rows += "Скорость" to DownloadService.speedText(t.speedBps).ifEmpty { "—" }
                rows += "Осталось" to DownloadService.etaText(t.eta).ifEmpty { "—" }
                if (t.fragment.isNotEmpty()) rows += "Фрагменты" to t.fragment
                if (t.connections > 0) rows += "Соединений" to "${t.connections} (aria2c)"
                rows += "Прошло" to DownloadService.durationText(elapsed)
            }
            Status.DONE -> {
                rows += "Размер файла" to Formats.bytes(t.fileSize)
                rows += "Заняло" to DownloadService.durationText(elapsed)
                if (elapsed > 0 && t.fileSize > 0) rows += "Средняя скорость" to DownloadService.speedText(t.fileSize / elapsed)
                if (t.finishedAt > 0) rows += "Завершено" to DATE.format(Date(t.finishedAt))
            }
            Status.PAUSED, Status.ERROR, Status.CANCELED -> {
                if (t.progress > 0) rows += "Было скачано" to "%.0f%%".format(t.progress)
                if (t.total > 0) rows += "Размер потока" to Formats.bytes(t.total)
                if (elapsed > 0) rows += "Прошло" to DownloadService.durationText(elapsed)
            }
            Status.QUEUED -> {
                val pos = DownloadRepo.tasks.value.filter { it.status == Status.QUEUED }.indexOfFirst { it.id == t.id } + 1
                rows += "Место в очереди" to "$pos"
            }
        }

        val container = b.stats
        container.removeAllViews()
        val secondary = MaterialColors.getColor(container, M.attr.colorOnSurfaceVariant)
        rows.forEach { (k, v) ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(3), 0, dp(3))
            }
            row.addView(TextView(ctx).apply {
                text = k; setTextColor(secondary); textSize = 14f
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(TextView(ctx).apply {
                text = v; textSize = 14f; setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            container.addView(row)
        }
    }

    private fun renderSteps(ctx: Context, t: DownloadTask) {
        val steps = buildList {
            add(Stage.CONNECTING to "Подключение и получение данных")
            when {
                t.audioOnly -> add(Stage.AUDIO to "Загрузка звука")
                t.parts > 1 -> { add(Stage.VIDEO to "Загрузка видео"); add(Stage.AUDIO to "Загрузка звука") }
                else -> add(Stage.VIDEO to "Загрузка")
            }
            add(Stage.POSTPROCESS to if (t.audioOnly) "Конвертация и обложка" else "Склейка и обработка")
            add(Stage.SAVING to "Сохранение в «Загрузки»")
        }
        val stageKey = when (t.stage) {
            Stage.MERGING -> Stage.POSTPROCESS
            Stage.AUDIO -> if (!t.audioOnly && t.parts <= 1) Stage.VIDEO else Stage.AUDIO
            else -> t.stage
        }
        val currentIdx = when {
            t.status == Status.DONE || t.stage == Stage.FINISHED -> steps.size
            t.stage == Stage.WAITING -> -1
            else -> steps.indexOfFirst { it.first == stageKey }.coerceAtLeast(0)
        }

        val cDone = MaterialColors.getColor(b.steps, M.attr.colorPrimary)
        val cErr = MaterialColors.getColor(b.steps, M.attr.colorError)
        val cIdle = MaterialColors.getColor(b.steps, M.attr.colorOnSurfaceVariant)
        val cNow = MaterialColors.getColor(b.steps, M.attr.colorOnSurface)

        b.steps.removeAllViews()
        steps.forEachIndexed { i, (_, label) ->
            val (mark, color) = when {
                i < currentIdx -> "✓" to cDone
                i == currentIdx -> when (t.status) {
                    Status.RUNNING -> "●" to cNow
                    Status.PAUSED -> "❚❚" to cIdle
                    Status.ERROR -> "✕" to cErr
                    Status.CANCELED -> "✕" to cIdle
                    else -> "○" to cIdle
                }
                else -> "○" to cIdle
            }
            val extra = if (i == currentIdx && t.status == Status.RUNNING && (stageKey == Stage.VIDEO || stageKey == Stage.AUDIO))
                "  %.0f%%".format(t.partProgress) else ""
            b.steps.addView(TextView(ctx).apply {
                text = "$mark   $label$extra"
                setTextColor(color)
                textSize = 14f
                setPadding(0, dp(4), 0, dp(4))
                if (i == currentIdx && t.status == Status.RUNNING) setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
        }
    }

    private fun com.google.android.material.button.MaterialButton.set(text: String, icon: Int, click: () -> Unit) {
        this.text = text
        setIconResource(icon)
        setOnClickListener { click() }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val ARG_ID = "id"
        private val DATE = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale("ru"))

        fun newInstance(id: String) = TaskSheet().apply { arguments = bundleOf(ARG_ID to id) }
    }
}

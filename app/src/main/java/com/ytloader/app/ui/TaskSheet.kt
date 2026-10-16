package com.ytloader.app.ui

import com.ytloader.app.str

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
    private var lastThumb: Any? = null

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

        val thumb = com.ytloader.app.ThumbCache.model(t)
        if (lastThumb != thumb) {
            lastThumb = thumb
            b.thumb.load(thumb) { crossfade(true) }
        }
        b.title.text = t.title
        b.meta.text = listOf(t.platform, t.quality, DATE.format(Date(t.createdAt))).joinToString(" · ")

        // Заголовок статуса
        b.stage.text = when (t.status) {
            Status.RUNNING -> t.stage.title + partSuffix(t)
            Status.QUEUED -> if (t.isScheduled) str(R.string.sched_nachnetsya_v, com.ytloader.app.Scheduler.timeText(t.startAt))
                else str(R.string.dl_v_ocheredi)
            Status.PAUSED -> str(R.string.sheet_na_pauze)
            Status.DONE -> str(R.string.adapter_gotovo)
            Status.ERROR -> str(R.string.adapter_oshibka)
            Status.CANCELED -> str(R.string.adapter_otmeneno)
        }
        b.percent.text = if (t.status == Status.DONE) "100%" else "%.0f%%".format(t.progress)

        val busy = (t.status == Status.QUEUED && !t.isScheduled) || (t.status == Status.RUNNING &&
            (t.stage == Stage.CONNECTING || t.stage == Stage.MERGING || t.stage == Stage.POSTPROCESS || t.stage == Stage.SAVING || t.progress <= 0f))
        b.progress.setMode(busy)
        if (!busy) b.progress.setProgressCompat(if (t.status == Status.DONE) 100 else t.progress.toInt(), true)

        TaskSteps.apply(b.stepBar, t)
        renderStats(ctx, t)

        // Ошибка
        if (t.status == Status.ERROR) {
            b.errorCard.visibility = View.VISIBLE
            b.errorTitle.text = t.message
            b.errorText.text = t.error.orEmpty().lines().filter { it.isNotBlank() }.takeLast(8).joinToString("\n")
            b.copyErrorBtn.setOnClickListener {
                (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("error", "${t.url}\n${t.error}"))
                android.widget.Toast.makeText(ctx, str(R.string.sheet_skopirovano), android.widget.Toast.LENGTH_SHORT).show()
            }
        } else b.errorCard.visibility = View.GONE

        // «Удалить видео» — только у готовых, с подтверждением
        b.deleteBtn.visibility = if (t.status == Status.DONE && t.resultUri != null) View.VISIBLE else View.GONE
        b.deleteBtn.setOnClickListener { TaskActions.confirmDelete(ctx, t) }
        b.path.text = t.savedPath ?: t.url
        b.path.visibility = View.VISIBLE

        // Кнопки
        when (t.status) {
            Status.QUEUED -> {
                if (t.isScheduled) b.primaryBtn.set(str(R.string.sched_nachat_seychas), R.drawable.ic_play) { TaskActions.primary(ctx, t) }
                else b.primaryBtn.set(str(R.string.adapter_pauza), R.drawable.ic_pause) { TaskActions.primary(ctx, t) }
                b.secondaryBtn.set(str(R.string.adapter_otmenit), R.drawable.ic_close) { DownloadRepo.cancel(t.id) }
            }
            Status.RUNNING -> {
                b.primaryBtn.set(str(R.string.adapter_pauza), R.drawable.ic_pause) { TaskActions.primary(ctx, t) }
                b.secondaryBtn.set(str(R.string.adapter_otmenit), R.drawable.ic_close) { DownloadRepo.cancel(t.id) }
            }
            Status.PAUSED -> {
                b.primaryBtn.set(str(R.string.adapter_prodolzhit), R.drawable.ic_play) { TaskActions.primary(ctx, t) }
                b.secondaryBtn.set(str(R.string.adapter_otmenit), R.drawable.ic_close) { DownloadRepo.cancel(t.id) }
            }
            Status.DONE -> {
                b.primaryBtn.set(str(R.string.adapter_otkryt), R.drawable.ic_play) { TaskActions.open(ctx, t) }
                b.secondaryBtn.set(str(R.string.dl_podelitsya), R.drawable.ic_share) { TaskActions.share(ctx, t) }
            }
            Status.ERROR, Status.CANCELED -> {
                b.primaryBtn.set(str(R.string.adapter_povtorit), R.drawable.ic_retry) { TaskActions.primary(ctx, t) }
                b.secondaryBtn.set(str(R.string.sheet_ubrat), R.drawable.ic_delete) { DownloadRepo.remove(t.id); dismiss() }
            }
        }
    }

    private fun partSuffix(t: DownloadTask) =
        if (t.parts > 1 && (t.stage == Stage.VIDEO || t.stage == Stage.AUDIO)) str(R.string.sheet_iz, t.part.coerceAtLeast(1), t.parts) else ""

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
                if (t.total > 0) rows += str(R.string.sheet_skachano) to str(R.string.sheet_iz_2, Formats.bytes(t.downloaded), Formats.bytes(t.total))
                if (t.parts > 1) rows += str(R.string.sheet_potok) to (if (t.stage == Stage.AUDIO) str(R.string.sheet_zvuk) else str(R.string.sheet_video)) + " · %.0f%%".format(t.partProgress)
                rows += str(R.string.settings_skorost) to DownloadService.speedText(t.speedBps).ifEmpty { "—" }
                rows += str(R.string.sheet_ostalos) to DownloadService.etaText(t.eta).ifEmpty { "—" }
                if (t.fragment.isNotEmpty()) rows += str(R.string.sheet_fragmenty) to t.fragment
                if (t.connections > 0) rows += str(R.string.sheet_soedineniy) to "${t.connections} (aria2c)"
                rows += str(R.string.sheet_proshlo) to DownloadService.durationText(elapsed)
            }
            Status.DONE -> {
                rows += str(R.string.sheet_razmer_fayla) to Formats.bytes(t.fileSize)
                rows += str(R.string.sheet_zanyalo) to DownloadService.durationText(elapsed)
                if (elapsed > 0 && t.fileSize > 0) rows += str(R.string.sheet_srednyaya_skorost) to DownloadService.speedText(t.fileSize / elapsed)
                if (t.finishedAt > 0) rows += str(R.string.sheet_zaversheno) to DATE.format(Date(t.finishedAt))
            }
            Status.PAUSED, Status.ERROR, Status.CANCELED -> {
                if (t.progress > 0) rows += str(R.string.sheet_bylo_skachano) to "%.0f%%".format(t.progress)
                if (t.total > 0) rows += str(R.string.sheet_razmer_potoka) to Formats.bytes(t.total)
                if (elapsed > 0) rows += str(R.string.sheet_proshlo) to DownloadService.durationText(elapsed)
            }
            Status.QUEUED -> if (t.isScheduled) {
                rows += str(R.string.sched_nachalo) to com.ytloader.app.Scheduler.timeText(t.startAt)
                val left = (t.startAt - now) / 1000
                rows += str(R.string.sched_cherez) to DownloadService.durationText(left.coerceAtLeast(0))
            } else {
                val pos = DownloadRepo.tasks.value.filter { it.status == Status.QUEUED && !it.isScheduled }.indexOfFirst { it.id == t.id } + 1
                rows += str(R.string.sheet_mesto_v_ocheredi) to "$pos"
            }
        }

        // плитки по две в ряд: подпись сверху, крупное значение снизу
        val container = b.stats
        container.removeAllViews()
        val label = MaterialColors.getColor(container, M.attr.colorOnSurfaceVariant)
        rows.chunked(2).forEach { pair ->
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEachIndexed { i, (k, v) ->
                val tile = com.google.android.material.card.MaterialCardView(ctx).apply {
                    radius = dp(20).toFloat()
                    cardElevation = 0f
                    strokeWidth = dp(1)
                    strokeColor = androidx.core.content.ContextCompat.getColor(ctx, R.color.glass_stroke)
                    setCardBackgroundColor(androidx.core.content.ContextCompat.getColor(ctx, R.color.glass_fill_strong))
                }
                val inner = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                }
                inner.addView(TextView(ctx).apply { text = k; setTextColor(label); textSize = 12f })
                inner.addView(TextView(ctx).apply {
                    text = v; textSize = 20f; setTypeface(typeface, android.graphics.Typeface.BOLD)
                    maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                })
                tile.addView(inner)
                row.addView(tile, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i == 0 && pair.size == 2) marginEnd = dp(8)
                })
            }
            if (pair.size == 1) row.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(8) })
            container.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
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

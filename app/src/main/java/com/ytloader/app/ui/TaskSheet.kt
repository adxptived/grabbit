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
import com.google.android.material.R as M
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors
import com.ytloader.app.DownloadRepo
import com.ytloader.app.Engine
import com.ytloader.app.Prefs
import com.ytloader.app.YtErrors
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.Formats
import com.ytloader.app.R
import com.ytloader.app.Stage
import com.ytloader.app.Status
import com.ytloader.app.databinding.SheetTaskBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Подробный статус одной загрузки: этапы, скорость, размер, время, ошибка. */
class TaskSheet : BottomSheetDialogFragment() {

    private var _b: SheetTaskBinding? = null
    private val b get() = _b!!
    private val taskId get() = requireArguments().getString(ARG_ID)!!

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetTaskBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        b.logsBtn.setOnClickListener { startActivity(Intent(requireContext(), LogsActivity::class.java)) }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                // только своя задача: изменения других загрузок шторку не перерисовывают
                launch {
                    DownloadRepo.tasks.map { l -> l.find { it.id == taskId } }.distinctUntilChanged().collect { render() }
                }
                // «прошло времени», обратный отсчёт и место в очереди — раз в секунду, только пока они меняются
                launch {
                    while (true) {
                        delay(1000)
                        val t = DownloadRepo.get(taskId) ?: continue
                        if (t.status == Status.RUNNING || t.status == Status.QUEUED) render()
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        tileKeys = emptyList(); tileValues.clear(); shownFixes = null
        _b = null
        super.onDestroyView()
    }

    private fun render() {
        val t = DownloadRepo.get(taskId) ?: run { dismissAllowingStateLoss(); return }
        val ctx = requireContext()

        b.thumb.showThumb(com.ytloader.app.ThumbCache.model(t), t.id)
        b.title.text = t.title
        b.meta.text = listOf(t.platform, t.quality, DATE.format(Date(t.createdAt))).joinToString(" · ")

        // Заголовок статуса
        b.stage.text = when (t.status) {
            Status.RUNNING -> t.stageTitle + partSuffix(t)
            Status.QUEUED -> if (t.isScheduled) str(R.string.sched_nachnetsya_v, com.ytloader.app.Scheduler.timeText(t.startAt))
                else str(R.string.dl_v_ocheredi)
            Status.PAUSED -> str(R.string.sheet_na_pauze)
            Status.DONE -> str(R.string.adapter_gotovo)
            Status.ERROR -> str(R.string.adapter_oshibka)
            Status.CANCELED -> str(R.string.adapter_otmeneno)
        }
        b.percent.text = when {
            t.status == Status.DONE -> "100%"
            t.stage == Stage.SAVING -> "%.0f%%".format(t.partProgress)
            // 5.15: размер файла неизвестен — вместо «0%» сколько уже скачано
            t.isFileJob && t.total <= 0 && t.downloaded > 0 -> Formats.bytes(t.downloaded)
            else -> "%.0f%%".format(t.progress)
        }
        // у ошибки и отмены нет «0%» и пустых полос; у ждущей — только бегущая полоса, без «0%»
        val finishedBad = t.status == Status.ERROR || t.status == Status.CANCELED
        val started = t.status == Status.RUNNING || t.status == Status.DONE ||
            (t.status == Status.PAUSED && (t.progress > 0f || t.stage != Stage.WAITING))
        b.percent.visibility = if (started && t.stage != Stage.MERGING &&
            (t.stage != Stage.POSTPROCESS || t.isLocalJob)) View.VISIBLE else View.GONE
        b.progress.visibility = if (finishedBad) View.GONE else View.VISIBLE
        b.stepBar.visibility = if (started) View.VISIBLE else View.GONE

        val busy = (t.status == Status.QUEUED && !t.isScheduled) || (t.status == Status.RUNNING &&
            (t.stage == Stage.CONNECTING || t.stage == Stage.MERGING ||
                (t.stage == Stage.POSTPROCESS && !t.isLocalJob) ||
                (t.stage != Stage.SAVING && t.progress <= 0f)))
        b.progress.setMode(busy)
        if (!busy) b.progress.setProgressCompat(when {
            t.status == Status.DONE -> 100
            t.stage == Stage.SAVING -> t.partProgress.toInt()
            else -> t.progress.toInt()
        }, true)

        if (started) TaskSteps.apply(b.stepBar, t)
        renderStats(ctx, t)

        // Ошибка
        if (t.status == Status.ERROR) {
            b.errorCard.visibility = View.VISIBLE
            b.errorTitle.text = t.message
            b.errorText.text = t.error.orEmpty().lines().filter { it.isNotBlank() }.takeLast(8).joinToString("\n")
            renderFixes(t)
            b.copyErrorBtn.setOnClickListener {
                (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("error", "${t.url}\n${t.error}"))
                android.widget.Toast.makeText(ctx, str(R.string.sheet_skopirovano), android.widget.Toast.LENGTH_SHORT).show()
            }
        } else b.errorCard.visibility = View.GONE

        // «Скачать по мобильной сети» (D5): задача ждёт Wi-Fi, а ждать не хочется
        val waitsWifi = DownloadRepo.waitsForWifi(t)
        b.mobileBtn.visibility = if (waitsWifi) View.VISIBLE else View.GONE
        if (waitsWifi) b.mobileBtn.setOnClickListener {
            DownloadRepo.allowMobile(t.id)
            DownloadService.start(ctx)
        }

        // «Удалить видео» — только у готовых, с подтверждением
        b.deleteBtn.visibility = if (t.hasSavedFile) View.VISIBLE else View.GONE
        b.deleteBtn.setOnClickListener { TaskActions.confirmDelete(ctx, t) }
        b.path.text = t.savedPath ?: t.url
        b.path.visibility = View.VISIBLE

        // Кнопки
        val showActions = t.status != Status.DONE || t.hasSavedFile
        b.primaryBtn.visibility = if (showActions) View.VISIBLE else View.GONE
        b.secondaryBtn.visibility = b.primaryBtn.visibility
        when (t.status) {
            Status.QUEUED -> {
                if (t.isScheduled) b.primaryBtn.set(str(R.string.sched_nachat_seychas), R.drawable.ic_play) { TaskActions.primary(ctx, t) }
                else b.primaryBtn.set(str(R.string.adapter_pauza), R.drawable.ic_pause) { TaskActions.primary(ctx, t) }
                b.secondaryBtn.set(str(R.string.adapter_otmenit), R.drawable.ic_close) { cancelWithUndo(t) }
            }
            Status.RUNNING -> {
                b.primaryBtn.set(str(R.string.adapter_pauza), R.drawable.ic_pause) { TaskActions.primary(ctx, t) }
                b.secondaryBtn.set(str(R.string.adapter_otmenit), R.drawable.ic_close) { cancelWithUndo(t) }
            }
            Status.PAUSED -> {
                b.primaryBtn.set(str(R.string.adapter_prodolzhit), R.drawable.ic_play) { TaskActions.primary(ctx, t) }
                b.secondaryBtn.set(str(R.string.adapter_otmenit), R.drawable.ic_close) { cancelWithUndo(t) }
            }
            Status.DONE -> {
                b.primaryBtn.set(str(R.string.adapter_otkryt), if (downloadKind(t) != 3) R.drawable.ic_play else R.drawable.ic_open) { TaskActions.open(ctx, t) }
                b.secondaryBtn.set(str(R.string.dl_podelitsya), R.drawable.ic_share) { TaskActions.share(ctx, t) }
            }
            Status.ERROR, Status.CANCELED -> {
                b.primaryBtn.set(str(R.string.adapter_povtorit), R.drawable.ic_retry) { TaskActions.primary(ctx, t) }
                b.secondaryBtn.set(str(R.string.sheet_ubrat), R.drawable.ic_delete) {
                    // «Убрать» без вопроса, но с «Вернуть» — как у свайпа
                    val act = activity as? MainActivity
                    DownloadRepo.remove(t.id)
                    dismiss()
                    act?.snackbar(str(R.string.sheet_ubrano), com.google.android.material.snackbar.Snackbar.LENGTH_LONG)
                        ?.setAction(str(R.string.sheet_vernut)) { DownloadRepo.restore(t) }?.show()
                }
            }
        }
    }

    /** «Отменить» с возможностью вернуть: загрузка снова встанет в очередь (5.9). */
    private fun cancelWithUndo(t: DownloadTask) {
        val ctx = requireContext().applicationContext
        DownloadRepo.cancel(t.id)
        com.google.android.material.snackbar.Snackbar.make(b.root, str(R.string.sheet_otmeneno), com.google.android.material.snackbar.Snackbar.LENGTH_LONG)
            .setAction(str(R.string.sheet_vernut)) {
                if (t.isScheduled) {
                    // запланированная остаётся запланированной, а не стартует сразу
                    DownloadRepo.update(t.id) {
                        if (it.status != Status.CANCELED) it
                        else it.copy(status = Status.QUEUED, stage = Stage.WAITING, message = str(R.string.dl_v_ocheredi), wait = com.ytloader.app.Wait.QUEUE)
                    }
                    com.ytloader.app.Scheduler.arm(ctx)
                    if (t.startAt <= System.currentTimeMillis()) DownloadService.start(ctx)
                } else {
                    DownloadRepo.resume(t.id)
                    DownloadService.start(ctx)
                }
            }
            .show()
    }

    private var shownFixes: List<YtErrors.Fix>? = null

    /** Кнопки по типу ошибки: обновить движок, войти, другое качество, без субтитров… */
    private fun renderFixes(t: DownloadTask) {
        val fixes = YtErrors.fixes(
            t.error.orEmpty(), t.message, ipv4On = Prefs.forceIpv4,
            hasCookies = Prefs.cookiesFile().let { it.exists() && it.length() > 0 },
        ).filterNot { it == YtErrors.Fix.NO_SUBS && t.noSubs }
        if (fixes == shownFixes) return
        shownFixes = fixes
        val group = b.errorActions
        group.removeAllViews()
        for (f in fixes) {
            val chip = com.google.android.material.chip.Chip(requireContext()).apply {
                text = str(fixLabel(f))
                isCheckable = false
                setOnClickListener { applyFix(f, t, this) }
            }
            group.addView(chip)
        }
        group.visibility = if (fixes.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun fixLabel(f: YtErrors.Fix) = when (f) {
        YtErrors.Fix.UPDATE_ENGINE -> R.string.fix_update_engine
        YtErrors.Fix.LOGIN -> R.string.fix_login
        YtErrors.Fix.OTHER_QUALITY -> R.string.fix_other_quality
        YtErrors.Fix.NO_SUBS -> R.string.fix_no_subs
        YtErrors.Fix.STANDARD_DOWNLOADER -> R.string.fix_standard
        YtErrors.Fix.IPV4 -> R.string.fix_ipv4
        YtErrors.Fix.CLEAR_CACHE -> R.string.fix_clear_cache
        YtErrors.Fix.REPORT -> R.string.fix_report
    }

    private fun retry(t: DownloadTask) {
        DownloadRepo.resume(t.id)
        DownloadService.start(requireContext())
    }

    private fun applyFix(f: YtErrors.Fix, t: DownloadTask, chip: View) {
        val app = requireContext().applicationContext
        fun toast(s: String) = android.widget.Toast.makeText(app, s, android.widget.Toast.LENGTH_LONG).show()
        when (f) {
            YtErrors.Fix.UPDATE_ENGINE -> {
                chip.isEnabled = false
                (chip as? TextView)?.text = str(R.string.settings_obnovlyayu)
                com.ytloader.app.App.scope.launch {
                    val r = runCatching { Engine.awaitReady(); Engine.update(app) }
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        r.onSuccess { toast(it); if (DownloadRepo.get(t.id)?.status == Status.ERROR) { DownloadRepo.resume(t.id); DownloadService.start(app) } }
                            .onFailure { toast(str(R.string.main_ne_udalos_obnovit, DownloadService.humanError(it.message ?: ""))) }
                        if (_b != null) { shownFixes = null; render() }
                    }
                }
            }
            YtErrors.Fix.LOGIN -> startActivity(Intent(requireContext(), LoginActivity::class.java))
            YtErrors.Fix.OTHER_QUALITY -> {
                val act = activity as? MainActivity ?: return
                dismiss()
                act.openTab(R.id.nav_home)
                act.b.urlInput.setText(t.url)
                act.fetch()
            }
            YtErrors.Fix.NO_SUBS -> {
                DownloadRepo.update(t.id) { it.copy(noSubs = true) }
                retry(t)
            }
            YtErrors.Fix.STANDARD_DOWNLOADER -> {
                Prefs.downloader = "native"
                toast(str(R.string.fix_standard_done))
                retry(t)
            }
            YtErrors.Fix.IPV4 -> {
                Prefs.forceIpv4 = true
                toast(str(R.string.fix_ipv4_done))
                retry(t)
            }
            YtErrors.Fix.CLEAR_CACHE -> {
                chip.isEnabled = false
                com.ytloader.app.App.scope.launch {
                    val freed = runCatching { com.ytloader.app.CacheCleaner.clear(app) }.getOrDefault(0L)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        toast(if (freed > 0) str(R.string.settings_osvobozhdeno, Formats.bytes(freed)) else str(R.string.settings_kesh_uzhe_pust))
                        if (_b != null) chip.isEnabled = true
                    }
                }
            }
            YtErrors.Fix.REPORT -> (activity as? androidx.appcompat.app.AppCompatActivity)?.let { ReportShare.share(it) }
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
        }.coerceAtLeast(0)
        when (t.status) {
            Status.RUNNING -> {
                if (t.total > 0) rows += str(R.string.sheet_skachano) to str(R.string.sheet_iz_2, Formats.bytes(t.downloaded), Formats.bytes(t.total))
                else if (t.isFileJob && t.downloaded > 0) rows += str(R.string.sheet_skachano) to Formats.bytes(t.downloaded)
                if (t.parts > 1) rows += str(R.string.sheet_potok) to (if (t.stage == Stage.AUDIO) str(R.string.sheet_zvuk) else str(R.string.sheet_video)).replaceFirstChar { it.titlecase() } + " · %.0f%%".format(t.partProgress)
                rows += str(R.string.settings_skorost) to DownloadService.speedText(t.speedBps).ifEmpty { "—" }
                rows += str(R.string.sheet_ostalos) to DownloadService.etaText(t.eta).ifEmpty { "—" }
                if (t.fragment.isNotEmpty()) rows += str(R.string.sheet_fragmenty) to t.fragment
                // у файлов несколько соединений — свой загрузчик, не aria2c
                if (t.connections > 0) rows += str(R.string.sheet_soedineniy) to if (t.isFileJob) "${t.connections}" else "${t.connections} (aria2c)"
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

        // плитки по две в ряд: подпись сверху, крупное значение снизу. Набор строк тот же —
        // меняем только текст значений (без мерцания и сброса фокуса TalkBack)
        val keys = rows.map { it.first }
        if (keys == tileKeys && tileValues.size == rows.size) {
            rows.forEachIndexed { i, (_, v) ->
                if (tileValues[i].text != v) { tileValues[i].text = v; tileValues[i].fitToWidth(20f, 13f) }
            }
            return
        }
        tileKeys = keys
        tileValues.clear()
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
                    // в светлой теме — сиреневая плитка, а не белая на белой шторке
                    setCardBackgroundColor(androidx.core.content.ContextCompat.getColor(ctx, R.color.pill_off_card))
                }
                val inner = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                }
                inner.addView(TextView(ctx).apply { text = k; setTextColor(label); textSize = 12f })
                inner.addView(TextView(ctx).apply {
                    text = v; textSize = 20f; setTypeface(typeface, android.graphics.Typeface.BOLD)
                    maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                    // длинное значение («75.0 МБ из 180.0 МБ») — мельче, но целиком
                    fitToWidth(20f, 13f)
                }.also { tileValues += it })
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

    private var tileKeys: List<String> = emptyList()
    private val tileValues = mutableListOf<TextView>()

    private fun com.google.android.material.button.MaterialButton.set(text: String, icon: Int, click: () -> Unit) {
        this.text = text
        setIconResource(icon)
        setOnClickListener { click() }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val ARG_ID = "id"
        // формат даты — по языку системы, а не всегда русский
        private val DATE get() = SimpleDateFormat(
            android.text.format.DateFormat.getBestDateTimePattern(Locale.getDefault(), "ddMMyyyyHHmm"), Locale.getDefault())

        fun newInstance(id: String) = TaskSheet().apply { arguments = bundleOf(ARG_ID to id) }
    }
}

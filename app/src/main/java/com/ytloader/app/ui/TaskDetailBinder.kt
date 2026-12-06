package com.ytloader.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.fragment.app.Fragment
import com.google.android.material.R as M
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.ytloader.app.ChaptersHelper
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.FileIntegrity
import com.ytloader.app.Formats
import com.ytloader.app.Prefs
import com.ytloader.app.R
import com.ytloader.app.Saver
import com.ytloader.app.ScheduleConditions
import com.ytloader.app.Scheduler
import com.ytloader.app.Stage
import com.ytloader.app.Status
import com.ytloader.app.TaskOps
import com.ytloader.app.ThumbCache
import com.ytloader.app.Wait
import com.ytloader.app.YtErrors
import com.ytloader.app.databinding.SheetTaskBinding
import com.ytloader.app.str
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Общий биндер карточки задачи для [TaskSheet] и планшетной правой панели [TaskDetailFragment]. */
@Suppress("TooManyFunctions")
internal class TaskDetailBinder(
    private val fragment: Fragment,
    private val currentTaskId: () -> String?,
    private val onTaskGone: () -> Unit,
) {
    private var tileKeys: List<String> = emptyList()
    private val tileValues = mutableListOf<TextView>()
    private var shownFixes: List<YtErrors.Fix>? = null

    private val storagePermission = fragment.registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) currentTaskId()?.let { DownloadRepo.get(it) }?.let { retry(it) }
    }

    private val pickDestination = fragment.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val tid = currentTaskId() ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { fragment.requireContext().contentResolver.takePersistableUriPermission(uri, flags) }
            .onSuccess {
                Prefs.treeUri = uri.toString()
                DownloadRepo.changeDestination(tid)
                DownloadRepo.get(tid)?.let(::retry)
            }.onFailure {
                Toast.makeText(fragment.requireContext(), str(R.string.audit_folder_no_access), Toast.LENGTH_LONG).show()
            }
    }

    private val pickRelinkFile = fragment.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val tid = currentTaskId() ?: return@registerForActivityResult
        val ctx = fragment.context ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val info = FileIntegrity.queryRelinkInfo(ctx, uri)
        DownloadRepo.relinkFile(tid, info.uriString, info.displayPath, info.fileSize)
        Toast.makeText(ctx, str(R.string.integrity_relink_done), Toast.LENGTH_SHORT).show()
    }

    fun reset() {
        tileKeys = emptyList()
        tileValues.clear()
        shownFixes = null
    }

    fun clearFixCache() {
        shownFixes = null
    }

    fun bind(b: SheetTaskBinding) {
        val id = currentTaskId() ?: return
        val t = DownloadRepo.get(id) ?: run { onTaskGone(); return }
        val ctx = fragment.context ?: return
        bindHeader(b, ctx, t)
        renderProgressHeader(b, t)
        renderStats(b, ctx, t)
        renderErrorBox(b, ctx, t)
        renderPathCard(b, ctx, t)
        renderSheetButtons(b, ctx, t)
        renderQuickActions(b, ctx, t)
        b.deleteBtn.visibility = if (t.hasSavedFile && !t.fileMissing) View.VISIBLE else View.GONE
        b.deleteBtn.setOnClickListener { TaskActions.confirmDelete(ctx, t) }
    }

    private fun bindHeader(b: SheetTaskBinding, ctx: Context, t: DownloadTask) {
        b.thumb.showThumb(ThumbCache.model(t), t.id)
        val ext = downloadExtension(t).uppercase().takeIf { t.hasSavedFile && !t.fileMissing && it.length in 2..4 }
        b.thumbBadge.text = ext.orEmpty()
        b.thumbBadge.visibility = if (ext != null) View.VISIBLE else View.GONE
        val hasHttp = Uri.parse(t.url).scheme in setOf("http", "https")
        b.thumbCard.setOnClickListener {
            when {
                t.hasSavedFile && !t.fileMissing -> TaskActions.open(ctx, t)
                hasHttp -> runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(t.url))) }
            }
        }
        b.title.text = t.title
        b.meta.text = listOf(t.platform, formatDetailDate(t.createdAt)).joinToString(" · ")
        renderStatusBadge(b, ctx, t)
    }

    private fun renderStatusBadge(b: SheetTaskBinding, ctx: Context, t: DownloadTask) {
        if (t.status == Status.RUNNING) {
            b.statusBadge.visibility = View.GONE
            return
        }
        b.statusBadge.visibility = View.VISIBLE
        val (label, bgColor, fgColor) = when {
            t.status == Status.PAUSED -> {
                val warn = ContextCompat.getColor(ctx, R.color.c_warning)
                Triple(str(R.string.sheet_na_pauze), ColorUtils.setAlphaComponent(warn, 36), warn)
            }
            t.status == Status.DONE && t.fileMissing -> {
                val warn = ContextCompat.getColor(ctx, R.color.c_warning)
                Triple(str(R.string.integrity_missing_badge), ColorUtils.setAlphaComponent(warn, 36), warn)
            }
            t.status == Status.DONE -> {
                val ok = ContextCompat.getColor(ctx, R.color.c_success)
                Triple(str(R.string.adapter_gotovo), ColorUtils.setAlphaComponent(ok, 40), ok)
            }
            t.status == Status.ERROR -> Triple(
                str(R.string.adapter_oshibka),
                MaterialColors.getColor(b.statusBadge, M.attr.colorErrorContainer),
                MaterialColors.getColor(b.statusBadge, M.attr.colorOnErrorContainer),
            )
            else -> Triple(
                headerStageText(t),
                ContextCompat.getColor(ctx, R.color.pill_off_card),
                MaterialColors.getColor(b.statusBadge, M.attr.colorOnSurfaceVariant),
            )
        }
        b.statusBadge.text = label
        b.statusBadge.backgroundTintList = ColorStateList.valueOf(bgColor)
        b.statusBadge.setTextColor(fgColor)
    }

    private fun renderProgressHeader(b: SheetTaskBinding, t: DownloadTask) {
        val showCard = t.status == Status.RUNNING ||
            (t.status == Status.PAUSED && (t.progress > 0f || t.stage != Stage.WAITING))
        b.progressCard.visibility = if (showCard) View.VISIBLE else View.GONE
        if (!showCard) return
        b.stage.text = if (t.status == Status.PAUSED) t.stageTitle + partSuffix(t) else headerStageText(t)
        b.percent.text = headerPercentText(t)
        b.percent.visibility = if (showHeaderPercent(t)) View.VISIBLE else View.GONE
        val indeterminate = isIndeterminateHeader(t)
        b.progress.visibility = View.VISIBLE
        b.progress.setMode(indeterminate)
        if (!indeterminate) b.progress.setProgressCompat(headerProgressValue(t), true)
        b.stepBar.visibility = View.VISIBLE
        TaskSteps.apply(b.stepBar, t)
    }

    private fun renderPathCard(b: SheetTaskBinding, ctx: Context, t: DownloadTask) {
        val display = if (t.fileMissing) str(R.string.integrity_missing_badge) else (t.savedPath ?: if (t.isLocalJob) t.title else t.url)
        b.path.text = display
        val sourceLink = !t.fileMissing && t.savedPath == null && Uri.parse(t.url).scheme in setOf("http", "https")
        b.path.setCompoundDrawablesRelativeWithIntrinsicBounds(
            if (sourceLink) R.drawable.ic_link else R.drawable.ic_folder,
            0,
            0,
            0,
        )
        b.pathCopyBtn.visibility = if (t.fileMissing) View.GONE else View.VISIBLE
        b.pathOpenBtn.visibility = if (sourceLink) View.VISIBLE else View.GONE
        b.pathCopyBtn.contentDescription = str(if (sourceLink) R.string.dl_skopirovat_ssylku else R.string.sheet_skopirovat_put)
        val onCopy = View.OnClickListener {
            if (sourceLink) {
                TaskActions.copyLink(ctx, t)
            } else {
                (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("path", display))
                Toast.makeText(ctx, str(R.string.sheet_skopirovano), Toast.LENGTH_SHORT).show()
            }
        }
        b.pathCopyBtn.setOnClickListener(onCopy)
        b.pathCard.setOnClickListener(if (t.fileMissing) null else onCopy)
        b.pathCard.isClickable = !t.fileMissing
        b.pathCard.isFocusable = !t.fileMissing
        b.pathOpenBtn.setOnClickListener {
            runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(t.url))) }
        }
    }

    private fun renderErrorBox(b: SheetTaskBinding, ctx: Context, t: DownloadTask) {
        if (t.status != Status.ERROR) {
            b.taskErrorCard.visibility = View.GONE
            return
        }
        b.taskErrorCard.visibility = View.VISIBLE
        b.taskErrorTitle.text = t.message
        b.taskErrorText.text = t.error.orEmpty().lines().filter { it.isNotBlank() }.takeLast(5).joinToString("\n")
        renderFixes(b, ctx, t)
        b.copyErrorBtn.setOnClickListener {
            (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("error", "${t.url}\n${t.error}"))
            Toast.makeText(ctx, str(R.string.sheet_skopirovano), Toast.LENGTH_SHORT).show()
        }
    }

    private fun renderQuickActions(b: SheetTaskBinding, ctx: Context, t: DownloadTask) {
        bindMobileOrScheduleBtn(b, ctx, t)
        bindPlayNextBtn(b, ctx, t)
        bindSpeedLimitBtn(b, t)
        bindMediaQuickActions(b, t)
        bindRetryAndSubsQuickActions(b, ctx, t)
        val anyVisible = (0 until b.quickActionsRow.childCount).any {
            b.quickActionsRow.getChildAt(it).visibility == View.VISIBLE
        }
        b.quickActionsScroll.visibility = if (anyVisible) View.VISIBLE else View.GONE
    }

    private fun bindMobileOrScheduleBtn(b: SheetTaskBinding, ctx: Context, t: DownloadTask) {
        val waitsWifi = DownloadRepo.waitsForWifi(t)
        val condBlocked = t.wait == Wait.WAIT_CHARGING || t.wait == Wait.WAIT_WINDOW
        b.mobileBtn.visibility = if (waitsWifi || t.isScheduled || condBlocked) View.VISIBLE else View.GONE
        if (t.isScheduled || condBlocked) {
            b.mobileBtn.text = str(R.string.sched_reschedule)
            b.mobileBtn.setOnClickListener {
                val fm = fragment.parentFragmentManager
                if (!fm.isStateSaved && fm.findFragmentByTag("reschedule") == null) {
                    SchedulePickerDialogFragment.newInstance(t.id, t.startAt).show(fm, "reschedule")
                }
            }
        } else if (waitsWifi) {
            b.mobileBtn.text = str(R.string.task_skachat_po_mobilnoy)
            b.mobileBtn.setOnClickListener { DownloadRepo.allowMobile(t.id); DownloadService.start(ctx) }
        }
    }

    private fun bindPlayNextBtn(b: SheetTaskBinding, ctx: Context, t: DownloadTask) {
        val canPlayNext = t.status == Status.QUEUED && !t.isScheduled &&
            DownloadRepo.tasks.value.count { it.status == Status.QUEUED && !it.isScheduled } > 1
        b.playNextBtn.visibility = if (canPlayNext) View.VISIBLE else View.GONE
        b.playNextBtn.setOnClickListener {
            if (DownloadRepo.moveToNext(t.id)) {
                Toast.makeText(ctx, str(R.string.queue_play_next_done), Toast.LENGTH_SHORT).show()
                DownloadService.start(ctx)
            }
        }
    }

    private fun bindSpeedLimitBtn(b: SheetTaskBinding, t: DownloadTask) {
        val activeStatus = t.status in setOf(Status.QUEUED, Status.RUNNING, Status.PAUSED)
        b.speedLimitBtn.visibility = if (!t.isLocalJob && activeStatus) View.VISIBLE else View.GONE
        b.speedLimitBtn.text = if (t.speedLimitKbps > 0) {
            "${str(R.string.queue_speed_limit)}: ${str(R.string.queue_speed_val, t.speedLimitKbps)}"
        } else {
            str(R.string.queue_speed_limit)
        }
        b.speedLimitBtn.setOnClickListener { fragment.activity?.showTaskSpeedLimitDialog(t.id) }
    }

    private fun bindMediaQuickActions(b: SheetTaskBinding, t: DownloadTask) {
        val hasUsableFile = t.hasSavedFile && !t.fileMissing
        bindChaptersQuickAction(b, t, hasUsableFile)
        val mainAct = (fragment.activity as? MainActivity)?.takeIf { hasUsableFile }
        val kind = downloadKind(t)
        val isMedia = kind == 1 || kind == 2
        if (mainAct == null || !isMedia) {
            b.trimBtn.visibility = View.GONE
            b.mp3Btn.visibility = View.GONE
            b.compressBtn.visibility = View.GONE
            return
        }
        b.trimBtn.visibility = View.VISIBLE
        b.trimBtn.setOnClickListener { dismissIfSheet(); mainAct.askTrim(t) }
        val canMp3 = downloadExtension(t) != "mp3"
        b.mp3Btn.visibility = if (canMp3) View.VISIBLE else View.GONE
        b.mp3Btn.setOnClickListener { mainAct.addJob(t, "mp3", null); dismissIfSheet() }
        b.compressBtn.visibility = if (kind == 1) View.VISIBLE else View.GONE
        b.compressBtn.setOnClickListener { dismissIfSheet(); mainAct.askCompress(t) }
    }

    private fun bindChaptersQuickAction(b: SheetTaskBinding, t: DownloadTask, hasUsableFile: Boolean) {
        val hasChapters = hasUsableFile && ChaptersHelper.parseFromInfoJson(t.infoJson).isNotEmpty()
        b.chaptersBtn.visibility = if (hasChapters) View.VISIBLE else View.GONE
        b.chaptersBtn.setOnClickListener { openChaptersFromTask(t.id) }
    }

    private fun bindRetryAndSubsQuickActions(b: SheetTaskBinding, ctx: Context, t: DownloadTask) {
        b.relinkBtn.visibility = if (t.status == Status.DONE && t.fileMissing) View.VISIBLE else View.GONE
        b.relinkBtn.setOnClickListener { pickRelinkFile.launch(arrayOf("*/*")) }

        val ext = downloadExtension(t)
        val hasUsableFile = t.hasSavedFile && !t.fileMissing
        val isSubsFile = hasUsableFile && (t.isSubsJob || ext == "srt" || ext == "vtt")
        b.subsSearchBtn.visibility = if (isSubsFile) View.VISIBLE else View.GONE
        b.subsSearchBtn.setOnClickListener { openSubsSearchFromTask(t) }

        b.downloadAgainBtn.visibility = if (!t.isLocalJob && t.status == Status.DONE) View.VISIBLE else View.GONE
        b.downloadAgainBtn.setOnClickListener { enqueueDownloadAgain(ctx, t) }

        val stopped = t.status == Status.CANCELED || t.status == Status.ERROR
        val mainAct = fragment.activity as? MainActivity
        b.otherQualityBtn.visibility = if (!t.isLocalJob && stopped && mainAct != null) View.VISIBLE else View.GONE
        b.otherQualityBtn.setOnClickListener { openHomeForOtherQuality(t.url) }
    }

    private fun openChaptersFromTask(taskId: String) {
        val fm = fragment.parentFragmentManager
        if (!fm.isStateSaved && fm.findFragmentByTag("chapters_split") == null) {
            dismissIfSheet()
            ChaptersBottomSheet.forTask(taskId).show(fm, "chapters_split")
        }
    }

    private fun openSubsSearchFromTask(t: DownloadTask) {
        val fm = fragment.parentFragmentManager
        if (!fm.isStateSaved && fm.findFragmentByTag("subs_search") == null) {
            SubtitleSearchSheet.forSubsTask(t.id, t.resultUri).show(fm, "subs_search")
        }
    }

    private fun enqueueDownloadAgain(ctx: Context, t: DownloadTask) {
        val added = DownloadRepo.add(listOf(downloadAgain(t)), allowDuplicate = true).added
        if (added.isNotEmpty()) {
            DownloadService.start(ctx)
            Toast.makeText(ctx, str(R.string.home_v_ochered_dobavleno, added.size), Toast.LENGTH_SHORT).show()
        }
        dismissIfSheet()
    }

    private fun openHomeForOtherQuality(url: String) {
        val act = fragment.activity as? MainActivity ?: return
        dismissIfSheet()
        if (fragment !is TaskSheet) onTaskGone()
        act.openTab(R.id.nav_home)
        act.b.urlInput.setText(url)
        act.fetch()
    }

    private fun dismissIfSheet() {
        (fragment as? TaskSheet)?.dismissAllowingStateLoss()
    }

    private fun renderSheetButtons(b: SheetTaskBinding, ctx: Context, t: DownloadTask) {
        b.primaryActionsRow.visibility = View.VISIBLE
        when (t.status) {
            Status.QUEUED -> {
                b.primaryBtn.visibility = View.VISIBLE
                b.secondaryBtn.visibility = View.VISIBLE
                bindQueuedButtons(b, ctx, t)
            }
            Status.RUNNING -> {
                b.primaryBtn.visibility = View.VISIBLE
                b.secondaryBtn.visibility = View.VISIBLE
                b.primaryBtn.set(str(R.string.adapter_pauza), R.drawable.ic_pause) { TaskActions.primary(ctx, t) }
                b.secondaryBtn.set(str(R.string.adapter_otmenit), R.drawable.ic_close) { cancelWithUndo(b, t) }
            }
            Status.PAUSED -> {
                b.primaryBtn.visibility = View.VISIBLE
                b.secondaryBtn.visibility = View.VISIBLE
                b.primaryBtn.set(str(R.string.adapter_prodolzhit), R.drawable.ic_play) { TaskActions.primary(ctx, t) }
                b.secondaryBtn.set(str(R.string.adapter_otmenit), R.drawable.ic_close) { cancelWithUndo(b, t) }
            }
            Status.DONE -> bindDoneButtons(b, ctx, t)
            Status.ERROR, Status.CANCELED -> {
                b.primaryBtn.visibility = View.VISIBLE
                b.secondaryBtn.visibility = View.VISIBLE
                b.primaryBtn.set(str(R.string.adapter_povtorit), R.drawable.ic_retry) { TaskActions.primary(ctx, t) }
                b.secondaryBtn.set(str(R.string.sheet_ubrat), R.drawable.ic_delete) { removeTaskWithUndo(t) }
            }
        }
    }

    private fun bindDoneButtons(b: SheetTaskBinding, ctx: Context, t: DownloadTask) {
        if (t.hasSavedFile && !t.fileMissing) {
            b.primaryBtn.visibility = View.VISIBLE
            b.secondaryBtn.visibility = View.VISIBLE
            b.primaryBtn.set(str(R.string.adapter_otkryt), if (downloadKind(t) != 3) R.drawable.ic_play else R.drawable.ic_open) {
                TaskActions.open(ctx, t)
            }
            b.secondaryBtn.set(str(R.string.dl_podelitsya), R.drawable.ic_share) { TaskActions.share(ctx, t) }
        } else {
            b.primaryBtn.visibility = View.GONE
            b.secondaryBtn.visibility = View.VISIBLE
            b.secondaryBtn.set(str(R.string.sheet_ubrat), R.drawable.ic_delete) { removeTaskWithUndo(t) }
        }
    }

    private fun removeTaskWithUndo(t: DownloadTask) {
        val act = fragment.activity as? MainActivity
        DownloadRepo.remove(t.id)
        onTaskGone()
        act?.snackbar(str(R.string.sheet_ubrano), Snackbar.LENGTH_LONG)
            ?.setAction(str(R.string.sheet_vernut)) { DownloadRepo.restore(t) }?.show()
    }

    private fun bindQueuedButtons(b: SheetTaskBinding, ctx: Context, t: DownloadTask) {
        val startImmediate = t.isScheduled || t.wait == Wait.WAIT_CHARGING || t.wait == Wait.WAIT_WINDOW
        if (startImmediate) {
            b.primaryBtn.set(str(R.string.sched_nachat_seychas), R.drawable.ic_play) {
                DownloadRepo.startNow(t.id)
                DownloadService.start(ctx)
            }
        } else {
            b.primaryBtn.set(str(R.string.adapter_pauza), R.drawable.ic_pause) { TaskActions.primary(ctx, t) }
        }
        b.secondaryBtn.set(str(R.string.adapter_otmenit), R.drawable.ic_close) { cancelWithUndo(b, t) }
    }

    private fun cancelWithUndo(b: SheetTaskBinding, t: DownloadTask) {
        val ctx = fragment.context ?: return
        TaskActions.cancelWithUndo(ctx, b.root, t)
    }

    private fun renderDestinationFixes(b: SheetTaskBinding, ctx: Context, tid: String) {
        b.taskErrorActions.removeAllViews()
        for (label in listOf(R.string.audit_choose_folder, R.string.audit_save_internal)) {
            b.taskErrorActions.addView(
                Chip(ctx).apply {
                    text = str(label)
                    isCheckable = false
                    setOnClickListener {
                        if (label == R.string.audit_choose_folder) {
                            pickDestination.launch(null)
                        } else {
                            Prefs.treeUri = ""
                            DownloadRepo.changeDestination(tid)
                            if (Saver.needsStoragePermission(ctx)) askStoragePermission()
                            else DownloadRepo.get(tid)?.let(::retry)
                        }
                    }
                },
            )
        }
        b.taskErrorActions.visibility = View.VISIBLE
    }

    private fun askStoragePermission() {
        val ctx = fragment.context ?: return
        MaterialAlertDialogBuilder(ctx)
            .setMessage(R.string.audit_storage_explanation)
            .setPositiveButton(R.string.audit_storage_allow) { _, _ ->
                storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun renderFixes(b: SheetTaskBinding, ctx: Context, t: DownloadTask) {
        if (t.destinationError) {
            shownFixes = null
            renderDestinationFixes(b, ctx, t.id)
            return
        }
        val fixes = YtErrors.fixes(
            t.error.orEmpty(),
            t.message,
            ipv4On = Prefs.forceIpv4,
            hasCookies = Prefs.cookiesFile().let { it.exists() && it.length() > 0 },
        ).filterNot { it == YtErrors.Fix.NO_SUBS && t.noSubs }
        val updating = TaskOps.busyEngineUpdate.value
        val clearing = TaskOps.busyCacheClear.value
        val group = b.taskErrorActions
        if (fixes == shownFixes && !updating && !clearing) return
        shownFixes = fixes
        group.removeAllViews()
        fixes.forEach { f -> group.addView(buildFixChip(ctx, f, t, updating, clearing)) }
        group.visibility = if (fixes.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun buildFixChip(ctx: Context, f: YtErrors.Fix, t: DownloadTask, updating: Boolean, clearing: Boolean) = Chip(ctx).apply {
        text = if (f == YtErrors.Fix.UPDATE_ENGINE && updating) str(R.string.settings_obnovlyayu) else str(fixLabel(f))
        val locked = (f == YtErrors.Fix.UPDATE_ENGINE && updating) || (f == YtErrors.Fix.CLEAR_CACHE && clearing)
        isEnabled = !locked
        isCheckable = false
        setOnClickListener { applyFix(f, t) }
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
        val ctx = fragment.context ?: return
        DownloadRepo.resume(t.id)
        DownloadService.start(ctx)
    }

    private fun applyFix(f: YtErrors.Fix, t: DownloadTask) {
        val ctx = fragment.context ?: return
        val app = ctx.applicationContext
        when (f) {
            YtErrors.Fix.UPDATE_ENGINE -> TaskOps.updateEngineAndRetry(app, t.id)
            YtErrors.Fix.LOGIN -> fragment.startActivity(Intent(ctx, LoginActivity::class.java))
            YtErrors.Fix.OTHER_QUALITY -> openHomeForOtherQuality(t.url)
            YtErrors.Fix.NO_SUBS -> { DownloadRepo.update(t.id) { it.copy(noSubs = true) }; retry(t) }
            YtErrors.Fix.STANDARD_DOWNLOADER -> {
                Prefs.downloader = "native"
                Toast.makeText(app, str(R.string.fix_standard_done), Toast.LENGTH_LONG).show()
                retry(t)
            }
            YtErrors.Fix.IPV4 -> {
                Prefs.forceIpv4 = true
                Toast.makeText(app, str(R.string.fix_ipv4_done), Toast.LENGTH_LONG).show()
                retry(t)
            }
            YtErrors.Fix.CLEAR_CACHE -> TaskOps.clearCache(app)
            YtErrors.Fix.REPORT -> (fragment.activity as? androidx.appcompat.app.AppCompatActivity)?.let { ReportShare.share(it) }
        }
    }

    private fun renderStats(b: SheetTaskBinding, ctx: Context, t: DownloadTask) {
        val rows = buildTaskStatRows(t)
        b.stats.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
        val keys = rows.map { it.first }
        if (keys == tileKeys && tileValues.size == rows.size) {
            rows.forEachIndexed { i, (_, v) ->
                if (tileValues[i].text != v) { tileValues[i].text = v; tileValues[i].fitToWidth(14f, 12f) }
            }
            return
        }
        tileKeys = keys
        tileValues.clear()
        val container = b.stats
        container.removeAllViews()
        val labelColor = MaterialColors.getColor(container, M.attr.colorOnSurfaceVariant)
        rows.chunked(2).forEach { pair ->
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEachIndexed { i, (k, v) -> row.addView(buildStatTile(ctx, k, v, labelColor, i == 0 && pair.size == 2)) }
            container.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) },
            )
        }
    }

    private fun buildStatTile(ctx: Context, label: String, value: String, labelColor: Int, endMargin: Boolean): View {
        val tile = MaterialCardView(ctx).apply {
            radius = dp(14).toFloat()
            cardElevation = 0f
            strokeWidth = dp(1)
            strokeColor = ContextCompat.getColor(ctx, R.color.glass_stroke)
            setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.pill_off_card))
        }
        val inner = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        inner.addView(TextView(ctx).apply { text = label; setTextColor(labelColor); textSize = 11f })
        inner.addView(
            TextView(ctx).apply {
                text = value
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                fitToWidth(14f, 12f)
            }.also { tileValues += it },
        )
        tile.addView(inner)
        tile.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            if (endMargin) marginEnd = dp(6)
        }
        return tile
    }

    private fun dp(v: Int) = (v * fragment.resources.displayMetrics.density).toInt()

    private fun MaterialButton.set(text: String, iconRes: Int, onClick: () -> Unit) {
        this.text = text
        setIconResource(iconRes)
        setOnClickListener { onClick() }
    }
}

private fun headerStageText(t: DownloadTask): String = when (t.status) {
    Status.RUNNING -> t.stageTitle + partSuffix(t)
    Status.QUEUED -> when {
        t.isScheduled -> str(R.string.sched_nachnetsya_v, Scheduler.timeText(t.startAt))
        t.wait != Wait.QUEUE && t.message.isNotBlank() -> t.message
        else -> str(R.string.dl_v_ocheredi)
    }
    Status.PAUSED -> str(R.string.sheet_na_pauze)
    Status.DONE -> str(R.string.adapter_gotovo)
    Status.ERROR -> str(R.string.adapter_oshibka)
    Status.CANCELED -> str(R.string.adapter_otmeneno)
}

private fun headerPercentText(t: DownloadTask): String = when {
    t.status == Status.DONE -> "100%"
    t.stage == Stage.SAVING -> "%.0f%%".format(t.partProgress)
    t.isFileJob && t.total <= 0 && t.downloaded > 0 -> Formats.bytes(t.downloaded)
    else -> "%.0f%%".format(t.progress)
}

private fun showHeaderPercent(t: DownloadTask): Boolean =
    t.stage != Stage.MERGING && (t.stage != Stage.POSTPROCESS || t.isLocalJob)

private fun isIndeterminateHeader(t: DownloadTask): Boolean = when (t.status) {
    Status.QUEUED -> !t.isScheduled
    Status.RUNNING -> when {
        t.stage == Stage.CONNECTING || t.stage == Stage.MERGING -> true
        t.stage == Stage.POSTPROCESS && !t.isLocalJob -> true
        t.stage != Stage.SAVING && t.progress <= 0f -> true
        else -> false
    }
    else -> false
}

private fun headerProgressValue(t: DownloadTask): Int = when {
    t.status == Status.DONE -> 100
    t.stage == Stage.SAVING -> t.partProgress.toInt()
    else -> t.progress.toInt()
}

private fun partSuffix(t: DownloadTask) =
    if (t.parts > 1 && (t.stage == Stage.VIDEO || t.stage == Stage.AUDIO)) str(R.string.sheet_iz, t.part.coerceAtLeast(1), t.parts) else ""

private fun buildTaskStatRows(t: DownloadTask): List<Pair<String, String>> {
    val now = System.currentTimeMillis()
    val elapsed = computeElapsedSeconds(t, now)
    val rows = when (t.status) {
        Status.RUNNING -> runningStatRows(t, elapsed)
        Status.DONE -> doneStatRows(t, elapsed)
        Status.PAUSED, Status.ERROR, Status.CANCELED -> stoppedStatRows(t, elapsed)
        Status.QUEUED -> queuedStatRows(t, now)
    }
    val extra = buildList {
        t.section?.takeIf { it.isNotBlank() }?.let { sec ->
            val (a, b2) = DownloadService.sectionBounds(sec)
            if (b2 > 0L) add(str(R.string.step_fragment) to "${formatDuration(a).ifEmpty { "0:00" }}–${formatDuration(b2)}")
        }
        t.folder?.takeIf { it.isNotBlank() }?.let { add(str(R.string.sheet_papka) to it) }
        if (!t.isLocalJob && t.speedLimitKbps > 0) add(str(R.string.sheet_speed_limit) to str(R.string.queue_speed_val, t.speedLimitKbps))
        val conds = ScheduleConditions.describeConditions(t)
        if (conds.isNotEmpty()) add(str(R.string.sheet_conditions) to conds)
    }
    return rows + extra
}

private fun computeElapsedSeconds(t: DownloadTask, now: Long): Long = when {
    t.startedAt == 0L -> 0L
    t.finishedAt > 0 && !t.isActive -> (t.finishedAt - t.startedAt) / 1000
    else -> (now - t.startedAt) / 1000
}.coerceAtLeast(0)

private fun runningStatRows(t: DownloadTask, elapsed: Long): List<Pair<String, String>> = buildList {
    add(str(R.string.sheet_razmer_fayla) to when {
        t.total > 0 -> str(R.string.sheet_iz_2, Formats.bytes(t.downloaded), Formats.bytes(t.total))
        t.downloaded > 0 -> Formats.bytes(t.downloaded)
        else -> "—"
    })
    add(str(R.string.settings_skorost) to DownloadService.speedText(t.speedBps).ifEmpty { "—" })
    add(str(R.string.sheet_ostalos) to DownloadService.etaText(t.eta).ifEmpty { "—" })
    add(str(R.string.sheet_proshlo) to DownloadService.durationText(elapsed))
    add(str(R.string.ui_main_kachestvo) to (t.actual ?: t.quality).ifBlank { "—" })
    if (t.parts > 1) {
        val kind = if (t.stage == Stage.AUDIO) str(R.string.sheet_zvuk) else str(R.string.sheet_video)
        add(str(R.string.sheet_potok) to kind.replaceFirstChar { it.titlecase() } + " · %.0f%%".format(t.partProgress))
    }
    if (t.fragment.isNotEmpty()) add(str(R.string.sheet_fragmenty) to t.fragment)
    if (t.connections > 0) add(str(R.string.sheet_soedineniy) to if (t.isFileJob) "${t.connections}" else "${t.connections} (aria2c)")
}

private fun doneStatRows(t: DownloadTask, elapsed: Long): List<Pair<String, String>> = buildList {
    add(str(R.string.sheet_razmer_fayla) to if (t.fileSize > 0) Formats.bytes(t.fileSize) else "—")
    add(str(R.string.ui_main_kachestvo) to (t.actual ?: t.quality).ifBlank { "—" })
    if (elapsed > 0) add(str(R.string.sheet_zanyalo) to DownloadService.durationText(elapsed))
    if (elapsed > 0 && t.fileSize > 0) add(str(R.string.sheet_srednyaya_skorost) to DownloadService.speedText(t.fileSize / elapsed))
    if (t.finishedAt > 0) add(str(R.string.sheet_zaversheno) to formatDetailDate(t.finishedAt))
    if (t.originalSizeBytes > t.fileSize && t.fileSize > 0) {
        val saved = t.originalSizeBytes - t.fileSize
        val pct = ((saved * 100L) / t.originalSizeBytes).toInt()
        add(str(R.string.stats_saved_compress) to "-$pct% · ${Formats.bytes(saved)}")
    }
}

private fun stoppedStatRows(t: DownloadTask, elapsed: Long): List<Pair<String, String>> = buildList {
    add(str(R.string.ui_main_kachestvo) to (t.actual ?: t.quality).ifBlank { "—" })
    when {
        t.progress > 0 -> add(str(R.string.sheet_bylo_skachano) to "%.0f%%".format(t.progress))
        t.expectedSize > 0 -> add(str(R.string.sheet_razmer_fayla) to "~${Formats.bytes(t.expectedSize)}")
        else -> add(str(R.string.sheet_istochnik) to t.platform)
    }
    if (t.total > 0) add(str(R.string.sheet_razmer_potoka) to Formats.bytes(t.total))
    if (elapsed > 0) add(str(R.string.sheet_proshlo) to DownloadService.durationText(elapsed))
    add(str(R.string.sheet_dobavleno) to formatDetailDate(t.createdAt))
}

private fun queuedStatRows(t: DownloadTask, now: Long): List<Pair<String, String>> = buildList {
    if (t.isScheduled) {
        add(str(R.string.sched_nachalo) to Scheduler.timeText(t.startAt))
        add(str(R.string.sched_cherez) to DownloadService.durationText(((t.startAt - now) / 1000).coerceAtLeast(0)))
    } else {
        val pos = DownloadRepo.tasks.value.filter { it.status == Status.QUEUED && !it.isScheduled }.indexOfFirst { it.id == t.id } + 1
        add(str(R.string.sheet_mesto_v_ocheredi) to "$pos")
    }
    add(str(R.string.ui_main_kachestvo) to (t.actual ?: t.quality).ifBlank { "—" })
    if (t.expectedSize > 0) add(str(R.string.sheet_razmer_fayla) to "~${Formats.bytes(t.expectedSize)}")
    add(str(R.string.sheet_dobavleno) to formatDetailDate(t.createdAt))
}

private fun formatDetailDate(ms: Long): String = SimpleDateFormat("dd.MM, HH:mm", Locale.getDefault()).format(Date(ms))

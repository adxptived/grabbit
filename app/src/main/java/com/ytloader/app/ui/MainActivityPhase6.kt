@file:Suppress("TooManyFunctions")

package com.ytloader.app.ui

import android.view.View
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadTask
import com.ytloader.app.FileIntegrity
import com.ytloader.app.Formats
import com.ytloader.app.MediaInfo
import com.ytloader.app.R
import com.ytloader.app.SubscriptionsRepo
import com.ytloader.app.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Вспомогательные диалоги, статистика, проверка целостности и Tablet Master-Detail Фазы 6. */
internal fun MainActivity.openSubscriptionsSheet() {
    if (supportFragmentManager.isStateSaved) return
    if (supportFragmentManager.findFragmentByTag("subs_sheet") == null) {
        SubscriptionsSheet().show(supportFragmentManager, "subs_sheet")
    }
}

internal fun MainActivity.openChaptersSheet() {
    if (supportFragmentManager.isStateSaved) return
    if (supportFragmentManager.findFragmentByTag("chapters_sheet") == null) {
        ChaptersBottomSheet.forHome().show(supportFragmentManager, "chapters_sheet")
    }
}

internal fun MainActivity.openStatsSheet() {
    if (supportFragmentManager.isStateSaved) return
    if (supportFragmentManager.findFragmentByTag("stats_sheet") == null) {
        StatsSheet().show(supportFragmentManager, "stats_sheet")
    }
}

internal fun MainActivity.openSubtitleSearchSheet() {
    if (supportFragmentManager.isStateSaved) return
    if (supportFragmentManager.findFragmentByTag("subs_search_sheet") == null) {
        val dur = info?.duration ?: 0L
        SubtitleSearchSheet.forHome(dur).show(supportFragmentManager, "subs_search_sheet")
    }
}

internal fun MainActivity.subscribeToCurrentPlaylist(i: MediaInfo) {
    lifecycleScope.launch {
        val saved = withContext(Dispatchers.IO) {
            runCatching {
                SubscriptionsRepo.addOrUpdate(
                    url = i.url,
                    title = i.title,
                    extractor = i.platform,
                    autoDownload = false,
                    initialEntries = i.entries,
                )
            }.onFailure { com.ytloader.app.AppLog.w("Subscriptions", "Save failed: ${it.message}") }
                .getOrNull()
        }
        if (!isFinishing) {
            val msg = when {
                saved == null -> str(R.string.subs_error_save)
                i.entries.isNotEmpty() -> resources.getQuantityString(R.plurals.subs_first_synced_toast, i.entries.size, i.entries.size)
                else -> str(R.string.subs_saved)
            }
            snack(msg)
        }
    }
}

internal fun MainActivity.openAttentionCenterSheet() {
    if (supportFragmentManager.isStateSaved) return
    if (supportFragmentManager.findFragmentByTag("attention_sheet") == null) {
        AttentionCenterSheet().show(supportFragmentManager, "attention_sheet")
    }
}

internal fun MainActivity.runIntegrityScan() {
    val app = applicationContext
    lifecycleScope.launch {
        val missing = withContext(Dispatchers.IO) { FileIntegrity.scanAndMark(app) }
        if (isFinishing || isDestroyed) return@launch
        val msg = if (missing.isEmpty()) str(R.string.integrity_all_ok)
        else resources.getQuantityString(R.plurals.integrity_missing_found, missing.size, missing.size)
        snack(msg)
    }
}

internal fun MainActivity.cleanMissingFilesAction() {
    val removed = DownloadRepo.removeMissingFiles()
    if (removed > 0) {
        snack(resources.getQuantityString(R.plurals.integrity_removed_count, removed, removed))
    }
}

internal fun MainActivity.showDownloadsDetailPane(taskId: String) {
    if (supportFragmentManager.isStateSaved) return
    vm.selectedDetailTaskId = taskId
    val cur = supportFragmentManager.findFragmentById(R.id.downloadsDetailPane) as? TaskDetailFragment
    if (cur?.arguments?.getString("id") == taskId) return
    supportFragmentManager.beginTransaction()
        .setReorderingAllowed(true)
        .replace(R.id.downloadsDetailPane, TaskDetailFragment.newInstance(taskId))
        .commitAllowingStateLoss()
}

internal fun MainActivity.clearDownloadsDetail() {
    vm.selectedDetailTaskId = null
    syncDownloadsMasterDetail()
}

internal fun MainActivity.isTabletMasterDetail(): Boolean =
    WindowBounds.widthDp(this) >= 840 && WindowBounds.heightDp(this) >= 500

internal fun MainActivity.syncDownloadsMasterDetail(visibleItems: List<DownloadTask> = emptyList()) {
    val wide = isTabletMasterDetail()
    val all = DownloadRepo.tasks.value
    if (!wide || all.isEmpty()) {
        b.downloadsDetailPane.visibility = View.GONE
        if (!supportFragmentManager.isStateSaved) {
            supportFragmentManager.findFragmentById(R.id.downloadsDetailPane)?.let { existing ->
                supportFragmentManager.beginTransaction().remove(existing).commitAllowingStateLoss()
            }
        }
        return
    }
    b.downloadsDetailPane.visibility = View.VISIBLE
    val curId = vm.selectedDetailTaskId?.takeIf { DownloadRepo.get(it) != null }
    val targetId = curId ?: visibleItems.firstOrNull()?.id ?: all.firstOrNull()?.id
    if (targetId != null) showDownloadsDetailPane(targetId)
}

internal fun androidx.fragment.app.FragmentActivity.showTaskSpeedLimitDialog(taskId: String) {
    val cur = DownloadRepo.get(taskId)?.speedLimitKbps ?: 0
    val options = listOf(0, 250, 500, 1024, 2048, 5120)
    val labels = options.map { kbps ->
        when {
            kbps <= 0 -> str(R.string.queue_speed_unlimited)
            kbps >= 1024 -> Formats.bytes(kbps.toLong() * 1024L) + "/s"
            else -> str(R.string.queue_speed_val, kbps)
        }
    }.toTypedArray()
    val checked = options.indexOfFirst { it == cur }.coerceAtLeast(0)
    MaterialAlertDialogBuilder(this)
        .setTitle(str(R.string.queue_speed_limit))
        .setSingleChoiceItems(labels, checked) { dlg, which ->
            DownloadRepo.setSpeedLimit(taskId, options[which])
            dlg.dismiss()
        }
        .setNegativeButton(str(R.string.dl_otmena), null)
        .show()
}

package com.ytloader.app.ui

import android.app.Dialog
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.ytloader.app.BatchPrecheck
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.Formats
import com.ytloader.app.Prefs
import com.ytloader.app.R
import com.ytloader.app.TitleFiller
import com.ytloader.app.str
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Диалог пакетной вставки нескольких ссылок с предварительной проверкой и сохранением выбора (U-10, Фаза 6 P1).
 */
class BatchPasteDialogFragment : DialogFragment() {

    private var choice = 0
    private var sequential = false
    private var fallback = false
    private var skipQueued = true
    private var skipArchived = true
    private var report = BatchPrecheck.Report(emptyList())

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val urls = requireArguments().getStringArrayList(ARG_URLS).orEmpty()
        val presets = Formats.presets()
        choice = savedInstanceState?.getInt(KEY_CHOICE) ?: if (Prefs.startMode == "audio") presets.lastIndex else 0
        sequential = savedInstanceState?.getBoolean(KEY_SEQ) ?: false
        fallback = savedInstanceState?.getBoolean(KEY_FALLBACK) ?: false
        skipQueued = savedInstanceState?.getBoolean(KEY_SKIP_QUEUED) ?: true
        skipArchived = savedInstanceState?.getBoolean(KEY_SKIP_ARCHIVED) ?: true
        report = BatchPrecheck.analyze(urls)

        val ctx = requireContext()
        val summaryView = TextView(ctx).apply {
            textSize = 13f
            text = formatSummary(report)
        }
        val box = buildOptionsView(ctx, urls.size, presets, summaryView)
        val labels = presets.map { opt ->
            if (opt.audioOnly) str(R.string.home_tolko_zvuk, Prefs.audioFormat.uppercase()) else opt.label
        }
        val act = activity as? MainActivity
        val word = act?.plural(
            urls.size,
            str(R.string.xc_plural_ssylku),
            str(R.string.xc_plural_ssylki),
            str(R.string.xc_plural_ssylok),
        ) ?: str(R.string.xc_plural_ssylok)

        return MaterialAlertDialogBuilder(ctx)
            .setTitle(str(R.string.home_skachat, urls.size, word))
            .setSingleChoiceItems(labels.toTypedArray(), choice) { _, w ->
                choice = w
                box.findViewWithTag<MaterialCheckBox>("fallback")?.isEnabled = presets[w].height > 0
            }
            .setView(box)
            .setPositiveButton(str(R.string.home_skachat_vse)) { _, _ -> submitBatch(presets) }
            .setNegativeButton(str(R.string.dl_otmena), null)
            .create()
    }

    private fun buildOptionsView(
        ctx: android.content.Context,
        urlCount: Int,
        presets: List<com.ytloader.app.QualityOption>,
        summaryView: TextView,
    ): LinearLayout {
        val seqBox = MaterialCheckBox(ctx).apply {
            text = getString(R.string.home_batch_sequential)
            isChecked = sequential
            setOnCheckedChangeListener { _, checked -> sequential = checked }
        }
        val fallbackBox = MaterialCheckBox(ctx).apply {
            tag = "fallback"
            text = getString(R.string.home_batch_quality_fallback)
            isChecked = fallback
            isEnabled = (presets.getOrNull(choice)?.height ?: 0) > 0
            setOnCheckedChangeListener { _, checked -> fallback = checked }
        }
        val skipQBox = MaterialCheckBox(ctx).apply {
            text = getString(R.string.batch_skip_dups)
            isChecked = skipQueued
            setOnCheckedChangeListener { _, checked -> skipQueued = checked }
        }
        val skipABox = MaterialCheckBox(ctx).apply {
            text = getString(R.string.batch_skip_archived)
            isChecked = skipArchived
            setOnCheckedChangeListener { _, checked -> skipArchived = checked }
        }
        val checkBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.batch_check_btn)
            setOnClickListener { btn ->
                btn.isEnabled = false
                lifecycleScope.launch {
                    val sizes = BatchPrecheck.probeDirectSizes(report.candidates)
                    report = BatchPrecheck.withSizes(report, sizes)
                    summaryView.text = formatSummary(report)
                    btn.isEnabled = true
                }
            }
        }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * ctx.resources.displayMetrics.density).toInt()
            setPadding(pad, 0, pad, 0)
            addView(summaryView)
            if (urlCount > 1) addView(seqBox)
            addView(fallbackBox)
            if (report.queuedCount > 0) addView(skipQBox)
            if (report.archivedCount > 0) addView(skipABox)
            if (report.candidates.any { it.isDirectFile }) addView(checkBtn)
        }
    }

    private fun formatSummary(r: BatchPrecheck.Report): String {
        fun cnt(n: Int) = resources.getQuantityString(R.plurals.batch_count_items, n, n)
        val base = getString(
            R.string.batch_summary,
            cnt(r.readyCount),
            cnt(r.queuedCount),
            cnt(r.archivedCount),
            cnt(r.duplicateBatchCount + r.invalidCount),
        )
        return if (r.totalEstimatedBytes > 0L) {
            base + getString(R.string.batch_est_size, Formats.bytes(r.totalEstimatedBytes))
        } else {
            base
        }
    }

    private fun submitBatch(presets: List<com.ytloader.app.QualityOption>) {
        val act = activity as? MainActivity ?: return
        val o = presets[choice]
        val batch = if (sequential) UUID.randomUUID().toString() else null
        val filteredUrls = report.filteredUrls(skipQueued, skipArchived)
        val tasks = filteredUrls.distinct().map { u ->
            DownloadTask(
                url = u,
                title = u,
                thumbnail = null,
                platform = act.hostPlatform(u),
                quality = if (o.audioOnly) str(R.string.home_zvuk, Prefs.audioFormat.uppercase()) else o.label,
                selector = o.selector,
                audioOnly = o.audioOnly,
                sequentialBatch = batch,
                preferredHeight = o.height,
                allowBestFallback = o.height > 0 && fallback,
            )
        }
        if (tasks.isEmpty()) {
            act.snack(str(R.string.home_eti_ssylki_uzhe_skachivayutsya))
            return
        }
        val result = DownloadRepo.add(tasks)
        if (result.added.isEmpty()) {
            act.snack(str(R.string.audit_already_queued, result.skipped.size))
            return
        }
        TitleFiller.fill(result.added)
        filteredUrls.forEach { com.ytloader.app.Recents.addLink(it, null) }
        DownloadService.start(act)
        act.b.urlInput.setText("")
        act.renderMiniBar(DownloadRepo.tasks.value)
        val extra = if (result.skipped.isNotEmpty()) " · " + str(R.string.audit_already_queued, result.skipped.size) else ""
        act.snackbar(str(R.string.home_v_ochered_dobavleno, result.added.size) + extra, Snackbar.LENGTH_LONG)
            .setAction(str(R.string.home_smotret)) { act.openTab(R.id.nav_downloads) }
            .show()
        act.notifCoordinator.requestIfNeeded()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_CHOICE, choice)
        outState.putBoolean(KEY_SEQ, sequential)
        outState.putBoolean(KEY_FALLBACK, fallback)
        outState.putBoolean(KEY_SKIP_QUEUED, skipQueued)
        outState.putBoolean(KEY_SKIP_ARCHIVED, skipArchived)
    }

    companion object {
        private const val ARG_URLS = "urls"
        private const val KEY_CHOICE = "choice"
        private const val KEY_SEQ = "seq"
        private const val KEY_FALLBACK = "fallback"
        private const val KEY_SKIP_QUEUED = "skip_queued"
        private const val KEY_SKIP_ARCHIVED = "skip_archived"

        fun newInstance(urls: List<String>) = BatchPasteDialogFragment().apply {
            arguments = Bundle().apply { putStringArrayList(ARG_URLS, ArrayList(urls)) }
        }
    }
}

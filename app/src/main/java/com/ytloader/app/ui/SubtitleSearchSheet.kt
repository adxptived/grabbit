package com.ytloader.app.ui

import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.card.MaterialCardView
import com.ytloader.app.DownloadRepo
import com.ytloader.app.R
import com.ytloader.app.Subtitles
import com.ytloader.app.databinding.SheetSubtitleSearchBinding
import com.ytloader.app.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Поиск по тексту субтитров (.srt/.vtt) с мгновенным переходом к обрезке фрагмента (Фаза 6 P3). */
class SubtitleSearchSheet : BottomSheetDialogFragment() {

    private var _b: SheetSubtitleSearchBinding? = null
    private val b get() = _b!!
    private var cues: List<Subtitles.Cue> = emptyList()

    private val pickSubFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) loadFromUri(uri)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetSubtitleSearchBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        EdgeToEdgeHelper.applyPaddingInsets(view, bottom = true, includeIme = true)
        b.subsPickBtn.setOnClickListener { pickSubFile.launch(arrayOf("text/*", "application/x-subrip", "*/*")) }
        b.subsQueryInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
            override fun afterTextChanged(e: Editable?) {
                if (_b != null && cues.isNotEmpty()) renderMatches(e?.toString().orEmpty())
            }
        })
        arguments?.getString(ARG_URI)?.takeIf { it.isNotBlank() }?.let { uriStr ->
            loadFromUri(Uri.parse(uriStr))
        }
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

    private fun loadFromUri(uri: Uri) {
        val ctx = requireContext()
        lifecycleScope.launch {
            val raw = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } }
                    .getOrNull()
            }
            if (_b == null) return@launch
            if (raw.isNullOrBlank()) {
                b.subsSearchStatus.text = str(R.string.subs_search_no_match)
                return@launch
            }
            cues = Subtitles.parseCues(raw)
            renderMatches(b.subsQueryInput.text?.toString().orEmpty())
        }
    }

    private fun renderMatches(query: String) {
        val matches = Subtitles.search(cues, query)
        b.subsResultsList.removeAllViews()
        if (matches.isEmpty()) {
            b.subsSearchStatus.text = str(R.string.subs_search_no_match)
            b.subsSearchStatus.visibility = View.VISIBLE
            return
        }
        b.subsSearchStatus.visibility = View.GONE
        val d = resources.displayMetrics.density
        val ctx = requireContext()
        matches.take(80).forEach { cue ->
            val card = MaterialCardView(ctx).apply {
                radius = 14 * d
                cardElevation = 0f
                strokeWidth = (1 * d).toInt()
                strokeColor = ContextCompat.getColor(ctx, R.color.glass_stroke)
                setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.pill_off_card))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = (6 * d).toInt() }
                setOnClickListener { onCuePicked(cue) }
            }
            val startLabel = formatDuration((cue.start / 1000L).coerceAtLeast(0L)).ifEmpty { "0:00" }
            card.addView(
                TextView(ctx).apply {
                    val pad = (12 * d).toInt()
                    setPadding(pad, pad, pad, pad)
                    text = getString(R.string.subtitle_cue_row_fmt, startLabel, cue.text)
                    textSize = 14f
                },
            )
            b.subsResultsList.addView(card)
        }
    }

    private fun onCuePicked(cue: Subtitles.Cue) {
        val act = activity as? MainActivity ?: return
        val totalDur = arguments?.getLong(ARG_DURATION, 0L) ?: (act.info?.duration ?: 0L)
        val (st, en) = Subtitles.clipRangeForCue(cue, padSec = 3L, totalDurationSec = totalDur)
        val taskId = arguments?.getString(ARG_TASK_ID)
        val targetVideo = taskId?.let { DownloadRepo.get(it) }?.let { findSiblingVideoTask(it) ?: it }
        if (targetVideo != null && !targetVideo.isSubsJob && !parentFragmentManager.isStateSaved) {
            TrimDialogFragment.newInstance(targetVideo, durationSec = totalDur, initialStartSec = st, initialEndSec = en)
                .show(parentFragmentManager, "trim_dialog")
            dismissAllowingStateLoss()
            return
        }
        applyRangeToHomeClip(act, st, en)
        dismissAllowingStateLoss()
    }

    private fun findSiblingVideoTask(subsTask: com.ytloader.app.DownloadTask): com.ytloader.app.DownloadTask? =
        DownloadRepo.tasks.value.firstOrNull {
            !it.isSubsJob && it.hasSavedFile && it.url == subsTask.url
        }

    private fun applyRangeToHomeClip(act: MainActivity, startSec: Long, endSec: Long) {
        val startText = formatDuration(startSec).ifEmpty { str(R.string.clip_default_start) }
        val endText = formatDuration(endSec)
        val targetUrl = act.info?.url ?: act.previewUrl
        if (targetUrl != null) {
            act.vm.saveTrim(targetUrl, enabled = true, start = startText, end = endText, precise = false)
        }
        act.openTab(R.id.nav_home)
        act.b.clipChip.isChecked = true
        val cs = act.clipSection()
        cs.clipContainer.visibility = View.VISIBLE
        cs.clipStart.setText(startText)
        cs.clipEnd.setText(endText)
        Toast.makeText(act, str(R.string.subs_search_jumped, startText, endText), Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val ARG_URI = "uri"
        private const val ARG_TASK_ID = "task_id"
        private const val ARG_DURATION = "duration"

        fun forHome(durationSec: Long = 0L) = SubtitleSearchSheet().apply {
            arguments = Bundle().apply { putLong(ARG_DURATION, durationSec) }
        }

        fun forSubsTask(taskId: String, uriStr: String?, durationSec: Long = 0L) = SubtitleSearchSheet().apply {
            arguments = Bundle().apply {
                putString(ARG_TASK_ID, taskId)
                putString(ARG_URI, uriStr.orEmpty())
                putLong(ARG_DURATION, durationSec)
            }
        }
    }
}

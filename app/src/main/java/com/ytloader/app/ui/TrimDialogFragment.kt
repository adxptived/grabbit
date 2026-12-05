package com.ytloader.app.ui

import android.app.Dialog
import android.content.DialogInterface
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.VideoView
import androidx.core.os.bundleOf
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.RangeSlider
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadTask
import com.ytloader.app.R
import com.ytloader.app.str
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Диалог обрезки файла с ползунком, превью ключевых кадров, встроенным VideoView и сохранением состояния (U-06, Фаза 6 P3).
 */
class TrimDialogFragment : DialogFragment() {

    private var startLayout: TextInputLayout? = null
    private var endLayout: TextInputLayout? = null
    private var preciseBox: MaterialCheckBox? = null
    private var durationLabel: TextView? = null
    private var startThumbView: ImageView? = null
    private var endThumbView: ImageView? = null
    private var videoView: VideoView? = null
    private var previewBtn: MaterialButton? = null
    private var previewJob: Job? = null
    private var playbackStopJob: Job? = null
    private var syncing = false

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val durationSec = arguments?.getLong(ARG_DURATION_SEC, 0L) ?: 0L
        val box = buildTrimContent(ctx, durationSec, savedInstanceState)
        updateClipDurationLabel(durationSec)
        scheduleThumbRefresh()

        val dlg = MaterialAlertDialogBuilder(ctx)
            .setTitle(str(R.string.conv_vyrezat).removeSuffix("…"))
            .setView(NestedScrollView(ctx).apply { addView(box) })
            .setPositiveButton(str(R.string.conv_vyrezat_btn), null)
            .setNegativeButton(str(R.string.dl_otmena), null)
            .create()

        dlg.setOnShowListener {
            dlg.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener { onConfirm(durationSec) }
        }
        return dlg
    }

    private fun buildTrimContent(
        ctx: android.content.Context,
        durationSec: Long,
        savedInstanceState: Bundle?,
    ): LinearLayout {
        val pad = (20 * ctx.resources.displayMetrics.density).toInt()
        val start = makeTimeField(ctx, R.string.conv_nachalo, initialStartText(savedInstanceState), durationSec).also { startLayout = it }
        val end = makeTimeField(ctx, R.string.conv_konec, initialEndText(savedInstanceState, durationSec), durationSec).also { endLayout = it }
        val lenView = TextView(ctx).apply { textSize = 13f }.also { durationLabel = it }
        val precise = MaterialCheckBox(ctx).apply {
            text = str(R.string.home_clip_precise)
            isChecked = savedInstanceState?.getBoolean(KEY_PRECISE) == true
        }.also { preciseBox = it }

        val previewRow = buildKeyframeRow(ctx, pad)
        val toggleBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = str(R.string.trim_preview_btn)
            setOnClickListener { toggleVideoPreview() }
        }.also { previewBtn = it }
        val player = VideoView(ctx).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, (160 * ctx.resources.displayMetrics.density).toInt()).apply {
                topMargin = pad / 3
            }
        }.also { videoView = it }

        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
            addView(TextView(ctx).apply {
                text = str(R.string.conv_vyrezat_text)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                setTextColor(com.google.android.material.color.MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
            })
            if (durationSec > 1L) addView(buildRangeSlider(ctx, durationSec, start, end))
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(start, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = pad / 4 })
                addView(end, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = pad / 4 })
            }, topMarginParams(pad / 2))
            addView(previewRow, topMarginParams(pad / 3))
            addView(lenView, topMarginParams(pad / 3))
            addView(precise)
            addView(toggleBtn, topMarginParams(pad / 3))
            addView(player)
        }
    }

    private fun buildKeyframeRow(ctx: android.content.Context, pad: Int): LinearLayout {
        val h = (68 * ctx.resources.displayMetrics.density).toInt()
        val startImg = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            contentDescription = str(R.string.trim_preview_start_label)
        }.also { startThumbView = it }
        val endImg = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            contentDescription = str(R.string.trim_preview_end_label)
        }.also { endThumbView = it }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(startImg, LinearLayout.LayoutParams(0, h, 1f).apply { marginEnd = pad / 4 })
            addView(endImg, LinearLayout.LayoutParams(0, h, 1f).apply { marginStart = pad / 4 })
        }
    }

    private fun initialStartText(savedInstanceState: Bundle?): String {
        savedInstanceState?.getString(KEY_START)?.let { return it }
        val initSec = arguments?.getLong(ARG_INIT_START, -1L) ?: -1L
        return if (initSec >= 0L) formatDuration(initSec).ifEmpty { str(R.string.clip_default_start) }
        else str(R.string.clip_default_start)
    }

    private fun initialEndText(savedInstanceState: Bundle?, durationSec: Long): String {
        savedInstanceState?.getString(KEY_END)?.let { return it }
        val initEnd = arguments?.getLong(ARG_INIT_END, -1L) ?: -1L
        return when {
            initEnd > 0L -> formatDuration(initEnd)
            durationSec > 0L -> formatDuration(durationSec)
            else -> ""
        }
    }

    private fun topMarginParams(topPx: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = topPx }

    private fun makeTimeField(
        ctx: android.content.Context,
        hintRes: Int,
        initial: String,
        durationSec: Long,
    ): TextInputLayout = TextInputLayout(ctx).apply {
        hint = str(hintRes)
        addView(
            TextInputEditText(context).apply {
                inputType = InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME
                isSingleLine = true
                setText(initial)
                addTextChangedListener(
                    object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
                        override fun afterTextChanged(s: Editable?) {
                            if (!syncing) {
                                updateClipDurationLabel(durationSec)
                                scheduleThumbRefresh()
                            }
                        }
                    },
                )
            },
        )
    }

    private fun buildRangeSlider(
        ctx: android.content.Context,
        durationSec: Long,
        start: TextInputLayout,
        end: TextInputLayout,
    ) = RangeSlider(ctx).apply {
        valueFrom = 0f
        valueTo = durationSec.toFloat()
        stepSize = 1f
        val initSt = (arguments?.getLong(ARG_INIT_START, 0L) ?: 0L).coerceIn(0L, durationSec)
        val rawEnd = arguments?.getLong(ARG_INIT_END, -1L)?.takeIf { it > 0L } ?: durationSec
        values = listOf(initSt.toFloat(), rawEnd.coerceIn(initSt, durationSec).toFloat())
        addOnChangeListener { slider, _, fromUser ->
            if (!fromUser || syncing) return@addOnChangeListener
            syncing = true
            val v = slider.values
            start.editText?.setText(formatDuration(v[0].toLong()).ifEmpty { str(R.string.clip_default_start) })
            end.editText?.setText(formatDuration(v[1].toLong()).ifEmpty { str(R.string.clip_default_start) })
            updateClipDurationLabel(durationSec)
            syncing = false
            scheduleThumbRefresh()
        }
    }

    private fun scheduleThumbRefresh() {
        val src = arguments?.getString(ARG_URL) ?: return
        val durationSec = arguments?.getLong(ARG_DURATION_SEC, 0L) ?: 0L
        val check = TimeParser.validateRange(
            startLayout?.editText?.text?.toString().orEmpty(),
            endLayout?.editText?.text?.toString().orEmpty(),
            durationSec,
        )
        if (!check.isValid) return
        val st = check.startSec ?: 0L
        val en = check.endSec ?: 0L
        val app = context?.applicationContext ?: return
        previewJob?.cancel()
        previewJob = lifecycleScope.launch {
            delay(250)
            val startBmp = TrimPreviewHelper.extractKeyframe(app, src, st)
            val endBmp = TrimPreviewHelper.extractKeyframe(app, src, en)
            if (isAdded) {
                startBmp?.let { startThumbView?.apply { setImageBitmap(it); visibility = View.VISIBLE } }
                endBmp?.let { endThumbView?.apply { setImageBitmap(it); visibility = View.VISIBLE } }
            }
        }
    }

    private fun toggleVideoPreview() {
        val vv = videoView ?: return
        if (vv.visibility == View.VISIBLE) {
            stopVideoPreview()
            return
        }
        val uriStr = arguments?.getString(ARG_URL) ?: return
        val durationSec = arguments?.getLong(ARG_DURATION_SEC, 0L) ?: 0L
        val check = TimeParser.validateRange(
            startLayout?.editText?.text?.toString().orEmpty(),
            endLayout?.editText?.text?.toString().orEmpty(),
            durationSec,
        )
        if (!check.isValid) return
        val stMs = ((check.startSec ?: 0L) * 1000L).toInt()
        val lenMs = (((check.endSec ?: 1L) - (check.startSec ?: 0L)).coerceAtLeast(1L) * 1000L)
        vv.visibility = View.VISIBLE
        previewBtn?.text = str(R.string.trim_preview_stop)
        vv.setVideoURI(Uri.parse(uriStr))
        vv.setOnPreparedListener { mp ->
            runCatching {
                mp.seekTo(stMs)
                vv.start()
            }
            playbackStopJob?.cancel()
            playbackStopJob = lifecycleScope.launch {
                delay(lenMs)
                stopVideoPreview()
            }
        }
    }

    private fun stopVideoPreview() {
        playbackStopJob?.cancel()
        videoView?.let { vv ->
            runCatching { if (vv.isPlaying) vv.stopPlayback() }
            vv.visibility = View.GONE
        }
        previewBtn?.text = str(R.string.trim_preview_btn)
    }

    private fun updateClipDurationLabel(durationSec: Long) {
        val res = TimeParser.validateRange(
            startLayout?.editText?.text?.toString().orEmpty(),
            endLayout?.editText?.text?.toString().orEmpty(),
            durationSec,
        )
        durationLabel?.text = if (res.isValid) {
            val diff = (res.endSec!! - res.startSec!!).coerceAtLeast(1L)
            str(R.string.trim_duration_label, formatDuration(diff).ifEmpty { "0:01" })
        } else ""
    }

    private fun onConfirm(durationSec: Long) {
        val check = TimeParser.validateRange(
            startLayout?.editText?.text?.toString().orEmpty(),
            endLayout?.editText?.text?.toString().orEmpty(),
            durationSec,
        )
        startLayout?.error = check.startError
        endLayout?.error = check.endError
        if (!check.isValid) return
        val act = activity as? MainActivity ?: return
        val task = resolveTask() ?: return
        stopVideoPreview()
        act.addJob(
            task,
            "trim",
            "*${check.startSec}-${check.endSec}",
            preciseCut = preciseBox?.isChecked == true,
        )
        dismissAllowingStateLoss()
    }

    private fun resolveTask(): DownloadTask? {
        val id = arguments?.getString(ARG_TASK_ID)
        if (id != null) DownloadRepo.get(id)?.let { return it }
        val uri = arguments?.getString(ARG_URL) ?: return null
        return DownloadTask(
            url = uri,
            title = arguments?.getString(ARG_TITLE).orEmpty(),
            thumbnail = null,
            platform = arguments?.getString(ARG_PLATFORM) ?: str(R.string.local_platform),
            quality = "",
            selector = "",
            audioOnly = arguments?.getBoolean(ARG_AUDIO_ONLY) ?: false,
            resultUri = uri,
            savedPath = arguments?.getString(ARG_SAVED_PATH),
            mime = arguments?.getString(ARG_MIME),
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_START, startLayout?.editText?.text?.toString().orEmpty())
        outState.putString(KEY_END, endLayout?.editText?.text?.toString().orEmpty())
        outState.putBoolean(KEY_PRECISE, preciseBox?.isChecked == true)
    }

    override fun onDestroyView() {
        previewJob?.cancel()
        stopVideoPreview()
        super.onDestroyView()
    }

    companion object {
        private const val ARG_TASK_ID = "task_id"
        private const val ARG_URL = "url"
        private const val ARG_TITLE = "title"
        private const val ARG_PLATFORM = "platform"
        private const val ARG_AUDIO_ONLY = "audio_only"
        private const val ARG_SAVED_PATH = "saved_path"
        private const val ARG_MIME = "mime"
        private const val ARG_DURATION_SEC = "duration_sec"
        private const val ARG_INIT_START = "init_start"
        private const val ARG_INIT_END = "init_end"
        private const val KEY_START = "start"
        private const val KEY_END = "end"
        private const val KEY_PRECISE = "precise"

        fun newInstance(
            task: DownloadTask,
            durationSec: Long = 0L,
            initialStartSec: Long = -1L,
            initialEndSec: Long = -1L,
        ) = TrimDialogFragment().apply {
            arguments = bundleOf(
                ARG_TASK_ID to task.id,
                ARG_URL to (task.resultUri ?: task.url),
                ARG_TITLE to task.title,
                ARG_PLATFORM to task.platform,
                ARG_AUDIO_ONLY to task.audioOnly,
                ARG_SAVED_PATH to task.savedPath,
                ARG_MIME to task.mime,
                ARG_DURATION_SEC to durationSec,
                ARG_INIT_START to initialStartSec,
                ARG_INIT_END to initialEndSec,
            )
        }
    }
}

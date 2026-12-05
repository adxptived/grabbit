package com.ytloader.app.ui

import android.app.Dialog
import android.os.Bundle
import android.util.TypedValue
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.ytloader.app.AppLog
import com.ytloader.app.CrashReport
import com.ytloader.app.Formats
import com.ytloader.app.R
import com.ytloader.app.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** «Отправить отчёт разработчику» с обязательным предпросмотром перед отправкой (S-09). */
object ReportShare {
    fun share(a: AppCompatActivity, onSent: () -> Unit = {}) {
        a.lifecycleScope.launch {
            val (file, text) = withContext(Dispatchers.IO) {
                val f = runCatching { CrashReport.buildFile() }.getOrNull()
                val t = runCatching { CrashReport.build() }.getOrDefault("")
                f to t
            }
            if (text.isEmpty() && file == null) {
                Toast.makeText(a, str(R.string.report_ne_udalos), Toast.LENGTH_LONG).show()
                return@launch
            }
            if (!a.supportFragmentManager.isStateSaved && a.supportFragmentManager.findFragmentByTag("report_preview") == null) {
                ReportPreviewDialogFragment.newInstance(
                    filePath = file?.absolutePath,
                    previewText = text.ifEmpty { runCatching { file?.readText() }.getOrNull().orEmpty() },
                    totalBytes = file?.length() ?: text.toByteArray().size.toLong(),
                ).apply { onSentCallback = onSent }.show(a.supportFragmentManager, "report_preview")
            } else {
                sendDirectly(a, file, text, onSent)
            }
        }
    }

    internal fun sendDirectly(a: AppCompatActivity, file: File?, text: String, onSent: () -> Unit = {}) {
        val ok = file != null && runCatching { a.startActivity(CrashReport.shareFileIntent(a, file)) }
            .onFailure { AppLog.e("Report", "Отчёт файлом не отправился", it) }.isSuccess
        if (!ok) {
            if (text.isEmpty() || runCatching { a.startActivity(CrashReport.shareIntent(text.takeLast(60_000))) }.isFailure) {
                Toast.makeText(a, str(R.string.report_ne_udalos), Toast.LENGTH_LONG).show()
                return
            }
        }
        onSent()
    }
}

class ReportPreviewDialogFragment : DialogFragment() {

    internal var onSentCallback: (() -> Unit)? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val pad = (20 * ctx.resources.displayMetrics.density).toInt()
        val path = arguments?.getString(ARG_PATH)
        val preview = arguments?.getString(ARG_PREVIEW).orEmpty()
        val bytes = arguments?.getLong(ARG_BYTES, 0L) ?: 0L

        val note = TextView(ctx).apply {
            text = str(R.string.report_preview_privacy, Formats.bytes(bytes.coerceAtLeast(1L)))
            setTextColor(ContextCompat.getColor(ctx, R.color.c_on_surface_variant))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        val body = TextView(ctx).apply {
            text = if (preview.length > 8_000) preview.takeLast(8_000) else preview
            typeface = android.graphics.Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextIsSelectable(true)
            setPadding(0, pad / 2, 0, pad / 2)
        }
        val scroller = ScrollView(ctx).apply {
            addView(body)
        }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(note)
            addView(scroller, LinearLayout.LayoutParams(-1, (260 * ctx.resources.displayMetrics.density).toInt()))
        }

        return MaterialAlertDialogBuilder(ctx)
            .setTitle(str(R.string.report_preview_title))
            .setView(root)
            .setPositiveButton(str(R.string.main_otpravit)) { _, _ ->
                val act = activity as? AppCompatActivity ?: return@setPositiveButton
                val f = path?.let(::File)?.takeIf { it.exists() }
                ReportShare.sendDirectly(act, f, preview, onSentCallback ?: {})
            }
            .setNegativeButton(str(R.string.dl_otmena), null)
            .create()
    }

    companion object {
        private const val ARG_PATH = "path"
        private const val ARG_PREVIEW = "preview"
        private const val ARG_BYTES = "bytes"

        fun newInstance(filePath: String?, previewText: String, totalBytes: Long) = ReportPreviewDialogFragment().apply {
            arguments = Bundle().apply {
                if (filePath != null) putString(ARG_PATH, filePath)
                putString(ARG_PREVIEW, previewText.takeLast(12_000))
                putLong(ARG_BYTES, totalBytes)
            }
        }
    }
}

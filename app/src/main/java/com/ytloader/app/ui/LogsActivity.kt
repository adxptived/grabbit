package com.ytloader.app.ui

import com.ytloader.app.str

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.ytloader.app.AppLog
import com.ytloader.app.R
import com.ytloader.app.databinding.ActivityLogsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LogsActivity : AppCompatActivity() {

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(R.anim.hold, R.anim.slide_out_right)
    }

    private lateinit var b: ActivityLogsBinding
    private var raw = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityLogsBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.toolbar.setNavigationOnClickListener { finish() }
        b.toolbar.setOnMenuItemClickListener {
            when (it.itemId) {
                R.id.action_refresh -> load()
                R.id.action_copy -> copy()
                R.id.action_share -> share()
                R.id.action_report -> ReportShare.share(this)
                R.id.action_clear -> confirmClear()
            }
            true
        }
        b.filterGroup.setOnCheckedStateChangeListener { _, _ -> render() }
        load()
    }

    private fun load() {
        lifecycleScope.launch {
            raw = withContext(Dispatchers.IO) { AppLog.read() }
            render()
        }
    }

    private fun render() {
        val errorsOnly = b.filterErrors.isChecked
        val errColor = MaterialColors.getColor(b.logText, com.google.android.material.R.attr.colorError)
        val warnColor = 0xFFE0A000.toInt()
        val sb = SpannableStringBuilder()
        var inError = false
        for (line in raw.lineSequence()) {
            val isHeader = LINE_RE.containsMatchIn(line)
            if (isHeader) inError = line.contains(" E/") || line.contains(" W/")
            if (errorsOnly && !inError) continue
            val start = sb.length
            sb.append(line).append('\n')
            val color = when {
                isHeader && line.contains(" E/") -> errColor
                isHeader && line.contains(" W/") -> warnColor
                !isHeader && inError -> errColor
                else -> null
            }
            if (color != null) sb.setSpan(ForegroundColorSpan(color), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        b.logText.text = if (sb.isBlank()) {
            if (errorsOnly) str(R.string.logs_oshibok_net) else str(R.string.logs_log_pust)
        } else sb
        b.scroll.post { b.scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun copy() {
        val text = raw.takeLast(60_000)
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("logs", text))
        Toast.makeText(this, str(R.string.logs_logi_skopirovany), Toast.LENGTH_SHORT).show()
    }

    private fun share() {
        lifecycleScope.launch {
            val f = withContext(Dispatchers.IO) { AppLog.export() }
            if (f == null || f.length() == 0L) {
                Toast.makeText(this@LogsActivity, str(R.string.logs_log_pust), Toast.LENGTH_SHORT).show(); return@launch
            }
            val uri = FileProvider.getUriForFile(this@LogsActivity, "$packageName.files", f)
            val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_SUBJECT, str(R.string.logs_grabbit_logi))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, str(R.string.logs_otpravit_logi)))
        }
    }

    private fun confirmClear() {
        MaterialAlertDialogBuilder(this)
            .setTitle(str(R.string.logs_ochistit_logi))
            .setPositiveButton(str(R.string.home_ochistit)) { _, _ ->
                lifecycleScope.launch { withContext(Dispatchers.IO) { AppLog.clear() }; load() }
            }
            .setNegativeButton(str(R.string.dl_otmena), null)
            .show()
    }

    companion object {
        private val LINE_RE = Regex("^\\d\\d\\.\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3} [DIWE]/")
    }
}

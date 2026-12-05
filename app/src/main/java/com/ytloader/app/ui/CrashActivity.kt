package com.ytloader.app.ui

import com.ytloader.app.str

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.ytloader.app.CrashReport
import com.ytloader.app.R
import kotlin.concurrent.thread

/**
 * Экран «Grabbit закрылся с ошибкой». Работает в отдельном процессе (:crash), поэтому
 * открывается, даже если приложение падает при запуске: текст ошибки можно отправить разработчику.
 */
class CrashActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        EdgeToEdgeHelper.enable(this)
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val report = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
            text = str(R.string.crash_sobirayu)
        }
        val send = MaterialButton(this).apply { text = str(R.string.crash_otpravit); isEnabled = false }
        val copy = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = str(R.string.crash_skopirovat); isEnabled = false
        }
        val restart = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = str(R.string.crash_perezapustit)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(12))
            addView(TextView(this@CrashActivity).apply {
                text = str(R.string.crash_zagolovok)
                textSize = 22f
                setTypeface(typeface, Typeface.BOLD)
            })
            addView(TextView(this@CrashActivity).apply {
                text = str(R.string.crash_opisanie)
                textSize = 14f
                setPadding(0, dp(6), 0, dp(12))
            })
            addView(ScrollView(this@CrashActivity).apply {
                addView(HorizontalScrollView(this@CrashActivity).apply { addView(report) })
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(send, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
            addView(copy, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(restart, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        setContentView(root)
        EdgeToEdgeHelper.applyPaddingInsets(root, top = true, bottom = true, horizontal = true)
        loadReportAsync(report, send, copy)
        CrashReport.dismiss()
        restart.setOnClickListener {
            CrashReport.dismiss()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            finish()
        }
    }

    private fun loadReportAsync(report: TextView, send: MaterialButton, copy: MaterialButton) {
        thread(name = "crash-report") {
            val text = runCatching { CrashReport.build() }.getOrElse { str(R.string.xc_report_build_failed, it) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                report.text = text
                send.isEnabled = true
                copy.isEnabled = true
                send.setOnClickListener { ReportShare.share(this) }
                copy.setOnClickListener {
                    (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Grabbit crash", text))
                    Toast.makeText(this, str(R.string.sheet_skopirovano), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}

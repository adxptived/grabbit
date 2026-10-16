package com.ytloader.app.ui

import com.ytloader.app.str

import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.ytloader.app.AppLog
import com.ytloader.app.CrashReport
import com.ytloader.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** «Отправить отчёт разработчику» — одна точка для экрана ошибки, настроек, логов и диалога после падения. */
object ReportShare {
    fun share(a: AppCompatActivity, onSent: () -> Unit = {}) {
        a.lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) { runCatching { CrashReport.buildFile() }.getOrNull() }
            val ok = file != null && runCatching { a.startActivity(CrashReport.shareFileIntent(a, file)) }
                .onFailure { AppLog.e("Report", "Отчёт файлом не отправился", it) }.isSuccess
            if (!ok) {
                // запасной путь — текстом
                val text = withContext(Dispatchers.IO) { runCatching { CrashReport.build() }.getOrDefault("") }
                if (text.isEmpty() || runCatching { a.startActivity(CrashReport.shareIntent(text.takeLast(60_000))) }.isFailure) {
                    Toast.makeText(a, str(R.string.report_ne_udalos), Toast.LENGTH_LONG).show()
                    return@launch
                }
            }
            onSent()
        }
    }
}

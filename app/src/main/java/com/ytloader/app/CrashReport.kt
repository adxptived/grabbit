package com.ytloader.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Отчёт о падении без сторонних сервисов: при падении сохраняем причину в файл,
 * а при следующем запуске предлагаем отправить её (почта, Telegram — через «Поделиться»).
 * Cookies и прочие личные данные в отчёт не попадают — только ошибка, версии и хвост лога.
 */
object CrashReport {
    private var file: File? = null

    fun init(ctx: Context) {
        file = File(ctx.filesDir, "last_crash.txt")
    }

    /** Вызывается из обработчика падений — максимально просто, без потоков. */
    fun record(thread: Thread, e: Throwable) {
        val f = file ?: return
        runCatching {
            f.writeText(
                buildString {
                    appendLine("Время: ${SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.US).format(Date())}")
                    appendLine("Поток: ${thread.name}")
                    appendLine()
                    append(Log.getStackTraceString(e))
                }
            )
        }
    }

    fun pending(): Boolean = file?.let { it.exists() && it.length() > 0 } == true

    fun dismiss() {
        file?.delete()
    }

    /** Текст отчёта: устройство, версии, ошибка и последние строки лога. Не вызывать с главного потока. */
    fun build(): String {
        val crash = runCatching { file?.readText() }.getOrNull().orEmpty()
        val log = AppLog.read(30_000).lines().takeLast(120).joinToString("\n")
        return buildString {
            appendLine("Grabbit ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("yt-dlp ${Prefs.ytdlpVersion}")
            appendLine()
            appendLine("=== Ошибка ===")
            appendLine(crash)
            appendLine()
            appendLine("=== Последние строки лога ===")
            append(log)
        }
    }

    fun shareIntent(text: String): Intent = Intent.createChooser(
        Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Grabbit ${BuildConfig.VERSION_NAME} — отчёт о падении")
            .putExtra(Intent.EXTRA_TEXT, text),
        "Отправить отчёт",
    )
}

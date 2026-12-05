package com.ytloader.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Отчёты о падениях без сторонних сервисов.
 * - Каждое падение сохраняется отдельным файлом (хранятся последние [KEEP]).
 * - Отчёт можно отправить всегда — после падения и просто из настроек/логов.
 * - Отчёт уходит файлом .txt: длинный текст не обрезается мессенджерами.
 * Cookies и прочие личные данные в отчёт не попадают — только ошибки, версии и хвост лога.
 */
object CrashReport {
    private const val KEEP = 5
    private var dir: File? = null
    private var cacheDir: File? = null
    /** Отметка «уже показали»: экран/диалог не всплывает повторно для того же падения */
    private var seenFile: File? = null

    fun init(ctx: Context) {
        dir = File(ctx.filesDir, "crashes").apply { mkdirs() }
        cacheDir = File(ctx.cacheDir, "reports")
        seenFile = File(dir, ".seen")
        // старый формат (один файл) — переносим в историю
        File(ctx.filesDir, "last_crash.txt").takeIf { it.exists() }?.let { old ->
            runCatching { old.renameTo(File(dir, "crash-${old.lastModified()}.txt")) }
        }
    }

    /** Вызывается из обработчика падений — максимально просто, без потоков. */
    fun record(thread: Thread, e: Throwable) = write(
        buildString {
            appendLine(str(R.string.xc_report_time, now()))
            appendLine(str(R.string.xc_report_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE))
            appendLine(str(R.string.xc_report_thread, thread.name))
            appendLine()
            append(Log.getStackTraceString(e))
        }
    )

    /**
     * Ошибка, которую приложение пережило (например, сломался необязательный компонент при запуске).
     * Попадает в отчёт, но экран падения не показывает.
     */
    fun recordNonFatal(where: String, e: Throwable) {
        AppLog.e("Guard", "Сбой: $where (приложение продолжает работу)", e)
        write(
            buildString {
                appendLine(str(R.string.xc_report_time, now()))
                appendLine(str(R.string.xc_report_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE))
                appendLine(str(R.string.xc_report_nonfatal, where))
                appendLine()
                append(Log.getStackTraceString(e))
            },
            fatal = false,
        )
    }

    private fun write(text: String, fatal: Boolean = true) {
        val d = dir ?: return
        runCatching {
            d.mkdirs()
            val prefix = if (fatal) "crash" else "error"
            // S-01: те же правила очистки, что у логов, — до записи на диск
            File(d, "$prefix-${System.currentTimeMillis()}.txt").writeText(AppLog.redact(text))
            // последние KEEP падений и KEEP сбоев отдельно: частые сбои не вытесняют падения
            list().filter { it.name.startsWith("$prefix-") }.drop(KEEP).forEach { it.delete() }
        }
    }

    /** Сохранённые падения и сбои, новые первыми. */
    fun list(): List<File> = dir?.listFiles { f -> f.isFile && f.name.endsWith(".txt") }
        ?.sortedByDescending { it.name.substringAfter('-').substringBefore('.').toLongOrNull() ?: it.lastModified() }
        .orEmpty()

    private fun lastFatal(): File? = list().firstOrNull { it.name.startsWith("crash-") }

    /** Есть новое (ещё не показанное) падение. */
    fun pending(): Boolean {
        val last = lastFatal() ?: return false
        val seen = runCatching { seenFile?.readText()?.trim() }.getOrNull()
        return seen != last.name
    }

    /** Больше не предлагать отправить это падение (история остаётся для отчёта). */
    fun dismiss() {
        val last = lastFatal() ?: return
        runCatching { seenFile?.writeText(last.name) }
    }

    fun count(): Int = list().size

    /** Текст отчёта: устройство, версии, падения и последние строки лога. Не вызывать с главного потока. */
    fun build(): String {
        val crashes = list()
        val log = AppLog.read(40_000).lines().takeLast(150).joinToString("\n")
        return buildString {
            appendLine("Grabbit ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("ABI ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("yt-dlp ${runCatching { Prefs.ytdlpVersion }.getOrDefault("?")}")
            appendLine(str(R.string.xc_report_collected, now()))
            appendLine()
            if (crashes.isEmpty()) {
                appendLine(str(R.string.xc_report_no_crashes))
            } else crashes.forEachIndexed { i, f ->
                appendLine(if (i == 0) str(R.string.xc_report_last_error) else str(R.string.xc_report_error_n, i + 1))
                // старые файлы могли быть записаны до появления очистки
                appendLine(runCatching { AppLog.redact(f.readText()) }.getOrDefault(str(R.string.xc_report_unreadable)))
                appendLine()
            }
            appendLine(str(R.string.xc_report_log_tail))
            append(log)
        }
    }

    /** Отчёт файлом в кэше — для «Поделиться». Не вызывать с главного потока. */
    fun buildFile(): File {
        val d = (cacheDir ?: error("CrashReport не инициализирован")).apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        d.listFiles()?.forEach { it.delete() }
        return File(d, "grabbit-${BuildConfig.VERSION_NAME}-report-$stamp.txt").apply { writeText(build()) }
    }

    /** «Поделиться» отчётом: файл .txt (мессенджеры не обрежут) + короткий текст в теле письма. */
    fun shareFileIntent(ctx: Context, file: File): Intent {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", file)
        val first = runCatching { file.useLines { l -> l.firstOrNull { it.startsWith("java.") || it.contains("Exception") } } }.getOrNull()
        return Intent.createChooser(
            Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_SUBJECT, str(R.string.xc_share_subject, BuildConfig.VERSION_NAME))
                .putExtra(Intent.EXTRA_TEXT, str(R.string.xc_share_text, BuildConfig.VERSION_NAME) + (first?.let { "\n$it" } ?: ""))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            str(R.string.report_otpravit),
        )
    }

    /** Текстом — запасной вариант, если файлом поделиться не вышло. */
    fun shareIntent(text: String): Intent = Intent.createChooser(
        Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, str(R.string.xc_share_subject, BuildConfig.VERSION_NAME))
            .putExtra(Intent.EXTRA_TEXT, text),
        str(R.string.report_otpravit),
    )

    private fun now() = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.US).format(Date())
}

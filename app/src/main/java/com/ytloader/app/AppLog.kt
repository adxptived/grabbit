package com.ytloader.app

import android.content.Context
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Простой файловый лог: filesDir/logs/app.log, ротация при ~1.5 МБ. */
object AppLog {
    private const val MAX_SIZE = 1_500_000L
    private var file: File? = null
    private val fmt = SimpleDateFormat("dd.MM HH:mm:ss.SSS", Locale.US)

    fun init(ctx: Context) {
        val dir = File(ctx.filesDir, "logs").apply { mkdirs() }
        file = File(dir, "app.log")
    }

    fun logFile(): File? = file

    fun d(tag: String, msg: String) {
        if (Prefs.verboseLogs) write('D', tag, msg)
    }

    fun i(tag: String, msg: String) = write('I', tag, msg)
    fun w(tag: String, msg: String) = write('W', tag, msg)
    fun e(tag: String, msg: String, t: Throwable? = null) =
        write('E', tag, if (t == null) msg else msg + "\n" + Log.getStackTraceString(t))

    @Synchronized
    private fun write(level: Char, tag: String, msg: String) {
        val priority = when (level) {
            'E' -> Log.ERROR; 'W' -> Log.WARN; 'D' -> Log.DEBUG; else -> Log.INFO
        }
        Log.println(priority, "YTLoader/$tag", msg)
        val f = file ?: return
        try {
            f.appendText("${fmt.format(Date())} $level/$tag: $msg\n")
            if (f.length() > MAX_SIZE) rotate(f)
        } catch (_: Exception) {
        }
    }

    private fun rotate(f: File) {
        val keep = tail(f, MAX_SIZE / 2)
        f.writeText("— лог укорочен —\n$keep")
    }

    /** Последние [maxBytes] байт лога. */
    @Synchronized
    fun read(maxBytes: Long = 400_000): String {
        val f = file ?: return ""
        if (!f.exists()) return ""
        return tail(f, maxBytes)
    }

    private fun tail(f: File, maxBytes: Long): String {
        RandomAccessFile(f, "r").use { raf ->
            val len = raf.length()
            val start = (len - maxBytes).coerceAtLeast(0)
            raf.seek(start)
            val bytes = ByteArray((len - start).toInt())
            raf.readFully(bytes)
            val text = String(bytes, Charsets.UTF_8)
            return if (start > 0) text.substringAfter('\n') else text
        }
    }

    @Synchronized
    fun clear() {
        file?.writeText("")
    }
}

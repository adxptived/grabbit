package com.ytloader.app

import android.content.Context
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Файловый лог: filesDir/logs/app.log + предыдущая часть app.log.1.
 * Запись идёт в отдельном потоке — вызовы с главного потока не ждут диска.
 * При ~1.5 МБ файл не переписывается, а просто переименовывается в app.log.1.
 */
object AppLog {
    private const val MAX_SIZE = 1_500_000L
    private var dir: File? = null
    private var file: File? = null
    private var writer: Writer? = null
    private var written = 0L
    private val fmt = SimpleDateFormat("dd.MM HH:mm:ss.SSS", Locale.US)

    private val queue = LinkedBlockingQueue<Runnable>()
    private val io = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, queue) { r ->
        Thread(r, "AppLog").apply { isDaemon = true }
    }

    fun init(ctx: Context) {
        val d = File(ctx.filesDir, "logs").apply { mkdirs() }
        dir = d
        file = File(d, "app.log")
    }

    fun d(tag: String, msg: String) {
        if (Prefs.verboseLogs) write('D', tag, msg)
    }

    fun i(tag: String, msg: String) = write('I', tag, msg)
    fun w(tag: String, msg: String) = write('W', tag, msg)
    fun e(tag: String, msg: String, t: Throwable? = null) =
        write('E', tag, if (t == null) msg else msg + "\n" + Log.getStackTraceString(t))

    private fun write(level: Char, tag: String, msg: String) {
        val priority = when (level) {
            'E' -> Log.ERROR; 'W' -> Log.WARN; 'D' -> Log.DEBUG; else -> Log.INFO
        }
        Log.println(priority, "Grabbit/$tag", msg)
        // время берём сейчас, а не в момент записи на диск
        val line = "${synchronized(fmt) { fmt.format(Date()) }} $level/$tag: $msg\n"
        runCatching { io.execute { append(line) } }
    }

    /** Только из потока [io]. */
    private fun append(line: String) {
        val f = file ?: return
        try {
            val w = writer ?: run {
                written = if (f.exists()) f.length() else 0L
                java.io.BufferedWriter(java.io.OutputStreamWriter(java.io.FileOutputStream(f, true), Charsets.UTF_8), 8192)
            }.also { writer = it }
            w.write(line)
            // лимит — в байтах: кириллица в UTF-8 занимает 2 байта на символ
            written += utf8Size(line)
            if (written > MAX_SIZE) rotate(f)
            // очередь опустела — сбрасываем на диск; при потоке строк пишем пакетами
            else if (queue.isEmpty()) w.flush()
        } catch (_: Exception) {
            runCatching { writer?.close() }
            writer = null
        }
    }

    /** Размер строки в UTF-8 без создания массива байтов. */
    internal fun utf8Size(s: String): Long {
        var n = 0L
        var i = 0
        while (i < s.length) {
            val c = s[i]
            n += when {
                c.code < 0x80 -> 1
                c.code < 0x800 -> 2
                Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1]) -> { i++; 4 }
                else -> 3
            }
            i++
        }
        return n
    }

    private fun rotate(f: File) {
        runCatching { writer?.close() }
        writer = null
        val old = File(f.parentFile, "app.log.1")
        old.delete()
        f.renameTo(old)
        written = 0
    }

    private fun flushNow() {
        runCatching { writer?.flush() }
    }

    /** Дождаться записи всего, что уже в очереди (например, перед падением). */
    fun flush(timeoutMs: Long = 1000) {
        runCatching { io.submit { flushNow() }.get(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    /** Последние [maxBytes] байт лога (вместе с предыдущей частью). Не вызывать с главного потока. */
    fun read(maxBytes: Long = 400_000): String = runCatching {
        io.submit<String> {
            flushNow()
            val f = file ?: return@submit ""
            val cur = if (f.exists()) tail(f, maxBytes) else ""
            val rest = maxBytes - cur.length
            val old = File(f.parentFile, "app.log.1")
            val prev = if (rest > 1000 && old.exists()) tail(old, rest) else ""
            prev + cur
        }.get(10, TimeUnit.SECONDS)
    }.getOrDefault("")

    /** Файл со всем логом для отправки («Поделиться»). Не вызывать с главного потока. */
    fun export(): File? = runCatching {
        io.submit<File?> {
            flushNow()
            val d = dir ?: return@submit null
            val out = File(d, "grabbit-log.txt")
            out.outputStream().use { o ->
                File(d, "app.log.1").takeIf { it.exists() }?.inputStream()?.use { it.copyTo(o) }
                file?.takeIf { it.exists() }?.inputStream()?.use { it.copyTo(o) }
            }
            out
        }.get(10, TimeUnit.SECONDS)
    }.getOrNull()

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

    fun clear() {
        runCatching {
            io.submit {
                runCatching { writer?.close() }
                writer = null
                written = 0
                file?.writeText("")
                dir?.let { File(it, "app.log.1").delete() }
            }.get(5, TimeUnit.SECONDS)
        }
    }
}

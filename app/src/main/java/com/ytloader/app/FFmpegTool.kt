package com.ytloader.app

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Запуск ffmpeg, который уже есть в приложении (его ставит движок yt-dlp):
 * конвертация и обрезка готовых файлов без повторной загрузки.
 */
object FFmpegTool {
    private const val TAG = "FFmpeg"
    private val running = ConcurrentHashMap<String, Process>()

    /** Аргументы ffmpeg для задачи. trim — секунды «с … по …». */
    fun args(job: String, input: File, output: File, trim: Pair<Long, Long>?): List<String> = buildList {
        add("-hide_banner"); add("-y")
        if (trim != null) { add("-ss"); add(trim.first.toString()) }
        add("-i"); add(input.absolutePath)
        if (trim != null) { add("-t"); add((trim.second - trim.first).coerceAtLeast(1).toString()) }
        when (job) {
            "mp3" -> { add("-vn"); add("-c:a"); add("libmp3lame"); add("-q:a"); add("2") }
            "m4a" -> { add("-vn"); add("-c:a"); add("aac"); add("-b:a"); add("192k") }
            // обрезка без перекодирования — мгновенно и без потери качества (по ближайшим ключевым кадрам)
            else -> {
                listOf("0:v?", "0:a?", "0:s?").forEach { add("-map"); add(it) }
                add("-c"); add("copy"); add("-avoid_negative_ts"); add("make_zero")
            }
        }
        // обложку и теги переносим, где это возможно
        add("-map_metadata"); add("0")
        add(output.absolutePath)
    }

    /**
     * Выполняет ffmpeg; onProgress получает 0..100. Бросает исключение с концом лога при ошибке.
     * id — чтобы паузу/отмену можно было сделать через [kill].
     */
    fun run(ctx: Context, id: String, args: List<String>, durationHint: Long, onProgress: (Float) -> Unit) {
        val base = File(ctx.noBackupFilesDir, "youtubedl-android/packages")
        val bin = File(ctx.applicationInfo.nativeLibraryDir, "libffmpeg.so")
        if (!bin.exists()) error("ffmpeg не найден — дождитесь запуска движка")
        val pb = ProcessBuilder(listOf(bin.absolutePath) + args).redirectErrorStream(true)
        pb.environment().apply {
            put("LD_LIBRARY_PATH", listOf("python", "ffmpeg").joinToString(":") { File(base, "$it/usr/lib").absolutePath })
            put("TMPDIR", ctx.cacheDir.absolutePath)
        }
        AppLog.d(TAG, "ffmpeg " + args.joinToString(" "))
        val p = pb.start()
        running[id] = p
        val tail = ArrayDeque<String>()
        var total = durationHint
        try {
            // ffmpeg пишет прогресс через \r — читаем посимвольно, режем и по \r, и по \n
            val r = p.inputStream.bufferedReader()
            val line = StringBuilder()
            while (true) {
                val c = r.read()
                if (c == -1 || c == '\r'.code || c == '\n'.code) {
                    val l = line.toString().trim()
                    line.clear()
                    if (l.isNotEmpty()) {
                        if (tail.size >= 15) tail.removeFirst()
                        tail.addLast(l)
                        if (total <= 0) DURATION_RE.find(l)?.let { total = seconds(it) }
                        TIME_RE.find(l)?.let { m ->
                            if (total > 0) onProgress((seconds(m) * 100f / total).coerceIn(0f, 99f))
                        }
                    }
                    if (c == -1) break
                } else line.append(c.toChar())
            }
            val code = p.waitFor()
            if (code != 0) error("ffmpeg завершился с ошибкой $code\n" + tail.joinToString("\n"))
        } finally {
            running.remove(id)
        }
    }

    fun kill(id: String) {
        running.remove(id)?.destroy()
    }

    fun isRunning(id: String) = running.containsKey(id)

    private val TIME_RE = Regex("time=(\\d+):(\\d+):(\\d+(?:\\.\\d+)?)")
    private val DURATION_RE = Regex("Duration: (\\d+):(\\d+):(\\d+(?:\\.\\d+)?)")

    private fun seconds(m: MatchResult): Long =
        m.groupValues[1].toLong() * 3600 + m.groupValues[2].toLong() * 60 + m.groupValues[3].toDouble().toLong()

    /** Расширение результата. */
    fun outExt(job: String, sourceName: String): String = when (job) {
        "mp3" -> "mp3"
        "m4a" -> "m4a"
        else -> sourceName.substringAfterLast('.', "mp4").lowercase().ifEmpty { "mp4" }
    }
}

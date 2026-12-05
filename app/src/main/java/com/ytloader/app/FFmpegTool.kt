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

    /** Поток-обложка в исходном файле: номер потока и кодек («mjpeg», «png»…). */
    data class Cover(val index: Int, val codec: String)

    /**
     * Аргументы ffmpeg для задачи. trim — секунды «с … по …».
     * [cover] — обложка исходника (attached pic): в MP3/M4A переносим только её, а не кадры видео.
     */
    fun args(
        job: String, input: File, output: File, trim: Pair<Long, Long>?, cover: Cover? = null,
        height: Int = 720, encoder: String = "libx264",
    ): List<String> = buildList {
        add("-hide_banner"); add("-y")
        if (trim != null) { add("-ss"); add(trim.first.toString()) }
        add("-i"); add(input.absolutePath)
        if (trim != null) { add("-t"); add((trim.second - trim.first).coerceAtLeast(1).toString()) }
        when (job) {
            "mp3" -> addAudioWithCover("mp3", cover, "-c:a", "libmp3lame", "-q:a", "2")
            "m4a" -> addAudioWithCover("m4a", cover, "-c:a", "aac", "-b:a", "192k")
            // 5.15: сжатие — H.264 не выше [height] по меньшей стороне (вертикальные видео тоже),
            // без увеличения маленьких; звук AAC 128k; MP4 с «быстрым стартом» для мессенджеров
            "compress" -> addCompressArgs(height, encoder)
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

    fun compressSizeArgs(
        input: File,
        output: File,
        height: Int,
        targetBitrateKbps: Int,
        encoder: String = "libx264",
    ): List<String> = buildList {
        val kbps = targetBitrateKbps.coerceIn(150, 8000)
        add("-hide_banner"); add("-y")
        add("-i"); add(input.absolutePath)
        add("-map"); add("0:v:0"); add("-map"); add("0:a:0?")
        if (encoder == "libx264") {
            add("-c:v"); add("libx264"); add("-preset"); add("veryfast")
        } else {
            add("-c:v"); add(encoder)
        }
        add("-b:v"); add("${kbps}k")
        add("-maxrate"); add("${(kbps * 1.25).toInt()}k")
        add("-bufsize"); add("${kbps * 2}k")
        add("-vf"); add(scaleFilter(height))
        add("-pix_fmt"); add("yuv420p")
        add("-c:a"); add("aac"); add("-b:a"); add("96k")
        add("-movflags"); add("+faststart")
        add("-map_metadata"); add("0")
        add(output.absolutePath)
    }

    private fun MutableList<String>.addAudioWithCover(job: String, cover: Cover?, vararg codec: String) {
        if (cover == null) { add("-vn"); codec.forEach { add(it) }; return }
        add("-map"); add("0:a:0"); add("-map"); add("0:${cover.index}")
        codec.forEach { add(it) }
        // MP3 (ID3) и M4A принимают обложку только в JPEG/PNG — остальное пережимаем в JPEG
        add("-c:v"); add(if (cover.codec == "mjpeg" || cover.codec == "png") "copy" else "mjpeg")
        add("-disposition:v:0"); add("attached_pic")
        if (job == "mp3") { add("-id3v2_version"); add("3") }
    }

    private fun MutableList<String>.addCompressArgs(height: Int, encoder: String) {
        add("-map"); add("0:v:0"); add("-map"); add("0:a:0?")
        if (encoder == "libx264") {
            add("-c:v"); add("libx264"); add("-preset"); add("veryfast")
            add("-crf"); add(if (height <= 480) "28" else "26")
        } else {
            // запасной кодер, если в сборке ffmpeg нет x264: MPEG-4 Part 2 тоже играют везде
            add("-c:v"); add(encoder); add("-q:v"); add(if (height <= 480) "7" else "5")
        }
        add("-vf"); add(scaleFilter(height))
        add("-pix_fmt"); add("yuv420p")
        add("-c:a"); add("aac"); add("-b:a"); add("128k")
        add("-movflags"); add("+faststart")
    }

    /**
     * Выполняет ffmpeg; onProgress получает 0..100. Бросает исключение с концом лога при ошибке.
     * id — чтобы паузу/отмену можно было сделать через [kill].
     */
    fun run(ctx: Context, id: String, args: List<String>, durationHint: Long, onProgress: (Float) -> Unit) {
        val base = File(ctx.noBackupFilesDir, "youtubedl-android/packages")
        val bin = File(ctx.applicationInfo.nativeLibraryDir, "libffmpeg.so")
        if (!bin.exists()) error(str(R.string.xb_ffmpeg_missing))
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
        // C-22: зависший ffmpeg не должен держать задачу бесконечно. Нет вывода [STALL_MS] —
        // процесс останавливаем, ошибка уходит в обычный путь
        val lastOutput = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        val watchdog = Thread {
            try {
                while (running[id] === p) {
                    Thread.sleep(5_000)
                    if (System.currentTimeMillis() - lastOutput.get() > STALL_MS) {
                        AppLog.w(TAG, "ffmpeg не отвечает ${STALL_MS / 1000} с — останавливаю")
                        runCatching { p.destroy() }
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) runCatching { p.destroyForcibly() }
                        return@Thread
                    }
                }
            } catch (_: InterruptedException) {
            }
        }.apply { isDaemon = true; start() }
        try {
            // ffmpeg пишет прогресс через \r — режем и по \r, и по \n, но читаем блоками, а не посимвольно
            val r = p.inputStream.bufferedReader()
            val chunk = CharArray(8192)
            val line = StringBuilder()
            fun consume(s: String) {
                val l = s.trim()
                lastOutput.set(System.currentTimeMillis())
                if (l.isEmpty()) return
                if (tail.size >= 15) tail.removeFirst()
                tail.addLast(l)
                if (total <= 0) DURATION_RE.find(l)?.let { total = seconds(it) }
                TIME_RE.find(l)?.let { m ->
                    if (total > 0) onProgress((seconds(m) * 100f / total).coerceIn(0f, 99f))
                }
            }
            while (true) {
                val n = r.read(chunk)
                if (n < 0) { consume(line.toString()); break }
                for (i in 0 until n) {
                    val c = chunk[i]
                    if (c == '\r' || c == '\n') { consume(line.toString()); line.clear() }
                    else line.append(c)
                }
            }
            val code = p.waitFor()
            if (code != 0) error(str(R.string.xb_ffmpeg_failed, code, tail.joinToString("\n")))
        } finally {
            watchdog.interrupt()
            running.remove(id)
        }
    }

    /** Сколько ffmpeg может молчать, прежде чем считаться зависшим. */
    private const val STALL_MS = 120_000L

    /**
     * Обложка в файле (для MP3/M4A): ffmpeg -i печатает потоки и выходит с ошибкой «нет выходного файла» —
     * это нормально, нам нужен только список потоков.
     */
    fun coverStream(ctx: Context, input: File): Cover? = try {
        val bin = File(ctx.applicationInfo.nativeLibraryDir, "libffmpeg.so")
        if (!bin.exists()) null else {
            val base = File(ctx.noBackupFilesDir, "youtubedl-android/packages")
            val pb = ProcessBuilder(bin.absolutePath, "-hide_banner", "-i", input.absolutePath).redirectErrorStream(true)
            pb.environment().put("LD_LIBRARY_PATH", listOf("python", "ffmpeg").joinToString(":") { File(base, "$it/usr/lib").absolutePath })
            val p = pb.start()
            // страховка от зависания (waitFor с таймаутом — только с Android 8)
            val killer = Thread { try { Thread.sleep(15_000); p.destroy() } catch (_: InterruptedException) {} }
                .apply { isDaemon = true; start() }
            val out = p.inputStream.bufferedReader().use { r -> r.readText().take(64_000) }
            p.waitFor()
            killer.interrupt()
            parseCover(out)
        }
    } catch (e: Exception) {
        AppLog.w(TAG, "Не удалось прочитать потоки файла: ${e.message}")
        null
    }

    /** «Stream #0:2[0x3](und): Video: mjpeg (Baseline) … (attached pic)» → Cover(2, "mjpeg"). */
    fun parseCover(probe: String): Cover? = COVER_RE.find(probe)?.let { Cover(it.groupValues[1].toInt(), it.groupValues[2].lowercase()) }

    private val COVER_RE = Regex("Stream #0:(\\d+)\\S*: Video: (\\w+)[^\\n]*\\(attached pic\\)")

    fun kill(id: String) {
        running.remove(id)?.destroy()
    }

    fun isRunning(id: String) = running.containsKey(id)

    private val TIME_RE = Regex("time=(\\d+):(\\d+):(\\d+(?:\\.\\d+)?)")
    private val DURATION_RE = Regex("Duration: (\\d+):(\\d+):(\\d+(?:\\.\\d+)?)")

    private fun seconds(m: MatchResult): Long =
        m.groupValues[1].toLong() * 3600 + m.groupValues[2].toLong() * 60 + m.groupValues[3].toDouble().toLong()

    /**
     * Уменьшение до [h] по меньшей стороне: горизонтальное — по высоте, вертикальное — по ширине;
     * меньшие видео не растягиваются, стороны — чётные (их требует H.264).
     */
    fun scaleFilter(h: Int): String =
        "scale=w='if(gte(iw,ih),-2,trunc(min($h,iw)/2)*2)':h='if(gte(iw,ih),trunc(min($h,ih)/2)*2,-2)'"

    fun probeDurationSec(@Suppress("UNUSED_PARAMETER") ctx: Context, input: File): Long = runCatching {
        val mmr = android.media.MediaMetadataRetriever()
        try {
            mmr.setDataSource(input.absolutePath)
            val ms = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            (ms / 1000L).coerceAtLeast(0L)
        } finally {
            mmr.release()
        }
    }.getOrDefault(0L)

    fun targetBitrateKbps(targetMb: Int, durationSec: Long, audioKbps: Int = 96): Int {
        if (durationSec <= 0L) return 800
        val totalKbits = targetMb * 8.0 * 1024.0 * 0.92
        return ((totalKbits / durationSec) - audioKbps).toInt().coerceIn(150, 8000)
    }

    fun recommendedHeightForTarget(videoBitrateKbps: Int): Int = when {
        videoBitrateKbps >= 2500 -> 1080
        videoBitrateKbps >= 1100 -> 720
        videoBitrateKbps >= 500 -> 480
        else -> 360
    }

    /** Расширение результата. */
    fun outExt(job: String, sourceName: String): String = when (job) {
        "mp3" -> "mp3"
        "m4a" -> "m4a"
        "compress", "compress_size" -> "mp4"
        else -> sourceName.substringAfterLast('.', "mp4").lowercase().ifEmpty { "mp4" }
    }
}

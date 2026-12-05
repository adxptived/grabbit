package com.ytloader.app

import java.io.File
import kotlinx.coroutines.CancellationException

/**
 * A-01: разбор вывода yt-dlp/aria2c и чистая математика прогресса. Сервис только
 * диспетчеризует строки, а вся арифметика и форматирование живут здесь и проверяются тестами.
 */
internal object ProgressParser {

    /** Промежуточное состояние разбора вывода для каждой задачи. */
    class Track {
        var part = 0
        var parts = 1
        var lastUi = 0L
        var lastLine = ""
        var lastPct = 0f
        var destination = ""
        /** Размеры частей (видео, звук) в байтах: из info.json, затем — по факту загрузки. 0 — неизвестно. */
        val sizes = LongArray(2)
        val received = LongArray(2)
        /** Общий прогресс не идёт назад, даже когда уточнились размеры частей. */
        var lastOverall = 0f
    }

    fun stageFor(task: DownloadTask, tr: Track): Stage = when {
        task.audioOnly -> Stage.AUDIO
        tr.parts >= 2 && tr.part >= 2 -> Stage.AUDIO
        else -> Stage.VIDEO
    }

    /** Общий прогресс по долям частей в байтах; не убывает в пределах попытки. */
    fun overall(tr: Track, pct: Float): Float {
        val v = overallProgress(tr.parts, tr.part, pct, tr.sizes)
        tr.lastOverall = maxOf(tr.lastOverall, v.coerceAtMost(99f))
        return tr.lastOverall
    }

    /** Точный размер текущей части — из строки прогресса (он надёжнее оценки из info.json). */
    fun noteSize(tr: Track, total: Long) {
        if (total > 0 && tr.part in 1..tr.parts) tr.sizes[tr.part - 1] = total
    }

    fun transferTotal(tr: Track): Long =
        if ((0 until tr.parts).all { tr.sizes[it] > 0 }) tr.sizes.sum() else 0

    /** Время до конца всей задачи (видео + звук), а не только текущей части. */
    fun overallEta(tr: Track, pct: Float, bps: Long, partEta: Long): Long {
        if (tr.parts < 2 || tr.part >= 2) return partEta.coerceAtLeast(0)
        if (bps <= 0 || (pct < 100f && partEta <= 0)) return 0
        val audio = tr.sizes[1].takeIf { it > 0 } ?: return 0
        return partEta.coerceAtLeast(0) + audio / bps
    }

    val TEMP_EXT = setOf("part", "ytdl", "jpg", "jpeg", "webp", "png", "vtt", "srt", "ass", "json", "temp", "lrc", "aria2")

    val FORMATS_RE = Regex("Downloading \\d+ format\\(s\\):\\s*(\\S+)")
    val PROGRESS_RE = Regex(
        "\\[download]\\s+([\\d.]+)%\\s+of\\s+~?\\s*([\\d.]+)\\s*([KMGT]?i?B)" +
            "(?:\\s+at\\s+~?\\s*([\\d.]+\\s*[KMGT]?i?B/s|Unknown B/s))?" +
            "(?:\\s+ETA\\s+([\\d:]+|Unknown))?" +
            "(?:\\s+\\(frag\\s+(\\d+)/(\\d+)\\))?"
    )

    /** Строка сводки aria2c: [#2089b0 40.0MiB/332.2MiB(12%) CN:16 DL:8.1MiB ETA:36s] */
    val ARIA_RE = Regex(
        "\\[#\\w+\\s+([\\d.]+)([KMGT]?i?B)/([\\d.]+)([KMGT]?i?B)\\((\\d+)%\\)\\s+CN:(\\d+)" +
            "(?:\\s+DL:([\\d.]+)([KMGT]?i?B))?(?:\\s+ETA:(\\w+))?"
    )

    val FFMPEG_TIME_RE = Regex("time=(\\d+):(\\d+):([\\d.]+)")
    val SIZE_RE = Regex("size=\\s*([\\d.]+)\\s*([kKMG]i?B)")

    /** Промежуточный поток перед склейкой: «… [id].f137.mp4» */
    val INTERMEDIATE_RE = Regex("\\.f\\d+[\\w-]*\\.\\w+$")

    val POST_STAGES = linkedMapOf(
        "[Merger]" to R.string.xb_post_merger,
        "[ExtractAudio]" to R.string.xb_post_extract_audio,
        "[VideoConvertor]" to R.string.xb_post_video_convert,
        "[FixupM3u8]" to R.string.xb_post_fixup_m3u8,
        "[FixupM4a]" to R.string.xb_post_fixup_m4a,
        "[ThumbnailsConvertor]" to R.string.xb_post_thumbnails,
        "[EmbedThumbnail]" to R.string.xb_post_embed_thumbnail,
        "[EmbedSubtitle]" to R.string.xb_post_embed_subtitle,
        "[SponsorBlock]" to R.string.xb_post_sponsorblock,
        "[ModifyChapters]" to R.string.xb_post_modify_chapters,
        "[Metadata]" to R.string.xb_post_metadata,
    )

    /** «*60-120» → (60, 120) */
    fun sectionBounds(s: String): Pair<Long, Long> {
        val p = s.removePrefix("*").split('-')
        return (p.getOrNull(0)?.toDoubleOrNull()?.toLong() ?: 0L) to (p.getOrNull(1)?.toDoubleOrNull()?.toLong() ?: 0L)
    }

    fun parseAriaEta(s: String): Long {
        if (s.isEmpty()) return 0
        var total = 0L
        Regex("(\\d+)([hms])").findAll(s).forEach { m ->
            val v = m.groupValues[1].toLong()
            total += when (m.groupValues[2]) { "h" -> v * 3600; "m" -> v * 60; else -> v }
        }
        return total
    }

    fun parseSize(num: String, unit: String): Long =
        ((num.toDoubleOrNull() ?: 0.0) * unitMul(unit)).toLong()

    fun parseSpeed(s: String): Long {
        val m = Regex("([\\d.]+)\\s*([KMGT]?i?B)/s").find(s) ?: return 0
        return parseSize(m.groupValues[1], m.groupValues[2])
    }

    fun parseEta(s: String): Long {
        if (s.isEmpty() || s == "Unknown") return 0
        return s.split(':').fold(0L) { acc, p -> acc * 60 + (p.toLongOrNull() ?: 0) }
    }

    private fun unitMul(unit: String): Double = when (unit.uppercase().replace("I", "")) {
        "KB" -> 1024.0; "MB" -> 1024.0 * 1024; "GB" -> 1024.0 * 1024 * 1024; "TB" -> 1024.0 * 1024 * 1024 * 1024
        else -> 1.0
    }

    fun etaText(sec: Long): String = when {
        sec <= 0 -> ""
        sec < 60 -> str(R.string.xb_sec_short, sec)
        sec < 3600 -> str(R.string.xb_min_sec, sec / 60, sec % 60)
        else -> str(R.string.xb_hour_min, sec / 3600, (sec % 3600) / 60)
    }

    fun durationText(sec: Long): String = when {
        sec < 60 -> str(R.string.xb_sec_short, sec)
        sec < 3600 -> "%d:%02d".format(sec / 60, sec % 60)
        else -> "%d:%02d:%02d".format(sec / 3600, (sec % 3600) / 60, sec % 60)
    }

    fun speedText(bps: Long): String = when {
        bps <= 0 -> ""
        bps >= 1024 * 1024 -> str(R.string.xb_speed_mb).format(bps / 1048576.0)
        else -> str(R.string.xb_speed_kb).format(bps / 1024.0)
    }

    /** Понятное объяснение частых ошибок yt-dlp (D10: по строкам «ERROR:» и целым фразам). */
    fun humanError(raw: String): String = YtErrors.human(raw)

    fun validResult(file: File): Boolean = file.isFile && file.length() > 0

    /** Части и склейка или файл и его копия на внутреннем накопителе занимают место одновременно. */
    fun requiredSpace(expected: Long, alreadyHave: Long = 0): Long =
        if (expected <= 0) 200L * 1024 * 1024 else maxOf(
            200L * 1024 * 1024,
            (expected * 2.1).toLong().coerceAtMost(Long.MAX_VALUE - 200L * 1024 * 1024) + 200L * 1024 * 1024 -
                alreadyHave.coerceAtLeast(0),
        )

    fun noSpaceText(need: Long, free: Long): String =
        str(R.string.xb_no_space, Formats.bytes(need), Formats.bytes(free))

    /** Одновременно показываем только совместимые этапы. Для одного сохранения доступен процент копии. */
    fun summaryProgress(running: List<DownloadTask>): Float? {
        val single = running.singleOrNull()
        if (single?.stage == Stage.SAVING) return single.partProgress
        if (single?.isLocalJob == true && single.stage == Stage.POSTPROCESS) return single.progress
        if (running.isEmpty() || running.any {
                it.stage !in listOf(Stage.VIDEO, Stage.AUDIO) || it.progress <= 0f
            }) return null
        return running.map { it.progress }.average().toFloat()
    }

    /** «1080|avc1.640028|mp4a.40.2» → «1080p · H.264 · AAC» */
    @Suppress("CyclomaticComplexMethod")
    fun actualText(line: String, audioOnly: Boolean): String? {
        val p = line.split('|')
        val h = p.getOrNull(0)?.toIntOrNull()
        val v = p.getOrNull(1).orEmpty().takeUnless { it == "none" || it == "NA" }.orEmpty()
        val a = p.getOrNull(2).orEmpty().lowercase()
        val audio = when {
            a.startsWith("mp4a") || a == "aac" -> "AAC"
            a.startsWith("opus") -> "Opus"
            a.startsWith("mp3") -> "MP3"
            a.startsWith("vorbis") -> "Vorbis"
            a.startsWith("flac") -> "FLAC"
            a.isEmpty() || a == "none" || a == "na" -> null
            else -> a.substringBefore('.')
        }
        val parts = if (audioOnly || v.isEmpty()) listOfNotNull(audio)
            else listOfNotNull(h?.let { "${it}p" }, Engine.codecName(v).takeIf { it != "—" }, audio)
        return parts.joinToString(" · ").ifEmpty { null }
    }

    /** «Готово», «Готово · без субтитров», «Готово · 720p — выбранного качества не было». */
    fun doneMessage(t: DownloadTask, actual: String?): String = buildString {
        append(str(R.string.adapter_gotovo))
        if (t.quality.endsWith(str(R.string.xb_quality_fallback)) && actual != null)
            append(str(R.string.xb_no_quality_suffix, actual.substringBefore(" · ")))
        if (t.noSubs) append(str(R.string.xb_no_subs_suffix))
    }

    /**
     * Общий прогресс задачи из видео и звука. Доли — по размерам частей [sizes] (байты),
     * если оба известны; иначе прежнее приближение «видео ≈ 90%, звук ≈ 10%».
     */
    fun overallProgress(parts: Int, part: Int, pct: Float, sizes: LongArray): Float {
        if (parts < 2) return pct.coerceIn(0f, 100f)
        val v = sizes.getOrElse(0) { 0L }
        val a = sizes.getOrElse(1) { 0L }
        val wv = if (v > 0 && a > 0) (v.toDouble() / (v + a)).toFloat().coerceIn(0.05f, 0.995f) else 0.9f
        val r = if (part <= 1) pct * wv else wv * 100f + pct * (1 - wv)
        return r.coerceIn(0f, 100f)
    }

    /** Размеры форматов «137», «140» из info.json карточки (filesize или filesize_approx); 0 — неизвестно. */
    @Suppress("CyclomaticComplexMethod", "TooGenericExceptionCaught", "SwallowedException", "LoopWithTooManyJumpStatements")
    fun formatSizes(infoJson: String?, ids: List<String>): List<Long> {
        val f = infoJson?.let { File(it) }?.takeIf { it.isFile && it.length() < 32L shl 20 } ?: return emptyList()
        // ключ включает ids: один и тот же info.json спрашивают для разных пар форматов
        val key = f.absolutePath + "\n" + ids.joinToString(",")
        val stamp = f.lastModified()
        formatSizeCache[key]?.let { if (it.first == stamp) return it.second }
        val sizes = try {
            val formats = org.json.JSONObject(f.readText()).optJSONArray("formats") ?: return emptyList()
            ids.map { want ->
                var size = 0L
                for (i in 0 until formats.length()) {
                    val o = formats.optJSONObject(i) ?: continue
                    if (o.optString("format_id") != want) continue
                    size = o.optLong("filesize").takeIf { it > 0 } ?: o.optDouble("filesize_approx", 0.0).toLong()
                    break
                }
                size
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
        if (formatSizeCache.size > 32) formatSizeCache.clear()
        formatSizeCache[key] = stamp to sizes
        return sizes
    }

    /** «Песня [dQw4w9WgXcQ].mp4» → «Песня» */
    fun titleFromFile(f: File): String =
        f.nameWithoutExtension.replace(Regex("\\s*\\[[\\w-]{6,}]$"), "").trim().ifEmpty { f.nameWithoutExtension }

    /** Размеры форматов из info.json: файл до 32 МБ, а строка «Downloading N formats» приходит на каждый кусок. */
    private val formatSizeCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<Long>>>()
}

package com.ytloader.app

import org.json.JSONObject
import java.util.Locale

/** Дорожка субтитров видео (5.15): код языка для yt-dlp, название для меню, автоматические ли. */
data class SubTrack(val lang: String, val name: String, val auto: Boolean) {
    /** Для задачи: «sub:en» — авторские, «auto:en-orig» — автоматические */
    val selector get() = (if (auto) "auto:" else "sub:") + lang
}

/** Субтитры отдельно от видео: список дорожек, разбор VTT/SRT, файл .srt и сплошной текст (5.15). */
object Subtitles {
    data class Cue(val start: Long, val end: Long, val text: String)
    data class Selector(val auto: Boolean, val lang: String)

    private const val MAX_TRACKS = 12
    private val RU = Locale.forLanguageTag("ru")

    /** Дорожки из JSON yt-dlp: авторские — первыми, затем распознанные автоматически и автоперевод на русский. */
    fun tracks(j: JSONObject): List<SubTrack> {
        val out = ArrayList<SubTrack>()
        val subs = j.optJSONObject("subtitles")
        val manual = subs?.keys()?.asSequence()?.filter { !it.startsWith("live_chat") && hasFormats(subs, it) }?.toList().orEmpty()
        manual.sortedWith(compareBy({ rank(it) }, { langName(it, subs) })).forEach { out += SubTrack(it, langName(it, subs), false) }
        val auto = j.optJSONObject("automatic_captions")
        val keys = auto?.keys()?.asSequence()?.filter { hasFormats(auto, it) }?.toList().orEmpty()
        if (auto != null && keys.isNotEmpty()) {
            val orig = keys.filter { it.endsWith("-orig") }
            val have = { l: String -> out.any { base(it.lang) == l } }
            when {
                // YouTube: «xx-orig» — распознанная речь на языке видео, остальное — машинный перевод на 100+ языков
                orig.isNotEmpty() -> {
                    orig.forEach { k -> out += SubTrack(k, str(R.string.xa_sub_auto, langName(base(k), auto)), true) }
                    if ("ru" in keys && !have("ru")) out += SubTrack("ru", str(R.string.xa_sub_ru_autotrans), true)
                }
                // у сайта немного автоматических дорожек — все
                keys.size <= 8 -> keys.sortedBy { rank(it) }.forEach { k ->
                    if (!have(base(k))) out += SubTrack(k, str(R.string.xa_sub_auto, langName(k, auto)), true)
                }
                // старый yt-dlp: какая дорожка исходная, не видно — русский и английский
                else -> listOf("ru", "en").filter { it in keys && !have(it) }.forEach { k ->
                    out += SubTrack(k, str(R.string.xa_sub_auto, langName(k, auto)), true)
                }
            }
        }
        return out.distinctBy { it.selector }.take(MAX_TRACKS)
    }

    private fun hasFormats(o: JSONObject, k: String) = (o.optJSONArray(k)?.length() ?: 0) > 0

    private fun base(lang: String) = lang.removeSuffix("-orig").substringBefore('-').lowercase()

    private fun rank(lang: String) = when (base(lang)) { "ru" -> 0; "en" -> 1; "uk" -> 2; else -> 3 }

    /** «en» → «Английский»; неизвестный код — название от сайта или сам код. */
    fun langName(lang: String, src: JSONObject? = null): String {
        val code = lang.removeSuffix("-orig")
        val byLocale = runCatching { Locale.forLanguageTag(code).getDisplayName(Locale.getDefault()) }.getOrNull().orEmpty()
        val name = byLocale.takeIf { it.isNotBlank() && !it.equals(code, true) }
            ?: src?.optJSONArray(lang)?.optJSONObject(0)?.optString("name")?.takeIf { it.isNotBlank() }
                ?.replace(Regex("\\s*\\((?:auto-generated|Original)\\)", RegexOption.IGNORE_CASE), "")
            ?: code
        return name.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
    }

    fun parseSelector(s: String): Selector? {
        val kind = s.substringBefore(':', "")
        val lang = s.substringAfter(':', "").trim()
        if (lang.isEmpty() || kind !in setOf("sub", "auto")) return null
        return Selector(kind == "auto", lang)
    }

    /** Код языка для --sub-langs: это регулярное выражение yt-dlp (Python), спецсимволы экранируем. */
    fun langPattern(lang: String): String = buildString { lang.forEach { c -> if (c in "\\.^$*+?{}[]|()") append('\\'); append(c) } }

    // ---------- Разбор ----------

    private val TIME = Regex("(?:(\\d+):)?(\\d{1,2}):(\\d{2})[.,](\\d{1,3})\\s*-->\\s*(?:(\\d+):)?(\\d{1,2}):(\\d{2})[.,](\\d{1,3})")
    private val TAG = Regex("<[^>]*>")
    private val ENTITIES = mapOf(
        "&amp;" to "&", "&lt;" to "<", "&gt;" to ">", "&quot;" to "\"", "&#39;" to "'", "&apos;" to "'",
        "&nbsp;" to " ", "&lrm;" to "", "&rlm;" to "",
    )

    /** WebVTT или SRT: реплики со временем, текст без тегов и разметки. */
    fun parse(text: String): List<Cue> {
        val lines = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val out = ArrayList<Cue>()
        var i = 0
        while (i < lines.size) {
            val m = if ("-->" in lines[i]) TIME.find(lines[i]) else null
            if (m == null) { i++; continue }
            val g = m.groupValues
            val start = ms(g[1], g[2], g[3], g[4])
            val end = ms(g[5], g[6], g[7], g[8])
            i++
            val body = ArrayList<String>()
            // текст реплики — до пустой строки или до следующей строки времени
            while (i < lines.size && lines[i].isNotBlank() && "-->" !in lines[i]) { body += lines[i]; i++ }
            val clean = body.map { clean(it) }.filter { it.isNotEmpty() }
            if (clean.isNotEmpty()) out += Cue(start, maxOf(end, start), clean.joinToString("\n"))
        }
        return out
    }

    private fun ms(h: String, m: String, s: String, frac: String): Long =
        ((h.toLongOrNull() ?: 0) * 3600 + m.toLong() * 60 + s.toLong()) * 1000 + frac.padEnd(3, '0').take(3).toLong()

    private fun clean(line: String): String {
        var t = TAG.replace(line, "")
        ENTITIES.forEach { (k, v) -> t = t.replace(k, v, ignoreCase = true) }
        t = Regex("&#(\\d+);").replace(t) { r -> r.groupValues[1].toIntOrNull()?.let { String(Character.toChars(it)) } ?: r.value }
        return t.replace(Regex("[ \\t\\u00A0]+"), " ").trim()
    }

    /**
     * Автоматические субтитры YouTube «бегут»: каждая реплика повторяет предыдущую строку и добавляет
     * новую, а между ними — реплики по 10 мс. Оставляем каждую строку один раз и продлеваем её время.
     */
    fun dedupeRolling(cues: List<Cue>): List<Cue> {
        val out = ArrayList<Cue>()
        val recent = ArrayDeque<String>()
        for (c in cues) {
            val lines = c.text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val fresh = lines.filter { it !in recent }
            if (fresh.isEmpty()) {
                val last = out.lastOrNull()
                if (last != null && c.end > last.end && lines.any { it in last.text.lines() }) out[out.size - 1] = last.copy(end = c.end)
                continue
            }
            out += Cue(c.start, c.end, fresh.joinToString("\n"))
            fresh.forEach { recent.addLast(it); if (recent.size > 3) recent.removeFirst() }
        }
        return out
    }

    // ---------- Результат ----------

    fun toSrt(cues: List<Cue>): String = buildString {
        cues.forEachIndexed { i, c ->
            append(i + 1).append('\n')
            append(srtTime(c.start)).append(" --> ").append(srtTime(c.end)).append('\n')
            append(c.text).append("\n\n")
        }
    }

    private fun srtTime(ms: Long): String =
        "%02d:%02d:%02d,%03d".format(Locale.ROOT, ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)

    private val NOISE = Regex("^[\\[(](?:music|музыка|applause|аплодисменты|laughter|смех|silence|тишина|noise|шум)[])]$", RegexOption.IGNORE_CASE)

    /**
     * Сплошной текст для чтения: абзац — после паузы в речи от 2,5 с или когда абзац стал длинным;
     * без пометок «[Музыка]» и повторов строк.
     */
    fun toText(cues: List<Cue>): String {
        val paras = ArrayList<StringBuilder>()
        var cur = StringBuilder()
        var prevEnd = -1L
        var prevLine = ""
        for (c in cues) {
            val lines = c.text.lines().map { it.trim().removePrefix("♪").removeSuffix("♪").trim() }
                .filter { it.isNotEmpty() && !NOISE.matches(it) }
            if (lines.isEmpty()) continue
            val gap = prevEnd >= 0 && c.start - prevEnd >= 2500
            val long = cur.length >= 600 && cur.lastOrNull()?.let { it in ".!?…" } == true
            if (cur.isNotEmpty() && (gap || long || cur.length >= 1200)) { paras += cur; cur = StringBuilder() }
            for (l in lines) {
                if (l == prevLine) continue
                if (cur.isNotEmpty()) cur.append(' ')
                cur.append(l)
                prevLine = l
            }
            prevEnd = c.end
        }
        if (cur.isNotEmpty()) paras += cur
        return paras.joinToString("\n\n") { it.toString() } + "\n"
    }
}

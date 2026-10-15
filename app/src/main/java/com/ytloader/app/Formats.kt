package com.ytloader.app

/** Вариант качества для выбора в интерфейсе. */
data class QualityOption(
    val label: String,       // «1080p60»
    val sub: String,         // «MP4 · ~350 МБ»
    val selector: String,    // формат yt-dlp
    val audioOnly: Boolean,
    val height: Int,         // 0 — «лучшее»/звук
)

object Formats {

    /** Варианты для конкретного видео — по реально доступным форматам. */
    fun forVideo(info: MediaInfo): List<QualityOption> {
        val container = Prefs.container.uppercase()
        val byHeight = info.formats.groupBy { it.height }.toSortedMap(compareByDescending { it })
        val list = mutableListOf<QualityOption>()
        for ((h, fmts) in byHeight) {
            val fps = fmts.maxOf { it.fps }
            val videoOnly = fmts.filter { it.acodec == "none" }
            val size = if (videoOnly.isNotEmpty()) {
                val preferred = if (Prefs.preferH264) videoOnly.filter { it.vcodec.startsWith("avc") } else emptyList()
                (preferred.ifEmpty { videoOnly }).maxOf { it.size } + info.audioSize
            } else fmts.maxOf { it.size }
            list += QualityOption(
                label = "${h}p" + (if (fps > 30) "$fps" else "") ,
                sub = listOfNotNull(container, badge(h), sizeText(size)).joinToString(" · "),
                selector = videoSelector(h),
                audioOnly = false,
                height = h,
            )
        }
        if (list.isEmpty()) {
            list += QualityOption("Лучшее", container, "bv*+ba/b", false, 0)
        }
        list += audioOption(sizeText(info.audioSize))
        return list
    }

    /** Варианты для плейлиста/сериала — форматы заранее неизвестны. */
    fun presets(): List<QualityOption> {
        val c = Prefs.container.uppercase()
        val heights = listOf(2160, 1440, 1080, 720, 480, 360)
        return listOf(QualityOption("Лучшее", c, "bv*+ba/b", false, 0)) +
            heights.map { QualityOption("${it}p", listOfNotNull(c, badge(it)).joinToString(" · "), videoSelector(it), false, it) } +
            audioOption(null)
    }

    private fun audioOption(size: String?): QualityOption {
        val af = Prefs.audioFormat
        val sel = when (af) {
            "m4a" -> "ba[ext=m4a]/ba/b"
            "opus" -> "ba[acodec=opus]/ba/b"
            else -> "ba/b"
        }
        return QualityOption("Только звук", listOfNotNull(af.uppercase(), size).joinToString(" · "), sel, true, 0)
    }

    /**
     * Видео высотой h. Сначала пытаемся взять H.264 ровно этой высоты (лучше
     * воспроизводится на телефонах), иначе лучший поток не выше h.
     * Для Twitch (там видео и звук вместе) срабатывает вариант b[height<=h].
     */
    fun videoSelector(h: Int): String {
        val parts = mutableListOf<String>()
        if (Prefs.preferH264) parts += "bv[height=$h][vcodec^=avc]+ba[ext=m4a]"
        parts += "bv[height<=$h]+ba"
        parts += "b[height<=$h]"
        parts += "bv*+ba/b"
        return parts.joinToString("/")
    }

    /**
     * Звук на нужном языке (озвучка): каждому варианту «…+ba» и «ba» добавляем [language^=xx],
     * а исходный селектор остаётся запасным — если такой дорожки нет, скачается как раньше.
     */
    fun withAudioLang(selector: String, lang: String?): String {
        val l = lang?.trim()?.lowercase()?.takeIf { Regex("[a-z]{2,3}").matches(it) } ?: return selector
        val cond = "[language^=$l]"
        val alts = selector.split('/').mapNotNull { alt ->
            when {
                "+ba" in alt -> alt.replace(Regex("\\+ba((?:\\[[^\\]]*\\])*)")) { "+ba${it.groupValues[1]}$cond" }
                alt.startsWith("ba") -> Regex("^ba((?:\\[[^\\]]*\\])*)").replace(alt) { "ba${it.groupValues[1]}$cond" }
                alt.startsWith("b") && !alt.startsWith("bv") -> Regex("^b((?:\\[[^\\]]*\\])*)").replace(alt) { "b${it.groupValues[1]}$cond" }
                else -> null
            }
        }.distinct()
        return (alts + selector).joinToString("/")
    }

    /** «ru» → «Русский», «ja» → «Японский» */
    fun langName(code: String): String {
        val n = java.util.Locale.forLanguageTag(code).getDisplayLanguage(java.util.Locale("ru"))
        return if (n.isBlank() || n.equals(code, true)) code.uppercase() else n.replaceFirstChar { it.uppercase() }
    }

    /** Индекс варианта по умолчанию из настроек. */
    fun defaultIndex(options: List<QualityOption>): Int {
        val pref = Prefs.defaultQuality
        if (pref == "audio") return options.indexOfFirst { it.audioOnly }.coerceAtLeast(0)
        if (pref == "best") return 0
        val h = pref.toIntOrNull() ?: return 0
        val idx = options.indexOfFirst { !it.audioOnly && it.height in 1..h }
        return if (idx >= 0) idx else 0
    }

    private fun badge(h: Int) = when {
        h >= 2160 -> "4K"
        h >= 1440 -> "2K"
        h >= 1080 -> "Full HD"
        h >= 720 -> "HD"
        else -> null
    }

    fun sizeText(bytes: Long): String? {
        if (bytes <= 0) return null
        val mb = bytes / 1_048_576.0
        return if (mb >= 1024) "~%.1f ГБ".format(mb / 1024) else "~%.0f МБ".format(mb.coerceAtLeast(1.0))
    }

    /** Точный размер: «345.2 МБ». */
    fun bytes(b: Long): String = when {
        b <= 0 -> "—"
        b >= 1L shl 30 -> "%.2f ГБ".format(b / 1073741824.0)
        b >= 1L shl 20 -> "%.1f МБ".format(b / 1048576.0)
        else -> "%.0f КБ".format(b / 1024.0)
    }
}

package com.ytloader.app

/** Вариант качества для выбора в интерфейсе. */
data class QualityOption(
    val label: String,       // «1080p60»
    val sub: String,         // «MP4 · ~350 МБ»
    val selector: String,    // формат yt-dlp
    val audioOnly: Boolean,
    val height: Int,         // 0 — «лучшее»/звук
    /** Ожидаемый размер в байтах (0 — неизвестен): по нему проверяется свободное место (D12) */
    val size: Long = 0,
    /** Кодек видео, который скачается: «H.264», «VP9», «AV1» (D13) */
    val codec: String? = null,
)

object Formats {

    /** null — нужен выбор пользователя; максимум допустим только по явному согласию. */
    internal fun fallbackHeight(available: List<Int>, requested: Int, allowBestFallback: Boolean): Int? =
        available.filter { it > 0 && it <= requested }.maxOrNull()
            ?: available.filter { it > 0 }.maxOrNull()?.takeIf { allowBestFallback }

    internal fun requestedHeight(task: DownloadTask): Int = task.preferredHeight.takeIf { it > 0 }
        ?: HEIGHT_SELECTOR.find(task.selector)?.groupValues?.get(1)?.toIntOrNull()
        ?: HEIGHT_LABEL.find(task.quality)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private val HEIGHT_SELECTOR = Regex("height[<]?=(\\d+)")
    private val HEIGHT_LABEL = Regex("(\\d{3,4})p")

    /** Чистая часть выбора: отсутствие разрешённого формата требует паузы и выбора в UI. */
    internal fun selectQuality(
        task: DownloadTask,
        info: MediaInfo,
        requested: Int,
        fallback: Boolean = false,
        container: String = Prefs.container,
        preferH264: Boolean = Prefs.preferH264,
        audioFormat: String = Prefs.audioFormat,
    ): DownloadTask {
        val options = forVideo(info, container = container, preferH264 = preferH264, audioFormat = audioFormat)
            .filter { it.height > 0 }
        val height = fallbackHeight(options.map { it.height }, requested, task.allowBestFallback)
        val chosen = options.firstOrNull { it.height == height }
        return if (chosen == null) task.copy(
            status = Status.PAUSED, message = str(R.string.xb_choose_available_quality), availableHeights = options.map { it.height },
        ) else task.copy(
            title = info.title, quality = chosen.label,
            selector = videoSelector(chosen.height, container = container, preferH264 = preferH264, exact = true),
            preferredHeight = 0, availableHeights = if (fallback) options.map { it.height } else emptyList(),
            infoJson = info.infoJson, expectedSize = chosen.size,
        )
    }

    /** Варианты для конкретного видео — по реально доступным форматам. */
    fun forVideo(
        info: MediaInfo,
        container: String = Prefs.container,
        preferH264: Boolean = Prefs.preferH264,
        av1: Boolean = Device.av1Hardware,
        audioFormat: String = Prefs.audioFormat,
    ): List<QualityOption> {
        val byHeight = info.formats.groupBy { it.height }.toSortedMap(compareByDescending { it })
        val list = mutableListOf<QualityOption>()
        for ((h, fmts) in byHeight) {
            val fps = fmts.maxOf { it.fps }
            val videoOnly = fmts.filter { it.acodec == "none" }
            // формат, который выберет селектор, — его кодек и размер показываем в чипе
            val picked = pickVideo(videoOnly.ifEmpty { fmts }, h, preferH264, av1)
            val size = if (videoOnly.isNotEmpty()) (picked?.size ?: videoOnly.maxOf { it.size }) + info.audioSize
                else fmts.maxOf { it.size }
            val codec = picked?.let { Engine.codecName(it.vcodec) }?.takeIf { it != "—" }
            list += QualityOption(
                label = "${h}p" + (if (fps > 30) "$fps" else ""),
                sub = listOfNotNull(container.uppercase(), codec, badge(h), sizeText(size)).joinToString(" · "),
                selector = videoSelector(h, container, preferH264, av1),
                audioOnly = false,
                height = h,
                size = size,
                codec = codec,
            )
        }
        if (list.isEmpty()) {
            list += QualityOption(str(R.string.ui_main_luchshee), container.uppercase(), "bv*+ba/b", false, 0)
        }
        list += audioOption(sizeText(info.audioSize), audioFormat).copy(size = info.audioSize)
        return list
    }

    /**
     * Какой видеопоток высоты h возьмёт [videoSelector]: H.264 (если предпочитается), иначе как
     * yt-dlp по умолчанию — AV1 > VP9 > H.264, но AV1 только с аппаратным декодером.
     */
    internal fun pickVideo(fmts: List<VideoFormat>, h: Int, preferH264: Boolean, av1: Boolean): VideoFormat? {
        val atH = fmts.filter { it.height == h }
        if (preferH264) atH.filter { it.vcodec.startsWith("avc") }.maxByOrNull { it.size }?.let { return it }
        fun rank(v: String) = when {
            v.startsWith("av01") -> 3
            v.startsWith("vp09") || v.startsWith("vp9") -> 2
            v.startsWith("avc") -> 1
            else -> 0
        }
        val allowed = atH.filter { av1 || !it.vcodec.startsWith("av01") }.ifEmpty { atH }
        return allowed.maxWithOrNull(compareBy<VideoFormat>({ rank(it.vcodec) }, { it.size }))
    }

    /** Варианты для плейлиста/сериала — форматы заранее неизвестны. */
    fun presets(): List<QualityOption> {
        val c = Prefs.container.uppercase()
        val heights = listOf(2160, 1440, 1080, 720, 480, 360)
        return listOf(QualityOption(str(R.string.ui_main_luchshee), c, bestSelector(), false, 0)) +
            heights.map { QualityOption("${it}p", listOfNotNull(c, badge(it)).joinToString(" · "), videoSelector(it), false, it) } +
            audioOption(null)
    }

    /** «Лучшее» без ограничения высоты — с теми же правилами совместимости, что и [videoSelector]. */
    fun bestSelector(
        container: String = Prefs.container,
        av1: Boolean = Device.av1Hardware,
        preferH264: Boolean = Prefs.preferH264,
    ): String {
        val noAv1 = if (av1) "" else "[vcodec!^=av01]"
        val parts = mutableListOf<String>()
        // F-06: «Лучшее» тоже уважает «Предпочитать H.264», а не только конкретные высоты
        if (preferH264) parts += "bv*[vcodec^=avc]+ba[ext=m4a]"
        if (preferH264) parts += "bv*[vcodec^=avc]+ba"
        if (container == "mp4") parts += "bv*$noAv1+ba[ext=m4a]"
        parts += "bv*$noAv1+ba"
        parts += "bv*+ba"
        parts += "b"
        return parts.distinct().joinToString("/")
    }

    private fun audioOption(size: String?, af: String = Prefs.audioFormat): QualityOption {
        val sel = when (af) {
            "m4a" -> "ba[ext=m4a]/ba/b"
            "opus" -> "ba[acodec=opus]/ba/b"
            else -> "ba/b"
        }
        return QualityOption(str(R.string.ui_main_tolko_zvuk), listOfNotNull(af.uppercase(), size).joinToString(" · "), sel, true, 0)
    }

    /**
     * Видео высотой h. Сначала пытаемся взять H.264 ровно этой высоты (лучше
     * воспроизводится на телефонах), иначе лучший поток не выше h.
     * Для Twitch (там видео и звук вместе) срабатывает вариант b[height<=h].
     *
     * D13: в MP4 — звук AAC (m4a): Opus в MP4 не воспроизводят часть плееров, телевизоров и iOS.
     * AV1 без аппаратного декодера тормозит и разряжает батарею — берётся, только если другого нет.
     */
    fun videoSelector(
        h: Int,
        container: String = Prefs.container,
        preferH264: Boolean = Prefs.preferH264,
        av1: Boolean = Device.av1Hardware,
        exact: Boolean = false,
    ): String {
        val noAv1 = if (av1) "" else "[vcodec!^=av01]"
        val height = if (exact) "[height=$h]" else "[height<=$h]"
        val parts = mutableListOf<String>()
        if (preferH264) parts += "bv[height=$h][vcodec^=avc]+ba[ext=m4a]"
        if (container == "mp4") parts += "bv$height$noAv1+ba[ext=m4a]"
        parts += "bv$height$noAv1+ba"
        if (!av1) parts += "bv$height+ba"
        parts += "b$height"
        return parts.distinct().joinToString("/")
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
        return if (mb >= 1024) str(R.string.xa_size_gb).format(mb / 1024)
        else str(R.string.xa_size_mb).format(mb.coerceAtLeast(1.0))
    }

    /** Точный размер: «345.2 МБ». */
    fun bytes(b: Long): String = when {
        b <= 0 -> "—"
        b >= 1L shl 30 -> str(R.string.xa_bytes_gb).format(b / 1073741824.0)
        b >= 1L shl 20 -> str(R.string.xa_bytes_mb).format(b / 1048576.0)
        else -> str(R.string.xa_bytes_kb).format(b / 1024.0)
    }
}

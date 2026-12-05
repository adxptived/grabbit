package com.ytloader.app

/** Ссылки в тексте и понятное название сайта — общее для главного экрана, «Поделиться» и браузера. */
object Links {
    /**
     * Все ссылки из текста (по одной на видео, без повторов). Схема не зависит от регистра,
     * а «)» в конце отрезается только тогда, когда она не уравновешена — ссылки Википедии целы.
     */
    fun urls(text: String): List<String> = LinkParser.hrefs(text)

    /** S-08: ссылки из «Поделиться» — не больше [MAX_SHARE_LINKS] за одно действие. */
    fun shareUrls(text: String): List<String> = urls(text).take(MAX_SHARE_LINKS)

    const val MAX_SHARE_LINKS = 30

    /** Хост ссылки в нижнем регистре, включая поддомен. */
    fun host(url: String): String =
        runCatching { java.net.URI(url).host }.getOrNull().orEmpty().lowercase().trimEnd('.')

    fun matchesDomain(host: String, domain: String): Boolean = host == domain || host.endsWith(".$domain")

    /** «www.youtube.com» → «YouTube», «vkvideo.ru» → «VK», «example.com» → «Example» */
    fun platform(url: String): String {
        val h = host(url)
        // сравнение по границе домена: «netflix.com» не «x.com», «vkusvill.ru» не «VK»
        fun on(vararg domains: String) = domains.any { matchesDomain(h, it) }
        return when {
            on("youtube.com", "youtu.be", "youtube-nocookie.com") -> "YouTube"
            on("twitch.tv") -> "Twitch"
            on("vk.com", "vk.ru", "vkvideo.ru", "vk.me") -> "VK"
            on("rutube.ru") -> "Rutube"
            on("tiktok.com") -> "TikTok"
            on("instagram.com") -> "Instagram"
            on("x.com", "twitter.com") -> "X"
            on("dzen.ru", "zen.yandex.ru") -> str(R.string.xa_platform_dzen)
            on("ok.ru") -> "OK"
            on("reddit.com", "redd.it", "redditmedia.com") -> "Reddit"
            on("vimeo.com") -> "Vimeo"
            on("bilibili.com", "bilibili.tv", "b23.tv") -> "Bilibili"
            on("dailymotion.com", "dai.ly") -> "Dailymotion"
            on("coub.com") -> "Coub"
            on("streamable.com") -> "Streamable"
            on("facebook.com", "fb.watch") -> "Facebook"
            on("soundcloud.com") -> "SoundCloud"
            on("kick.com") -> "Kick"
            else -> h.removePrefix("www.").removePrefix("m.").substringBefore('.').replaceFirstChar { it.uppercase() }
                .ifEmpty { str(R.string.home_video) }
        }
    }
}

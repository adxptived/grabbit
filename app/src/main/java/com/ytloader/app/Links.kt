package com.ytloader.app

/** Ссылки в тексте и понятное название сайта — общее для главного экрана, «Поделиться» и браузера. */
object Links {
    /** Все ссылки из текста (по одной на видео, без повторов). */
    fun urls(text: String): List<String> =
        Regex("https?://\\S+").findAll(text).map { it.value.trimEnd(')', ']', '.', ',', ';', '»', '"', '\'') }.distinct().toList()

    /** «www.youtube.com» → «YouTube», «vkvideo.ru» → «VK», «example.com» → «Example» */
    fun platform(url: String): String {
        val h = runCatching { java.net.URI(url).host }.getOrNull().orEmpty().lowercase().trimEnd('.')
        // сравнение по границе домена: «netflix.com» не «x.com», «vkusvill.ru» не «VK»
        fun on(vararg domains: String) = domains.any { d -> h == d || h.endsWith(".$d") }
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
            else -> h.removePrefix("www.").removePrefix("m.").substringBefore('.').replaceFirstChar { it.uppercase() }
                .ifEmpty { str(R.string.home_video) }
        }
    }
}

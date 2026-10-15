package com.ytloader.app

/** Ссылки в тексте и понятное название сайта — общее для главного экрана, «Поделиться» и браузера. */
object Links {
    /** Все ссылки из текста (по одной на видео, без повторов). */
    fun urls(text: String): List<String> =
        Regex("https?://\\S+").findAll(text).map { it.value.trimEnd(')', ']', '.', ',', ';', '»', '"', '\'') }.distinct().toList()

    /** «www.youtube.com» → «YouTube», «vkvideo.ru» → «VK», «example.com» → «Example» */
    fun platform(url: String): String {
        val h = runCatching { java.net.URI(url).host }.getOrNull().orEmpty().lowercase()
        return when {
            "youtu" in h -> "YouTube"
            "twitch" in h -> "Twitch"
            "vk" in h -> "VK"
            "rutube" in h -> "Rutube"
            "tiktok" in h -> "TikTok"
            "instagram" in h -> "Instagram"
            h.endsWith("x.com") || "twitter" in h -> "X"
            "dzen" in h -> "Дзен"
            "ok.ru" in h -> "OK"
            else -> h.removePrefix("www.").removePrefix("m.").substringBefore('.').replaceFirstChar { it.uppercase() }
                .ifEmpty { "Видео" }
        }
    }
}

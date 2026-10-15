package com.ytloader.app

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Собирает видеопотоки, которые запрашивает страница во встроенном браузере:
 * плейлисты HLS (.m3u8), DASH (.mpd) и прямые файлы (.mp4, .webm…).
 * Куски потоков (.ts, .m4s) и повторы одного файла с разными диапазонами отсеиваются.
 */
class MediaSniffer {

    data class Item(val url: String, val kind: String, val label: String)

    private val found = CopyOnWriteArrayList<Item>()
    private val keys = HashSet<String>()

    /** true — найден новый поток. */
    @Synchronized
    fun offer(url: String, accept: String? = null): Boolean {
        val kind = kindOf(url) ?: return false
        if (found.size >= LIMIT) return false
        if (!keys.add(dedupKey(url))) return false
        found += Item(url, kind, label(url, kind))
        return true
    }

    fun items(): List<Item> = found.toList()

    @Synchronized
    fun clear() {
        found.clear()
        keys.clear()
    }

    companion object {
        private const val LIMIT = 50
        private val EXT = Regex("\\.(m3u8|mpd|mp4|webm|mkv|mov|m4v|flv|mp3|m4a|aac|ogg|opus)(?:$|[?#;/])", RegexOption.IGNORE_CASE)
        /** Явные куски потока и заставки — не видео целиком */
        private val SEGMENT = Regex("(?:\\.ts|\\.m4s|/seg[-_]?\\d|/chunk[-_]?\\d|/frag[-_]?\\d|init\\.mp4|/range/\\d)", RegexOption.IGNORE_CASE)

        /** Вид потока по ссылке или null, если это не видео/звук. */
        fun kindOf(url: String): String? {
            if (!url.startsWith("http")) return null
            val path = url.substringBefore('?').substringBefore('#')
            if (SEGMENT.containsMatchIn(path)) return null
            val ext = EXT.find(path)?.groupValues?.get(1)?.lowercase()
                // часть CDN прячет расширение в параметрах: …?file=video.mp4 / mime=video%2Fmp4
                ?: EXT.find(url.substringAfter('?', ""))?.groupValues?.get(1)?.lowercase()
                ?: return null
            return when (ext) {
                "m3u8" -> "HLS"
                "mpd" -> "DASH"
                "mp3", "m4a", "aac", "ogg", "opus" -> "Звук " + ext.uppercase()
                else -> ext.uppercase()
            }
        }

        /** Один и тот же файл с разными range/токенами считаем одним. */
        fun dedupKey(url: String): String {
            val base = url.substringBefore('#')
            val path = base.substringBefore('?')
            return if (path.endsWith(".m3u8", true) || path.endsWith(".mpd", true)) base else path
        }

        private fun label(url: String, kind: String): String {
            val u = runCatching { java.net.URI(url) }.getOrNull()
            val name = u?.path.orEmpty().trimEnd('/').substringAfterLast('/').take(40)
            return "$kind · ${u?.host.orEmpty().removePrefix("www.")}" + if (name.isNotEmpty()) " · $name" else ""
        }
    }
}

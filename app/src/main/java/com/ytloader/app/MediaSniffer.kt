package com.ytloader.app

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Собирает видеопотоки, которые запрашивает страница во встроенном браузере:
 * плейлисты HLS (.m3u8), DASH (.mpd) и прямые файлы (.mp4, .webm…).
 * Куски потоков (.ts, .m4s) и повторы одного файла с разными диапазонами отсеиваются.
 */
class MediaSniffer {

    /** embed — встроенный плеер известного сайта: его лучше открыть через yt-dlp (с выбором качества) */
    data class Item(val url: String, val kind: String, val label: String, val embed: Boolean = false)

    private val found = CopyOnWriteArrayList<Item>()
    private val keys = HashSet<String>()

    /** true — найден новый поток. [accept] — заголовок Accept запроса: по нему видно медиа без расширения. */
    @Synchronized
    fun offer(url: String, accept: String? = null): Boolean {
        val kind = kindOf(url, accept) ?: return false
        if (found.size >= LIMIT) return false
        if (!keys.add(dedupKey(url))) return false
        found += Item(url, kind, label(url, kind))
        return true
    }

    /**
     * Находка со страницы (скрипт ищет <video>, <audio>, og:video и <iframe>):
     * hint — «video», «audio», «meta» или «iframe».
     */
    @Synchronized
    fun offerFromPage(url: String, hint: String): Boolean {
        if (!url.startsWith("http") || found.size >= LIMIT) return false
        val embed = hint == "iframe"
        val kind = if (embed) embedKind(url) ?: return false
        else kindOf(url) ?: if (hint == "audio") str(R.string.adapter_zvuk_2) else str(R.string.home_video)
        if (!keys.add(if (embed) url.substringBefore('#') else dedupKey(url))) return false
        found += Item(url, kind, label(url, kind), embed)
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

        /** Встроенные плееры, которые yt-dlp умеет разбирать. */
        private val EMBEDS = listOf(
            "youtube.com/embed/" to "YouTube", "youtube-nocookie.com/embed/" to "YouTube",
            "player.vimeo.com/video/" to "Vimeo", "vk.com/video_ext.php" to "VK",
            "vkvideo.ru/video_ext.php" to "VK", "vk.ru/video_ext.php" to "VK",
            "rutube.ru/play/embed/" to "Rutube", "dzen.ru/embed/" to "Dzen", "ok.ru/videoembed/" to "OK",
            "dailymotion.com/embed/" to "Dailymotion", "geo.dailymotion.com/player/" to "Dailymotion",
            "geo.dailymotion.com/player.html" to "Dailymotion",
            "player.twitch.tv" to "Twitch", "clips.twitch.tv/embed" to "Twitch", "coub.com/embed/" to "Coub",
            "streamable.com/e/" to "Streamable", "facebook.com/plugins/video.php" to "Facebook",
            "player.bilibili.com/player.html" to "Bilibili", "tiktok.com/embed/" to "TikTok",
            "tiktok.com/player/" to "TikTok", "instagram.com/p/" to "Instagram",
            "w.soundcloud.com/player" to "SoundCloud", "player.soundcloud.com/player" to "SoundCloud",
            "p.soundcloud.com/player" to "SoundCloud",
        )

        fun embedKind(url: String): String? {
            val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return null
            if (uri.scheme?.lowercase() !in setOf("http", "https")) return null
            val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
            val path = uri.rawPath.orEmpty().ifEmpty { "/" }
            val platform = EMBEDS.firstOrNull { (pattern, _) ->
                val domain = pattern.substringBefore('/')
                val route = pattern.removePrefix(domain).ifEmpty { "/" }
                Links.matchesDomain(host, domain) && when {
                    route == "/" -> path == route
                    route.endsWith('/') -> path.startsWith(route)
                    else -> path == route || path == "$route/"
                }
            }?.second ?: return null
            return str(R.string.xa_player_prefix, if (platform == "Dzen") str(R.string.xa_platform_dzen) else platform)
        }

        /** Скрипт для страницы: видео- и аудиоэлементы, og:video и iframe-плееры → JSON [[url, hint]…] */
        const val SCAN_JS = "(function(){var o=[];function a(u,k){if(u&&/^https?:/.test(u))o.push([u,k]);}" +
            "document.querySelectorAll('video,audio,video source,audio source').forEach(function(e){" +
            "var t=(e.closest&&e.closest('audio'))?'audio':'video';a(e.currentSrc||e.src,t);});" +
            "['og:video','og:video:url','og:video:secure_url','twitter:player:stream'].forEach(function(p){" +
            "document.querySelectorAll('meta[property=\"'+p+'\"],meta[name=\"'+p+'\"]').forEach(function(m){a(m.content,'meta');});});" +
            "document.querySelectorAll('iframe').forEach(function(f){a(f.src||f.getAttribute('data-src'),'iframe');});" +
            "return JSON.stringify(o);})()"

        /** Ответ evaluateJavascript (JSON-строка с JSON внутри) → пары (url, hint). */
        fun parseScan(result: String?): List<Pair<String, String>> = runCatching {
            val inner = org.json.JSONTokener(result ?: return emptyList()).nextValue() as? String ?: return emptyList()
            val arr = org.json.JSONArray(inner)
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONArray(i)?.let { it.optString(0) to it.optString(1) }
            }
        }.getOrDefault(emptyList())

        /** Вид потока по ссылке (и заголовку Accept) или null, если это не видео/звук. */
        fun kindOf(url: String, accept: String? = null): String? {
            if (!url.startsWith("http")) return null
            val path = url.substringBefore('?').substringBefore('#')
            if (SEGMENT.containsMatchIn(path)) return null
            val ext = EXT.find(path)?.groupValues?.get(1)?.lowercase()
                // часть CDN прячет расширение в параметрах: …?file=video.mp4 / mime=video%2Fmp4
                ?: EXT.find(url.substringAfter('?', ""))?.groupValues?.get(1)?.lowercase()
            if (ext == null) {
                // N-25: расширения нет, но браузер запросил видео/звук — это медиа
                val a = accept.orEmpty().lowercase()
                return when {
                    "video/" in a || "application/vnd.apple.mpegurl" in a || "application/dash+xml" in a -> str(R.string.home_video)
                    "audio/" in a -> str(R.string.adapter_zvuk_2)
                    else -> null
                }
            }
            return when (ext) {
                "m3u8" -> "HLS"
                "mpd" -> "DASH"
                "mp3", "m4a", "aac", "ogg", "opus" -> str(R.string.xa_kind_audio_ext, ext.uppercase())
                else -> ext.uppercase()
            }
        }

        /**
         * Один и тот же файл с разными служебными параметрами считаем одним (N-25), но
         * значимые параметры (`?id=1` / `?id=2`) различают файлы — иначе два разных ролика
         * сливались бы в одну находку.
         */
        fun dedupKey(url: String): String {
            val base = url.substringBefore('#')
            val path = base.substringBefore('?')
            if (path.endsWith(".m3u8", true) || path.endsWith(".mpd", true)) return base
            val query = base.substringAfter('?', "").split('&')
                .filter { it.isNotEmpty() && it.substringBefore('=').lowercase() !in NOISE_PARAMS }
                .sorted()
            return path + if (query.isEmpty()) "" else "?" + query.joinToString("&")
        }

        /** Параметры диапазона/кэша: их смена не делает файл другим. */
        private val NOISE_PARAMS = setOf("range", "bytestart", "byteend", "rn", "rbuf", "sq", "_")

        private fun label(url: String, kind: String): String {
            val u = runCatching { java.net.URI(url) }.getOrNull()
            val name = u?.path.orEmpty().trimEnd('/').substringAfterLast('/').take(40)
            return "$kind · ${u?.host.orEmpty().removePrefix("www.")}" + if (name.isNotEmpty()) " · $name" else ""
        }
    }
}

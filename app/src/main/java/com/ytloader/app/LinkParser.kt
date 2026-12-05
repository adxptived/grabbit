package com.ytloader.app

import java.net.URI
import java.util.Locale

/**
 * Структурный разбор ссылки (N-01, N-02): хост сравнивается по границе домена, а не поиском
 * подстроки, поэтому `notyoutube.com/watch?v=…` или `example.test/?next=https://youtube.com/…`
 * не выдают себя за ролик YouTube. ID видео — ровно 11 символов, без «обрезки» длинного.
 */
data class ParsedLink(
    val url: String,
    val scheme: String,
    val host: String,
    /** Площадка для быстрого распознавания: «youtube», «vimeo»…; null — обычный сайт. */
    val site: String? = null,
    val mediaId: String? = null,
    val playlistId: String? = null,
    /** Номер ролика в плейлисте, с 1 */
    val playlistIndex: Int? = null,
    /** С какого времени начинать (секунды) — из `t=`, `start=` или `#t=` */
    val startAt: Long? = null,
) {
    /** Ссылка на плейлист без конкретного ролика. */
    val isPlaylist: Boolean get() = playlistId != null && mediaId == null
}

object LinkParser {
    private const val YT_ID = "[A-Za-z0-9_-]{11}"
    private val YT_ID_ONLY = Regex("^$YT_ID$")
    private val PLAYLIST_ID = Regex("^[A-Za-z0-9_-]{2,64}$")

    /** Хосты YouTube, у которых путь и параметры одинаковы на всех зеркалах. */
    private val YT_HOSTS = listOf("youtube.com", "youtube-nocookie.com", "youtu.be")

    /** «Смотреть видео» на youtube.com: путь → откуда брать ID. */
    private val YT_PATH = Regex("^/(?:watch|shorts|live|embed|v|e|watch_popup)/?")

    @Suppress("ReturnCount")
    fun parse(raw: String): ParsedLink? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return null
        if (host.isEmpty()) return null

        if (isYoutube(host)) return youtube(trimmed, host, uri)
        return ParsedLink(trimmed, scheme, host, site = siteOf(host), startAt = startAt(uri))
    }

    fun youtubeId(url: String): String? = parse(url)?.takeIf { it.site == "youtube" }?.mediaId

    /** Все ссылки из текста: схема не зависит от регистра, легальная «)» в конце не отрезается. */
    fun hrefs(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        return URL_IN_TEXT.findAll(text)
            .map { trimTail(it.value) }
            .filter { it.length > "https://".length + 1 }
            .distinct()
            .toList()
    }

    private fun isYoutube(host: String) = YT_HOSTS.any { Links.matchesDomain(host, it) }

    private fun youtube(url: String, host: String, uri: URI): ParsedLink {
        val query = query(uri)
        val path = uri.rawPath.orEmpty()
        val id: String?
        val playlist: String?
        if (Links.matchesDomain(host, "youtu.be")) {
            id = path.trim('/').substringBefore('/').takeIf { YT_ID_ONLY.matches(it) }
            playlist = query["list"]?.takeIf { PLAYLIST_ID.matches(it) }
        } else {
            id = when {
                path.startsWith("/watch") -> query["v"]
                YT_PATH.containsMatchIn(path) -> path.trim('/').substringAfter('/').substringBefore('/')
                else -> null
            }?.takeIf { YT_ID_ONLY.matches(it) }
            playlist = query["list"]?.takeIf { PLAYLIST_ID.matches(it) }
        }
        return ParsedLink(
            url = url,
            scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty(),
            host = host,
            site = "youtube",
            mediaId = id,
            playlistId = playlist,
            playlistIndex = query["index"]?.toIntOrNull()?.takeIf { it > 0 },
            startAt = startAt(uri),
        )
    }

    /** Площадка по хосту — только те, где это влияет на разбор ссылки. */
    private fun siteOf(host: String): String? = when {
        Links.matchesDomain(host, "vimeo.com") -> "vimeo"
        else -> null
    }

    private fun query(uri: URI): Map<String, String> =
        uri.rawQuery.orEmpty().split('&').mapNotNull { part ->
            if (part.isEmpty()) return@mapNotNull null
            val key = part.substringBefore('=').lowercase(Locale.ROOT)
            val value = part.substringAfter('=', "")
            if (key.isEmpty()) null else key to percentDecode(value)
        }.toMap()

    private fun percentDecode(v: String): String =
        if ('%' !in v && '+' !in v) v else runCatching {
            java.net.URLDecoder.decode(v.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(v)

    /** `t=90`, `t=1m30s`, `start=90`, `#t=90` — в секунды. */
    private fun startAt(uri: URI): Long? {
        val raw = query(uri)["t"] ?: query(uri)["start"] ?: fragmentTime(uri.rawFragment)
        return raw?.let(::seconds)
    }

    private fun fragmentTime(fragment: String?): String? =
        fragment?.split('&')?.firstOrNull { it.startsWith("t=") }?.substringAfter('=')

    internal fun seconds(value: String?): Long? {
        val v = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        v.toLongOrNull()?.let { return it.takeIf { s -> s >= 0 } }
        // 1h2m3s / 1m30s / 90s
        var total = 0L
        var matched = false
        for (m in DURATION_PART.findAll(v.lowercase(Locale.ROOT))) {
            matched = true
            val n = m.groupValues[1].toLongOrNull() ?: return null
            total += n * when (m.groupValues[2]) {
                "h" -> 3600
                "m" -> 60
                else -> 1
            }
        }
        return total.takeIf { matched }
    }

    private val DURATION_PART = Regex("(\\d+)([hms])")

    private val URL_IN_TEXT = Regex("https?://[^\\s<>\"'«»]+", RegexOption.IGNORE_CASE)

    /** Хвостовая пунктуация — не часть ссылки; «)» сохраняем, если она уравновешена. */
    private fun trimTail(value: String): String {
        var s = value.trimEnd('.', ',', ';', ':', '!', '?', '»', '"', '\'', '…', '、', '。')
        while (s.endsWith(')') && s.count { it == ')' } > s.count { it == '(' }) s = s.dropLast(1)
        while (s.endsWith(']') && s.count { it == ']' } > s.count { it == '[' }) s = s.dropLast(1)
        return s
    }
}

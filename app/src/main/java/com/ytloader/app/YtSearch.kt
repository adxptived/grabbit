package com.ytloader.app

import org.json.JSONArray
import org.json.JSONObject

/**
 * Быстрый поиск по YouTube напрямую через внутренний API сайта (InnerTube):
 * один HTTP-запрос без запуска Python — обычно в 5–10 раз быстрее, чем `ytsearch` в yt-dlp.
 * Если ответ не удалось разобрать, вызывающий код переходит на yt-dlp.
 */
object YtSearch {
    private const val TAG = "Search"
    private const val ENDPOINT = "https://www.youtube.com/youtubei/v1/search?prettyPrint=false"
    private const val CLIENT_VERSION = "2.20251001.00.00"
    /** Фильтр «только видео» */
    private const val PARAMS_VIDEOS = "EgIQAQ=="
    /** Фильтр «только плейлисты» — сериалы, сезоны, подборки серий */
    const val PARAMS_PLAYLISTS = "EgIQAw=="

    fun search(query: String, limit: Int = 30, playlists: Boolean = false): List<Entry> {
        val lang = java.util.Locale.getDefault().language.ifEmpty { "en" }
        val country = java.util.Locale.getDefault().country.ifEmpty { "US" }
        val body = JSONObject()
            .put("context", JSONObject().put("client", JSONObject()
                .put("clientName", "WEB")
                .put("clientVersion", CLIENT_VERSION)
                .put("hl", lang)
                .put("gl", country)))
            .put("query", query)
            .put("params", if (playlists) PARAMS_PLAYLISTS else PARAMS_VIDEOS)
            .toString()

        val c = Http.open(
            ENDPOINT,
            Http.Request(
                headers = mapOf(
                    "Content-Type" to "application/json",
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0 Safari/537.36",
                    "X-YouTube-Client-Name" to "1",
                    "X-YouTube-Client-Version" to CLIENT_VERSION,
                    "Origin" to "https://www.youtube.com",
                ),
                connectTimeoutMs = 6_000,
                readTimeoutMs = 8_000,
            ),
        )
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.outputStream.use { it.write(body.toByteArray()) }
            if (c.responseCode != 200) error("YouTube ответил ${c.responseCode}")
            val text = IoUtil.readText(c, 8 shl 20)
            return if (playlists) parsePlaylists(JSONObject(text), limit) else parse(JSONObject(text), limit)
        } finally {
            c.disconnect()
        }
    }

    /** Ищет все videoRenderer в ответе — так разбор не зависит от вложенности разметки. */
    fun parse(root: JSONObject, limit: Int = 30): List<Entry> {
        val out = mutableListOf<Entry>()
        val seen = HashSet<String>()
        fun visit(node: Any?) {
            if (out.size >= limit) return
            when (node) {
                is JSONObject -> {
                    node.optJSONObject("videoRenderer")?.let { v -> toEntry(v)?.let { e -> if (seen.add(e.url)) out += e } }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k != "videoRenderer") visit(node.opt(k))
                    }
                }
                is JSONArray -> for (i in 0 until node.length()) visit(node.opt(i))
            }
        }
        visit(root)
        return out
    }

    /**
     * Плейлисты из ответа поиска. YouTube отдаёт их в двух видах: старый playlistRenderer
     * и новый lockupViewModel — разбираем оба. Миксы («RD…») пропускаем: это не сериалы.
     */
    fun parsePlaylists(root: JSONObject, limit: Int = 30): List<Entry> {
        val out = mutableListOf<Entry>()
        val seen = HashSet<String>()
        fun add(e: Entry?) { if (e != null && out.size < limit && seen.add(e.url)) out += e }
        fun visit(node: Any?) {
            if (out.size >= limit) return
            when (node) {
                is JSONObject -> {
                    node.optJSONObject("playlistRenderer")?.let { add(fromPlaylistRenderer(it)) }
                    node.optJSONObject("lockupViewModel")?.let { add(fromLockup(it)) }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k != "playlistRenderer" && k != "lockupViewModel") visit(node.opt(k))
                    }
                }
                is JSONArray -> for (i in 0 until node.length()) visit(node.opt(i))
            }
        }
        visit(root)
        return out
    }

    private fun playlistEntry(id: String, title: String, uploader: String?, thumb: String?, count: Int) = Entry(
        url = "https://www.youtube.com/playlist?list=$id",
        title = title,
        thumbnail = thumb?.let { if (it.startsWith("//")) "https:$it" else it },
        duration = 0,
        uploader = uploader,
        nested = true,
        count = count,
    )

    private fun fromPlaylistRenderer(p: JSONObject): Entry? {
        val id = p.optString("playlistId").takeIf { it.isNotEmpty() && !it.startsWith("RD") } ?: return null
        val title = text(p.optJSONObject("title")) ?: return null
        val thumb = findString(p.optJSONArray("thumbnails") ?: p.optJSONObject("thumbnailRenderer"), "url")
        val uploader = text(p.optJSONObject("shortBylineText")) ?: text(p.optJSONObject("longBylineText"))
        val count = p.optString("videoCount").filter { it.isDigit() }.toIntOrNull()
            ?: parseCount(text(p.optJSONObject("videoCountText")))
        return playlistEntry(id, title, uploader, thumb, count)
    }

    private fun fromLockup(l: JSONObject): Entry? {
        val type = l.optString("contentType")
        if (type.isNotEmpty() && type != "LOCKUP_CONTENT_TYPE_PLAYLIST" && type != "LOCKUP_CONTENT_TYPE_PODCAST") return null
        val id = l.optString("contentId").takeIf { it.isNotEmpty() && !it.startsWith("RD") } ?: return null
        val meta = l.optJSONObject("metadata")?.optJSONObject("lockupMetadataViewModel") ?: return null
        val title = meta.optJSONObject("title")?.optString("content")?.takeIf { it.isNotBlank() } ?: return null
        val uploader = findString(meta.optJSONObject("metadata"), "content")
        val thumb = findString(l.optJSONObject("contentImage"), "url")
        // «12 видео» / «12 videos» — в значке на обложке
        val badge = findAll(l.optJSONObject("contentImage"), "text").firstOrNull { it.any(Char::isDigit) }
        return playlistEntry(id, title, uploader, thumb, parseCount(badge))
    }

    /** Первая строка с таким ключом в глубину. */
    private fun findString(node: Any?, key: String): String? = findAll(node, key).firstOrNull()

    private fun findAll(node: Any?, key: String, out: MutableList<String> = mutableListOf()): List<String> {
        when (node) {
            is JSONObject -> {
                (node.opt(key) as? String)?.takeIf { it.isNotBlank() }?.let { out += it }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val v = node.opt(keys.next())
                    if (v is JSONObject || v is JSONArray) findAll(v, key, out)
                }
            }
            is JSONArray -> for (i in 0 until node.length()) findAll(node.opt(i), key, out)
        }
        return out
    }

    /** «12 видео» → 12, «1,234 videos» → 1234 */
    fun parseCount(s: String?): Int = s?.filter { it.isDigit() }?.take(9)?.toIntOrNull() ?: 0

    private fun toEntry(v: JSONObject): Entry? {
        val id = v.optString("videoId").takeIf { it.length == 11 } ?: return null
        val title = text(v.optJSONObject("title")) ?: return null
        val uploader = text(v.optJSONObject("ownerText")) ?: text(v.optJSONObject("longBylineText"))
        val thumbs = v.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        var thumb = thumbs?.optJSONObject(thumbs.length() - 1)?.optString("url")?.takeIf { it.isNotEmpty() }
        if (thumb?.startsWith("//") == true) thumb = "https:$thumb"
        return Entry(
            url = "https://www.youtube.com/watch?v=$id",
            title = title,
            thumbnail = thumb ?: "https://i.ytimg.com/vi/$id/mqdefault.jpg",
            duration = parseDuration(text(v.optJSONObject("lengthText"))),
            uploader = uploader,
            views = parseViews(text(v.optJSONObject("viewCountText"))),
        )
    }

    private fun text(o: JSONObject?): String? {
        if (o == null) return null
        o.optString("simpleText").takeIf { it.isNotEmpty() }?.let { return it }
        val runs = o.optJSONArray("runs") ?: return null
        return (0 until runs.length()).joinToString("") { runs.optJSONObject(it)?.optString("text").orEmpty() }
            .takeIf { it.isNotBlank() }
    }

    /** «1:02:03» → 3723 */
    fun parseDuration(s: String?): Long {
        if (s.isNullOrBlank()) return 0
        val parts = s.trim().split(':').map { it.trim().toLongOrNull() ?: return 0 }
        return parts.fold(0L) { acc, p -> acc * 60 + p }
    }

    /**
     * «1 234 567 просмотров» / «1,234,567 views» / «1.2M views» / «12 тыс. просмотров» → число (N-14).
     * Раньше все нецифровые символы выбрасывались, и «1.2M» превращалось в 12.
     */
    @Suppress("ReturnCount")
    fun parseViews(s: String?): Long {
        val text = s?.lowercase()?.trim()?.takeIf { it.isNotEmpty() } ?: return 0
        val m = VIEWS.find(text) ?: return text.filter { it.isDigit() }.take(15).toLongOrNull() ?: 0
        val number = m.groupValues[1].trim().trimEnd(',', '.', '\'', ' ')
        // «1,2» и «1.2» — дробная часть; «1,234,567» — разделители тысяч
        val parts = number.split(',', '.')
        val value = if (parts.size == 2 && parts[1].length <= 2) {
            (parts[0].filter { it.isDigit() }.toDoubleOrNull() ?: return 0) +
                (parts[1].toDoubleOrNull() ?: 0.0) / Math.pow(10.0, parts[1].length.toDouble())
        } else number.filter { it.isDigit() }.toDoubleOrNull() ?: return 0
        val mult = when (m.groupValues[2]) {
            "k", "тыс" -> 1_000.0
            "m", "млн" -> 1_000_000.0
            "b", "млрд" -> 1_000_000_000.0
            else -> 1.0
        }
        return (value * mult).toLong().coerceAtLeast(0)
    }

    /** Число и его множитель: «1.2M», «12 тыс», «3,4 млн». */
    private val VIEWS = Regex("([\\d][\\d\\s,.']*)\\s*(тыс|млн|млрд|k|m|b)")
}

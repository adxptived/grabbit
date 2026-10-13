package com.ytloader.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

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

    fun search(query: String, limit: Int = 30): List<Entry> {
        val body = JSONObject()
            .put("context", JSONObject().put("client", JSONObject()
                .put("clientName", "WEB")
                .put("clientVersion", CLIENT_VERSION)
                .put("hl", "ru")
                .put("gl", "RU")))
            .put("query", query)
            .put("params", PARAMS_VIDEOS)
            .toString()

        val c = URL(ENDPOINT).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 6000; c.readTimeout = 8000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0 Safari/537.36")
            c.setRequestProperty("X-YouTube-Client-Name", "1")
            c.setRequestProperty("X-YouTube-Client-Version", CLIENT_VERSION)
            c.setRequestProperty("Origin", "https://www.youtube.com")
            c.outputStream.use { it.write(body.toByteArray()) }
            if (c.responseCode != 200) error("YouTube ответил ${c.responseCode}")
            val text = c.inputStream.bufferedReader().use { it.readText() }
            return parse(JSONObject(text), limit)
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

    /** «1 234 567 просмотров» / «1,234,567 views» → 1234567 */
    fun parseViews(s: String?): Long = s?.filter { it.isDigit() }?.take(15)?.toLongOrNull() ?: 0
}

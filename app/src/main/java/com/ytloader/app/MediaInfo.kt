package com.ytloader.app

import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject

data class VideoFormat(
    val height: Int,
    val fps: Int,
    val vcodec: String,
    val acodec: String,
    val ext: String,
    val size: Long,
)

data class Entry(
    val url: String,
    val title: String,
    val thumbnail: String?,
    val duration: Long,
    var checked: Boolean = true,
    val uploader: String? = null,
    val views: Long = 0,
)

data class MediaInfo(
    val url: String,
    val title: String,
    val uploader: String?,
    val thumbnail: String?,
    val duration: Long,
    val views: Long,
    val uploadDate: String?,
    val platform: String,
    val isLive: Boolean,
    val isPlaylist: Boolean,
    val entries: List<Entry>,
    val formats: List<VideoFormat>,
    val audioSize: Long,
    /** Файл с полным JSON от yt-dlp (для быстрого старта загрузки) */
    val infoJson: String? = null,
)

object InfoFetcher {
    private const val TAG = "Info"

    private const val CACHE_TTL = 15 * 60 * 1000L
    private val cache = object : LinkedHashMap<String, Pair<Long, MediaInfo>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, MediaInfo>>?) = size > 20
    }

    /** Информация из кэша (повторное открытие той же ссылки — мгновенно). */
    @Synchronized
    fun cached(url: String): MediaInfo? {
        val (t, info) = cache[url] ?: return null
        return if (System.currentTimeMillis() - t < CACHE_TTL) info else null
    }

    fun fetch(url: String, useCache: Boolean = true): MediaInfo {
        if (useCache) cached(url)?.let { AppLog.i(TAG, "Из кэша: $url"); return it }
        AppLog.i(TAG, "Запрос информации: $url")
        val req = YoutubeDLRequest(url).apply {
            addOption("-J")
            addOption("--flat-playlist")
            // огромные каналы/плейлисты: первые записи приходят сразу, а не после обхода тысяч страниц
            addOption("--playlist-items", "1:$PLAYLIST_LIMIT")
            addOption("--lazy-playlist")
            if (Prefs.noPlaylist) addOption("--no-playlist")
            addOption("--socket-timeout", "15")
            // меньше лишних запросов к YouTube — быстрее ответ
            addOption("--extractor-args", Engine.ytExtractorArgs(Prefs.ytClient))
            Engine.applyCommon(this)
        }
        val t = System.currentTimeMillis()
        val resp = Engine.execute(req)
        if (resp.err.isNotBlank()) AppLog.d(TAG, "stderr: ${resp.err.take(4000)}")
        val json = JSONObject(resp.out)
        val info = parse(json, url).let { i ->
            // сохраняем полный ответ: загрузка возьмёт его и не будет второй раз разбирать страницу
            if (i.isPlaylist) i else i.copy(infoJson = saveInfoJson(url, resp.out))
        }
        synchronized(this) { cache[url] = System.currentTimeMillis() to info }
        AppLog.i(
            TAG,
            "Получено за ${System.currentTimeMillis() - t} мс: «${info.title}» [${info.platform}] " +
                if (info.isPlaylist) "плейлист, ${info.entries.size} шт." else "${info.formats.size} видеоформатов"
        )
        return info
    }

    private var infoDir: java.io.File? = null

    fun init(ctx: android.content.Context) {
        val dir = java.io.File(ctx.cacheDir, "info")
        infoDir = dir
        // старые файлы (ссылки на видео живут несколько часов) удаляем в фоне — запуск не ждёт
        Thread({
            dir.mkdirs()
            dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > INFO_TTL }?.forEach { it.delete() }
        }, "info-cleanup").apply { priority = Thread.MIN_PRIORITY }.start()
    }

    const val INFO_TTL = 3 * 60 * 60 * 1000L

    private fun saveInfoJson(url: String, json: String): String? {
        val dir = infoDir ?: return null
        return try {
            val f = java.io.File(dir, "${url.hashCode().toUInt()}-${System.currentTimeMillis()}.json")
            f.writeText(json)
            f.absolutePath
        } catch (e: Exception) {
            null
        }
    }

    private const val PLAYLIST_LIMIT = 500

    /** Для «Очистить кэш»: забыть сохранённые ответы о видео и результаты поиска. */
    fun clearCaches() {
        synchronized(this) { cache.clear() }
        synchronized(searchCache) { searchCache.clear() }
        infoDir?.listFiles()?.forEach { it.delete() }
    }
    private const val SEARCH_TTL = 10 * 60 * 1000L
    private val searchCache = object : LinkedHashMap<String, Pair<Long, List<Entry>>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, List<Entry>>>?) = size > 10
    }

    /**
     * Поиск по YouTube. Сначала — прямой запрос к YouTube (быстро, без Python),
     * при неудаче — yt-dlp `ytsearchN:запрос`. Результаты кэшируются на 10 минут.
     */
    suspend fun search(query: String, count: Int = 20): List<Entry> {
        val key = query.trim().lowercase()
        synchronized(searchCache) {
            searchCache[key]?.let { (t, list) -> if (System.currentTimeMillis() - t < SEARCH_TTL) return list.map { it.copy() } }
        }
        AppLog.i(TAG, "Поиск: «$query»")
        val t = System.currentTimeMillis()
        val fast = runCatching { YtSearch.search(query, count) }
            .onFailure { AppLog.w(TAG, "Быстрый поиск не сработал (${it.message}), ищу через yt-dlp") }
            .getOrNull()
        val list = if (!fast.isNullOrEmpty()) {
            AppLog.i(TAG, "Найдено ${fast.size} за ${System.currentTimeMillis() - t} мс (напрямую)")
            fast
        } else {
            Engine.awaitReady()
            val req = YoutubeDLRequest("ytsearch$count:$query").apply {
                addOption("-J")
                addOption("--flat-playlist")
                addOption("--socket-timeout", "15")
                Engine.applyCommon(this)
            }
            val resp = Engine.execute(req)
            parse(JSONObject(resp.out), "").entries.also {
                AppLog.i(TAG, "Найдено ${it.size} за ${System.currentTimeMillis() - t} мс (yt-dlp)")
            }
        }
        if (list.isNotEmpty()) synchronized(searchCache) { searchCache[key] = System.currentTimeMillis() to list }
        return list.map { it.copy() }
    }

    /** ID видео YouTube из ссылки (watch, youtu.be, shorts, live). */
    fun youtubeId(url: String): String? =
        Regex("(?:youtube\\.com/(?:watch\\?(?:.*&)?v=|shorts/|live/|embed/)|youtu\\.be/)([\\w-]{11})").find(url)?.groupValues?.get(1)

    /** Мгновенные название и автор через oEmbed (без запуска yt-dlp). */
    fun quickPreview(url: String): Pair<String, String?>? {
        val api = "https://www.youtube.com/oembed?format=json&url=" + java.net.URLEncoder.encode(url, "UTF-8")
        val c = runCatching { java.net.URL(api).openConnection() as java.net.HttpURLConnection }.getOrNull() ?: return null
        return try {
            c.connectTimeout = 4000; c.readTimeout = 4000
            c.setRequestProperty("User-Agent", "Mozilla/5.0")
            if (c.responseCode == 200) {
                val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                j.optString("title") to j.optStringOrNull("author_name")
            } else null
        } catch (e: Exception) {
            null
        } finally {
            c.disconnect()
        }
    }

    private fun parse(j: JSONObject, srcUrl: String): MediaInfo {
        val isPlaylist = j.optString("_type") == "playlist"
        val extractor = j.optString("extractor_key", j.optString("extractor", ""))
        val duration = j.optDouble("duration", 0.0).toLong()

        val formats = mutableListOf<VideoFormat>()
        j.optJSONArray("formats")?.forEachObj { f ->
            val vcodec = f.optString("vcodec", "none")
            val height = f.optInt("height", 0)
            if (vcodec == "none" || height <= 0) return@forEachObj
            val size = f.optLongOrNull("filesize")
                ?: f.optLongOrNull("filesize_approx")
                ?: (f.optDouble("tbr", 0.0) * duration * 125).toLong()
            formats += VideoFormat(
                height = height,
                fps = f.optDouble("fps", 0.0).toInt(),
                vcodec = vcodec,
                acodec = f.optString("acodec", "none"),
                ext = f.optString("ext"),
                size = size,
            )
        }
        // лучший аудиопоток — для оценки размера
        var audioSize = 0L
        j.optJSONArray("formats")?.forEachObj { f ->
            if (f.optString("vcodec") == "none" && f.optString("acodec", "none") != "none") {
                val s = f.optLongOrNull("filesize") ?: f.optLongOrNull("filesize_approx") ?: 0L
                if (s > audioSize) audioSize = s
            }
        }

        val entries = mutableListOf<Entry>()
        if (isPlaylist) {
            j.optJSONArray("entries")?.forEachObj { e ->
                val id = e.optString("id")
                val ie = e.optString("ie_key")
                var u = e.optString("url").ifEmpty { e.optString("webpage_url") }
                if (!u.startsWith("http")) {
                    u = if (ie.equals("Youtube", true) && id.isNotEmpty()) "https://www.youtube.com/watch?v=$id" else ""
                }
                if (u.isEmpty()) return@forEachObj
                var thumb = bestThumb(e)
                if (thumb == null && ie.equals("Youtube", true) && id.isNotEmpty()) {
                    thumb = "https://i.ytimg.com/vi/$id/mqdefault.jpg"
                }
                entries += Entry(
                    url = u,
                    title = e.optString("title").ifEmpty { "Эпизод ${entries.size + 1}" },
                    thumbnail = thumb,
                    duration = e.optDouble("duration", 0.0).toLong(),
                    uploader = e.optStringOrNull("channel") ?: e.optStringOrNull("uploader"),
                    views = e.optLong("view_count", 0),
                )
            }
        }

        return MediaInfo(
            url = j.optString("webpage_url").ifEmpty { srcUrl },
            title = j.optString("title").ifEmpty { "Без названия" },
            uploader = j.optStringOrNull("uploader") ?: j.optStringOrNull("channel"),
            thumbnail = j.optStringOrNull("thumbnail") ?: bestThumb(j) ?: entries.firstOrNull()?.thumbnail,
            duration = duration,
            views = j.optLong("view_count", 0),
            uploadDate = j.optStringOrNull("upload_date"),
            platform = platformName(extractor),
            isLive = j.optBoolean("is_live", false),
            isPlaylist = isPlaylist,
            entries = entries,
            formats = formats,
            audioSize = audioSize,
        )
    }

    private fun bestThumb(j: JSONObject): String? {
        val arr = j.optJSONArray("thumbnails") ?: return null
        var best: String? = null
        var bestW = -1
        arr.forEachObj { t ->
            val u = t.optString("url")
            val w = t.optInt("width", 0)
            if (u.startsWith("http") && (w >= bestW) && w <= 1280) { best = u; bestW = w }
        }
        return best ?: arr.optJSONObject(arr.length() - 1)?.optString("url")
    }

    fun platformName(extractor: String): String {
        val e = extractor.lowercase()
        return when {
            e.startsWith("youtube") -> "YouTube"
            e.startsWith("twitch") -> "Twitch"
            e.startsWith("vk") -> "VK"
            e.startsWith("rutube") -> "Rutube"
            e.isEmpty() -> "Видео"
            else -> extractor.removeSuffix("IE")
        }
    }
}

private inline fun JSONArray.forEachObj(block: (JSONObject) -> Unit) {
    for (i in 0 until length()) optJSONObject(i)?.let(block)
}

private fun JSONObject.optLongOrNull(key: String): Long? =
    if (has(key) && !isNull(key)) optDouble(key, 0.0).toLong().takeIf { it > 0 } else null

private fun JSONObject.optStringOrNull(key: String): String? =
    if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotBlank() } else null

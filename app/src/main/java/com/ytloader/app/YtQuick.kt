package com.ytloader.app

import org.json.JSONArray
import org.json.JSONObject

/**
 * Быстрый список качеств YouTube одним запросом к API плеера YouTube — без запуска Python.
 * Обычно полсекунды против нескольких секунд у yt-dlp. Если видео требует входа, ограничено
 * по возрасту или ответ не разобрался — возвращает null, и карточку заполняет yt-dlp.
 * Сама загрузка всё равно идёт через yt-dlp: отсюда берутся только высоты, fps и размеры.
 */
object YtQuick {
    private const val TAG = "Info"

    /** Клиент API плеера: те же данные, что передаёт yt-dlp (extractor/youtube/_base.py). */
    private class Client(val name: String, val version: String, val id: Int, val ua: String, val device: Map<String, Any>)

    private val VR = Client(
        "ANDROID_VR", "1.65.10", 28,
        "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
        mapOf("deviceMake" to "Oculus", "deviceModel" to "Quest 3", "androidSdkVersion" to 32, "osName" to "Android", "osVersion" to "12L"),
    )

    /** Запасной клиент (5.14): yt-dlp сам берёт его без JS; отвечает и там, где ANDROID_VR отказывает. */
    private val VISION = Client(
        "VISIONOS", "1.02", 101,
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
        mapOf("deviceMake" to "Apple", "deviceModel" to "RealityDevice17,1", "osName" to "visionOS", "osVersion" to "26.5.23O471"),
    )

    /** Если первый клиент молчит дольше — параллельно спрашиваем второй. */
    private const val HEDGE_MS = 1200L
    private const val TOTAL_MS = 12_000L

    /** Ответы по ID видео: предзагрузка из буфера обмена и карточка не спрашивают YouTube дважды. */
    private const val CACHE_TTL = 10 * 60 * 1000L
    private val cache = object : LinkedHashMap<String, Pair<Long, MediaInfo>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, MediaInfo>>?) = size > 30
    }
    private val inflight = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<MediaInfo?>>()

    @Synchronized
    fun cached(videoId: String): MediaInfo? {
        val (t, info) = cache[videoId] ?: return null
        return if (System.currentTimeMillis() - t < CACHE_TTL) info else null
    }

    @Synchronized
    private fun remember(videoId: String, info: MediaInfo) {
        cache[videoId] = System.currentTimeMillis() to info
    }

    @Synchronized
    fun clearCache() = cache.clear()

    /**
     * Качества одним запросом. Сначала ANDROID_VR; если он отказал или не ответил за 1,2 с —
     * параллельно VISIONOS, берётся первый ответ с форматами. Повторный вызов для того же видео
     * (карточка после предзагрузки) ждёт уже идущий запрос.
     */
    fun info(videoId: String): MediaInfo? {
        cached(videoId)?.let { return it }
        val mine = java.util.concurrent.CompletableFuture<MediaInfo?>()
        inflight.putIfAbsent(videoId, mine)?.let { running ->
            return runCatching { running.get(TOTAL_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull()
        }
        try {
            val r = hedged(videoId)
            if (r != null) remember(videoId, r)
            mine.complete(r)
            return r
        } catch (e: Throwable) {
            mine.complete(null)
            throw e
        } finally {
            inflight.remove(videoId, mine)
        }
    }

    private fun hedged(videoId: String): MediaInfo? {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2) { r -> Thread(r, "yt-quick").apply { isDaemon = true } }
        val done = java.util.concurrent.ExecutorCompletionService<MediaInfo?>(pool)
        val t = System.currentTimeMillis()
        try {
            done.submit { request(VR, videoId, t) }
            var running = 1
            var second = false
            while (running > 0) {
                val left = TOTAL_MS - (System.currentTimeMillis() - t)
                if (left <= 0) break
                val f = done.poll(if (second) left else minOf(HEDGE_MS, left), java.util.concurrent.TimeUnit.MILLISECONDS)
                if (f != null) {
                    running--
                    runCatching { f.get() }.getOrNull()?.let { return it }
                }
                if (!second) {
                    second = true
                    running++
                    done.submit { request(VISION, videoId, t) }
                }
            }
            return null
        } finally {
            pool.shutdownNow()
        }
    }

    private fun request(client: Client, videoId: String, t0: Long): MediaInfo? {
        val lang = java.util.Locale.getDefault().language.ifEmpty { "en" }
        val country = java.util.Locale.getDefault().country.ifEmpty { "US" }
        val ctx = JSONObject()
            .put("clientName", client.name)
            .put("clientVersion", client.version)
            .put("userAgent", client.ua)
            .put("hl", lang)
            .put("gl", country)
        client.device.forEach { (k, v) -> ctx.put(k, v) }
        val body = JSONObject()
            .put("context", JSONObject().put("client", ctx))
            .put("videoId", videoId)
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
            .toString()
        val ms = { System.currentTimeMillis() - t0 }
        val c = NetProxy.open("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 5000; c.readTimeout = 6000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("User-Agent", client.ua)
            c.setRequestProperty("X-YouTube-Client-Name", client.id.toString())
            c.setRequestProperty("X-YouTube-Client-Version", client.version)
            c.outputStream.use { it.write(body.toByteArray()) }
            if (c.responseCode != 200) {
                AppLog.i(TAG, "Быстрые качества (${client.name}): HTTP ${c.responseCode} за ${ms()} мс")
                return null
            }
            val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val info = parse(j, videoId)
            if (info == null) {
                // причина в лог: «не бот» (IP, VPN), вход по возрасту, ролик для детей и т. п.
                val ps = j.optJSONObject("playabilityStatus")
                AppLog.i(TAG, "Быстрые качества (${client.name}): ${ps?.optString("status")} " +
                    "«${ps?.optString("reason").orEmpty().take(120)}» за ${ms()} мс")
            } else {
                AppLog.i(TAG, "Быстрые качества (${client.name}): ${info.formats.size} форматов за ${ms()} мс")
            }
            return info
        } catch (e: Exception) {
            AppLog.i(TAG, "Быстрые качества (${client.name}): ${e.javaClass.simpleName} ${e.message.orEmpty().take(120)} за ${ms()} мс")
            return null
        } finally {
            c.disconnect()
        }
    }

    fun parse(j: JSONObject, videoId: String): MediaInfo? {
        if (j.optJSONObject("playabilityStatus")?.optString("status") != "OK") return null
        val d = j.optJSONObject("videoDetails") ?: return null
        val sd = j.optJSONObject("streamingData") ?: return null
        val duration = d.optString("lengthSeconds").toLongOrNull() ?: 0L
        val formats = mutableListOf<VideoFormat>()
        var audioSize = 0L
        fun each(arr: JSONArray?, f: (JSONObject) -> Unit) {
            if (arr != null) for (i in 0 until arr.length()) arr.optJSONObject(i)?.let(f)
        }
        val all = listOf(sd.optJSONArray("adaptiveFormats"), sd.optJSONArray("formats"))
        all.forEach { arr ->
            each(arr) { f ->
                val mime = f.optString("mimeType")              // video/mp4; codecs="avc1.640028"
                val type = mime.substringBefore(';')
                val codecs = mime.substringAfter("codecs=\"", "").substringBefore('"').split(',').map { it.trim() }
                val size = f.optString("contentLength").toLongOrNull()
                    ?: (f.optLong("bitrate") * duration / 8).takeIf { it > 0 } ?: 0L
                when {
                    type.startsWith("video/") -> {
                        val h = f.optInt("height")
                        if (h <= 0) return@each
                        formats += VideoFormat(
                            height = h,
                            fps = f.optInt("fps"),
                            vcodec = codecs.firstOrNull().orEmpty(),
                            // у совмещённых форматов второй кодек — звук
                            acodec = codecs.getOrNull(1) ?: "none",
                            ext = type.substringAfter('/'),
                            size = size,
                        )
                    }
                    type.startsWith("audio/") -> if (size > audioSize) audioSize = size
                }
            }
        }
        if (formats.isEmpty()) return null
        val thumbs = d.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        val thumb = thumbs?.optJSONObject(thumbs.length() - 1)?.optString("url")?.takeIf { it.startsWith("http") }
            ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        return MediaInfo(
            url = "https://www.youtube.com/watch?v=$videoId",
            title = d.optString("title").ifEmpty { "YouTube" },
            uploader = d.optString("author").ifEmpty { null },
            thumbnail = thumb,
            duration = duration,
            views = d.optString("viewCount").toLongOrNull() ?: 0L,
            uploadDate = null,
            platform = "YouTube",
            isLive = d.optBoolean("isLive", false) || d.optBoolean("isLiveContent", false) && duration == 0L,
            isPlaylist = false,
            entries = emptyList(),
            formats = formats,
            audioSize = audioSize,
        )
    }
}

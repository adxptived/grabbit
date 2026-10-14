package com.ytloader.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Быстрый список качеств YouTube одним запросом к API плеера YouTube — без запуска Python.
 * Обычно полсекунды против нескольких секунд у yt-dlp. Если видео требует входа, ограничено
 * по возрасту или ответ не разобрался — возвращает null, и карточку заполняет yt-dlp.
 * Сама загрузка всё равно идёт через yt-dlp: отсюда берутся только высоты, fps и размеры.
 */
object YtQuick {
    private const val VERSION = "1.65.10"
    private const val UA = "com.google.android.apps.youtube.vr.oculus/$VERSION (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"

    fun info(videoId: String): MediaInfo? {
        val body = JSONObject()
            .put("context", JSONObject().put("client", JSONObject()
                .put("clientName", "ANDROID_VR")
                .put("clientVersion", VERSION)
                .put("deviceMake", "Oculus")
                .put("deviceModel", "Quest 3")
                .put("androidSdkVersion", 32)
                .put("osName", "Android")
                .put("osVersion", "12L")
                .put("hl", "ru")
                .put("gl", "RU")))
            .put("videoId", videoId)
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
            .toString()
        val c = URL("https://www.youtube.com/youtubei/v1/player?prettyPrint=false").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 5000; c.readTimeout = 6000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("X-YouTube-Client-Name", "28")
            c.setRequestProperty("X-YouTube-Client-Version", VERSION)
            c.outputStream.use { it.write(body.toByteArray()) }
            if (c.responseCode != 200) return null
            return parse(JSONObject(c.inputStream.bufferedReader().use { it.readText() }), videoId)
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
                val codecs = mime.substringAfter("codecs=\\"", "").substringBefore('"').split(',').map { it.trim() }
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

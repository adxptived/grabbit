package com.ytloader.app

import com.yausername.youtubedl_android.YoutubeDL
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
)

object InfoFetcher {
    private const val TAG = "Info"

    fun fetch(url: String): MediaInfo {
        AppLog.i(TAG, "Запрос информации: $url")
        val req = YoutubeDLRequest(url).apply {
            addOption("-J")
            addOption("--flat-playlist")
            if (Prefs.noPlaylist) addOption("--no-playlist")
            Engine.applyCommon(this)
        }
        val t = System.currentTimeMillis()
        val resp = YoutubeDL.getInstance().execute(req)
        if (resp.err.isNotBlank()) AppLog.d(TAG, "stderr: ${resp.err.take(4000)}")
        val json = JSONObject(resp.out)
        val info = parse(json, url)
        AppLog.i(
            TAG,
            "Получено за ${System.currentTimeMillis() - t} мс: «${info.title}» [${info.platform}] " +
                if (info.isPlaylist) "плейлист, ${info.entries.size} шт." else "${info.formats.size} видеоформатов"
        )
        return info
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

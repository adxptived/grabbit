package com.ytloader.app

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Профили настроек загрузки (встроенные и пользовательские, Фаза 6 P1). */
data class DownloadProfile(
    val id: String,
    val name: String,
    val defaultQuality: String,
    val audioFormat: String,
    val container: String,
    val folder: String,
    val preferH264: Boolean,
    val subtitles: Boolean,
    val wifiOnly: Boolean,
    val builtIn: Boolean = false,
)

internal object DownloadProfiles {

    fun builtIns(): List<DownloadProfile> = listOf(
        DownloadProfile(
            id = "youtube_1080",
            name = safeStr(R.string.profiles_builtin_yt, "YouTube 1080p MP4"),
            defaultQuality = "1080",
            audioFormat = "m4a",
            container = "mp4",
            folder = "Grabbit",
            preferH264 = true,
            subtitles = false,
            wifiOnly = false,
            builtIn = true,
        ),
        DownloadProfile(
            id = "telegram_50mb",
            name = safeStr(R.string.profiles_builtin_tg, "Telegram / 720p H.264"),
            defaultQuality = "720",
            audioFormat = "m4a",
            container = "mp4",
            folder = "Grabbit_Share",
            preferH264 = true,
            subtitles = false,
            wifiOnly = false,
            builtIn = true,
        ),
        DownloadProfile(
            id = "podcast_mp3",
            name = safeStr(R.string.profiles_builtin_pod, "Podcasts MP3"),
            defaultQuality = "audio",
            audioFormat = "mp3",
            container = "mp4",
            folder = "Grabbit_Audio",
            preferH264 = true,
            subtitles = false,
            wifiOnly = false,
            builtIn = true,
        ),
        DownloadProfile(
            id = "archive_best",
            name = safeStr(R.string.profiles_builtin_arch, "Archive Best"),
            defaultQuality = "best",
            audioFormat = "m4a",
            container = "mkv",
            folder = "Grabbit_Archive",
            preferH264 = false,
            subtitles = true,
            wifiOnly = true,
            builtIn = true,
        ),
    )

    private fun safeStr(resId: Int, fallback: String): String =
        runCatching { str(resId) }.getOrDefault(fallback)

    fun all(customJson: String = Prefs.customProfilesJson): List<DownloadProfile> =
        builtIns() + parseCustom(customJson)

    fun parseCustom(json: String): List<DownloadProfile> = runCatching {
        val arr = JSONArray(json.ifBlank { "[]" })
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = o.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            DownloadProfile(
                id = id,
                name = name,
                defaultQuality = o.optString("defaultQuality", "1080"),
                audioFormat = o.optString("audioFormat", "m4a"),
                container = o.optString("container", "mp4"),
                folder = o.optString("folder", "Grabbit"),
                preferH264 = o.optBoolean("preferH264", true),
                subtitles = o.optBoolean("subtitles", false),
                wifiOnly = o.optBoolean("wifiOnly", false),
                builtIn = false,
            )
        }
    }.getOrDefault(emptyList())

    fun encodeCustom(list: List<DownloadProfile>): String {
        val arr = JSONArray()
        list.filter { !it.builtIn }.forEach { p ->
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("defaultQuality", p.defaultQuality)
                    put("audioFormat", p.audioFormat)
                    put("container", p.container)
                    put("folder", p.folder)
                    put("preferH264", p.preferH264)
                    put("subtitles", p.subtitles)
                    put("wifiOnly", p.wifiOnly)
                },
            )
        }
        return arr.toString()
    }

    fun active(sp: SharedPreferences = Prefs.sharedPrefs()): DownloadProfile? {
        val id = sp.getString("active_profile_id", "").orEmpty()
        if (id.isBlank()) return null
        return all(sp.getString("custom_profiles_json", "[]") ?: "[]").firstOrNull { it.id == id }
    }

    fun apply(profile: DownloadProfile, sp: SharedPreferences = Prefs.sharedPrefs()) {
        sp.edit()
            .putString("default_quality", profile.defaultQuality)
            .putString("audio_format", profile.audioFormat)
            .putString("container", profile.container)
            .putString("folder", profile.folder)
            .putBoolean("prefer_h264", profile.preferH264)
            .putBoolean("subtitles", profile.subtitles)
            .putBoolean("wifi_only", profile.wifiOnly)
            .putString("start_mode", if (profile.defaultQuality == "audio") "audio" else "video")
            .putString("active_profile_id", profile.id)
            .apply()
    }

    fun captureCurrent(id: String, name: String, sp: SharedPreferences = Prefs.sharedPrefs()): DownloadProfile =
        DownloadProfile(
            id = id,
            name = name.trim(),
            defaultQuality = sp.getString("default_quality", "1080") ?: "1080",
            audioFormat = sp.getString("audio_format", "m4a") ?: "m4a",
            container = sp.getString("container", "mp4") ?: "mp4",
            folder = sp.getString("folder", "Grabbit") ?: "Grabbit",
            preferH264 = sp.getBoolean("prefer_h264", true),
            subtitles = sp.getBoolean("subtitles", false),
            wifiOnly = sp.getBoolean("wifi_only", false),
            builtIn = false,
        )

    fun saveCustom(profile: DownloadProfile, sp: SharedPreferences = Prefs.sharedPrefs()) {
        val cur = parseCustom(sp.getString("custom_profiles_json", "[]") ?: "[]")
            .filterNot { it.id == profile.id } + profile.copy(builtIn = false)
        sp.edit().putString("custom_profiles_json", encodeCustom(cur)).apply()
    }

    fun deleteCustom(id: String, sp: SharedPreferences = Prefs.sharedPrefs()) {
        val cur = parseCustom(sp.getString("custom_profiles_json", "[]") ?: "[]").filterNot { it.id == id }
        val ed = sp.edit().putString("custom_profiles_json", encodeCustom(cur))
        if (sp.getString("active_profile_id", "") == id) ed.putString("active_profile_id", "")
        ed.apply()
    }
}

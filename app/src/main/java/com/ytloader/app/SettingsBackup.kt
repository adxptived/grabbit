package com.ytloader.app

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Экспорт и импорт безопасных настроек с предпросмотром diff без секретов, cookies и прокси (Фаза 6 P2). */
internal object SettingsBackup {

    data class SettingDiff(val key: String, val oldValue: String, val newValue: String)

    private val STRING_KEYS = setOf(
        "default_quality",
        "container",
        "audio_format",
        "name_template",
        "folder",
        "fragments",
        "rate_limit",
        "retries",
        "downloader",
        "connections",
        "parallel",
        "speed_profile",
        "sub_langs",
        "sponsorblock_mode",
        "theme",
        "start_mode",
        "history_sort",
        "ytdlp_channel",
        "custom_profiles_json",
        "active_profile_id",
        "quality_rules_json",
    )

    private val BOOLEAN_KEYS = setOf(
        "prefer_h264",
        "no_playlist",
        "series_folder",
        "wifi_only",
        "auto_resume",
        "force_ipv4",
        "downloads_grid",
        "embed_thumbnail",
        "embed_metadata",
        "subtitles",
        "sponsorblock",
        "dynamic_colors",
        "reduce_motion",
        "hide_lockscreen_titles",
        "notify_done",
        "clipboard_suggest",
        "quick_share",
        "presets_while_loading",
        "browser_desktop",
        "browser_third_party_cookies",
        "check_app_updates",
        "auto_update",
    )

    private val STRING_SET_KEYS = setOf("sponsorblock_categories")

    private const val KEY_FORMAT_VERSION = "grabbit_settings_version"
    private const val KEY_PAYLOAD = "settings"

    fun exportJson(sp: SharedPreferences = Prefs.sharedPrefs()): String {
        val payload = JSONObject()
        val all = sp.all
        STRING_KEYS.sorted().forEach { k -> (all[k] as? String)?.let { payload.put(k, it) } }
        BOOLEAN_KEYS.sorted().forEach { k -> (all[k] as? Boolean)?.let { payload.put(k, it) } }
        STRING_SET_KEYS.sorted().forEach { k ->
            @Suppress("UNCHECKED_CAST")
            (all[k] as? Set<String>)?.let { set -> payload.put(k, JSONArray(set.sorted())) }
        }
        return JSONObject().apply {
            put(KEY_FORMAT_VERSION, 1)
            put(KEY_PAYLOAD, payload)
        }.toString(2)
    }

    fun parsePayload(rawJson: String): JSONObject? = runCatching {
        val root = JSONObject(rawJson)
        root.optJSONObject(KEY_PAYLOAD) ?: root
    }.getOrNull()

    fun parseAndDiff(rawJson: String, sp: SharedPreferences = Prefs.sharedPrefs()): List<SettingDiff> {
        val payload = parsePayload(rawJson) ?: return emptyList()
        val all = sp.all
        val diffs = ArrayList<SettingDiff>()
        STRING_KEYS.forEach { k ->
            if (!payload.has(k)) return@forEach
            val newVal = payload.optString(k)
            val oldVal = (all[k] as? String).orEmpty()
            if (newVal != oldVal) diffs += SettingDiff(k, oldVal, newVal)
        }
        BOOLEAN_KEYS.forEach { k ->
            if (!payload.has(k)) return@forEach
            val newVal = payload.optBoolean(k).toString()
            val oldVal = (all[k] as? Boolean)?.toString().orEmpty()
            if (newVal != oldVal) diffs += SettingDiff(k, oldVal, newVal)
        }
        STRING_SET_KEYS.forEach { k ->
            val arr = payload.optJSONArray(k) ?: return@forEach
            val newSet = (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }.sorted()
            @Suppress("UNCHECKED_CAST")
            val oldSet = (all[k] as? Set<String>)?.sorted().orEmpty()
            if (newSet != oldSet) diffs += SettingDiff(k, oldSet.joinToString(","), newSet.joinToString(","))
        }
        return diffs.sortedBy { it.key }
    }

    fun applyImport(rawJson: String, sp: SharedPreferences = Prefs.sharedPrefs()): Int {
        val payload = parsePayload(rawJson) ?: return 0
        val diffs = parseAndDiff(rawJson, sp)
        if (diffs.isEmpty()) return 0
        val ed = sp.edit()
        STRING_KEYS.forEach { k -> if (payload.has(k)) ed.putString(k, payload.optString(k)) }
        BOOLEAN_KEYS.forEach { k -> if (payload.has(k)) ed.putBoolean(k, payload.optBoolean(k)) }
        STRING_SET_KEYS.forEach { k ->
            payload.optJSONArray(k)?.let { arr ->
                val set = (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }.toSet()
                ed.putStringSet(k, set)
            }
        }
        ed.apply()
        return diffs.size
    }
}

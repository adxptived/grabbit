package com.ytloader.app

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import java.io.File

/** Все настройки приложения. Ключи совпадают с res/xml/preferences.xml */
object Prefs {
    private lateinit var sp: SharedPreferences
    private lateinit var filesDir: File

    fun init(ctx: Context) {
        PreferenceManager.setDefaultValues(ctx, R.xml.preferences, false)
        sp = PreferenceManager.getDefaultSharedPreferences(ctx)
        // переименование YT Loader → Grabbit: стандартная папка тоже меняется
        if (sp.getString("folder", null) == "YTLoader") sp.edit().putString("folder", "Grabbit").apply()
        filesDir = ctx.filesDir
    }

    private fun str(key: String, def: String) = sp.getString(key, def)?.trim().takeUnless { it.isNullOrEmpty() } ?: def
    private fun bool(key: String, def: Boolean) = sp.getBoolean(key, def)

    // Загрузка
    val defaultQuality get() = str("default_quality", "1080")
    val preferH264 get() = bool("prefer_h264", true)
    val container get() = str("container", "mp4")
    val audioFormat get() = str("audio_format", "m4a")
    val nameTemplate get() = str("name_template", "%(title).120B [%(id)s].%(ext)s")
        .takeIf { it.contains("%(ext)s") } ?: "%(title).120B [%(id)s].%(ext)s"

    /** Папка, выбранная через системный диалог (SD-карта, любая папка); пусто — «Загрузки» */
    var treeUri: String
        get() = sp.getString("tree_uri", "") ?: ""
        set(v) = sp.edit().putString("tree_uri", v).apply()

    val folder get() = str("folder", "Grabbit").replace(Regex("[\\\\:*?\"<>|]"), "_")
    val fragments get() = str("fragments", "8").toIntOrNull()?.coerceIn(1, 32) ?: 8
    val rateLimit get() = str("rate_limit", "0")
    val noPlaylist get() = bool("no_playlist", true)
    /** Серии сериала/плейлиста — в отдельную папку, с номерами в имени */
    val seriesFolder get() = bool("series_folder", true)
    val retries get() = str("retries", "10")
    val downloader get() = str("downloader", "auto")
    val connections get() = str("connections", "16").toIntOrNull()?.coerceIn(1, 16) ?: 16
    val wifiOnly get() = bool("wifi_only", false)
    val autoResume get() = bool("auto_resume", true)
    val forceIpv4 get() = bool("force_ipv4", false)
    val parallel get() = str("parallel", "1").toIntOrNull()?.coerceIn(1, 3) ?: 1

    // Файл
    val embedThumbnail get() = bool("embed_thumbnail", true)
    val embedMetadata get() = bool("embed_metadata", true)
    val subtitles get() = bool("subtitles", false)
    val subLangs get() = str("sub_langs", "ru,en")
    val sponsorBlock get() = bool("sponsorblock", false)

    // Внешний вид
    val theme get() = str("theme", "system")
    val dynamicColors get() = bool("dynamic_colors", false)
    val notifyDone get() = bool("notify_done", true)
    val clipboardSuggest get() = bool("clipboard_suggest", true)
    val quickShare get() = bool("quick_share", false)

    /** Подсказка «смахните влево, чтобы удалить» уже показана */
    var swipeHintShown: Boolean
        get() = sp.getBoolean("swipe_hint_shown", false)
        set(v) = sp.edit().putBoolean("swipe_hint_shown", v).apply()

    /** Что выбрано на стартовом экране: "video" или "audio" */
    var startMode: String
        get() = sp.getString("start_mode", "video") ?: "video"
        set(v) = sp.edit().putString("start_mode", v).apply()

    /** Встроенный браузер: закладки и история (JSON) */
    var browserBookmarks: String
        get() = sp.getString("browser_bookmarks", "") ?: ""
        set(v) = sp.edit().putString("browser_bookmarks", v).apply()
    var browserHistory: String
        get() = sp.getString("browser_history", "") ?: ""
        set(v) = sp.edit().putString("browser_history", v).apply()
    var browserDesktop: Boolean
        get() = sp.getBoolean("browser_desktop", false)
        set(v) = sp.edit().putBoolean("browser_desktop", v).apply()

    var recentJson: String
        get() = sp.getString("recent", "") ?: ""
        set(v) = sp.edit().putString("recent", v).apply()

    /** Сортировка истории загрузок: new, old, name, size */
    var historySort: String
        get() = sp.getString("history_sort", "new") ?: "new"
        set(v) = sp.edit().putString("history_sort", v).apply()

    var onboarded: Boolean
        get() = sp.getBoolean("onboarded", false)
        set(v) = sp.edit().putBoolean("onboarded", v).apply()
    val checkAppUpdates get() = bool("check_app_updates", true)

    var lastAppUpdateCheck: Long
        get() = sp.getLong("last_app_update_check", 0L)
        set(v) = sp.edit().putLong("last_app_update_check", v).apply()

    var skippedVersion: String
        get() = sp.getString("skipped_version", "") ?: ""
        set(v) = sp.edit().putString("skipped_version", v).apply()

    // Движок
    val autoUpdate get() = bool("auto_update", true)
    val extraArgs get() = str("extra_args", "")
    val verboseLogs get() = if (::sp.isInitialized) bool("verbose_logs", false) else false

    /** Клиент YouTube, с которым загрузка сработала последней ("" — по умолчанию). */
    var ytClient: String
        get() = sp.getString("yt_client", "") ?: ""
        set(v) = sp.edit().putString("yt_client", v).apply()

    var lastUpdate: Long
        get() = sp.getLong("last_update", 0L)
        set(v) = sp.edit().putLong("last_update", v).apply()

    var ytdlpVersion: String
        get() = sp.getString("ytdlp_version", "") ?: ""
        set(v) = sp.edit().putString("ytdlp_version", v).apply()

    fun cookiesFile(): File = File(filesDir, "cookies.txt")
}

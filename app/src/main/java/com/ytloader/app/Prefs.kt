package com.ytloader.app

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import java.io.File

/** Все настройки приложения. Ключи совпадают с res/xml/preferences.xml */
object Prefs {
    private lateinit var sp: SharedPreferences
    private lateinit var filesDir: File
    /** S-06: закладки, история и недавние — не в резервных копиях, поэтому отдельные файлы. */
    private lateinit var privateDir: File
    private val _wifiOnlyChanges = kotlinx.coroutines.flow.MutableStateFlow(false)
    val wifiOnlyChanges: kotlinx.coroutines.flow.StateFlow<Boolean> = _wifiOnlyChanges
    private val networkListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "wifi_only") _wifiOnlyChanges.value = wifiOnly
    }

    var missedSchedule: String
        get() = sp.getString("missed_schedule", "") ?: ""
        set(v) = sp.edit().putString("missed_schedule", v).apply()

    fun init(ctx: Context) {
        PreferenceManager.setDefaultValues(ctx, R.xml.preferences, false)
        sp = PreferenceManager.getDefaultSharedPreferences(ctx)
        _wifiOnlyChanges.value = wifiOnly
        sp.registerOnSharedPreferenceChangeListener(networkListener)
        // переименование YT Loader → Grabbit: стандартная папка тоже меняется
        if (sp.getString("folder", null) == "YTLoader") sp.edit().putString("folder", "Grabbit").apply()
        // вариант «Название» стал длиннее (150 → 200 байт)
        if (sp.getString("name_template", null) == "%(title).150B.%(ext)s") sp.edit().putString("name_template", DEFAULT_NAME).apply()
        filesDir = ctx.filesDir
        privateDir = ctx.noBackupFilesDir.apply { mkdirs() }
    }

    /** Значение из приватного файла; старые версии держали его в настройках — переносим при первом чтении. */
    private fun privateString(name: String, legacyKey: String): String {
        if (!::privateDir.isInitialized) return ""
        val f = File(privateDir, name)
        if (f.exists()) return runCatching { f.readText() }.getOrDefault("")
        val legacy = sp.getString(legacyKey, "").orEmpty()
        if (legacy.isNotEmpty()) {
            privateWrite(name, legacy)
            // S-06: убираем данные из резервной копии настроек после переноса
            sp.edit().remove(legacyKey).apply()
        }
        return legacy
    }

    private fun privateWrite(name: String, value: String) {
        if (!::privateDir.isInitialized) return
        runCatching { File(privateDir, name).writeText(value) }
    }

    private fun str(key: String, def: String) = sp.getString(key, def)?.trim().takeUnless { it.isNullOrEmpty() } ?: def
    private fun bool(key: String, def: Boolean) = sp.getBoolean(key, def)

    // Загрузка
    val defaultQuality get() = str("default_quality", "1080")
    val preferH264 get() = bool("prefer_h264", true)
    val container get() = str("container", "mp4")
    val audioFormat get() = str("audio_format", "m4a")
    // 5.9: по умолчанию без [id] — MediaStore сам добавит «(1)» при совпадении, а кириллица
    // (2 байта на букву) больше не обрезается до ~60 символов
    val nameTemplate get() = str("name_template", DEFAULT_NAME)
        .takeIf { it.contains("%(ext)s") } ?: DEFAULT_NAME
    const val DEFAULT_NAME = "%(title).200B.%(ext)s"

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
    val retries get() = str("retries", "10").toIntOrNull()?.takeIf { it >= 0 } ?: 10
    var downloader: String
        get() = str("downloader", "auto")
        set(v) = sp.edit().putString("downloader", v).apply()
    val connections get() = str("connections", "16").toIntOrNull()?.coerceIn(1, 16) ?: 16
    val wifiOnly get() = bool("wifi_only", false)
    val autoResume get() = bool("auto_resume", true)
    var forceIpv4: Boolean
        get() = bool("force_ipv4", false)
        set(v) = sp.edit().putBoolean("force_ipv4", v).apply()
    // 5.9: по умолчанию две загрузки сразу — у плейлистов коротких роликов узкое место в анализе страниц
    val parallel get() = str("parallel", "2").toIntOrNull()?.coerceIn(1, 3) ?: 2

    // Профиль скорости и прокси
    val speedProfile: String
        get() = str("speed_profile", "normal").let { if (it == "eco" || it == "turbo") it else "normal" }
    val turbo get() = speedProfile == "turbo"
    val eco get() = speedProfile == "eco"
    val proxyEnabled get() = bool("proxy_enabled", false)
    val proxyUrl get() = str("proxy_url", "")

    val ariaPieceSize get() = if (turbo) "8M" else "1M"
    val nativeBuffer get() = if (turbo) "4M" else if (eco) "512K" else "1M"
    val fileBufferBytes get() = if (turbo) 262144 else if (eco) 32768 else 65536

    /** Сетка-галерея готовых загрузок вместо списка */
    var downloadsGrid: Boolean
        get() = sp.getBoolean("downloads_grid", false)
        set(v) = sp.edit().putBoolean("downloads_grid", v).apply()

    // Файл
    val embedThumbnail get() = bool("embed_thumbnail", true)
    val embedMetadata get() = bool("embed_metadata", true)
    val subtitles get() = bool("subtitles", false)
    val subLangs get() = str("sub_langs", "ru,en")
    val sponsorBlock get() = bool("sponsorblock", false)
    val sponsorBlockMode get() = str("sponsorblock_mode", "remove")
    val sponsorBlockCategories: Set<String>
        get() = sp.getStringSet("sponsorblock_categories", DEFAULT_SPONSORBLOCK_CATS)
            ?.takeIf { it.isNotEmpty() } ?: DEFAULT_SPONSORBLOCK_CATS

    // Внешний вид
    val theme get() = str("theme", "system")
    val dynamicColors get() = bool("dynamic_colors", false)
    val reduceMotion get() = bool("reduce_motion", false)
    val hideLockscreenTitles get() = bool("hide_lockscreen_titles", false)
    val notifyDone get() = bool("notify_done", true)
    val clipboardSuggest get() = bool("clipboard_suggest", true)
    val quickShare get() = bool("quick_share", false)

    /**
     * Показывать полный список разрешений (2160p–360p), пока карточка ещё грузится.
     * Выключено — до ответа сайта доступны только «Лучшее», «Экономно» и «Звук».
     */
    var presetsWhileLoading: Boolean
        get() = bool("presets_while_loading", false)
        set(v) = sp.edit().putBoolean("presets_while_loading", v).apply()

    /** Подсказка «смахните влево, чтобы удалить» уже показана */
    var swipeHintShown: Boolean
        get() = sp.getBoolean("swipe_hint_shown", false)
        set(v) = sp.edit().putBoolean("swipe_hint_shown", v).apply()

    /** Что выбрано на стартовом экране: "video" или "audio" */
    var startMode: String
        get() = sp.getString("start_mode", "video") ?: "video"
        set(v) = sp.edit().putString("start_mode", v).apply()

    /** Встроенный браузер: закладки и история (JSON, вне резервных копий) */
    var browserBookmarks: String
        get() = privateString("bookmarks.json", "browser_bookmarks")
        set(v) = privateWrite("bookmarks.json", v)
    var browserHistory: String
        get() = privateString("history.json", "browser_history")
        set(v) = privateWrite("history.json", v)
    var browserDesktop: Boolean
        get() = sp.getBoolean("browser_desktop", false)
        set(v) = sp.edit().putBoolean("browser_desktop", v).apply()

    /** Сторонние cookies во встроенном браузере (S-15). */
    var browserThirdPartyCookies: Boolean
        get() = sp.getBoolean("browser_third_party_cookies", true)
        set(v) = sp.edit().putBoolean("browser_third_party_cookies", v).apply()

    var recentJson: String
        get() = privateString("recent.json", "recent")
        set(v) = privateWrite("recent.json", v)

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
        get() = if (::sp.isInitialized) sp.getString("skipped_version", "") ?: "" else ""
        set(v) { if (::sp.isInitialized) sp.edit().putString("skipped_version", v).apply() }

    /** Кэшированные данные о найденном обновлении приложения (для баннера в приложении). */
    var cachedUpdateJson: String
        get() = if (::sp.isInitialized) sp.getString("cached_app_update", "") ?: "" else ""
        set(v) { if (::sp.isInitialized) sp.edit().putString("cached_app_update", v).apply() }

    /** S-08: когда в последний раз ставили ссылки через «Поделиться → Скачать сразу». */
    var lastShareAt: Long
        get() = sp.getLong("last_share_at", 0L)
        set(v) = sp.edit().putLong("last_share_at", v).apply()

    /** N-30: скачанный APK, которому не хватило разрешения на установку. */
    var pendingApk: String
        get() = sp.getString("pending_apk", "") ?: ""
        set(v) = sp.edit().putString("pending_apk", v).apply()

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

    /** Когда быстрый анализ YouTube (без JS и cookies) упёрся в проверку «вы не бот» (5.14). */
    var ytFastBlockedAt: Long
        get() = if (::sp.isInitialized) sp.getLong("yt_fast_blocked_at", 0L) else 0L
        set(v) = sp.edit().putLong("yt_fast_blocked_at", v).apply()

    var ytdlpVersion: String
        get() = sp.getString("ytdlp_version", "") ?: ""
        set(v) = sp.edit().putString("ytdlp_version", v).apply()

    /** Версия yt-dlp или пусто, если настройки ещё не загружены (тесты, ранний запуск). */
    fun ytdlpVersionOrEmpty(): String = if (::sp.isInitialized) ytdlpVersion else ""

    /** Разрешение на уведомления уже спрашивали (U2: один раз, при первой загрузке, с пояснением). */
    var notifAsked: Boolean
        get() = sp.getBoolean("notif_asked", false)
        set(v) = sp.edit().putBoolean("notif_asked", v).apply()

    fun cookiesFile(): File = File(filesDir, "cookies.txt")

    private val DEFAULT_SPONSORBLOCK_CATS = setOf("sponsor", "selfpromo")

    internal fun sharedPrefs(): SharedPreferences = sp

    var ytdlpChannel: String
        get() = if (::sp.isInitialized) sp.getString("ytdlp_channel", "stable") ?: "stable" else "stable"
        set(v) = sp.edit().putString("ytdlp_channel", v).apply()

    var ytdlpBackupVersion: String
        get() = if (::sp.isInitialized) sp.getString("ytdlp_backup_version", "") ?: "" else ""
        set(v) = sp.edit().putString("ytdlp_backup_version", v).apply()

    var ytdlpBackupSha256: String
        get() = if (::sp.isInitialized) sp.getString("ytdlp_backup_sha256", "") ?: "" else ""
        set(v) = sp.edit().putString("ytdlp_backup_sha256", v).apply()

    var customProfilesJson: String
        get() = if (::sp.isInitialized) sp.getString("custom_profiles_json", "[]") ?: "[]" else "[]"
        set(v) = sp.edit().putString("custom_profiles_json", v).apply()

    var activeProfileId: String
        get() = if (::sp.isInitialized) sp.getString("active_profile_id", "") ?: "" else ""
        set(v) = sp.edit().putString("active_profile_id", v).apply()

    var qualityRulesJson: String
        get() = if (::sp.isInitialized) sp.getString("quality_rules_json", "[]") ?: "[]" else "[]"
        set(v) = sp.edit().putString("quality_rules_json", v).apply()
}

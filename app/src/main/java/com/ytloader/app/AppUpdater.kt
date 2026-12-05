package com.ytloader.app

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** Проверка и установка новых версий приложения с GitHub Releases. */
@Suppress("TooManyFunctions")
object AppUpdater {
    private const val TAG = "AppUpdate"
    private const val UPDATE_NOTIF_ID = 7
    const val REPO = "adxptived/grabbit"

    private val KNOWN_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

    data class Release(
        val version: String,
        val notes: String,
        val apkUrl: String?,
        val pageUrl: String,
        /** SHA-256 файла из поля digest, которое GitHub считает для каждого файла релиза */
        val apkSha256: String? = null,
        /** Адрес файла через API — нужен для приватного форка (скачивание с токеном) */
        val apkApiUrl: String? = null,
    )

    sealed interface DownloadState {
        data object Idle : DownloadState
        data class Downloading(val version: String, val percent: Int) : DownloadState
        data class Ready(val version: String, val apkPath: String) : DownloadState
        data class Failed(val version: String, val message: String, val release: Release) : DownloadState
    }

    private val _availableRelease = MutableStateFlow<Release?>(null)
    val availableRelease: StateFlow<Release?> = _availableRelease

    private val _downloadState = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val downloadState: StateFlow<DownloadState> = _downloadState

    /**
     * Необязательный токен GitHub: приватный форк или повышенный лимит API.
     * Хранится зашифрованным ключом из Android Keystore
     * (U4) в отдельном файле, который не попадает в резервные копии (см. backup_rules).
     * Открытый файл прошлых версий переносится при первом чтении.
     */
    private var tokenBox: Secrets.Box? = null

    fun init(ctx: Context) {
        tokenBox = Secrets.Box(
            enc = File(ctx.filesDir, "github_token.enc"),
            legacy = File(ctx.filesDir, "github_token"),
        )
        val cached = loadCachedRelease()
        val valid = cached != null && isNewer(cached.version, currentVersion()) && cached.version != Prefs.skippedVersion
        if (valid) {
            _availableRelease.value = cached
        } else {
            Prefs.cachedUpdateJson = ""
            _availableRelease.value = null
        }
    }

    var token: String
        get() = runCatching { tokenBox?.read() }.getOrNull().orEmpty()
        set(v) {
            tokenBox?.write(v)
        }

    internal fun currentVersion(raw: String = BuildConfig.VERSION_NAME): String = raw.removeSuffix("-debug")

    fun dismiss(version: String) {
        Prefs.skippedVersion = version
        Prefs.cachedUpdateJson = ""
        _availableRelease.value = null
        if (!downloading.get()) _downloadState.value = DownloadState.Idle
    }

    fun revealRelease(rel: Release) {
        if (Prefs.skippedVersion == rel.version) Prefs.skippedVersion = ""
        cacheRelease(rel)
        _availableRelease.value = rel
    }

    internal fun setAvailableForTest(rel: Release?) {
        _availableRelease.value = rel
        _downloadState.value = DownloadState.Idle
    }

    fun installReady(ctx: Context): Boolean {
        val ready = _downloadState.value as? DownloadState.Ready ?: return false
        val apk = File(ready.apkPath)
        if (!apk.isFile) {
            _downloadState.value = DownloadState.Idle
            return false
        }
        val target = if (canInstall(ctx)) {
            Prefs.pendingApk = ""
            installIntent(ctx.applicationContext, apk)
        } else {
            Prefs.pendingApk = apk.absolutePath
            installPermissionIntent(ctx)
        }
        return runCatching { ctx.startActivity(target); true }.getOrDefault(false)
    }

    /** Возвращает новую версию, если она есть. Работает в фоне (сеть). */
    fun check(): Release? {
        var c = openLatestApi(withToken = token.isNotEmpty())
        try {
            // открытый репозиторий: устаревший или чужой токен не должен мешать — пробуем без него
            if (token.isNotEmpty() && c.responseCode == 401) {
                AppLog.w(TAG, "Токен GitHub отклонён — проверяю без токена")
                c.disconnect()
                c = openLatestApi(withToken = false)
            }
            val code = c.responseCode
            if ((code == 403 || code == 429) && token.isEmpty()) return tryRedirectFallback(code)
            if (code != 200) throwApiError(code)
            val j = JSONObject(IoUtil.readText(c, 1 shl 20))
            Prefs.lastAppUpdateCheck = System.currentTimeMillis()
            val version = j.optString("tag_name").removePrefix("v").removePrefix("V")
            AppLog.i(TAG, "Последняя версия на GitHub: $version, установлена ${currentVersion()}")
            if (!isNewer(version, currentVersion())) {
                clearCachedRelease()
                return null
            }
            val chosen = pickAsset(j.optJSONArray("assets"), Build.SUPPORTED_ABIS.toList())
            val rel = Release(
                version = version,
                notes = cleanNotes(j.optString("body")),
                apkUrl = chosen?.optString("browser_download_url")?.ifEmpty { null },
                pageUrl = j.optString("html_url"),
                apkSha256 = sha256FromDigest(chosen?.optString("digest")),
                apkApiUrl = chosen?.optString("url")?.ifEmpty { null },
            )
            publishCheckedRelease(rel)
            return rel
        } finally {
            runCatching { c.disconnect() }
        }
    }

    private fun openLatestApi(withToken: Boolean): HttpURLConnection = Http.open(
        "https://api.github.com/repos/$REPO/releases/latest",
        Http.Request(
            headers = buildMap {
                put("Accept", "application/vnd.github+json")
                put("User-Agent", "Grabbit/${BuildConfig.VERSION_NAME}")
                if (withToken) token.takeIf { it.isNotEmpty() }?.let { put("Authorization", "Bearer $it") }
            },
            connectTimeoutMs = 8_000,
            readTimeoutMs = 8_000,
        ),
    )

    private fun throwApiError(code: Int): Nothing = when (code) {
        401 -> error(str(R.string.xb_token_bad))
        // репозиторий без релизов или нет сети; приватный форк без токена тоже отвечает 404
        404 -> error(if (token.isEmpty()) str(R.string.xb_releases_404_empty) else str(R.string.xb_releases_404_token))
        403, 429 -> error(str(R.string.xb_github_limited, code))
        else -> error(str(R.string.xb_github_response, code))
    }

    private fun tryRedirectFallback(apiCode: Int): Release? {
        val c = Http.open(
            "https://github.com/$REPO/releases/latest",
            Http.Request(followRedirects = false, connectTimeoutMs = 8_000, readTimeoutMs = 8_000),
        )
        return try {
            val tag = if (c.responseCode in 300..399) parseRedirectTag(c.getHeaderField("Location")) else null
            if (tag == null) error(str(R.string.xb_github_limited, apiCode))
            Prefs.lastAppUpdateCheck = System.currentTimeMillis()
            val version = tag.removePrefix("v").removePrefix("V")
            AppLog.i(TAG, "Последняя версия на GitHub (redirect): $version, установлена ${currentVersion()}")
            if (!isNewer(version, currentVersion())) {
                clearCachedRelease()
                return null
            }
            val rel = Release(
                version = version,
                notes = "",
                apkUrl = buildDirectApkUrl(tag, version, Build.SUPPORTED_ABIS.toList()),
                pageUrl = "https://github.com/$REPO/releases/tag/$tag",
            )
            publishCheckedRelease(rel)
            rel
        } finally {
            runCatching { c.disconnect() }
        }
    }

    private fun publishCheckedRelease(rel: Release) {
        cacheRelease(rel)
        _availableRelease.value = if (rel.version == Prefs.skippedVersion) null else rel
    }

    private fun clearCachedRelease() {
        Prefs.cachedUpdateJson = ""
        _availableRelease.value = null
    }

    private fun cacheRelease(rel: Release) {
        Prefs.cachedUpdateJson = JSONObject().apply {
            put("version", rel.version)
            put("notes", rel.notes)
            put("apkUrl", rel.apkUrl.orEmpty())
            put("pageUrl", rel.pageUrl)
            put("apkSha256", rel.apkSha256.orEmpty())
            put("apkApiUrl", rel.apkApiUrl.orEmpty())
        }.toString()
    }

    private fun loadCachedRelease(): Release? = runCatching {
        val raw = Prefs.cachedUpdateJson
        if (raw.isBlank()) return@runCatching null
        val j = JSONObject(raw)
        val version = j.optString("version")
        val pageUrl = j.optString("pageUrl")
        if (version.isBlank() || pageUrl.isBlank()) return@runCatching null
        Release(
            version = version,
            notes = j.optString("notes"),
            apkUrl = j.optString("apkUrl").ifEmpty { null },
            pageUrl = pageUrl,
            apkSha256 = j.optString("apkSha256").ifEmpty { null },
            apkApiUrl = j.optString("apkApiUrl").ifEmpty { null },
        )
    }.getOrNull()

    internal fun cleanNotes(body: String): String = body
        .substringBefore("### Which file to download")
        .substringBefore("### Какой файл скачать")
        .trim()

    internal fun parseRedirectTag(location: String?): String? {
        val raw = location ?: return null
        if (!raw.contains("/releases/tag/")) return null
        return raw.substringAfter("/releases/tag/").substringBefore('?').substringBefore('#').substringBefore('/').trim().ifEmpty { null }
    }

    internal fun buildDirectApkUrl(tag: String, version: String, abis: List<String>): String {
        val abi = abis.firstOrNull { it in KNOWN_ABIS } ?: "universal"
        return "https://github.com/$REPO/releases/download/$tag/Grabbit-$version-$abi.apk"
    }

    internal fun pickAsset(assets: JSONArray?, abis: List<String>): JSONObject? {
        if (assets == null) return null
        val items = (0 until assets.length()).map { assets.getJSONObject(it) }
            .filter { it.optString("name").endsWith(".apk", ignoreCase = true) }
        for (abi in abis) {
            items.firstOrNull { a ->
                val n = a.optString("name")
                n.endsWith("-$abi.apk", ignoreCase = true) || n.contains("-$abi-", ignoreCase = true)
            }?.let { return it }
        }
        return items.firstOrNull { it.optString("name").contains("universal", ignoreCase = true) } ?: items.firstOrNull()
    }

    /** «sha256:abc…» → «abc…» */
    fun sha256FromDigest(digest: String?): String? =
        digest?.takeIf { it.startsWith("sha256:", ignoreCase = true) }
            ?.substringAfter(':')?.lowercase()?.takeIf { it.length == 64 && it.all { c -> c in "0123456789abcdef" } }

    /**
     * N-29: сравнение версий по SemVer-ядрам. «5.20-beta» — это 5.20 (предрелиз), а не 5.0;
     * окончательное решение всё равно принимается по longVersionCode скачанного APK.
     */
    fun isNewer(remote: String, local: String): Boolean {
        val r = parseVersion(remote) ?: return false
        val l = parseVersion(local) ?: return false
        for (i in 0 until maxOf(r.first.size, l.first.size)) {
            val a = r.first.getOrElse(i) { 0 }
            val b = l.first.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        // 5.20 > 5.20-beta; 5.20-alpha < 5.20-beta — по строке, как принято в SemVer
        val rp: String? = r.second
        val lp: String? = l.second
        return when {
            rp == null && lp != null -> true
            rp != null && lp != null -> rp > lp
            else -> false
        }
    }

    /** (числа ядра, предрелиз) или null, если версию не разобрать. */
    internal fun parseVersion(value: String): Pair<List<Int>, String?>? {
        val cleaned = value.trim().removePrefix("v").removePrefix("V").substringBefore('+').trim()
        if (cleaned.isEmpty()) return null
        val core = cleaned.substringBefore('-')
        val nums = core.split('.').map { part -> part.takeWhile { it.isDigit() }.toIntOrNull() ?: return null }
        if (nums.isEmpty()) return null
        return nums to cleaned.substringAfter('-', "").ifEmpty { null }
    }

    /**
     * Скачивает APK с прогрессом в уведомлении, проверяет контрольную сумму и открывает установку.
     * Публичный репозиторий — по прямой ссылке, приватный форк — через API с токеном.
     */
    fun downloadAndInstall(ctx: Context, rel: Release) {
        val app = ctx.applicationContext
        // N-28: повторное нажатие не запускает второе скачивание, которое удалило бы APK первого
        if (!downloading.compareAndSet(false, true)) {
            AppLog.i(TAG, str(R.string.audit_update_in_progress))
            return
        }
        val target = when {
            token.isNotEmpty() && rel.apkApiUrl != null -> rel.apkApiUrl to true
            rel.apkUrl != null -> rel.apkUrl to false
            else -> null
        }
        if (target == null) {
            downloading.set(false)
            openPage(ctx, rel)
            return
        }
        download(app, rel, target.first, target.second)
    }

    /** Идёт скачивание обновления (N-28): второе нажатие ничего не трогает. */
    private val downloading = AtomicBoolean(false)

    private fun notifyDownloadProgress(nm: NotificationManagerCompat, app: Context, rel: Release, text: String, pct: Int) = runCatching {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                app, android.Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) return@runCatching
        nm.notify(
            UPDATE_NOTIF_ID,
            NotificationCompat.Builder(app, Notifications.CH_PROGRESS)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle("Grabbit ${rel.version}")
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .setProgress(100, pct.coerceIn(0, 100), pct < 0)
                .build(),
        )
    }

    private fun notifyDownloadError(nm: NotificationManagerCompat, app: Context, rel: Release, message: String?) = runCatching {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                app, android.Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) return@runCatching
        val openIntent = Intent(Intent.ACTION_VIEW, Uri.parse(rel.pageUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(app, UPDATE_NOTIF_ID + 2, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val text = app.getString(R.string.xb_update_download_failed, message?.take(80).orEmpty())
        nm.notify(
            UPDATE_NOTIF_ID,
            NotificationCompat.Builder(app, Notifications.CH_DONE)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle("Grabbit ${rel.version}")
                .setContentText(text)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .addAction(0, app.getString(R.string.update_open_github), pi)
                .build(),
        )
    }

    /**
     * Файл приватного форка: запрос к API с токеном отвечает переадресацией на временную
     * ссылку хранилища, которую открываем уже без токена (иначе хранилище отклонит запрос).
     */
    private fun download(app: Context, rel: Release, url: String, viaApi: Boolean) {
        val nm = NotificationManagerCompat.from(app)
        App.scope.launch(Dispatchers.IO) {
            val dir = File(app.cacheDir, "updates").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val out = File(dir, "Grabbit-${rel.version}.apk")
            try {
                AppLog.i(TAG, "Скачиваю обновление ${rel.version}" + if (viaApi) " (с токеном)" else "")
                _downloadState.value = DownloadState.Downloading(rel.version, -1)
                notifyDownloadProgress(nm, app, rel, str(R.string.xb_downloading_update), -1)
                val sha256 = streamUpdateToFile(url, viaApi, out) { pct ->
                    _downloadState.value = DownloadState.Downloading(rel.version, pct)
                    notifyDownloadProgress(nm, app, rel, str(R.string.xb_downloading_update_pct, pct), pct)
                }
                if (rel.apkSha256 != null && rel.apkSha256 != sha256) {
                    out.delete()
                    error(str(R.string.xb_bad_checksum))
                }
                AppLog.i(TAG, "Обновление скачано" + if (rel.apkSha256 != null) ", контрольная сумма совпала" else "")
                verifyApk(app, out)?.let { reason ->
                    out.delete()
                    error(reason)
                }
                nm.cancel(UPDATE_NOTIF_ID)
                _downloadState.value = DownloadState.Ready(rel.version, out.absolutePath)
                readyToInstall(app, rel, out)
            } catch (e: Exception) {
                out.delete()
                AppLog.e(TAG, "Не удалось скачать обновление", e)
                _downloadState.value = DownloadState.Failed(rel.version, e.message.orEmpty().take(120), rel)
                notifyDownloadError(nm, app, rel, e.message)
            } finally {
                downloading.set(false)
            }
        }
    }

    private fun streamUpdateToFile(url: String, viaApi: Boolean, out: File, onPercent: (Int) -> Unit): String {
        val c = followUpdateRedirects(url, viaApi)
        val md = MessageDigest.getInstance("SHA-256")
        try {
            if (c.responseCode != 200) error(str(R.string.xb_github_response, c.responseCode))
            copyStreamWithDigest(c.inputStream, out, c.contentLengthLong, md, onPercent)
        } finally {
            runCatching { c.disconnect() }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun followUpdateRedirects(startUrl: String, viaApi: Boolean): HttpURLConnection {
        var current = startUrl
        var c = openUpdate(current, withToken = viaApi)
        var hops = 0
        var ok = false
        try {
            // S-05: только HTTPS и ограниченная цепочка переадресаций; каждый запрос — через прокси
            while (c.responseCode in 300..399) {
                val loc = c.getHeaderField("Location") ?: error(str(R.string.xb_no_download_link))
                c.disconnect()
                if (++hops > 5) error(str(R.string.xb_github_response, hops))
                current = URL(URL(current), loc).toString()
                c = openUpdate(current, withToken = false)
            }
            ok = true
            return c
        } finally {
            if (!ok) runCatching { c.disconnect() }
        }
    }

    private fun copyStreamWithDigest(
        input: java.io.InputStream,
        out: File,
        total: Long,
        md: MessageDigest,
        onPercent: (Int) -> Unit,
    ) = input.use { src ->
        out.outputStream().use { dst -> pipeWithDigest(src, dst, total, md, onPercent) }
    }

    private fun pipeWithDigest(
        src: java.io.InputStream,
        dst: java.io.OutputStream,
        total: Long,
        md: MessageDigest,
        onPercent: (Int) -> Unit,
    ) {
        val buf = ByteArray(1 shl 16)
        var done = 0L
        var lastPct = -1
        var n: Int
        while (src.read(buf).also { n = it } >= 0) {
            dst.write(buf, 0, n)
            md.update(buf, 0, n)
            done += n
            val pct = if (total > 0) (done * 100 / total).toInt() else -1
            if (pct != lastPct) { lastPct = pct; onPercent(pct) }
        }
    }

    /** S-05: обновление — только по HTTPS и с прокси из настроек. */
    private fun openUpdate(url: String, withToken: Boolean): HttpURLConnection {
        if (!url.startsWith("https://", ignoreCase = true)) error(str(R.string.audit_update_https))
        return Http.open(
            url,
            Http.Request(
                headers = buildMap {
                    put("User-Agent", "Grabbit/${BuildConfig.VERSION_NAME}")
                    if (withToken) {
                        put("Accept", "application/octet-stream")
                        token.takeIf { it.isNotEmpty() }?.let { put("Authorization", "Bearer $it") }
                    }
                },
                connectTimeoutMs = 15_000,
                readTimeoutMs = 30_000,
            ),
        )
    }

    /**
     * S-03/S-04: fail-closed. Устанавливаем только файл нашего пакета, новее установленного
     * и с достоверно совпавшей подписью. null — можно ставить, иначе текст причины.
     */
    private fun verifyApk(app: Context, apk: File): String? {
        val pm = app.packageManager
        val info = pm.getPackageArchiveInfo(apk.absolutePath, 0)
            ?: return str(R.string.audit_update_signature_unknown)
        if (info.packageName != app.packageName) return str(R.string.audit_update_package, info.packageName)
        val installed = runCatching { pm.getPackageInfo(app.packageName, 0) }.getOrNull()
        val installedCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) installed?.longVersionCode
        else @Suppress("DEPRECATION") installed?.versionCode?.toLong()
        val archivedCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
        if (installedCode != null && archivedCode <= installedCode) return str(R.string.audit_update_version)
        return when (checkSigner(app, apk)) {
            SignerCheck.MATCH -> null
            SignerCheck.MISMATCH -> str(R.string.xb_bad_signature)
            SignerCheck.UNKNOWN -> str(R.string.audit_update_signature_unknown)
        }
    }

    /** Intent установки скачанного APK (через FileProvider). */
    private fun installIntent(app: Context, apk: File): Intent {
        val uri = FileProvider.getUriForFile(app, app.packageName + ".files", apk)
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Можно ли приложению запускать установку (Android 8+: «Установка неизвестных приложений»). */
    fun canInstall(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ctx.packageManager.canRequestPackageInstalls()

    /**
     * N-30: пользователь вернулся после выдачи разрешения — продолжаем установку сразу,
     * не заставляя искать уведомление. true — установка запущена.
     */
    fun resumePendingInstall(ctx: Context): Boolean {
        val path = Prefs.pendingApk.takeIf { it.isNotEmpty() } ?: return false
        val apk = File(path)
        if (!apk.isFile) { Prefs.pendingApk = ""; return false }
        if (!canInstall(ctx)) return false
        Prefs.pendingApk = ""
        val app = ctx.applicationContext
        return runCatching {
            app.startActivity(installIntent(app, apk))
            true
        }.onFailure { AppLog.w(TAG, "Продолжить установку не удалось: ${it.message}") }.getOrDefault(false)
    }

    /** Экран системного разрешения «Установка неизвестных приложений» для Grabbit. */
    fun installPermissionIntent(ctx: Context): Intent =
        Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /**
     * U4: файл готов. Уведомление «Обновление готово — Установить» показываем всегда: из фона
     * (Android 10+) запуск установщика запрещён и молча не сработал бы. Если пользователь
     * сейчас в приложении — открываем установку (или сначала экран разрешения) сразу.
     */
    private fun readyToInstall(app: Context, rel: Release, apk: File) {
        val allowed = canInstall(app)
        // N-30: если разрешения ещё нет — запоминаем файл, чтобы продолжить установку при возврате
        Prefs.pendingApk = if (allowed) "" else apk.absolutePath
        val target = if (allowed) installIntent(app, apk) else installPermissionIntent(app)
        runCatching {
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                    app, android.Manifest.permission.POST_NOTIFICATIONS,
                ) != PackageManager.PERMISSION_GRANTED
            ) return@runCatching
            val pi = PendingIntent.getActivity(
                app, UPDATE_NOTIF_ID, installIntent(app, apk),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val perm = if (!allowed) {
                PendingIntent.getActivity(
                    app, UPDATE_NOTIF_ID + 1, installPermissionIntent(app),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            } else null
            val n = NotificationCompat.Builder(app, Notifications.CH_DONE)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(app.getString(R.string.update_ready_title, rel.version))
                .setContentText(app.getString(if (allowed) R.string.update_ready_text else R.string.update_ready_need_permission))
                .setContentIntent(perm ?: pi)
                .setAutoCancel(true)
                .addAction(0, app.getString(R.string.update_ready_install), pi)
            if (perm != null) n.addAction(0, app.getString(R.string.update_ready_allow), perm)
            NotificationManagerCompat.from(app).notify(UPDATE_NOTIF_ID, n.build())
        }.onFailure { AppLog.w(TAG, "Уведомление об обновлении не показано: ${it.message}") }
        if (App.isForeground) {
            runCatching { app.startActivity(target) }
                .onFailure { AppLog.w(TAG, "Не удалось открыть установку: ${it.message}") }
        } else AppLog.i(TAG, "Приложение в фоне — установка ждёт нажатия на уведомление")
    }

    enum class SignerCheck { MATCH, MISMATCH, UNKNOWN }

    /** Сравнивает подпись скачанного APK с установленной версией (U4). */
    private fun checkSigner(app: Context, apk: File): SignerCheck = runCatching {
        val (installed, incoming) = readSigners(app.packageManager, app.packageName, apk.absolutePath)
        signerVerdict(installed, incoming).also { AppLog.i(TAG, "Подпись обновления: $it") }
    }.getOrElse { e ->
        AppLog.w(TAG, "Не удалось сверить подпись обновления: ${e.message}")
        SignerCheck.UNKNOWN
    }

    private fun readSigners(pm: PackageManager, pkg: String, apkPath: String): Pair<Set<String>, Set<String>> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val flag = PackageManager.GET_SIGNING_CERTIFICATES
            val mine = pm.getPackageInfo(pkg, flag).signingInfo
            val theirs = pm.getPackageArchiveInfo(apkPath, flag)?.signingInfo
            val installed = mine?.apkContentsSigners.orEmpty().map { sha256(it.toByteArray()) }.toSet()
            val history = theirs?.takeIf { !it.hasMultipleSigners() }?.signingCertificateHistory.orEmpty().toList()
            val incoming = (theirs?.apkContentsSigners.orEmpty().toList() + history).map { sha256(it.toByteArray()) }.toSet()
            return installed to incoming
        }
        @Suppress("DEPRECATION")
        val flag = PackageManager.GET_SIGNATURES
        @Suppress("DEPRECATION")
        val installed = pm.getPackageInfo(pkg, flag).signatures.orEmpty().map { sha256(it.toByteArray()) }.toSet()
        @Suppress("DEPRECATION")
        val incoming = pm.getPackageArchiveInfo(apkPath, flag)?.signatures.orEmpty().map { sha256(it.toByteArray()) }.toSet()
        return installed to incoming
    }

    /**
     * Вердикт по отпечаткам: обновление годится, если среди подписей APK (с историей ротации
     * ключа) есть все текущие подписи установленной версии. Не прочитали — не мешаем установке.
     */
    fun signerVerdict(installed: Set<String>, incoming: Set<String>): SignerCheck = when {
        installed.isEmpty() || incoming.isEmpty() -> SignerCheck.UNKNOWN
        incoming.containsAll(installed) -> SignerCheck.MATCH
        else -> SignerCheck.MISMATCH
    }

    private fun sha256(b: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    fun openPage(ctx: Context, rel: Release) {
        runCatching {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(rel.pageUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

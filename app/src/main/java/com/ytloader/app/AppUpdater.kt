package com.ytloader.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.launch

/** Проверка и установка новых версий приложения с GitHub Releases. */
object AppUpdater {
    private const val TAG = "AppUpdate"
    const val REPO = "adxptived/yt-downl"

    data class Release(
        val version: String,
        val notes: String,
        val apkUrl: String?,
        val pageUrl: String,
        /** SHA-256 файла из поля digest, которое GitHub считает для каждого файла релиза */
        val apkSha256: String? = null,
        /** Адрес файла через API — нужен для закрытого репозитория (скачивание с токеном) */
        val apkApiUrl: String? = null,
    )

    /**
     * Токен GitHub для закрытого репозитория. Хранится зашифрованным ключом из Android Keystore
     * (U4) в отдельном файле, который не попадает в резервные копии (см. backup_rules).
     * Открытый файл прошлых версий переносится при первом чтении.
     */
    private var tokenBox: Secrets.Box? = null

    fun init(ctx: Context) {
        tokenBox = Secrets.Box(
            enc = java.io.File(ctx.filesDir, "github_token.enc"),
            legacy = java.io.File(ctx.filesDir, "github_token"),
        )
    }

    var token: String
        get() = runCatching { tokenBox?.read() }.getOrNull().orEmpty()
        set(v) {
            tokenBox?.write(v)
        }

    private fun HttpURLConnection.auth() {
        val t = token
        if (t.isNotEmpty()) setRequestProperty("Authorization", "Bearer $t")
    }


    /** Возвращает новую версию, если она есть. Работает в фоне (сеть). */
    fun check(): Release? {
        fun open(withToken: Boolean) = (URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000; readTimeout = 8000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "Grabbit/${BuildConfig.VERSION_NAME}")
            if (withToken) auth()
        }
        var c = open(withToken = token.isNotEmpty())
        // открытый репозиторий: устаревший или чужой токен не должен мешать — пробуем без него
        if (token.isNotEmpty() && c.responseCode == 401) {
            AppLog.w(TAG, "Токен GitHub отклонён — проверяю без токена")
            c.disconnect()
            c = open(withToken = false)
        }
        when (c.responseCode) {
            200 -> {}
            401 -> error("Токен GitHub не подходит — проверьте его в настройках («О программе»)")
            // закрытый репозиторий без токена или ещё нет ни одного релиза
            // закрытый репозиторий или ещё нет ни одного релиза
            404 -> error(
                if (token.isEmpty()) "Репозиторий закрыт — укажите токен GitHub в настройках («О программе»)"
                else "Релизы недоступны (404): у токена нет доступа к репозиторию или релизов нет"
            )
            403, 429 -> error("GitHub временно ограничил запросы (${c.responseCode}) — попробуйте позже")
            else -> error("GitHub ответил ${c.responseCode}")
        }
        val j = JSONObject(c.inputStream.bufferedReader().readText())
        Prefs.lastAppUpdateCheck = System.currentTimeMillis()
        val version = j.optString("tag_name").removePrefix("v")
        AppLog.i(TAG, "Последняя версия на GitHub: $version, установлена ${BuildConfig.VERSION_NAME}")
        if (!isNewer(version, BuildConfig.VERSION_NAME)) return null

        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        val assets = j.optJSONArray("assets")
        var apk: org.json.JSONObject? = null
        var universal: org.json.JSONObject? = null
        if (assets != null) for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name")
            if (abi.isNotEmpty() && (name.endsWith("-$abi.apk") || name.contains("-$abi-"))) apk = a
            if (name.contains("universal")) universal = a
        }
        val notes = j.optString("body").substringBefore("### Какой файл скачать").trim()
        val chosen = apk ?: universal
        return Release(
            version, notes,
            apkUrl = chosen?.optString("browser_download_url")?.ifEmpty { null },
            pageUrl = j.optString("html_url"),
            apkSha256 = sha256FromDigest(chosen?.optString("digest")),
            apkApiUrl = chosen?.optString("url")?.ifEmpty { null },
        )
    }

    /** «sha256:abc…» → «abc…» */
    fun sha256FromDigest(digest: String?): String? =
        digest?.takeIf { it.startsWith("sha256:", ignoreCase = true) }
            ?.substringAfter(':')?.lowercase()?.takeIf { it.length == 64 && it.all { c -> c in "0123456789abcdef" } }


    fun isNewer(remote: String, local: String): Boolean {
        val r = remote.split('.').map { it.toIntOrNull() ?: 0 }
        val l = local.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(r.size, l.size)) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    /**
     * Скачивает APK с прогрессом в уведомлении, проверяет контрольную сумму и открывает установку.
     * Открытый репозиторий — по прямой ссылке, закрытый — через API с токеном.
     */
    fun downloadAndInstall(ctx: Context, rel: Release) {
        val app = ctx.applicationContext
        when {
            token.isNotEmpty() && rel.apkApiUrl != null -> download(app, rel, rel.apkApiUrl, viaApi = true)
            rel.apkUrl != null -> download(app, rel, rel.apkUrl, viaApi = false)
            else -> openPage(ctx, rel)
        }
    }

    /**
     * Файл закрытого релиза: запрос к API с токеном отвечает переадресацией на временную
     * ссылку хранилища, которую открываем уже без токена (иначе хранилище отклонит запрос).
     */
    private fun download(app: Context, rel: Release, url: String, viaApi: Boolean) {
        val nm = androidx.core.app.NotificationManagerCompat.from(app)
        val nid = 7
        fun progress(text: String, pct: Int) = runCatching {
            // Android 13+: без разрешения на уведомления прогресс не показываем (а не падаем)
            if (android.os.Build.VERSION.SDK_INT >= 33 && androidx.core.content.ContextCompat.checkSelfPermission(
                    app, android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) return@runCatching
            nm.notify(nid, androidx.core.app.NotificationCompat.Builder(app, Notifications.CH_PROGRESS)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle("Grabbit ${rel.version}")
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .setProgress(100, pct.coerceIn(0, 100), pct < 0)
                .build())
        }
        App.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val dir = java.io.File(app.cacheDir, "updates").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val out = java.io.File(dir, "Grabbit-${rel.version}.apk")
            try {
                AppLog.i(TAG, "Скачиваю обновление ${rel.version}" + if (viaApi) " (с токеном)" else "")
                progress("Скачиваю обновление…", -1)
                var c = URL(url).openConnection() as HttpURLConnection
                c.instanceFollowRedirects = false
                c.connectTimeout = 15_000; c.readTimeout = 30_000
                c.setRequestProperty("User-Agent", "Grabbit/${BuildConfig.VERSION_NAME}")
                if (viaApi) {
                    c.setRequestProperty("Accept", "application/octet-stream")
                    c.auth()
                }
                // переадресация на хранилище файлов — туда идём уже без токена
                var hops = 0
                while (c.responseCode in 300..399 && hops++ < 5) {
                    val loc = c.getHeaderField("Location") ?: error("GitHub не дал ссылку на файл")
                    c.disconnect()
                    c = URL(loc).openConnection() as HttpURLConnection
                    c.instanceFollowRedirects = false
                    c.connectTimeout = 15_000; c.readTimeout = 30_000
                    c.setRequestProperty("User-Agent", "Grabbit/${BuildConfig.VERSION_NAME}")
                }
                if (c.responseCode != 200) error("GitHub ответил ${c.responseCode}")
                val total = c.contentLengthLong
                val md = java.security.MessageDigest.getInstance("SHA-256")
                c.inputStream.use { input ->
                    out.outputStream().use { o ->
                        val buf = ByteArray(1 shl 16)
                        var done = 0L
                        var lastPct = -1
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            o.write(buf, 0, n)
                            md.update(buf, 0, n)
                            done += n
                            val pct = if (total > 0) (done * 100 / total).toInt() else -1
                            if (pct != lastPct) { lastPct = pct; progress("Скачиваю обновление… $pct%", pct) }
                        }
                    }
                }
                val actual = md.digest().joinToString("") { "%02x".format(it) }
                val expected = rel.apkSha256
                if (expected != null && expected != actual) {
                    out.delete()
                    error("контрольная сумма не совпала — файл повреждён")
                }
                AppLog.i(TAG, "Обновление скачано" + if (expected != null) ", контрольная сумма совпала" else "")
                // U4: тем же ключом, что и установленная версия (или его преемником по ротации)?
                // Иначе Android откажет с невнятным «Приложение не установлено».
                val sig = checkSigner(app, out)
                if (sig == SignerCheck.MISMATCH) {
                    out.delete()
                    error("файл подписан другим ключом — установить его поверх этой версии нельзя")
                }
                nm.cancel(nid)
                readyToInstall(app, rel, out)
            } catch (e: Exception) {
                out.delete()
                AppLog.e(TAG, "Не удалось скачать обновление", e)
                progress("Не удалось скачать обновление: ${e.message?.take(80)}", 0)
            }
        }
    }

    /** Intent установки скачанного APK (через FileProvider). */
    private fun installIntent(app: Context, apk: java.io.File): Intent {
        val uri = androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", apk)
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Можно ли приложению запускать установку (Android 8+: «Установка неизвестных приложений»). */
    fun canInstall(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ctx.packageManager.canRequestPackageInstalls()

    /** Экран системного разрешения «Установка неизвестных приложений» для Grabbit. */
    fun installPermissionIntent(ctx: Context): Intent =
        Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /**
     * U4: файл готов. Уведомление «Обновление готово — Установить» показываем всегда: из фона
     * (Android 10+) запуск установщика запрещён и молча не сработал бы. Если пользователь
     * сейчас в приложении — открываем установку (или сначала экран разрешения) сразу.
     */
    private fun readyToInstall(app: Context, rel: Release, apk: java.io.File) {
        val allowed = canInstall(app)
        val target = if (allowed) installIntent(app, apk) else installPermissionIntent(app)
        runCatching {
            val pi = android.app.PendingIntent.getActivity(
                app, 7, installIntent(app, apk),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            )
            val n = androidx.core.app.NotificationCompat.Builder(app, Notifications.CH_DONE)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(app.getString(R.string.update_ready_title, rel.version))
                .setContentText(app.getString(if (allowed) R.string.update_ready_text else R.string.update_ready_need_permission))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .addAction(0, app.getString(R.string.update_ready_install), pi)
            if (!allowed) {
                val perm = android.app.PendingIntent.getActivity(
                    app, 8, installPermissionIntent(app),
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
                )
                n.addAction(0, app.getString(R.string.update_ready_allow), perm)
            }
            if (Build.VERSION.SDK_INT < 33 || androidx.core.content.ContextCompat.checkSelfPermission(
                    app, android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
            ) androidx.core.app.NotificationManagerCompat.from(app).notify(7, n.build())
        }.onFailure { AppLog.w(TAG, "Уведомление об обновлении не показано: ${it.message}") }
        if (App.isForeground) {
            runCatching { app.startActivity(target) }
                .onFailure { AppLog.w(TAG, "Не удалось открыть установку: ${it.message}") }
        } else AppLog.i(TAG, "Приложение в фоне — установка ждёт нажатия на уведомление")
    }

    enum class SignerCheck { MATCH, MISMATCH, UNKNOWN }

    /** Сравнивает подпись скачанного APK с установленной версией (U4). */
    private fun checkSigner(app: Context, apk: java.io.File): SignerCheck = try {
        val pm = app.packageManager
        val installed: Set<String>
        val incoming: Set<String>
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val flag = android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
            val mine = pm.getPackageInfo(app.packageName, flag).signingInfo
            val theirs = pm.getPackageArchiveInfo(apk.absolutePath, flag)?.signingInfo
            installed = mine?.apkContentsSigners.orEmpty().map { sha256(it.toByteArray()) }.toSet()
            incoming = if (theirs == null) emptySet() else (
                theirs.apkContentsSigners.orEmpty().toList() +
                    (if (!theirs.hasMultipleSigners()) theirs.signingCertificateHistory.orEmpty().toList() else emptyList())
                ).map { sha256(it.toByteArray()) }.toSet()
        } else {
            @Suppress("DEPRECATION")
            val flag = android.content.pm.PackageManager.GET_SIGNATURES
            @Suppress("DEPRECATION")
            installed = pm.getPackageInfo(app.packageName, flag).signatures.orEmpty().map { sha256(it.toByteArray()) }.toSet()
            @Suppress("DEPRECATION")
            incoming = pm.getPackageArchiveInfo(apk.absolutePath, flag)?.signatures.orEmpty().map { sha256(it.toByteArray()) }.toSet()
        }
        signerVerdict(installed, incoming).also { AppLog.i(TAG, "Подпись обновления: $it") }
    } catch (e: Exception) {
        AppLog.w(TAG, "Не удалось сверить подпись обновления: ${e.message}")
        SignerCheck.UNKNOWN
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
        java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    fun openPage(ctx: Context, rel: Release) {
        runCatching {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(rel.pageUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

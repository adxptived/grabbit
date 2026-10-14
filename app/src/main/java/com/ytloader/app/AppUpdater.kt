package com.ytloader.app

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat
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
     * Токен GitHub для закрытого репозитория. Лежит в отдельном файле, который
     * не попадает в резервные копии (см. backup_rules), а не в общих настройках.
     */
    private var tokenFile: java.io.File? = null

    fun init(ctx: Context) {
        tokenFile = java.io.File(ctx.filesDir, "github_token")
    }

    var token: String
        get() = runCatching { tokenFile?.readText()?.trim() }.getOrNull().orEmpty()
        set(v) {
            val f = tokenFile ?: return
            if (v.isBlank()) f.delete() else f.writeText(v.trim())
        }

    private fun HttpURLConnection.auth() {
        val t = token
        if (t.isNotEmpty()) setRequestProperty("Authorization", "Bearer $t")
    }

    /** Приёмник текущей загрузки обновления — один на приложение. */
    @Volatile private var receiver: BroadcastReceiver? = null

    /** Возвращает новую версию, если она есть. Работает в фоне (сеть). */
    fun check(): Release? {
        val c = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 8000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "Grabbit/${BuildConfig.VERSION_NAME}")
        c.auth()
        when (c.responseCode) {
            200 -> {}
            401 -> error("Токен GitHub не подходит — проверьте его в настройках («О программе»)")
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

    private fun sha256(input: java.io.InputStream): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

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

    /** Скачивает APK и по завершении открывает установку. */
    fun downloadAndInstall(ctx: Context, rel: Release) {
        // закрытый репозиторий: системный загрузчик не умеет авторизацию — качаем сами
        if (token.isNotEmpty() && rel.apkApiUrl != null) {
            downloadPrivate(ctx.applicationContext, rel, rel.apkApiUrl)
            return
        }
        val url = rel.apkUrl ?: run { openPage(ctx, rel); return }
        val app = ctx.applicationContext
        val dm = app.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val name = "Grabbit-${rel.version}.apk"
        val req = DownloadManager.Request(Uri.parse(url))
            .setTitle("Grabbit ${rel.version}")
            .setDescription("Обновление приложения")
            .setMimeType("application/vnd.android.package-archive")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(app, Environment.DIRECTORY_DOWNLOADS, name)
        app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.resolve(name)?.delete()
        val id = dm.enqueue(req)
        AppLog.i(TAG, "Скачиваю обновление ${rel.version}: $url")

        // прошлая загрузка обновления так и не завершилась — её приёмник больше не нужен
        receiver?.let { old -> runCatching { app.unregisterReceiver(old) } }
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) != id) return
                runCatching { app.unregisterReceiver(this) }
                if (receiver === this) receiver = null
                if (!isSuccessful(dm, id)) {
                    AppLog.e(TAG, "Обновление не скачалось")
                    return
                }
                val uri = dm.getUriForDownloadedFile(id) ?: run {
                    AppLog.e(TAG, "Обновление не скачалось: файл не найден")
                    return
                }
                // хэш считаем не на главном потоке: APK весит десятки мегабайт
                val pending = goAsync()
                Thread {
                    try {
                        val expected = rel.apkSha256
                        if (expected != null) {
                            val actual = app.contentResolver.openInputStream(uri)?.use(::sha256)
                            if (actual != expected) {
                                AppLog.e(TAG, "Контрольная сумма обновления не совпала: ожидалось $expected, получено $actual — установка отменена")
                                runCatching { dm.remove(id) }
                                return@Thread
                            }
                            AppLog.i(TAG, "Контрольная сумма обновления совпала")
                        } else {
                            AppLog.w(TAG, "В релизе нет контрольной суммы файла — проверка пропущена")
                        }
                        AppLog.i(TAG, "Обновление скачано, открываю установку")
                        val install = Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri, "application/vnd.android.package-archive")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { app.startActivity(install) }.onFailure { AppLog.e(TAG, "Не удалось открыть установщик", it) }
                    } catch (e: Exception) {
                        AppLog.e(TAG, "Ошибка проверки обновления", e)
                    } finally {
                        pending.finish()
                    }
                }.start()
            }
        }
        receiver = r
        // системный DownloadManager шлёт событие от другого процесса — приёмник должен быть доступен извне;
        // чужие события отсекаются по id загрузки, а файл берётся только у DownloadManager
        ContextCompat.registerReceiver(
            app, r, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), ContextCompat.RECEIVER_EXPORTED
        )
    }

    private fun isSuccessful(dm: DownloadManager, id: Long): Boolean =
        runCatching {
            dm.query(DownloadManager.Query().setFilterById(id))?.use { cur ->
                cur.moveToFirst() &&
                    cur.getInt(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) == DownloadManager.STATUS_SUCCESSFUL
            } ?: false
        }.getOrDefault(false)

    /**
     * Файл закрытого релиза: запрос к API с токеном отвечает переадресацией на временную
     * ссылку хранилища, которую открываем уже без токена (иначе хранилище отклонит запрос).
     */
    private fun downloadPrivate(app: Context, rel: Release, apiUrl: String) {
        val nm = androidx.core.app.NotificationManagerCompat.from(app)
        val nid = 7
        fun progress(text: String, pct: Int) = runCatching {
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
                AppLog.i(TAG, "Скачиваю обновление ${rel.version} (закрытый репозиторий)")
                progress("Скачиваю обновление…", -1)
                var c = URL(apiUrl).openConnection() as HttpURLConnection
                c.instanceFollowRedirects = false
                c.connectTimeout = 15_000; c.readTimeout = 30_000
                c.setRequestProperty("Accept", "application/octet-stream")
                c.setRequestProperty("User-Agent", "Grabbit/${BuildConfig.VERSION_NAME}")
                c.auth()
                if (c.responseCode in 300..399) {
                    val loc = c.getHeaderField("Location") ?: error("GitHub не дал ссылку на файл")
                    c.disconnect()
                    c = URL(loc).openConnection() as HttpURLConnection
                    c.connectTimeout = 15_000; c.readTimeout = 30_000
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
                nm.cancel(nid)
                AppLog.i(TAG, "Обновление скачано" + if (expected != null) ", контрольная сумма совпала" else "")
                val uri = androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", out)
                app.startActivity(
                    Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: Exception) {
                out.delete()
                AppLog.e(TAG, "Не удалось скачать обновление", e)
                progress("Не удалось скачать обновление: ${e.message?.take(80)}", 0)
            }
        }
    }

    fun openPage(ctx: Context, rel: Release) {
        runCatching {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(rel.pageUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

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
    )

    /** Приёмник текущей загрузки обновления — один на приложение. */
    @Volatile private var receiver: BroadcastReceiver? = null

    /** Возвращает новую версию, если она есть. Работает в фоне (сеть). */
    fun check(): Release? {
        val c = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 8000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "Grabbit/${BuildConfig.VERSION_NAME}")
        when (c.responseCode) {
            200 -> {}
            // закрытый репозиторий или ещё нет ни одного релиза
            404 -> error("Релизы недоступны (GitHub ответил 404): репозиторий закрыт или релизов нет")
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
        var apk: Pair<String, String?>? = null
        var universal: Pair<String, String?>? = null
        if (assets != null) for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name")
            val url = a.optString("browser_download_url")
            val sha = sha256FromDigest(a.optString("digest"))
            if (abi.isNotEmpty() && (name.endsWith("-$abi.apk") || name.contains("-$abi-"))) apk = url to sha
            if (name.contains("universal")) universal = url to sha
        }
        val notes = j.optString("body").substringBefore("### Какой файл скачать").trim()
        val chosen = apk ?: universal
        return Release(version, notes, chosen?.first, j.optString("html_url"), chosen?.second)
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

    /** Скачивает APK системным загрузчиком и по завершении открывает установку. */
    fun downloadAndInstall(ctx: Context, rel: Release) {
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

    fun openPage(ctx: Context, rel: Release) {
        runCatching {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(rel.pageUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

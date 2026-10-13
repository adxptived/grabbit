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

    data class Release(val version: String, val notes: String, val apkUrl: String?, val pageUrl: String)

    /** Возвращает новую версию, если она есть. Работает в фоне (сеть). */
    fun check(): Release? {
        val c = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 8000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "YTLoader/${BuildConfig.VERSION_NAME}")
        if (c.responseCode != 200) error("GitHub ответил ${c.responseCode}")
        val j = JSONObject(c.inputStream.bufferedReader().readText())
        Prefs.lastAppUpdateCheck = System.currentTimeMillis()
        val version = j.optString("tag_name").removePrefix("v")
        AppLog.i(TAG, "Последняя версия на GitHub: $version, установлена ${BuildConfig.VERSION_NAME}")
        if (!isNewer(version, BuildConfig.VERSION_NAME)) return null

        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        val assets = j.optJSONArray("assets")
        var apk: String? = null
        var universal: String? = null
        if (assets != null) for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name")
            val url = a.optString("browser_download_url")
            if (abi.isNotEmpty() && (name.endsWith("-$abi.apk") || name.contains("-$abi-"))) apk = url
            if (name.contains("universal")) universal = url
        }
        val notes = j.optString("body").substringBefore("### Какой файл скачать").trim()
        return Release(version, notes, apk ?: universal, j.optString("html_url"))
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
        val name = "YTLoader-${rel.version}.apk"
        val req = DownloadManager.Request(Uri.parse(url))
            .setTitle("YT Loader ${rel.version}")
            .setDescription("Обновление приложения")
            .setMimeType("application/vnd.android.package-archive")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(app, Environment.DIRECTORY_DOWNLOADS, name)
        app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.resolve(name)?.delete()
        val id = dm.enqueue(req)
        AppLog.i(TAG, "Скачиваю обновление ${rel.version}: $url")

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) != id) return
                runCatching { app.unregisterReceiver(this) }
                val uri = dm.getUriForDownloadedFile(id)
                if (uri == null) {
                    AppLog.e(TAG, "Обновление не скачалось")
                    return
                }
                AppLog.i(TAG, "Обновление скачано, открываю установку")
                val install = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { app.startActivity(install) }.onFailure { AppLog.e(TAG, "Не удалось открыть установщик", it) }
            }
        }
        ContextCompat.registerReceiver(
            app, receiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), ContextCompat.RECEIVER_EXPORTED
        )
    }

    fun openPage(ctx: Context, rel: Release) {
        runCatching {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(rel.pageUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

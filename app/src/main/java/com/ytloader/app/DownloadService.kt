package com.ytloader.app

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

/** Фоновый сервис: качает задачи из очереди по одной, показывает уведомление. */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var worker: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotify = 0L
    private var lastUi = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat(Notifications.progress(this, "Подготовка…", "", 0, 0))
        if (worker?.isActive != true) {
            worker = scope.launch {
                acquireWakeLock()
                try {
                    runQueue()
                } finally {
                    releaseWakeLock()
                    ServiceCompat.stopForeground(this@DownloadService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(n: android.app.Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        ServiceCompat.startForeground(this, Notifications.ID_PROGRESS, n, type)
    }

    private suspend fun runQueue() {
        try {
            Engine.awaitReady()
        } catch (e: Exception) {
            AppLog.e(TAG, "Движок не готов", e)
            DownloadRepo.tasks.value.filter { it.status == Status.QUEUED }.forEach { t ->
                DownloadRepo.update(t.id) { it.copy(status = Status.ERROR, message = "Движок не запустился", error = e.message) }
            }
            return
        }
        while (true) {
            val task = DownloadRepo.nextQueued() ?: break
            runTask(task)
        }
    }

    private fun runTask(task: DownloadTask) {
        val id = task.id
        val dir = File(cacheDir, "dl/$id").apply { deleteRecursively(); mkdirs() }
        DownloadRepo.update(id) { it.copy(status = Status.RUNNING, message = "Подключаюсь…", progress = 0f) }
        notifyProgress(task.title, "Подключаюсь…", 0, force = true)
        AppLog.i(TAG, "Старт: «${task.title}» [${task.quality}] ${task.url}")
        AppLog.d(TAG, "Формат: ${task.selector}")

        val req = buildRequest(task, dir)
        val started = System.currentTimeMillis()
        try {
            val resp = YoutubeDL.getInstance().execute(req, processId = id, callback = { p: Float, eta: Long, line: String ->
                onProgress(task, p, eta, line)
            })
            if (resp.err.isNotBlank()) AppLog.d(TAG, "stderr: ${resp.err.takeLast(4000)}")

            if (DownloadRepo.get(id)?.status == Status.CANCELED) return

            val file = dir.walkTopDown()
                .filter { it.isFile && it.extension.lowercase() !in TEMP_EXT }
                .maxByOrNull { it.length() }
                ?: error("Файл не найден после загрузки")

            DownloadRepo.update(id) { it.copy(message = "Сохраняю…", progress = 100f) }
            notifyProgress(task.title, "Сохраняю в «Загрузки»…", 100, force = true)
            val saved = Saver.save(this, file)
            val sec = (System.currentTimeMillis() - started) / 1000
            AppLog.i(TAG, "Готово за ${sec} с: ${saved.path} (${Formats.sizeText(file.length())})")

            DownloadRepo.update(id) {
                it.copy(
                    status = Status.DONE, progress = 100f, message = "Готово · ${Formats.sizeText(file.length()) ?: ""}",
                    resultUri = saved.uri.toString(), mime = saved.mime, savedPath = saved.path, speed = ""
                )
            }
            DownloadRepo.get(id)?.let { Notifications.done(this, it, true) }
        } catch (e: Throwable) {
            if (DownloadRepo.get(id)?.status == Status.CANCELED) {
                AppLog.i(TAG, "Прервано пользователем: «${task.title}»")
                return
            }
            val msg = humanError(e.message ?: e.toString())
            AppLog.e(TAG, "Ошибка загрузки «${task.title}»: ${e.message}", e)
            DownloadRepo.update(id) { it.copy(status = Status.ERROR, message = msg, error = e.message ?: e.toString(), speed = "") }
            DownloadRepo.get(id)?.let { Notifications.done(this, it, false) }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun buildRequest(task: DownloadTask, dir: File) = YoutubeDLRequest(task.url).apply {
        addOption("-f", task.selector)
        addOption("-o", dir.absolutePath + "/%(title).120B [%(id)s].%(ext)s")
        addOption("--no-playlist")
        addOption("--no-mtime")
        addOption("--no-part")
        addOption("-N", Prefs.fragments.toString())
        if (Prefs.rateLimit != "0") addOption("-r", Prefs.rateLimit)

        if (task.audioOnly) {
            addOption("-x")
            addOption("--audio-format", Prefs.audioFormat)
            addOption("--audio-quality", "0")
        } else {
            addOption("--merge-output-format", Prefs.container)
            if (Prefs.subtitles) {
                addOption("--write-subs")
                addOption("--sub-langs", Prefs.subLangs)
                addOption("--embed-subs")
            }
        }
        if (Prefs.embedThumbnail && Prefs.audioFormat != "opus") {
            addOption("--embed-thumbnail")
            addOption("--convert-thumbnails", "jpg")
        }
        if (Prefs.embedMetadata) addOption("--embed-metadata")
        if (Prefs.sponsorBlock && task.platform == "YouTube") addOption("--sponsorblock-remove", "sponsor,selfpromo")
        Engine.applyCommon(this)
    }

    private fun onProgress(task: DownloadTask, p: Float, eta: Long, line: String) {
        if (line.isNotBlank() && !line.startsWith("[download]")) AppLog.d(TAG, line)
        val now = System.currentTimeMillis()
        if (now - lastUi < 400 && p < 100f) return
        lastUi = now

        val speed = SPEED_RE.find(line)?.groupValues?.get(1).orEmpty()
        val stage = when {
            line.startsWith("[Merger]") -> "Склеиваю видео и звук…"
            line.startsWith("[ExtractAudio]") -> "Конвертирую звук…"
            line.startsWith("[EmbedThumbnail]") || line.startsWith("[ThumbnailsConvertor]") -> "Добавляю обложку…"
            line.startsWith("[EmbedSubtitle]") -> "Добавляю субтитры…"
            line.startsWith("[SponsorBlock]") || line.startsWith("[ModifyChapters]") -> "Вырезаю рекламу…"
            line.startsWith("[Metadata]") -> "Записываю метаданные…"
            else -> null
        }
        val pct = p.coerceIn(0f, 100f)
        val msg = stage ?: if (pct > 0) buildString {
            append("%.1f%%".format(pct))
            if (speed.isNotEmpty()) append(" · ").append(speed)
            if (eta > 0) append(" · ").append(etaText(eta))
        } else "Подключаюсь…"

        DownloadRepo.update(task.id) { t ->
            if (t.status != Status.RUNNING) t
            else t.copy(progress = if (stage == null) pct else t.progress, speed = speed, eta = eta, message = msg)
        }
        notifyProgress(task.title, msg, pct.toInt())
    }

    private fun notifyProgress(title: String, text: String, percent: Int, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotify < 1000) return
        lastNotify = now
        val queued = (DownloadRepo.activeCount() - 1).coerceAtLeast(0)
        try {
            NotificationManagerCompat.from(this)
                .notify(Notifications.ID_PROGRESS, Notifications.progress(this, title, text, percent, queued))
        } catch (_: SecurityException) {
        }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "YTLoader:download").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
    }

    override fun onDestroy() {
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "Download"
        private val TEMP_EXT = setOf("part", "ytdl", "jpg", "jpeg", "webp", "png", "vtt", "srt", "ass", "json", "temp")
        private val SPEED_RE = Regex("at\\s+~?\\s*([\\d.]+\\s*[KMG]?i?B/s)")

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java))
        }

        fun etaText(sec: Long): String = when {
            sec <= 0 -> ""
            sec < 60 -> "${sec} с"
            sec < 3600 -> "${sec / 60} мин ${sec % 60} с"
            else -> "${sec / 3600} ч ${(sec % 3600) / 60} мин"
        }

        /** Понятное объяснение частых ошибок yt-dlp. */
        fun humanError(raw: String): String {
            val r = raw.lowercase()
            return when {
                "sign in to confirm" in r || "confirm you’re not a bot" in r || "confirm you're not a bot" in r ->
                    "YouTube просит вход. Добавьте cookies в настройках или обновите движок"
                "private video" in r -> "Видео приватное"
                "subscriber" in r && "only" in r -> "Только для подписчиков — нужны cookies аккаунта"
                "members-only" in r || "join this channel" in r -> "Только для спонсоров канала"
                "age" in r && ("restricted" in r || "confirm your age" in r) -> "Ограничение по возрасту — нужны cookies"
                "drm" in r -> "Видео защищено DRM, скачать нельзя"
                "unsupported url" in r -> "Сайт не поддерживается"
                "http error 403" in r -> "Доступ запрещён (403). Обновите движок yt-dlp"
                "http error 404" in r || "not found" in r -> "Видео не найдено (404)"
                "unable to resolve host" in r || "network is unreachable" in r || "timed out" in r -> "Нет соединения с интернетом"
                "no space left" in r -> "Недостаточно места на телефоне"
                "requested format is not available" in r -> "Выбранное качество недоступно"
                else -> "Ошибка: " + raw.lineSequence().lastOrNull { it.contains("ERROR", true) }
                    ?.substringAfter("ERROR:")?.trim()?.take(160).orEmpty().ifEmpty { raw.take(160) }
            }
        }
    }
}

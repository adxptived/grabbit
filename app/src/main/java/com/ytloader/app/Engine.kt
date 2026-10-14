package com.ytloader.app

import android.content.Context
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.YoutubeDLResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock

/** Запуск yt-dlp/ffmpeg, обновление и общие параметры запросов. */
object Engine {
    sealed interface State {
        data object Loading : State
        data object Updating : State
        data class Ready(val version: String) : State
        data class Failed(val error: String) : State
    }

    /** Удалось ли запустить aria2c (многопоточный загрузчик). */
    @Volatile var aria2Ready = false
        private set

    private val _state = MutableStateFlow<State>(State.Loading)
    val state = _state.asStateFlow()

    /** Завершается, когда движок распакован и готов к работе (обновление идёт отдельно, в фоне). */
    private val initialized = CompletableDeferred<Unit>()

    /**
     * Запуски yt-dlp берут «чтение», обновление — «запись»: файл yt-dlp нельзя
     * заменять, пока Python читает из него модули.
     */
    private val lock = ReentrantReadWriteLock()

    private const val DAY_MS = 24 * 60 * 60 * 1000L

    fun start(ctx: Context, scope: CoroutineScope) = scope.launch(Dispatchers.IO) {
        val app = ctx.applicationContext
        try {
            val t = System.currentTimeMillis()
            YoutubeDL.getInstance().init(app)
            FFmpeg.getInstance().init(app)
            aria2Ready = try {
                Aria2c.getInstance().init(app); true
            } catch (e: Throwable) {
                AppLog.w("Engine", "aria2c недоступен, будет стандартный загрузчик: ${e.message}"); false
            }
            AppLog.i("Engine", "Движок запущен за ${System.currentTimeMillis() - t} мс")
        } catch (e: Throwable) {
            AppLog.e("Engine", "Не удалось запустить движок", e)
            _state.value = State.Failed(e.message ?: e.toString())
            initialized.completeExceptionally(IllegalStateException("Движок не запустился: ${e.message}", e))
            return@launch
        }

        // Движок готов сразу: карточки видео и загрузки не ждут проверки обновлений
        _state.value = State.Ready(readVersion(app))
        initialized.complete(Unit)
        AppLog.i("Engine", "yt-dlp ${Prefs.ytdlpVersion}")
        if (isOutdated()) AppLog.w("Engine", "yt-dlp устарел: ${Prefs.ytdlpVersion}")

        // устаревший движок обновляем всегда (YouTube отвечает 403 на старые версии)
        if (Prefs.autoUpdate && (isOutdated() || System.currentTimeMillis() - Prefs.lastUpdate > DAY_MS)) {
            backgroundUpdate(app)
        }
    }

    /** Фоновое обновление: ждёт момента, когда yt-dlp ничем не занят. */
    private suspend fun backgroundUpdate(app: Context) {
        repeat(20) { attempt ->
            try {
                update(app, waitMs = 0)
                return
            } catch (e: BusyException) {
                if (attempt == 0) AppLog.i("Engine", "Обновление yt-dlp отложено: идёт загрузка")
                delay(60_000)
            } catch (e: Throwable) {
                AppLog.w("Engine", "Автообновление не удалось: ${e.message}")
                return
            }
        }
    }

    private fun readVersion(ctx: Context): String {
        val v = runCatching { YoutubeDL.getInstance().version(ctx) }.getOrNull().orEmpty()
        if (v.isNotEmpty()) Prefs.ytdlpVersion = v
        return v
    }

    /** Дата сборки yt-dlp из версии вида 2025.11.12. */
    fun versionAgeDays(): Long? = versionAgeDays(Prefs.ytdlpVersion, System.currentTimeMillis())

    fun versionAgeDays(version: String, now: Long): Long? {
        val m = Regex("^(\\d{4})\\.(\\d{1,2})\\.(\\d{1,2})").find(version) ?: return null
        val cal = java.util.Calendar.getInstance().apply {
            clear(); set(m.groupValues[1].toInt(), m.groupValues[2].toInt() - 1, m.groupValues[3].toInt())
        }
        return (now - cal.timeInMillis) / DAY_MS
    }

    /** Версия yt-dlp не старше [min] (формат ГГГГ.ММ.ДД) — для опций, которых нет в старых версиях. */
    fun atLeast(min: String): Boolean = versionAtLeast(Prefs.ytdlpVersion, min)

    fun versionAtLeast(version: String, min: String): Boolean {
        fun parts(v: String) = Regex("^(\\d{4})\\.(\\d{1,2})\\.(\\d{1,2})").find(v)?.groupValues?.drop(1)?.map { it.toInt() }
        val a = parts(version) ?: return false
        val b = parts(min) ?: return false
        for (i in 0..2) if (a[i] != b[i]) return a[i] > b[i]
        return true
    }

    /** yt-dlp старше 90 дней — сам yt-dlp считает такую версию устаревшей. */
    fun isOutdated(): Boolean {
        // успешная проверка за последние сутки = это и есть последняя версия
        if (System.currentTimeMillis() - Prefs.lastUpdate < DAY_MS) return false
        return (versionAgeDays() ?: 0) > 90
    }

    class BusyException : IllegalStateException("Идёт загрузка — обновите yt-dlp, когда она закончится")

    /**
     * Обновление с повторами: сеть на телефоне (особенно с VPN) часто обрывается.
     * [waitMs] — сколько ждать, пока завершатся текущие запуски yt-dlp.
     */
    fun update(ctx: Context, waitMs: Long = 20_000): String {
        if (!lock.writeLock().tryLock(waitMs, TimeUnit.MILLISECONDS)) throw BusyException()
        try {
            var last: Throwable? = null
            for (attempt in 1..3) {
                try {
                    return updateOnce(ctx)
                } catch (e: Throwable) {
                    last = e
                    AppLog.w("Engine", "Попытка обновления $attempt из 3 не удалась: ${e.cause?.message ?: e.message}")
                    if (attempt < 3) Thread.sleep(attempt * 3000L)
                }
            }
            throw last ?: IllegalStateException("Не удалось обновить yt-dlp")
        } finally {
            lock.writeLock().unlock()
        }
    }

    private fun updateOnce(ctx: Context): String {
        val prev = _state.value
        _state.value = State.Updating
        AppLog.i("Engine", "Проверяю обновления yt-dlp…")
        return try {
            val status = YoutubeDL.getInstance().updateYoutubeDL(ctx, YoutubeDL.UpdateChannel.STABLE)
            Prefs.lastUpdate = System.currentTimeMillis()
            val v = readVersion(ctx)
            val text = when (status?.name) {
                "DONE" -> "yt-dlp обновлён до $v"
                "ALREADY_UP_TO_DATE" -> "Уже последняя версия ($v)"
                else -> "Готово ($v)"
            }
            AppLog.i("Engine", text)
            _state.value = State.Ready(v)
            text
        } catch (e: Throwable) {
            AppLog.e("Engine", "Ошибка обновления yt-dlp", e)
            _state.value = if (prev is State.Ready) prev else State.Ready(Prefs.ytdlpVersion)
            throw e
        }
    }

    suspend fun awaitReady() = initialized.await()

    /** Запуск yt-dlp; во время обновления ждёт его окончания. */
    fun execute(
        req: YoutubeDLRequest,
        processId: String? = null,
        callback: ((Float, Long, String) -> Unit)? = null,
    ): YoutubeDLResponse {
        lock.readLock().lock()
        try {
            return YoutubeDL.getInstance().execute(req, processId, callback)
        } finally {
            lock.readLock().unlock()
        }
    }

    /** Клиенты YouTube, которые пробуем по очереди при ошибке 403. "" — выбор yt-dlp по умолчанию. */
    private val YT_CLIENTS = listOf("", "tv", "android_vr", "web_safari", "mweb", "tv_simply", "web_embedded", "ios")

    /** Сначала — клиент, который сработал в прошлый раз. */
    fun ytClientOrder(): List<String> {
        val saved = Prefs.ytClient
        return listOf(saved) + YT_CLIENTS.filter { it != saved }
    }

    fun ytExtractorArgs(client: String): String =
        "youtube:skip=translated_subs" + if (client.isNotEmpty()) ";player_client=$client" else ""

    /** Параметры, общие для получения информации и загрузки. */
    fun applyCommon(req: YoutubeDLRequest) {
        val cookies = Prefs.cookiesFile()
        if (cookies.exists() && cookies.length() > 0) req.addOption("--cookies", cookies.absolutePath)
        req.addOption("--retries", Prefs.retries)
        req.addOption("--extractor-retries", "3")
        req.addOption("--no-warnings")
        // постоянный кэш yt-dlp (расшифровка подписей плеера YouTube и т.п.):
        // без него каждый запрос заново скачивает и разбирает JS плеера
        cacheDir?.let { req.addOption("--cache-dir", it.absolutePath) }
        if (Prefs.forceIpv4) req.addOption("--force-ipv4")
        // доп. аргументы разбирает сам yt-dlp как файл настроек: кавычки и значения
        // вида «-live_chat» обрабатываются так же, как в командной строке
        extraConfig()?.let { req.addOption("--config-locations", it.absolutePath) }
    }

    private var extraFile: File? = null
    private var extraWritten: String? = null
    private var cacheDir: File? = null

    fun initFiles(ctx: Context) {
        extraFile = File(ctx.filesDir, "yt-dlp-extra.conf")
        cacheDir = File(ctx.noBackupFilesDir, "yt-dlp-cache").apply { mkdirs() }
    }

    @Synchronized
    private fun extraConfig(): File? {
        val f = extraFile ?: return null
        val args = Prefs.extraArgs.trim()
        if (args.isEmpty()) return null
        if (args != extraWritten || !f.exists()) {
            f.writeText(args + "\n")
            extraWritten = args
        }
        return f
    }
}

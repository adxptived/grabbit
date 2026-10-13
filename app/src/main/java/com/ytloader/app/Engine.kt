package com.ytloader.app

import android.content.Context
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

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
            return@launch
        }

        val dayMs = 24 * 60 * 60 * 1000L
        readVersion(app)
        if (isOutdated()) AppLog.w("Engine", "yt-dlp устарел: ${Prefs.ytdlpVersion}")
        // устаревший движок обновляем всегда (YouTube отвечает 403 на старые версии)
        if (Prefs.autoUpdate && (isOutdated() || System.currentTimeMillis() - Prefs.lastUpdate > dayMs)) {
            try {
                update(app)
            } catch (e: Throwable) {
                AppLog.w("Engine", "Автообновление не удалось: ${e.message}")
            }
        }
        _state.value = State.Ready(readVersion(app))
        AppLog.i("Engine", "yt-dlp ${Prefs.ytdlpVersion}")
    }

    private fun readVersion(ctx: Context): String {
        val v = runCatching { YoutubeDL.getInstance().version(ctx) }.getOrNull().orEmpty()
        if (v.isNotEmpty()) Prefs.ytdlpVersion = v
        return v
    }

    /** Дата сборки yt-dlp из версии вида 2025.11.12. */
    fun versionAgeDays(): Long? {
        val m = Regex("^(\\d{4})\\.(\\d{1,2})\\.(\\d{1,2})").find(Prefs.ytdlpVersion) ?: return null
        val cal = java.util.Calendar.getInstance().apply {
            clear(); set(m.groupValues[1].toInt(), m.groupValues[2].toInt() - 1, m.groupValues[3].toInt())
        }
        return (System.currentTimeMillis() - cal.timeInMillis) / (24 * 60 * 60 * 1000L)
    }

    /** yt-dlp старше 90 дней — сам yt-dlp считает такую версию устаревшей. */
    fun isOutdated(): Boolean {
        // успешная проверка за последние сутки = это и есть последняя версия
        if (System.currentTimeMillis() - Prefs.lastUpdate < 24 * 60 * 60 * 1000L) return false
        return (versionAgeDays() ?: 0) > 90
    }

    private val updateLock = Any()

    /** Обновление с повторами: сеть на телефоне (особенно с VPN) часто обрывается. */
    fun update(ctx: Context): String = synchronized(updateLock) {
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

    suspend fun awaitReady() {
        val s = state.first { it is State.Ready || it is State.Failed }
        if (s is State.Failed) throw IllegalStateException("Движок не запустился: ${s.error}")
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
        splitArgs(Prefs.extraArgs).let { args ->
            var i = 0
            while (i < args.size) {
                val a = args[i]
                val next = args.getOrNull(i + 1)
                if (a.startsWith("-") && next != null && !next.startsWith("-")) {
                    req.addOption(a, next); i += 2
                } else {
                    req.addOption(a); i += 1
                }
            }
        }
    }

    /** Разбивает строку аргументов с учётом кавычек. */
    fun splitArgs(s: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        for (c in s) {
            when {
                quote != null && c == quote -> quote = null
                quote == null && (c == '"' || c == '\'') -> quote = c
                quote == null && c.isWhitespace() -> {
                    if (cur.isNotEmpty()) { out += cur.toString(); cur.clear() }
                }
                else -> cur.append(c)
            }
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out
    }
}

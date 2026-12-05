package com.ytloader.app

import android.annotation.SuppressLint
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
import java.util.concurrent.locks.ReentrantReadWriteLock

/** Запуск yt-dlp/ffmpeg, обновление и общие параметры запросов. */
@SuppressLint("StaticFieldLeak")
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

    /**
     * JS-рантайм для задач плеера YouTube (D2). youtubedl-android 0.18 кладёт QuickJS как libqjs.so
     * и сам передаёт yt-dlp «--js-runtimes quickjs:…/libqjs.so» — здесь только проверяем, что он на месте.
     */
    @Volatile var jsRuntime: String? = null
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
            val qjs = File(app.applicationInfo.nativeLibraryDir, "libqjs.so")
            jsRuntime = if (qjs.isFile && qjs.length() > 0) "QuickJS" else null
            if (jsRuntime != null) AppLog.i("Engine", "JS-рантайм для YouTube: QuickJS (${qjs.length() / 1024} КБ)")
            else AppLog.w("Engine", "Нет JS-рантайма (libqjs.so): часть форматов YouTube может быть недоступна")
        } catch (e: Throwable) {
            AppLog.e("Engine", "Не удалось запустить движок", e)
            _state.value = State.Failed(e.message ?: e.toString())
            initialized.completeExceptionally(IllegalStateException(str(R.string.xb_engine_start_failed, e.message), e))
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
                update(app, waitMs = 0, background = true)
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

    class BusyException : IllegalStateException(str(R.string.xb_busy))

    /**
     * Обновление с повторами: сеть на телефоне (особенно с VPN) часто обрывается.
     * [waitMs] — сколько ждать, пока завершатся текущие запуски yt-dlp.
     *
     * 5.14: сначала короткий запрос к GitHub без блокировки. Обычно версия уже последняя — тогда
     * анализ ссылок и загрузки вообще не ждут (раньше вся проверка шла под блокировкой и без
     * таймаутов: при медленном GitHub качества видео ждали десятки секунд). Фоновое обновление
     * без ответа GitHub откладывается до следующего запуска.
     */
    fun update(ctx: Context, waitMs: Long = 20_000, background: Boolean = false): String {
        val current = runCatching { YoutubeDL.getInstance().version(ctx) }.getOrNull().orEmpty()
        val t = System.currentTimeMillis()
        val latest = runCatching { latestTag() }
            .onFailure { AppLog.w("Engine", "Не удалось узнать последнюю версию yt-dlp: ${it.javaClass.simpleName} ${it.message.orEmpty().take(120)}") }
            .getOrNull()
        if (latest != null) AppLog.i("Engine", "Последняя версия yt-dlp: $latest (стоит ${current.ifEmpty { "?" }}, ответ за ${System.currentTimeMillis() - t} мс)")
        if (latest != null && latest == current) {
            Prefs.lastUpdate = System.currentTimeMillis()
            if (current != Prefs.ytdlpVersion) Prefs.ytdlpVersion = current
            return str(R.string.xb_already_latest, current).also { AppLog.i("Engine", it) }
        }
        if (latest == null && background) throw java.io.IOException(str(R.string.xb_github_no_answer))
        // Ждём опросом, а не tryLock(timeout): ожидающий «писатель» в ReentrantReadWriteLock блокирует
        // новых «читателей» — превью и новые загрузки замирали бы на всё время ожидания
        var last: Throwable? = null
        for (attempt in 1..3) {
            val deadline = System.currentTimeMillis() + waitMs
            while (!lock.writeLock().tryLock()) {
                if (System.currentTimeMillis() >= deadline) throw BusyException()
                Thread.sleep(250)
            }
            try {
                return updateOnce(ctx)
            } catch (e: Throwable) {
                last = e
                AppLog.w("Engine", "Попытка обновления $attempt из 3 не удалась: ${e.cause?.message ?: e.message}")
            } finally {
                lock.writeLock().unlock()
            }
            // паузу между попытками ждём без блокировки — превью и загрузки в это время работают
            if (attempt < 3) Thread.sleep(attempt * 3000L)
        }
        throw last ?: IllegalStateException(str(R.string.xb_update_failed))
    }

    /** Тег последнего выпуска yt-dlp (тот же адрес, что у youtubedl-android), с таймаутами и через прокси. */
    private fun updateChannel(): YoutubeDL.UpdateChannel =
        if (Prefs.ytdlpChannel == "nightly") YoutubeDL.UpdateChannel.NIGHTLY else YoutubeDL.UpdateChannel.STABLE

    fun backupVersion(): String = Prefs.ytdlpBackupVersion

    fun canRollback(ctx: Context): Boolean = EngineBackup.hasValidBackup(ctx)

    fun rollback(ctx: Context): String {
        val app = ctx.applicationContext
        val writeLock = lock.writeLock()
        writeLock.lock()
        val ver = try {
            YoutubeDL.getInstance().init(app)
            EngineBackup.restore(app)
        } finally {
            writeLock.unlock()
        }
        val active = readVersion(app).ifBlank { ver }
        _state.value = State.Ready(active)
        return ver
    }

    private fun latestTag(): String? {
        val c = Http.open(
            updateChannel().apiUrl,
            Http.Request(
                headers = mapOf("Accept" to "application/vnd.github+json", "User-Agent" to "Grabbit"),
                connectTimeoutMs = 5_000,
                readTimeoutMs = 8_000,
            ),
        )
        return try {
            if (c.responseCode != 200) error("HTTP ${c.responseCode}")
            parseTag(IoUtil.readText(c, 256 * 1024))
        } finally {
            c.disconnect()
        }
    }

    internal fun parseTag(json: String): String? =
        runCatching { org.json.JSONObject(json).optString("tag_name").trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun updateOnce(ctx: Context): String {
        val prev = _state.value
        _state.value = State.Updating
        AppLog.i("Engine", "Проверяю обновления yt-dlp…")
        return try {
            val prevVer = runCatching { YoutubeDL.getInstance().version(ctx).orEmpty() }.getOrDefault("")
            if (prevVer.isNotBlank()) EngineBackup.snapshot(ctx, prevVer)
            val status = YoutubeDL.getInstance().updateYoutubeDL(ctx, updateChannel())
            Prefs.lastUpdate = System.currentTimeMillis()
            val v = readVersion(ctx)
            val text = when (status?.name) {
                "DONE" -> str(R.string.xb_updated_to, v)
                "ALREADY_UP_TO_DATE" -> str(R.string.xb_already_latest, v)
                else -> str(R.string.xb_done_version, v)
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

    /** Предупреждения yt-dlp из stderr — в лог (без повторов, не больше 10 за запуск). */
    fun logWarnings(tag: String, stderr: String) {
        YtErrors.warnings(stderr).forEach { AppLog.w(tag, "yt-dlp: ${it.take(400)}") }
    }

    /** Сейчас работает yt-dlp (загрузка или анализ ссылки) — обновлять движок нельзя. */
    fun isBusy(): Boolean = lock.readLockCount > 0

    /**
     * Попытки при отказе YouTube (D8). С JS-рантаймом (D2) достаточно трёх: каждая — один запуск,
     * а yt-dlp сам объединяет форматы перечисленных клиентов. Раньше перебиралось 8 клиентов
     * по одному — ошибка показывалась только через 1–2 минуты. "" — выбор yt-dlp по умолчанию.
     */
    val YT_CLIENTS = listOf("", "tv,web_safari,android_vr", "tv_simply,web_embedded,mweb")

    /** Сначала — набор клиентов, который сработал в прошлый раз. */
    fun ytClientOrder(saved: String = Prefs.ytClient): List<String> {
        val first = normalizeClient(saved)
        return listOf(first) + YT_CLIENTS.filter { it != first }
    }

    /** Старые версии запоминали один клиент («tv», «ios»…) — переводим в набор новой схемы. */
    fun normalizeClient(c: String): String {
        val v = c.trim()
        if (v.isEmpty() || v in YT_CLIENTS) return v
        val names = v.split(',').map { it.trim() }
        return YT_CLIENTS.firstOrNull { set -> set.isNotEmpty() && names.any { it in set.split(',') } } ?: ""
    }

    fun ytExtractorArgs(client: String): String =
        "youtube:skip=translated_subs" + if (client.isNotEmpty()) ";player_client=$client" else ""

    /** Ролик для «Проверить YouTube»: короткий и давно доступный («Me at the zoo»). */
    private const val TEST_URL = "https://www.youtube.com/watch?v=jNQXAC9IVRw"

    /**
     * «Проверить YouTube» (D2): тестовый анализ ролика с подробным выводом. Итог — версия yt-dlp,
     * JS-рантайм из строки «[debug] JS runtimes», состояние cookies, клиент и доступный формат.
     */
    fun checkYoutube(): String {
        val client = ytClientOrder().first()
        val req = YoutubeDLRequest(TEST_URL).apply {
            addOption("-v")
            addOption("--simulate")
            addOption("--no-playlist")
            addOption("--print", "%(height)s|%(vcodec)s|%(acodec)s")
            addOption("--socket-timeout", "15")
            addOption("--extractor-args", ytExtractorArgs(client))
            applyCommon(this)
        }
        val t = System.currentTimeMillis()
        val r = runCatching { execute(req) }
        val ms = System.currentTimeMillis() - t
        val err = r.fold({ it.err }, { it.message.orEmpty() })
        val out = r.getOrNull()?.out.orEmpty()
        val hasCookies = Prefs.cookiesFile().let { it.exists() && it.length() > 0 }
        val report = checkReport(r.isSuccess, out, err, client, hasCookies, ms)
        AppLog.i("Engine", "Проверка YouTube: ${report.replace("\n", " · ")}")
        logWarnings("Engine", err)
        return report
    }

    /** Текст итога проверки — отдельно, чтобы проверять разбор тестами. */
    fun checkReport(ok: Boolean, out: String, err: String, client: String, hasCookies: Boolean, ms: Long): String {
        val version = Regex("\\[debug] yt-dlp version (?:\\S+@)?(\\S+)").find(err)?.groupValues?.get(1) ?: Prefs.ytdlpVersionOrEmpty()
        val js = Regex("\\[debug] JS runtimes: (.+)").find(err)?.groupValues?.get(1)?.trim()
        val jsFailed = YtErrors.jsChallengeFailed(err)
        val lines = mutableListOf<String>()
        lines += "yt-dlp: " + version.ifEmpty { "?" }
        lines += str(R.string.xb_check_js_runtime) + when {
            js == null -> str(R.string.xb_check_js_undefined)
            js.startsWith("none") -> str(R.string.xb_check_js_none)
            jsFailed -> str(R.string.xb_check_js_failed, js)
            else -> str(R.string.xb_check_js_ok, js)
        }
        lines += "Cookies: " + when {
            !hasCookies -> str(R.string.xb_check_cookies_no_login)
            "no longer valid" in err -> str(R.string.xb_check_cookies_stale)
            else -> str(R.string.xb_check_cookies_yes)
        }
        lines += str(R.string.xb_check_client) + client.ifEmpty { str(R.string.xb_default) }
        val fmt = out.lineSequence().map { it.trim() }.lastOrNull { it.contains('|') }?.split('|')
        lines += if (ok && fmt != null) {
            val h = fmt.getOrNull(0)?.toIntOrNull()
            str(R.string.xb_check_video_ok) + (if (h != null) str(R.string.xb_check_height, h) else "") + " · " +
                codecName(fmt.getOrNull(1).orEmpty()) + str(R.string.xb_check_sec, "%.1f".format(ms / 1000.0))
        } else if (ok) str(R.string.xb_check_video_ok)
        else str(R.string.xb_check_error, YtErrors.human(err))
        return lines.joinToString("\n")
    }

    /** «avc1.64001F» → «H.264» и т. п. */
    fun codecName(vcodec: String): String {
        val v = vcodec.lowercase()
        return when {
            v.startsWith("avc") || v.startsWith("h264") -> "H.264"
            v.startsWith("av01") -> "AV1"
            v.startsWith("vp09") || v.startsWith("vp9") -> "VP9"
            v.startsWith("hev") || v.startsWith("hvc") || v.startsWith("h265") -> "H.265"
            v.isEmpty() || v == "none" -> "—"
            else -> vcodec.substringBefore('.')
        }
    }

    /**
     * Быстрый анализ YouTube (5.14): yt-dlp без JS-рантайма сам берёт клиент, которому не нужны
     * задачи плеера (сейчас visionos), — около секунды вместо 8–30 с с QuickJS, а ссылки на файлы
     * те же и качаются на полной скорости. «default» указан явно: без него yt-dlp пишет длинное
     * предупреждение об отсутствии JS. С cookies yt-dlp перешёл бы на клиенты с JS — их не передаём.
     */
    const val FAST_YT_ARGS = "youtube:skip=translated_subs;player_client=default"

    /** После проверки «вы не бот» быстрый путь не пробуем столько времени — сразу обычный. */
    private const val FAST_PAUSE_MS = 2 * 60 * 60 * 1000L

    fun fastYoutubeAllowed(now: Long = System.currentTimeMillis()): Boolean =
        fastYoutubeAllowed(Prefs.ytdlpVersion, Prefs.extraArgs, Prefs.ytFastBlockedAt, now)

    internal fun fastYoutubeAllowed(version: String, extra: String, blockedAt: Long, now: Long): Boolean =
        // --no-js-runtimes есть с 2025.11.12 (как и --js-runtimes, без которого youtubedl-android 0.18
        // не работает; версия неизвестна до первого обновления); свои клиенты или JS в доп. аргументах — не вмешиваемся
        (version.isEmpty() || versionAtLeast(version, "2025.11.12")) && "player_client" !in extra && "js-runtime" !in extra &&
            now - blockedAt > FAST_PAUSE_MS

    /**
     * Выключить JS-рантайм для запроса. youtubedl-android всегда дописывает «--js-runtimes quickjs:…»
     * после наших параметров, а параметры с одинаковым именем идут подряд на месте первого. Поэтому
     * сначала ставим свой «--js-runtimes» (значение библиотеки встанет рядом), а следующий за ним
     * «--no-js-runtimes» очищает весь список.
     */
    fun disableJs(req: YoutubeDLRequest) {
        req.addOption("--js-runtimes", "deno")
        req.addOption("--no-js-runtimes")
    }

    internal fun proxyForUrl(url: String): NetProxy.Endpoint? =
        appCtx?.let { AccountProfiles.proxyForUrl(it, url) } ?: NetProxy.endpoint()

    /** Параметры, общие для получения информации и загрузки. [cookies] = false — без входа (быстрый анализ). */
    internal fun applyCommon(
        req: YoutubeDLRequest,
        cookies: Boolean = true,
        proxy: NetProxy.Endpoint? = NetProxy.endpoint(),
        url: String? = null,
    ) {
        val siteCookie = if (cookies && url != null) appCtx?.let { AccountProfiles.cookieFileForUrl(it, url) } else null
        val file = siteCookie ?: Prefs.cookiesFile()
        if (cookies && file.exists() && file.length() > 0) req.addOption("--cookies", file.absolutePath)
        req.addOption("--retries", Prefs.retries)
        req.addOption("--extractor-retries", "3")
        // прокси применяется ко всем сетевым запросам yt-dlp (включая обложки и субтитры)
        proxy?.let { endpoint ->
            req.addOption("--proxy", endpoint.url)
            req.addOption("--hls-prefer-native")
            req.addOption("--compat-options", "no-direct-merge")
            if (endpoint.proxy.type() == java.net.Proxy.Type.SOCKS) {
                // FFmpeg может быть выбран самим yt-dlp для live HLS. Через SOCKS он может читать только локальные файлы.
                req.addOption("--downloader-args", "ffmpeg_i:-protocol_whitelist file,pipe")
            }
        }
        // без --no-warnings (D9): предупреждения о JS-проверке YouTube, PO-токене, cookies и
        // пропавших форматах попадают в лог и отчёты — по ним видно настоящую причину сбоя
        // постоянный кэш yt-dlp (расшифровка подписей плеера YouTube и т.п.):
        // без него каждый запрос заново скачивает и разбирает JS плеера
        cacheDir?.let { req.addOption("--cache-dir", it.absolutePath) }
        if (Prefs.forceIpv4) req.addOption("--force-ipv4")
        // доп. аргументы разбирает сам yt-dlp как файл настроек: кавычки и значения
        // вида «-live_chat» обрабатываются так же, как в командной строке
        extraConfig()?.let { req.addOption("--config-locations", it.absolutePath) }
    }

    private var appCtx: Context? = null
    private var extraFile: File? = null
    private var extraWritten: String? = null
    private var cacheDir: File? = null

    fun initFiles(ctx: Context) {
        appCtx = ctx.applicationContext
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

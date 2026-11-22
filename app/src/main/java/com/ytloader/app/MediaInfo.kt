package com.ytloader.app

import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject

data class VideoFormat(
    val height: Int,
    val fps: Int,
    val vcodec: String,
    val acodec: String,
    val ext: String,
    val size: Long,
)

data class Entry(
    val url: String,
    val title: String,
    val thumbnail: String?,
    val duration: Long,
    var checked: Boolean = true,
    val uploader: String? = null,
    val views: Long = 0,
    /** Запись — сама плейлист (сезон сериала, плейлист канала), а не одно видео */
    val nested: Boolean = false,
    /** Сколько видео внутри (для плейлистов в поиске) */
    val count: Int = 0,
    /** Сезон: название и номер (0 — без сезонов) */
    val season: String? = null,
    val seasonNo: Int = 0,
    /** Номер серии внутри сезона или плейлиста, с 1 */
    val episodeNo: Int = 0,
)

data class MediaInfo(
    val url: String,
    val title: String,
    val uploader: String?,
    val thumbnail: String?,
    val duration: Long,
    val views: Long,
    val uploadDate: String?,
    val platform: String,
    val isLive: Boolean,
    val isPlaylist: Boolean,
    val entries: List<Entry>,
    val formats: List<VideoFormat>,
    val audioSize: Long,
    /** Файл с полным JSON от yt-dlp (для быстрого старта загрузки) */
    val infoJson: String? = null,
    /** 5.15: по ссылке файл (архив, документ, картинка…) — качается без yt-dlp */
    val file: RemoteFile? = null,
    /** 5.15: картинки страницы без видео (одна — в [file], несколько — в [entries]) */
    val images: Boolean = false,
    /** 5.15: субтитры видео — можно скачать отдельно файлом .srt или текстом */
    val subtitles: List<SubTrack> = emptyList(),
)

object InfoFetcher {
    private const val TAG = "Info"

    private const val CACHE_TTL = 15 * 60 * 1000L
    // до трёх записей на видео (ссылка, «yt:ID», адрес страницы) — хватает примерно на 15 последних
    private data class CacheKey(val url: String, val proxy: String?)
    private val cache = object : LinkedHashMap<CacheKey, Pair<Long, MediaInfo>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, Pair<Long, MediaInfo>>?) = size > 45
    }

    /** Информация из кэша (повторное открытие той же ссылки — мгновенно, в том числе другой ссылкой на то же видео). */
    @Synchronized
    fun cached(url: String): MediaInfo? {
        val proxy = NetProxy.routeKey()
        val (t, info) = cache[CacheKey(url, proxy)] ?: cache[CacheKey(key(url), proxy)] ?: return null
        val ttl = if (info.file != null) FileProbe.PROBE_TTL else CACHE_TTL
        return if (System.currentTimeMillis() - t < ttl) info else null
    }

    /**
     * Ключ ссылки: у одного видео YouTube много видов ссылок (youtu.be, watch, shorts, «?si=…»).
     * Ссылка с плейлистом — отдельная запись, если плейлисты не отключены в настройках.
     */
    internal fun key(url: String, noPlaylist: Boolean): String =
        youtubeId(url)?.takeIf { noPlaylist || "list=" !in url }?.let { "yt:$it" } ?: url

    private fun key(url: String) = key(url, runCatching { Prefs.noPlaylist }.getOrDefault(false))

    /** Идущие сейчас запросы (5.14): загрузка, начатая до ответа карточки, ждёт его, а не анализирует второй раз. */
    private val running = java.util.concurrent.ConcurrentHashMap<CacheKey, kotlinx.coroutines.CompletableDeferred<MediaInfo>>()

    fun fetch(url: String, useCache: Boolean = true): MediaInfo {
        if (useCache) cached(url)?.let { AppLog.i(TAG, "Из кэша: $url"); return it }
        AppLog.i(TAG, "Запрос информации: $url")
        val k = CacheKey(key(url), NetProxy.routeKey())
        val proxy = NetProxy.endpoint(k.proxy)
        val mine = kotlinx.coroutines.CompletableDeferred<MediaInfo>()
        running[k] = mine
        try {
            return load(url, k.proxy, proxy).also { mine.complete(it) }
        } catch (e: Throwable) {
            mine.completeExceptionally(e)
            throw e
        } finally {
            running.remove(k, mine)
        }
    }

    /** Ссылку сейчас анализирует карточка (ответа в кэше ещё нет). */
    fun isRunning(url: String): Boolean =
        cached(url) == null && running.containsKey(CacheKey(key(url), NetProxy.routeKey()))

    /**
     * Ответ для загрузки: из кэша или от запроса, который идёт сейчас (не дольше [timeoutMs]).
     * null — запроса нет, он не успел или не удался: загрузка проанализирует ссылку сама.
     */
    suspend fun forDownload(url: String, timeoutMs: Long): MediaInfo? {
        cached(url)?.let { return it }
        val d = running[CacheKey(key(url), NetProxy.routeKey())] ?: return null
        return kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            try {
                d.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (!d.isCompleted) throw e
                null
            } catch (e: Throwable) {
                null
            }
        }
    }

    /**
     * 5.15: ссылка на файл (архив, документ, картинка, APK…) — карточка по заголовкам ответа
     * сервера за доли секунды, без yt-dlp. null — это страница или видео: дальше обычный анализ.
     */
    fun fileInfo(url: String): MediaInfo? {
        cached(url)?.let { return it.takeIf { c -> c.file != null } }
        if (!FileProbe.worthProbing(url)) return null
        val t = System.currentTimeMillis()
        val cacheKey = CacheKey(url, NetProxy.routeKey())
        val rf = try {
            // у страниц короткое ожидание: медленный сервер не должен задерживать обычный анализ
            FileProbe.probeCached(
                url, timeoutMs = if (FileProbe.looksLikeFile(url)) 8_000 else 4_000,
                endpoint = NetProxy.endpoint(cacheKey.proxy),
            )
        } catch (e: HttpStatusException) {
            // файл по ссылке видно, но сервер его не отдаёт — ошибку покажет загрузка; страницу разберёт yt-dlp
            if (!FileProbe.looksLikeFile(url)) return null
            AppLog.w(TAG, "Файл по ссылке не отдаётся: ${e.message}")
            RemoteFile(url, FileProbe.nameFromUrl(url), null, -1, false, FileKind.FILE)
        } catch (e: Exception) {
            if (!FileProbe.looksLikeFile(url)) return null
            throw e
        }
        if (rf.kind != FileKind.FILE) return null
        val host = runCatching { java.net.URI(url).host }.getOrNull()?.removePrefix("www.")
        val info = MediaInfo(
            url = url, title = rf.name, uploader = host, thumbnail = rf.url.takeIf { rf.isImage }, duration = 0, views = 0,
            uploadDate = null, platform = Links.platform(url), isLive = false, isPlaylist = false, entries = emptyList(),
            formats = emptyList(), audioSize = 0, file = rf, images = rf.isImage,
        )
        AppLog.i(TAG, "Файл за ${System.currentTimeMillis() - t} мс: ${rf.name} (${rf.mime ?: "тип неизвестен"}, " +
            (if (rf.size > 0) Formats.sizeText(rf.size) else "размер неизвестен") + ")")
        if (rf.size >= 0) synchronized(this) { cache[cacheKey] = t to info }
        return info
    }

    private fun load(url: String, route: String?, proxy: NetProxy.Endpoint?): MediaInfo {
        val t = System.currentTimeMillis()
        val ytId = youtubeId(url)
        // YouTube: сначала быстрый анализ без JS (около секунды), при неудаче — обычный
        val fast = if (ytId != null && Engine.fastYoutubeAllowed()) fetchFast(url, ytId, proxy) else null
        val info = fast ?: try {
            val resp = Engine.execute(flatRequest(url, Prefs.noPlaylist, proxy = proxy))
            if (resp.err.isNotBlank()) AppLog.d(TAG, "stderr: ${resp.err.take(4000)}")
            Engine.logWarnings(TAG, resp.err)
            val json = JSONObject(resp.out)
            parse(json, url).let { i ->
                // сохраняем полный ответ: загрузка возьмёт его и не будет второй раз разбирать страницу
                if (i.isPlaylist) expandSeasons(i) else i.copy(infoJson = saveInfoJson(url, resp.out, proxy))
            }
        } catch (e: Exception) {
            // 5.15: видео на странице нет — может, есть фото (пост, статья, Pinterest): предлагаем его
            if (e is com.yausername.youtubedl_android.YoutubeDL.CanceledException || ytId != null ||
                !YtErrors.isNoVideo(e.message.orEmpty())
            ) throw e
            AppLog.i(TAG, "Видео нет — ищу на странице картинки")
            runCatching { PageImages.info(url) }.onFailure { AppLog.w(TAG, "Картинки не найдены: ${it.message}") }.getOrNull()
                ?: throw e
        }
        synchronized(this) {
            val now = System.currentTimeMillis()
            cache[CacheKey(url, route)] = now to info
            key(url).takeIf { it != url }?.let { cache[CacheKey(it, route)] = now to info }
            if (!info.isPlaylist) key(info.url).takeIf { it != url }?.let { cache[CacheKey(it, route)] = now to info }
        }
        AppLog.i(
            TAG,
            "Получено за ${System.currentTimeMillis() - t} мс" + (if (fast != null) " (быстрый анализ, без JS)" else "") +
                ": «${info.title}» [${info.platform}] " +
                if (info.isPlaylist) "плейлист, ${info.entries.size} шт." else "${info.formats.size} видеоформатов"
        )
        return info
    }

    /**
     * Быстрый анализ YouTube (5.14): yt-dlp без JS-рантайма и cookies — клиент visionos отдаёт
     * прямые ссылки на все качества за секунду, без скачивания и решения задач плеера (8–30 с
     * с QuickJS на телефоне). null — не подошёл (вход, «вы не бот», неполный список): обычный путь.
     */
    private fun fetchFast(url: String, ytId: String, proxy: NetProxy.Endpoint?): MediaInfo? {
        val t = System.currentTimeMillis()
        val resp = try {
            Engine.execute(flatRequest(url, Prefs.noPlaylist, fast = true, proxy = proxy))
        } catch (e: com.yausername.youtubedl_android.YoutubeDL.CanceledException) {
            throw e
        } catch (e: Exception) {
            val err = e.message.orEmpty()
            val bot = YtErrors.isBotCheck(err)
            if (bot) Prefs.ytFastBlockedAt = System.currentTimeMillis()
            AppLog.i(TAG, "Быстрый анализ не подошёл за ${System.currentTimeMillis() - t} мс: " +
                YtErrors.lastError(err).take(160) + " → обычный анализ" +
                if (bot) " (без входа YouTube просит подтвердить, что вы не бот: 2 ч сразу обычный)" else "")
            return null
        }
        val parsed = runCatching { parse(JSONObject(resp.out), url) }.getOrNull()
        val why = if (parsed == null) "ответ не разобран" else fastProblem(parsed, resp.err, YtQuick.cached(ytId))
        Engine.logWarnings(TAG, resp.err)
        if (parsed == null || why != null) {
            AppLog.i(TAG, "Быстрый анализ за ${System.currentTimeMillis() - t} мс: $why → обычный анализ")
            return null
        }
        return if (parsed.isPlaylist) expandSeasons(parsed) else parsed.copy(infoJson = saveInfoJson(url, resp.out, proxy))
    }

    /** Чем ответ быстрого анализа хуже обычного; null — подходит. [quick] — качества из прямого запроса, если есть. */
    internal fun fastProblem(info: MediaInfo, stderr: String, quick: MediaInfo?): String? {
        if (info.isPlaylist) return null
        if (info.formats.isEmpty()) return "нет видеоформатов"
        val err = stderr.lowercase()
        if ("po token" in err || "formats have been skipped" in err || "only images are available" in err) {
            return "часть форматов пропущена"
        }
        val have = info.formats.maxOf { it.height }
        val known = quick?.formats?.maxOfOrNull { it.height } ?: 0
        if (known > have) return "не все качества (до ${have}p, а есть ${known}p)"
        return null
    }

    private fun flatRequest(
        url: String, noPlaylist: Boolean, fast: Boolean = false, proxy: NetProxy.Endpoint? = NetProxy.endpoint(),
    ) = YoutubeDLRequest(url).apply {
        addOption("-J")
        addOption("--flat-playlist")
        // огромные каналы/плейлисты: первые записи приходят сразу, а не после обхода тысяч страниц
        addOption("--playlist-items", "1:$PLAYLIST_LIMIT")
        addOption("--lazy-playlist")
        if (noPlaylist) addOption("--no-playlist")
        addOption("--socket-timeout", "15")
        // меньше лишних запросов к YouTube — быстрее ответ
        addOption("--extractor-args", if (fast) Engine.FAST_YT_ARGS else Engine.ytExtractorArgs(Engine.ytClientOrder().first()))
        Engine.applyCommon(this, cookies = !fast, proxy = proxy)
        if (fast) Engine.disableJs(this)
    }

    private const val SEASON_LIMIT = 40
    private const val TOTAL_LIMIT = 1500

    /**
     * Сериал = плейлист из плейлистов (сезоны на VK/Rutube, вкладка «Плейлисты» канала YouTube).
     * Раньше каждый сезон вставал в очередь как одно видео, и из него сохранялась одна серия.
     * Теперь сезоны раскрываются в список серий с номерами «сезон / серия».
     */
    private fun expandSeasons(info: MediaInfo): MediaInfo {
        val nested = info.entries.filter { it.nested }.take(SEASON_LIMIT)
        if (nested.isEmpty()) return info
        AppLog.i(TAG, "Сериал «${info.title}»: ${nested.size} сезонов/плейлистов — получаю серии")
        val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
        val subs = try {
            nested.map { e ->
                pool.submit<MediaInfo?> {
                    runCatching { parse(JSONObject(Engine.execute(flatRequest(e.url, false)).out), e.url) }
                        .onFailure { AppLog.w(TAG, "Сезон «${e.title}» не получен: ${it.message?.lineSequence()?.lastOrNull { l -> l.isNotBlank() }}") }
                        .getOrNull()
                }
            }.map { runCatching { it.get() }.getOrNull() }
        } finally {
            pool.shutdown()
        }
        return info.copy(entries = mergeSeasons(info.entries, nested, subs, TOTAL_LIMIT))
    }

    /** Подставляет серии сезонов на место самих сезонов (порядок сохраняется). */
    internal fun mergeSeasons(entries: List<Entry>, nested: List<Entry>, subs: List<MediaInfo?>, limit: Int): List<Entry> {
        val out = mutableListOf<Entry>()
        var seasonNo = 0
        for (e in entries) {
            if (out.size >= limit) break
            if (!e.nested) { out += e; continue }
            val sub = subs.getOrNull(nested.indexOf(e)) ?: continue
            val eps = sub.entries.filter { !it.nested }
            if (eps.isEmpty()) continue
            seasonNo++
            val name = e.title.takeUnless { it.isBlank() || it.startsWith("Эпизод ") || it.startsWith("Episode ") } ?: sub.title
            eps.forEachIndexed { i, ep ->
                if (out.size < limit) out += ep.copy(
                    season = name, seasonNo = seasonNo, episodeNo = i + 1,
                    thumbnail = ep.thumbnail ?: e.thumbnail ?: sub.thumbnail,
                )
            }
        }
        return out
    }

    private var infoDir: java.io.File? = null

    fun init(ctx: android.content.Context) {
        val dir = java.io.File(ctx.cacheDir, "info")
        infoDir = dir
        // старые файлы (ссылки на видео живут несколько часов) удаляем в фоне — запуск не ждёт
        Thread({
            dir.mkdirs()
            dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > INFO_TTL }?.forEach { it.delete() }
        }, "info-cleanup").apply { priority = Thread.MIN_PRIORITY }.start()
    }

    const val INFO_TTL = 3 * 60 * 60 * 1000L

    internal fun infoFile(path: String?, proxy: NetProxy.Endpoint?): java.io.File? =
        path?.let { java.io.File(it) }?.takeIf {
            val routeMatches = if (proxy == null) !it.name.startsWith("proxy-") else it.name.startsWith(proxy.infoPrefix)
            routeMatches && it.isFile && System.currentTimeMillis() - it.lastModified() < INFO_TTL
        }

    private fun saveInfoJson(url: String, json: String, proxy: NetProxy.Endpoint?): String? {
        val dir = infoDir ?: return null
        return try {
            val f = java.io.File(dir, "${proxy?.infoPrefix.orEmpty()}${url.hashCode().toUInt()}-${System.currentTimeMillis()}.json")
            f.writeText(json)
            f.absolutePath
        } catch (e: Exception) {
            null
        }
    }

    private const val PLAYLIST_LIMIT = 500

    /** Для «Очистить кэш»: забыть сохранённые ответы о видео и результаты поиска. */
    fun clearCaches() {
        synchronized(this) { cache.clear() }
        YtQuick.clearCache()
        synchronized(searchCache) { searchCache.clear() }
        infoDir?.listFiles()?.forEach { it.delete() }
    }
    private const val SEARCH_TTL = 10 * 60 * 1000L
    private val searchCache = object : LinkedHashMap<String, Pair<Long, List<Entry>>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, List<Entry>>>?) = size > 10
    }

    /**
     * Поиск по YouTube. Сначала — прямой запрос к YouTube (быстро, без Python),
     * при неудаче — yt-dlp `ytsearchN:запрос`. Результаты кэшируются на 10 минут.
     */
    suspend fun search(query: String, count: Int = 20, series: Boolean = false): List<Entry> {
        val key = (if (series) "s:" else "v:") + query.trim().lowercase()
        synchronized(searchCache) {
            searchCache[key]?.let { (t, list) -> if (System.currentTimeMillis() - t < SEARCH_TTL) return list.map { it.copy() } }
        }
        AppLog.i(TAG, (if (series) "Поиск сериалов: " else "Поиск: ") + "«$query»")
        val t = System.currentTimeMillis()
        val fast = runCatching { YtSearch.search(query, count, playlists = series) }
            .onFailure { AppLog.w(TAG, "Быстрый поиск не сработал (${it.message}), ищу через yt-dlp") }
            .getOrNull()
        val list = if (!fast.isNullOrEmpty()) {
            AppLog.i(TAG, "Найдено ${fast.size} за ${System.currentTimeMillis() - t} мс (напрямую)")
            fast
        } else {
            Engine.awaitReady()
            // сериалы = плейлисты: страница поиска YouTube с фильтром «Плейлисты»
            val src = if (series) {
                "https://www.youtube.com/results?search_query=" + java.net.URLEncoder.encode(query, "UTF-8") +
                    "&sp=" + java.net.URLEncoder.encode(YtSearch.PARAMS_PLAYLISTS, "UTF-8")
            } else "ytsearch$count:$query"
            val req = YoutubeDLRequest(src).apply {
                addOption("-J")
                addOption("--flat-playlist")
                if (series) addOption("--playlist-items", "1:$count")
                addOption("--socket-timeout", "15")
                Engine.applyCommon(this)
            }
            val resp = Engine.execute(req)
            parse(JSONObject(resp.out), "").entries
                .let { all -> if (series) all.filter { it.nested } else all }
                .also { AppLog.i(TAG, "Найдено ${it.size} за ${System.currentTimeMillis() - t} мс (yt-dlp)") }
        }
        if (list.isNotEmpty()) synchronized(searchCache) { searchCache[key] = System.currentTimeMillis() to list }
        return list.map { it.copy() }
    }

    /** ID видео YouTube из ссылки (watch, youtu.be, shorts, live). */
    fun youtubeId(url: String): String? =
        Regex("(?:youtube\\.com/(?:watch\\?(?:.*&)?v=|shorts/|live/|embed/)|youtu\\.be/)([\\w-]{11})").find(url)?.groupValues?.get(1)

    data class QuickPreview(val title: String, val author: String?, val thumbnail: String?)

    private fun isVimeo(url: String) = Links.matchesDomain(Links.host(url), "vimeo.com")

    fun supportsQuickPreview(url: String): Boolean = youtubeId(url) != null || isVimeo(url)

    /** Быстрый oEmbed для карточки и очереди, без запуска движка. */
    fun quickPreview(url: String): QuickPreview? {
        val ytId = youtubeId(url)
        val endpoint = when {
            ytId != null -> "https://www.youtube.com/oembed?format=json&url="
            isVimeo(url) -> "https://vimeo.com/api/oembed.json?url="
            else -> return null
        }
        val api = endpoint + java.net.URLEncoder.encode(url, "UTF-8")
        val c = runCatching { NetProxy.open(api) }.getOrNull() ?: return null
        return try {
            c.connectTimeout = 4000; c.readTimeout = 4000
            c.setRequestProperty("User-Agent", "Mozilla/5.0")
            if (c.responseCode == 200) {
                val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                QuickPreview(
                    j.optStringOrNull("title") ?: return null,
                    j.optStringOrNull("author_name"),
                    ytId?.let(TitleFiller::thumbUrl) ?: j.optStringOrNull("thumbnail_url"),
                )
            } else null
        } catch (e: Exception) {
            null
        } finally {
            c.disconnect()
        }
    }

    private val UNAVAILABLE_TITLES = setOf("[private video]", "[deleted video]", "[unavailable video]")

    /** Приватные и удалённые серии: скачать их нельзя, только ошибка в очереди. */
    internal fun isUnavailable(e: JSONObject): Boolean =
        e.optString("title").trim().lowercase() in UNAVAILABLE_TITLES ||
            e.optString("availability") in setOf("private", "needs_auth", "subscriber_only", "premium_only")

    private val NESTED_IE = listOf("tab", "playlist", "season", "series", "show", "channel", "playlists")
    private val NESTED_URL = Regex("[?&]list=|/playlist(?:[/?]|$)|/playlists?/|/season[s]?/|/metainfo/tv/")

    /** Запись плейлиста — сама плейлист (сезон), а не видео. */
    internal fun isNestedEntry(e: JSONObject): Boolean {
        if (e.optString("_type") == "playlist") return true
        val ie = e.optString("ie_key").lowercase()
        if (ie.isNotEmpty() && NESTED_IE.any { ie.endsWith(it) }) return true
        val u = e.optString("url")
        return NESTED_URL.containsMatchIn(u) && !u.contains("watch?v=")
    }

    internal fun parse(j: JSONObject, srcUrl: String): MediaInfo {
        val isPlaylist = j.optString("_type") == "playlist"
        val extractor = j.optString("extractor_key", j.optString("extractor", ""))
        val duration = j.optDouble("duration", 0.0).toLong()

        val formats = mutableListOf<VideoFormat>()
        j.optJSONArray("formats")?.forEachObj { f ->
            val vcodec = f.optString("vcodec", "none")
            val height = f.optInt("height", 0)
            if (vcodec == "none" || height <= 0) return@forEachObj
            val size = f.optLongOrNull("filesize")
                ?: f.optLongOrNull("filesize_approx")
                ?: (f.optDouble("tbr", 0.0) * duration * 125).toLong()
            formats += VideoFormat(
                height = height,
                fps = f.optDouble("fps", 0.0).toInt(),
                vcodec = vcodec,
                acodec = f.optString("acodec", "none"),
                ext = f.optString("ext"),
                size = size,
            )
        }
        // лучший аудиопоток — для оценки размера
        var audioSize = 0L
        j.optJSONArray("formats")?.forEachObj { f ->
            if (f.optString("vcodec") == "none" && f.optString("acodec", "none") != "none") {
                val s = f.optLongOrNull("filesize") ?: f.optLongOrNull("filesize_approx") ?: 0L
                if (s > audioSize) audioSize = s
            }
        }

        val entries = mutableListOf<Entry>()
        if (isPlaylist) {
            j.optJSONArray("entries")?.forEachObj { e ->
                if (isUnavailable(e)) return@forEachObj
                val id = e.optString("id")
                val ie = e.optString("ie_key")
                val nested = isNestedEntry(e)
                var u = e.optString("url").ifEmpty { e.optString("webpage_url") }
                if (!u.startsWith("http")) u = e.optString("webpage_url")
                if (!u.startsWith("http")) {
                    u = when {
                        nested && ie.startsWith("Youtube", true) && id.startsWith("PL") -> "https://www.youtube.com/playlist?list=$id"
                        ie.equals("Youtube", true) && id.isNotEmpty() -> "https://www.youtube.com/watch?v=$id"
                        else -> ""
                    }
                }
                if (u.isEmpty()) return@forEachObj
                var thumb = bestThumb(e)
                if (thumb == null && ie.equals("Youtube", true) && id.isNotEmpty()) {
                    thumb = "https://i.ytimg.com/vi/$id/mqdefault.jpg"
                }
                entries += Entry(
                    url = u,
                    title = e.optString("title").ifEmpty { str(R.string.xa_episode_fallback, entries.size + 1) },
                    thumbnail = thumb,
                    duration = e.optDouble("duration", 0.0).toLong(),
                    uploader = e.optStringOrNull("channel") ?: e.optStringOrNull("uploader"),
                    views = e.optLong("view_count", 0),
                    nested = nested,
                    count = e.optInt("playlist_count", 0),
                    episodeNo = entries.size + 1,
                )
            }
        }

        return MediaInfo(
            url = j.optString("webpage_url").ifEmpty { srcUrl },
            title = j.optString("title").ifEmpty { str(R.string.xa_untitled) },
            uploader = j.optStringOrNull("uploader") ?: j.optStringOrNull("channel"),
            thumbnail = j.optStringOrNull("thumbnail") ?: bestThumb(j) ?: entries.firstOrNull()?.thumbnail,
            duration = duration,
            views = j.optLong("view_count", 0),
            uploadDate = j.optStringOrNull("upload_date"),
            platform = platformName(extractor),
            isLive = j.optBoolean("is_live", false),
            isPlaylist = isPlaylist,
            entries = entries,
            formats = formats,
            audioSize = audioSize,
            subtitles = if (isPlaylist) emptyList() else runCatching { Subtitles.tracks(j) }.getOrDefault(emptyList()),
        )
    }

    private fun bestThumb(j: JSONObject): String? {
        val arr = j.optJSONArray("thumbnails") ?: return null
        var best: String? = null
        var bestW = -1
        arr.forEachObj { t ->
            val u = t.optString("url")
            val w = t.optInt("width", 0)
            if (u.startsWith("http") && (w >= bestW) && w <= 1280) { best = u; bestW = w }
        }
        return best ?: arr.optJSONObject(arr.length() - 1)?.optString("url")
    }

    fun platformName(extractor: String): String {
        val e = extractor.lowercase()
        return when {
            e.startsWith("youtube") -> "YouTube"
            e.startsWith("twitch") -> "Twitch"
            e.startsWith("vk") -> "VK"
            e.startsWith("rutube") -> "Rutube"
            e.startsWith("bilibili") -> "Bilibili"
            e.startsWith("dailymotion") -> "Dailymotion"
            e.startsWith("coub") -> "Coub"
            e.startsWith("soundcloud") -> "SoundCloud"
            e.startsWith("reddit") -> "Reddit"
            e.startsWith("vimeo") -> "Vimeo"
            e.startsWith("facebook") -> "Facebook"
            e.startsWith("kick") -> "Kick"
            e.startsWith("streamable") -> "Streamable"
            e.startsWith("tiktok") -> "TikTok"
            e.startsWith("instagram") -> "Instagram"
            e.isEmpty() -> str(R.string.home_video)
            else -> extractor.removeSuffix("IE")
        }
    }
}

private inline fun JSONArray.forEachObj(block: (JSONObject) -> Unit) {
    for (i in 0 until length()) optJSONObject(i)?.let(block)
}

private fun JSONObject.optLongOrNull(key: String): Long? =
    if (has(key) && !isNull(key)) optDouble(key, 0.0).toLong().takeIf { it > 0 } else null

private fun JSONObject.optStringOrNull(key: String): String? =
    if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotBlank() } else null

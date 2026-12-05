package com.ytloader.app

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

/** Что лежит по ссылке (5.15). */
enum class FileKind {
    /** Веб-страница: видео на ней ищет yt-dlp */
    PAGE,
    /** Видео, звук или поток HLS/DASH: качает yt-dlp (качества, склейка, обложка) */
    MEDIA,
    /** Любой другой файл — архив, документ, программа, картинка: качаем сами */
    FILE,
}

/** Файл по прямой ссылке: что отдаёт сервер. */
data class RemoteFile(
    /** Ссылка после всех переадресаций — по ней и качаем */
    val url: String,
    val name: String,
    val mime: String?,
    /** Размер в байтах, -1 — неизвестен */
    val size: Long,
    /** Сервер отдаёт файл частями: докачка после обрыва и несколько соединений */
    val ranges: Boolean,
    val kind: FileKind,
    /** ETag или Last-Modified: файл на сервере не сменился между попытками */
    val validator: String? = null,
) {
    val ext get() = FileProbe.extOf(name)
    val isImage get() = FileProbe.isImage(mime, name)
}

/** Сервер ответил кодом ошибки (403, 404…). Текст — как у yt-dlp: «HTTP Error 404: Not Found». */
class HttpStatusException(val code: Int, message: String) : IOException(message)

/**
 * Прямые ссылки на файлы (5.15): HEAD-запрос (или GET первого байта, если HEAD запрещён —
 * так у подписанных ссылок облачных хранилищ) с переадресациями, имя из Content-Disposition
 * или из ссылки, тип файла. Логика без Android — проверяется обычными тестами.
 */
object FileProbe {
    private const val MAX_REDIRECTS = 10

    /** Короткий кэш зондирования: карточка и загрузка часто спрашивают одну и ту же ссылку подряд. */
    internal const val PROBE_TTL = 60_000L
    private data class ProbeKey(val url: String, val headers: Map<String, String>, val proxyUrl: String?)
    private data class ProbeEntry(val at: Long, val file: RemoteFile)
    private val probes = ConcurrentHashMap<ProbeKey, ProbeEntry>()
    internal val defaultHeaders = mapOf("User-Agent" to DownloadService.BROWSER_UA)

    /**
     * Короткий кэш [probe] отдельно для каждого набора заголовков и адреса прокси.
     */
    internal fun probeCached(
        url: String, headers: Map<String, String> = defaultHeaders, timeoutMs: Int = 10_000, refresh: Boolean = false,
        endpoint: NetProxy.Endpoint? = NetProxy.endpoint(),
    ): RemoteFile {
        val key = ProbeKey(normalize(url), headers.toMap(), endpoint?.url)
        if (refresh) probes.remove(key)
        probes[key]?.let { if (System.nanoTime() - it.at < PROBE_TTL * 1_000_000L) return it.file }
        val rf = probe(key.url, key.headers, timeoutMs, endpoint)
        if (probes.size > 64) probes.clear()
        probes[key] = ProbeEntry(System.nanoTime(), rf)
        return rf
    }

    /** Видео и звук: их качает yt-dlp (качества, звук, обложка). */
    private val MEDIA_EXT = setOf(
        "mp4", "m4v", "mkv", "webm", "mov", "avi", "flv", "3gp", "ts", "mts", "wmv", "mpg", "mpeg", "ogv",
        "mp3", "m4a", "aac", "ogg", "oga", "opus", "flac", "wav", "wma", "alac", "m3u8", "mpd",
    )
    private val MEDIA_MIME = setOf("application/x-mpegurl", "application/vnd.apple.mpegurl", "application/dash+xml", "application/ogg")
    val IMAGE_EXT = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "avif", "bmp", "svg", "tif", "tiff")
    private val ARCHIVE_EXT = setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "zst", "lz", "cab")
    private val APP_EXT = setOf("apk", "apks", "xapk", "apkm", "aab")
    private val DOC_EXT = setOf("pdf", "doc", "docx", "odt", "rtf", "pages")
    private val TABLE_EXT = setOf("xls", "xlsx", "ods", "csv", "numbers")
    private val SLIDES_EXT = setOf("ppt", "pptx", "odp", "key")
    private val TEXT_EXT = setOf("txt", "md", "log", "json", "xml", "yaml", "yml", "ini")
    private val BOOK_EXT = setOf("epub", "fb2", "mobi", "azw3", "djvu", "cbz", "cbr")
    private val DISK_EXT = setOf("iso", "img", "dmg", "vhd")
    private val PROGRAM_EXT = setOf("exe", "msi", "deb", "rpm", "appimage", "pkg", "bin", "jar")
    private val FONT_EXT = setOf("ttf", "otf", "woff", "woff2")
    private val SUBS_EXT = setOf("srt", "vtt", "ass", "ssa", "sub")

    /** Расширения, по которым видно файл прямо в ссылке: такие ссылки не отдаём yt-dlp. */
    private val FILE_EXT = IMAGE_EXT + ARCHIVE_EXT + APP_EXT + DOC_EXT + TABLE_EXT + SLIDES_EXT + BOOK_EXT +
        DISK_EXT + PROGRAM_EXT + FONT_EXT + SUBS_EXT + setOf("txt", "torrent")

    /** Имя скрипта, а не файла: «download.php» с типом PDF — это «download.pdf». */
    private val SCRIPT_EXT = setOf("php", "asp", "aspx", "jsp", "cgi", "pl", "do", "action", "html", "htm", "shtml")

    /** Видеосайты: их ссылки — всегда страницы, проверять заголовки незачем. */
    private val VIDEO_HOSTS = listOf(
        "youtube.com", "youtu.be", "youtube-nocookie.com", "twitch.tv", "vk.com", "vk.ru", "vkvideo.ru", "rutube.ru",
        "tiktok.com", "instagram.com", "x.com", "twitter.com", "dzen.ru", "ok.ru", "facebook.com", "fb.watch",
        "vimeo.com", "dailymotion.com", "dai.ly", "reddit.com", "redd.it", "redditmedia.com", "bilibili.com",
        "bilibili.tv", "b23.tv", "soundcloud.com", "coub.com", "kick.com", "streamable.com",
    )

    private val MIME_EXT = mapOf(
        "application/zip" to "zip", "application/x-zip-compressed" to "zip", "application/vnd.rar" to "rar",
        "application/x-rar-compressed" to "rar", "application/x-7z-compressed" to "7z", "application/gzip" to "gz",
        "application/x-gzip" to "gz", "application/x-tar" to "tar", "application/x-bzip2" to "bz2", "application/x-xz" to "xz",
        "application/pdf" to "pdf", "application/vnd.android.package-archive" to "apk", "application/epub+zip" to "epub",
        "application/msword" to "doc", "application/rtf" to "rtf",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx",
        "application/vnd.ms-excel" to "xls", "application/vnd.ms-powerpoint" to "ppt",
        "application/vnd.oasis.opendocument.text" to "odt", "application/vnd.oasis.opendocument.spreadsheet" to "ods",
        "text/plain" to "txt", "text/csv" to "csv", "application/json" to "json", "text/xml" to "xml", "application/xml" to "xml",
        "image/jpeg" to "jpg", "image/png" to "png", "image/gif" to "gif", "image/webp" to "webp", "image/svg+xml" to "svg",
        "image/heic" to "heic", "image/avif" to "avif", "image/bmp" to "bmp", "image/tiff" to "tif",
        "application/x-bittorrent" to "torrent", "application/x-iso9660-image" to "iso", "application/x-apple-diskimage" to "dmg",
        "application/x-msdownload" to "exe", "application/vnd.microsoft.portable-executable" to "exe",
        "application/x-msi" to "msi", "font/ttf" to "ttf", "font/otf" to "otf", "font/woff" to "woff", "font/woff2" to "woff2",
        "application/x-subrip" to "srt", "text/vtt" to "vtt", "application/x-fictionbook+xml" to "fb2",
        "video/mp4" to "mp4", "video/webm" to "webm", "audio/mpeg" to "mp3", "audio/mp4" to "m4a", "audio/ogg" to "ogg",
    )

    /**
     * Что отдаёт сервер по ссылке. [headers] — Referer, Cookie, User-Agent страницы (встроенный браузер).
     * Бросает IOException (нет сети) или [HttpStatusException] (ошибка сервера).
     */
    fun probe(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 10_000): RemoteFile =
        probe(normalize(url), headers, timeoutMs, NetProxy.endpoint())

    private fun probe(origin: String, headers: Map<String, String>, timeoutMs: Int, endpoint: NetProxy.Endpoint?): RemoteFile {
        var cur = origin
        var get = false
        var hops = 0
        while (true) {
            val h = headersFor(cur, origin, headers)
            val c = open(cur, h, timeoutMs, endpoint)
            try {
                if (get) c.setRequestProperty("Range", "bytes=0-0") else c.requestMethod = "HEAD"
                val code = c.responseCode
                if (code in 300..399 && code != 304) {
                    val loc = c.getHeaderField("Location") ?: throw HttpStatusException(code, "HTTP Error $code: " + str(R.string.xb_redirect_no_location))
                    if (++hops > MAX_REDIRECTS) throw IOException("Too many redirects")
                    cur = normalize(URL(URL(cur), loc).toString())
                    continue
                }
                // HEAD не поддерживается или запрещён (подписанные ссылки хранилищ) — GET первого байта
                if (!get && code !in 200..299) { get = true; continue }
                if (code !in 200..299) throw HttpStatusException(code, "HTTP Error $code: ${c.responseMessage.orEmpty()}".trim())
                val mime = c.contentType?.substringBefore(';')?.trim()?.lowercase()?.ifEmpty { null }
                val cd = c.getHeaderField("Content-Disposition")
                val size = if (code == 206) totalFromRange(c.getHeaderField("Content-Range")) else lengthOf(c)
                val ranges = code == 206 || c.getHeaderField("Accept-Ranges")?.contains("bytes", true) == true
                val kind = classify(mime, cd, cur)
                // HEAD без размера: размер файла часто есть в ответе на GET первого байта
                if (!get && kind == FileKind.FILE && size < 0) {
                    val again = runCatching { probeRange(cur, h, timeoutMs, endpoint) }.getOrNull()
                    if (again != null && again.first > 0) return RemoteFile(cur, nameFrom(cd, cur, mime), mime, again.first, again.second, kind, validator(c))
                }
                return RemoteFile(cur, nameFrom(cd, cur, mime), mime, size, ranges, kind, validator(c))
            } finally {
                c.disconnect()
            }
        }
    }

    /**
     * Cookies страницы — только её сайту: если ссылка переадресует на чужой домен (хранилище, CDN),
     * их туда не отправляем. Referer и User-Agent остаются.
     */
    fun headersFor(url: String, origin: String, headers: Map<String, String>): Map<String, String> {
        if (headers.keys.none { it.equals("Cookie", true) }) return headers
        val a = host(url)
        val b = host(origin)
        // S-02: cookie исходного хоста уходят только ему и его поддоменам, но не родительскому домену
        val same = a == b || a.endsWith(".$b")
        return if (same) headers else headers.filterKeys { !it.equals("Cookie", true) }
    }

    /** Размер и поддержка частей по GET первого байта. */
    private fun probeRange(url: String, headers: Map<String, String>, timeoutMs: Int, endpoint: NetProxy.Endpoint?): Pair<Long, Boolean>? {
        val c = open(url, headers, timeoutMs, endpoint)
        return try {
            c.setRequestProperty("Range", "bytes=0-0")
            when (c.responseCode) {
                206 -> totalFromRange(c.getHeaderField("Content-Range")) to true
                200 -> lengthOf(c) to false
                else -> null
            }
        } finally {
            c.disconnect()
        }
    }

    internal fun validator(c: HttpURLConnection): String? =
        c.getHeaderField("ETag")?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("W/") }
            ?: c.getHeaderField("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() }

    /** Content-Length; «0» у HEAD-ответов бывает и у непустых файлов — считаем неизвестным. */
    private fun lengthOf(c: HttpURLConnection): Long =
        c.getHeaderField("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it > 0 } ?: -1L

    /** «bytes 0-0/12345» → 12345 */
    internal fun totalFromRange(v: String?): Long = v?.substringAfterLast('/')?.trim()?.toLongOrNull() ?: -1L

    internal fun open(
        url: String, headers: Map<String, String>, timeoutMs: Int, endpoint: NetProxy.Endpoint? = NetProxy.endpoint(),
    ): HttpURLConnection = Http.open(
        url,
        Http.Request(headers = headers, connectTimeoutMs = timeoutMs, readTimeoutMs = timeoutMs),
        endpoint,
    )

    /** Кириллица и пробелы в ссылке — в %XX, домен .рф — в punycode, без #якоря. */
    fun normalize(url: String): String {
        val u = url.trim().substringBefore('#')
        val scheme = u.substringBefore("://", "")
        if (scheme.isEmpty()) return u
        val rest = u.substringAfter("://")
        val hostEnd = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, hostEnd)
        val tail = rest.substring(hostEnd)
        val host = authority.substringAfterLast('@').substringBefore(':')
        val asciiHost = if (host.any { it.code > 127 }) runCatching { java.net.IDN.toASCII(host) }.getOrDefault(host) else host
        val auth = authority.replace(host, asciiHost)
        val sb = StringBuilder()
        // эмодзи — это суррогатная пара; кодируем целой кодовой точкой (N-04), иначе получалось «?»
        var i = 0
        while (i < tail.length) {
            val cp = tail.codePointAt(i)
            val size = Character.charCount(cp)
            when {
                cp > 127 -> String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
                    .forEach { b -> sb.append('%').append("%02X".format(b.toInt() and 0xFF)) }
                cp == ' '.code -> sb.append("%20")
                cp < 128 && tail[i] in "\"<>\\^`{|}" -> sb.append('%').append("%02X".format(cp))
                else -> sb.appendRange(tail, i, i + size)
            }
            i += size
        }
        return "$scheme://$auth$sb"
    }

    /** Страница, видео (для yt-dlp) или файл — по типу, Content-Disposition и расширению. */
    fun classify(mime: String?, disposition: String?, url: String): FileKind {
        val m = mime?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        val attachment = disposition?.lowercase()?.contains("attachment") == true
        val ext = extOf(disposition?.let(::dispositionName) ?: nameFromUrl(url))
        return when {
            m in MEDIA_MIME || m.startsWith("video/") || m.startsWith("audio/") -> FileKind.MEDIA
            (m == "text/html" || m == "application/xhtml+xml") && !attachment -> FileKind.PAGE
            ext in MEDIA_EXT && (m.isEmpty() || m.endsWith("octet-stream")) -> FileKind.MEDIA
            m.isEmpty() && !attachment && ext !in FILE_EXT -> FileKind.PAGE
            else -> FileKind.FILE
        }
    }

    /** Стоит ли проверять заголовки ссылки до yt-dlp: видеосайты — нет (кроме явных файлов). */
    fun worthProbing(url: String): Boolean {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return false
        if (looksLikeFile(url)) return true
        val h = host(url)
        return VIDEO_HOSTS.none { h == it || h.endsWith(".$it") }
    }

    /** По ссылке видно, что это файл (архив, документ, картинка…), а не страница и не видео. */
    fun looksLikeFile(url: String): Boolean = extOf(nameFromUrl(url)) in FILE_EXT

    private fun host(url: String): String =
        url.substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@').substringBefore(':').lowercase().trimEnd('.')

    /** Имя файла: из Content-Disposition, иначе из ссылки; без запрещённых символов и с расширением по типу. */
    fun nameFrom(disposition: String?, url: String, mime: String?): String {
        val raw = disposition?.let(::dispositionName) ?: nameFromUrl(url)
        var name = sanitize(raw)
        // имени нет — по сайту; «.com» в «example.com» — не расширение файла
        val byHost = name.isEmpty()
        if (byHost) name = host(url).removePrefix("www.").ifEmpty { "file" }.let(::sanitize).ifEmpty { "file" }
        val ext = if (byHost) "" else extOf(name)
        val byMime = extForMime(mime)
        if (byMime != null && (ext.isEmpty() || ext in SCRIPT_EXT && mime != "text/html")) {
            name = (if (ext.isEmpty()) name else name.substringBeforeLast('.')) + ".$byMime"
        }
        return name
    }

    /** Последняя часть пути ссылки, %XX раскодированы. */
    fun nameFromUrl(url: String): String {
        val path = url.substringBefore('#').substringBefore('?').substringAfter("://", "").substringAfter('/', "")
        return decodePct(path.trimEnd('/').substringAfterLast('/'))
    }

    private val PCT = Regex("%[0-9A-Fa-f]{2}")

    private fun decodePct(s: String): String =
        if (!PCT.containsMatchIn(s)) s else runCatching { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)

    /** filename*=UTF-8''… (RFC 5987) главнее простого filename="…". */
    fun dispositionName(cd: String): String? {
        Regex("filename\\*\\s*=\\s*([^';]*)'[^']*'([^;]+)", RegexOption.IGNORE_CASE).find(cd)?.let { m ->
            val cs = m.groupValues[1].trim().trim('"').ifEmpty { "UTF-8" }
            val v = m.groupValues[2].trim().trim('"')
            runCatching { URLDecoder.decode(v.replace("+", "%2B"), cs) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        Regex("(?:^|[;\\s])filename\\s*=\\s*(\"((?:\\\\.|[^\"\\\\])*)\"|[^;]+)", RegexOption.IGNORE_CASE).find(cd)?.let { m ->
            var v = if (m.groupValues[1].startsWith("\"")) m.groupValues[2].replace(Regex("\\\\(.)"), "$1") else m.groupValues[1].trim()
            v = fixLatin1(v)
            if (PCT.containsMatchIn(v)) v = decodePct(v)
            return v.trim().takeIf { it.isNotEmpty() }
        }
        return null
    }

    /** Сервер прислал имя в UTF-8, а Java прочитала заголовок как Latin-1: «Ð¤Ð°Ð¹Ð»» → «Файл». */
    internal fun fixLatin1(s: String): String {
        if (s.none { it.code in 0x80..0xFF } || s.any { it.code > 0xFF }) return s
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(s.toByteArray(Charsets.ISO_8859_1))).toString()
        } catch (e: Exception) {
            s
        }
    }

    /** Имя без символов, которые не любят SD-карты и Windows; не длиннее [maxBytes] байт, расширение сохраняется. */
    fun sanitize(name: String, maxBytes: Int = 180): String {
        val n = name.replace(Regex("[\\\\/:*?\"<>|%\\p{Cntrl}]"), "_").replace(Regex("\\s+"), " ").trim().trim('.', ' ')
        if (n.isEmpty() || n.all { it == '_' }) return ""
        val ext = extOf(n).let { if (it.isEmpty()) "" else "." + n.substringAfterLast('.') }
        val base = n.substring(0, n.length - ext.length)
        val limit = maxBytes - ext.toByteArray(Charsets.UTF_8).size
        return (SaverNames.truncate(base, limit).trimEnd() + ext).ifEmpty { ext.trimStart('.') }
    }

    /** «Отчёт.PDF» → «pdf»; без расширения — «». */
    fun extOf(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return ""
        val e = name.substring(dot + 1).lowercase()
        return if (e.length in 1..8 && e.all { it.isLetterOrDigit() } && e.any { it.isLetter() }) e else ""
    }

    fun extForMime(mime: String?): String? = mime?.substringBefore(';')?.trim()?.lowercase()?.let { MIME_EXT[it] }

    /** «Архив · ZIP», «Картинка · JPG», «Файл» — подпись файла в карточке и в загрузках. */
    fun qualityLabel(name: String, mime: String?): String {
        val e = extOf(name).ifEmpty { extForMime(mime).orEmpty() }
        val type = str(typeLabel(name, mime))
        return if (e.isEmpty()) type else "$type · ${e.uppercase()}"
    }

    fun isImage(mime: String?, name: String): Boolean = mime?.startsWith("image/") == true || extOf(name) in IMAGE_EXT

    /** Вид файла для подписи: «Архив», «Документ», «Картинка»… (ресурс строки). */
    fun typeLabel(name: String, mime: String?): Int {
        val e = extOf(name).ifEmpty { extForMime(mime).orEmpty() }
        val m = mime.orEmpty()
        return when {
            e in ARCHIVE_EXT -> R.string.ft_archive
            e in APP_EXT -> R.string.ft_app
            e in DOC_EXT -> R.string.ft_doc
            e in TABLE_EXT -> R.string.ft_table
            e in SLIDES_EXT -> R.string.ft_slides
            e in BOOK_EXT -> R.string.ft_book
            e in IMAGE_EXT || m.startsWith("image/") -> R.string.ft_image
            e in DISK_EXT -> R.string.ft_disk
            e in PROGRAM_EXT -> R.string.ft_program
            e in FONT_EXT -> R.string.ft_font
            e in SUBS_EXT -> R.string.ft_subs
            e == "torrent" -> R.string.ft_torrent
            e in TEXT_EXT || m.startsWith("text/") -> R.string.ft_text
            m.startsWith("audio/") || e in setOf("mp3", "m4a", "aac", "ogg", "opus", "flac", "wav") -> R.string.ft_audio
            m.startsWith("video/") || e in MEDIA_EXT -> R.string.ft_video
            else -> R.string.ft_file
        }
    }
}

/** Понятные тексты ошибок загрузки файла (ресурсы строк). */
object FileErrors {
    fun textFor(e: Throwable): Int? = when (e) {
        is HttpStatusException -> when (e.code) {
            401, 403 -> R.string.file_err_403
            404, 410 -> R.string.file_err_404
            416 -> R.string.file_err_changed
            429 -> R.string.file_err_429
            in 500..599 -> R.string.file_err_5xx
            else -> R.string.file_err_http
        }
        is javax.net.ssl.SSLHandshakeException -> R.string.file_err_ssl
        is FileDownloader.Incomplete -> R.string.file_err_incomplete
        else -> null
    }

    /** Сервер ответил ошибкой, которая может пройти сама (перегрузка, лимит запросов). */
    fun retryable(code: Int) = code == 408 || code == 429 || code in 500..599
}

/**
 * Загрузка файла по прямой ссылке (5.15): докачка после паузы и обрыва (Range + If-Range),
 * большие файлы — в несколько соединений, каждое пишет свой кусок прямо на место в файле.
 * Состояние кусков — в «имя.parts»: после перезапуска приложения загрузка продолжается.
 * Блокирующий вызов [run]; [stop] прерывает его сразу, недокачанное остаётся для продолжения.
 */
internal class FileDownloader(
    private val out: File,
    private val headers: Map<String, String>,
    private val connections: Int = 1,
    private val timeoutMs: Int = 20_000,
    private val retries: Int = 4,
    private val bufferSize: Int = BUF,
    /** F-01: тот же лимит скорости, что у yt-dlp, — «МБ/с» из настроек (0 — без лимита). */
    private val rateBytesPerSec: Long = 0,
    private val endpoint: NetProxy.Endpoint? = NetProxy.endpoint(),
    private val onProgress: (done: Long, total: Long, conns: Int) -> Unit = { _, _, _ -> },
) {
    private val throttle = RateLimit.Throttle(rateBytesPerSec)
    class Stopped : IOException(str(R.string.xb_stopped))
    /** Скачалось меньше, чем обещал сервер, и докачать не вышло. */
    class Incomplete(have: Long, want: Long) : IOException(str(R.string.xb_incomplete, have, want))
    private class RangeIgnored : IOException(str(R.string.xb_range_ignored))

    @Volatile var stopped = false
        private set
    @Volatile private var abort = false
    private val conns: MutableSet<HttpURLConnection> = ConcurrentHashMap.newKeySet()

    val part = File(out.path + ".part")
    val state = File(out.path + ".parts")

    fun stop() {
        stopped = true
        conns.forEach { runCatching { it.disconnect() } }
    }

    private fun halted() = stopped || abort

    private class Seg(val start: Long, val end: Long, done: Long) {
        val done = AtomicLong(done)
        val left get() = end - start + 1 - done.get()
    }

    /** Качает [rf] до конца в [out]. Бросает [Stopped], [HttpStatusException] или IOException (сеть). */
    fun run(rf: RemoteFile) {
        out.parentFile?.mkdirs()
        val saved = readState()
        val same = rf.validator != null && saved != null && saved.first == rf.size &&
            saved.second == stateTag(rf) && part.exists()
        if (rf.validator != null && rf.size >= SPLIT_MIN && rf.ranges && connections > 1) {
            val segs = saved?.third?.takeIf { segments ->
                same && part.length() == rf.size && segments.size in 1..MAX_CONNECTIONS &&
                    segments.first().start == 0L && segments.last().end == rf.size - 1 &&
                    segments.all { s -> s.start in 0..s.end && s.end < rf.size &&
                        s.done.get() in 0..(s.end - s.start + 1) } &&
                    segments.zipWithNext().all { (a, b) -> a.end + 1 == b.start }
            } ?: split(rf.size)
            try {
                segmented(rf, segs)
                finish(rf.size)
                onProgress(rf.size, rf.size, 0)
                return
            } catch (e: RangeIgnored) {
                // сервер всё же отдаёт только целиком — с начала одним соединением
                abort = false
                part.delete(); state.delete()
            }
        }
        val total = single(rf, resume = same && saved?.third.isNullOrEmpty())
        finish(total)
        onProgress(out.length(), out.length(), 0)
    }

    private fun split(size: Long): List<Seg> {
        val n = (size / SEG_MIN).coerceIn(1, minOf(connections, MAX_CONNECTIONS).toLong()).toInt()
        val step = size / n
        return (0 until n).map { i -> Seg(i * step, if (i == n - 1) size - 1 else (i + 1) * step - 1, 0) }
    }

    private fun segmented(rf: RemoteFile, segs: List<Seg>) {
        RandomAccessFile(part, "rw").use { if (it.length() != rf.size) it.setLength(rf.size) }
        writeState(rf, segs)
        val errors = ConcurrentLinkedQueue<Throwable>()
        val threads = segs.filter { it.left > 0 }.mapIndexed { i, s ->
            Thread({ runSegment(rf, s, errors) }, "file-part-$i").apply { isDaemon = true; start() }
        }
        var lastSave = System.currentTimeMillis()
        while (threads.any { it.isAlive }) {
            threads.firstOrNull { it.isAlive }?.join(PROGRESS_MS)
            onProgress(segs.sumOf { it.done.get() }, rf.size, threads.count { it.isAlive })
            val now = System.currentTimeMillis()
            if (now - lastSave >= 1000) { writeState(rf, segs); lastSave = now }
        }
        writeState(rf, segs)
        if (stopped) throw Stopped()
        errors.firstOrNull { it is RangeIgnored }?.let { throw it }
        errors.firstOrNull { it is HttpStatusException }?.let { throw it }
        errors.peek()?.let { throw it }
        val received = segs.sumOf { it.done.get() }
        if (received != rf.size) throw Incomplete(received, rf.size)
    }

    private fun runSegment(rf: RemoteFile, s: Seg, errors: ConcurrentLinkedQueue<Throwable>) {
        var attempt = 0
        val buf = ByteArray(bufferSize)
        while (s.left > 0 && !halted()) {
            val before = s.done.get()
            val from = s.start + before
            try {
                val c = request(rf, from, s.end)
                try {
                    val code = c.responseCode
                    if (code == 200 || code == 416) throw RangeIgnored()
                    if (code != 206) throw status(c, code)
                    if (!validRange(c, from, s.end, rf.size) ||
                        FileProbe.validator(c)?.let { it != rf.validator } == true) throw RangeIgnored()
                    RandomAccessFile(part, "rw").use { raf ->
                        raf.seek(from)
                        c.inputStream.use { inp ->
                            while (s.left > 0 && !halted()) {
                                val n = inp.read(buf, 0, minOf(buf.size.toLong(), s.left).toInt())
                                if (n < 0) break
                                raf.write(buf, 0, n)
                                throttle.consume(n)
                                s.done.addAndGet(n.toLong())
                            }
                        }
                    }
                    if (s.left > 0 && !halted()) throw IOException("unexpected end of stream")
                } finally {
                    conns.remove(c)
                    c.disconnect()
                }
            } catch (e: RangeIgnored) {
                errors += e; abort = true; conns.forEach { runCatching { it.disconnect() } }; return
            } catch (e: IOException) {
                if (halted()) return
                if (s.done.get() > before) attempt = 0
                val fatal = e is HttpStatusException && !FileErrors.retryable(e.code)
                if (fatal || ++attempt > retries) {
                    errors += e; abort = true; conns.forEach { runCatching { it.disconnect() } }; return
                }
                pause(attempt)
            }
        }
    }

    private fun single(rf: RemoteFile, resume: Boolean): Long {
        var have = if (resume) part.length() else { part.delete(); 0L }
        var total = rf.size
        var validator = rf.validator.takeIf { have > 0 }
        var attempt = 0
        val buf = ByteArray(bufferSize)
        var lastReport = 0L
        while (true) {
            if (halted()) throw Stopped()
            val before = have
            try {
                val c = request(rf.copy(validator = validator), if (have > 0) have else -1, -1)
                try {
                    val code = c.responseCode
                    if (code == 416 && have > 0) {
                        part.delete(); have = 0; continue
                    }
                    if (code !in 200..299) throw status(c, code)
                    val responseValidator = FileProbe.validator(c)
                    if (code == 206 && (!validRange(c, have, -1, if (have > 0) total else -1L) ||
                            (have > 0 && responseValidator != null && responseValidator != validator))) {
                        if (have == 0L) throw IOException("Invalid Content-Range")
                        part.delete(); have = 0; continue
                    }
                    val append = code == 206 && have > 0
                    if (!append) {
                        have = 0
                        validator = responseValidator
                    }
                    total = if (code == 206) FileProbe.totalFromRange(c.getHeaderField("Content-Range"))
                    else c.getHeaderField("Content-Length")?.trim()?.toLongOrNull() ?: -1L
                    FileOutputStream(part, append).use { os ->
                        if (!append) writeState(rf.copy(size = total, validator = validator), emptyList())
                        onProgress(have, total, 1)
                        c.inputStream.use { inp ->
                            while (!halted()) {
                                val n = inp.read(buf)
                                if (n < 0) break
                                os.write(buf, 0, n)
                                throttle.consume(n)
                                have += n
                                val now = System.currentTimeMillis()
                                if (now - lastReport >= PROGRESS_MS) { lastReport = now; onProgress(have, total, 1) }
                            }
                        }
                    }
                    if (halted()) throw Stopped()
                    if (total >= 0 && have != total) throw Incomplete(have, total)
                    return total
                } finally {
                    conns.remove(c)
                    c.disconnect()
                }
            } catch (e: Stopped) {
                throw e
            } catch (e: IOException) {
                if (halted()) throw Stopped()
                if (validator != null && have > before) attempt = 0
                val fatal = e is HttpStatusException && !FileErrors.retryable(e.code)
                if (fatal || ++attempt > retries) throw e
                pause(attempt)
                have = if (validator != null) part.length() else 0L
            }
        }
    }

    private fun validRange(c: HttpURLConnection, from: Long, to: Long, size: Long): Boolean {
        val match = CONTENT_RANGE.matchEntire(c.getHeaderField("Content-Range")?.trim().orEmpty()) ?: return false
        val start = match.groupValues[1].toLongOrNull() ?: return false
        val end = match.groupValues[2].toLongOrNull() ?: return false
        val total = match.groupValues[3].toLongOrNull() ?: return false
        return start == from && end >= start && end < total &&
            end == (if (to < 0) total - 1 else to) && (size <= 0 || total == size)
    }

    private val CONTENT_RANGE = Regex("bytes (\\d+)-(\\d+)/(\\d+)", RegexOption.IGNORE_CASE)

    @Suppress("ThrowsCount")
    private fun request(rf: RemoteFile, from: Long, to: Long): HttpURLConnection {
        // N-09: переадресацию CDN (302 на подписанную ссылку) обрабатываем сами — единожды
        // сохраняя конечный адрес, чтобы все куски и докачка шли на него же
        var url = resolved ?: rf.url
        var hops = 0
        while (true) {
            val c = FileProbe.open(url, headers, timeoutMs, endpoint)
            if (from >= 0) {
                c.setRequestProperty("Range", "bytes=$from-" + if (to >= 0) "$to" else "")
                // файл на сервере сменился — сервер отдаст его целиком (200), и мы начнём заново
                rf.validator?.let { c.setRequestProperty("If-Range", it) }
            }
            conns += c
            if (halted()) { conns.remove(c); c.disconnect(); throw Stopped() }
            val code = try {
                c.responseCode
            } catch (e: IOException) {
                conns.remove(c)
                runCatching { c.disconnect() }
                throw e
            }
            if (code in 300..399 && code != 304) {
                val loc = c.getHeaderField("Location")
                conns.remove(c)
                runCatching { c.disconnect() }
                if (loc.isNullOrBlank()) throw HttpStatusException(code, "HTTP Error $code: " + str(R.string.xb_redirect_no_location))
                if (++hops > MAX_REDIRECTS) throw IOException("Too many redirects")
                url = FileProbe.normalize(URL(URL(url), loc).toString())
                continue
            }
            resolved = url
            return c
        }
    }

    /** Конечный адрес после переадресаций — все следующие запросы идут на него. */
    @Volatile private var resolved: String? = null

    private fun status(c: HttpURLConnection, code: Int) =
        HttpStatusException(code, "HTTP Error $code: ${runCatching { c.responseMessage }.getOrNull().orEmpty()}".trim())

    /** Пауза перед повтором: 1, 2, 4, 6… с; [stop] прерывает её сразу. */
    private fun pause(attempt: Int) {
        val until = System.currentTimeMillis() + minOf(1000L * (1 shl (attempt - 1).coerceAtMost(3)), 8000L)
        while (!halted() && System.currentTimeMillis() < until) Thread.sleep(50)
    }

    private fun finish(size: Long) {
        if (stopped) throw Stopped()
        val have = part.length()
        if (size >= 0 && have != size) throw Incomplete(have, size)
        replace(part, out)
        state.delete()
    }

    /**
     * N-11: прежний файл не удаляется до успешного переименования нового. Сначала отводим его
     * в сторону; если замена не удалась — возвращаем на место, и пользователь ничего не теряет.
     */
    @Suppress("ThrowsCount")
    private fun replace(from: File, to: File) {
        if (!to.exists()) {
            if (!from.renameTo(to)) throw IOException(str(R.string.xb_rename_failed, from.name))
            return
        }
        val backup = File(to.parentFile, to.name + ".bak")
        backup.delete()
        if (!to.renameTo(backup)) throw IOException(str(R.string.xb_rename_failed, from.name))
        if (from.renameTo(to)) {
            backup.delete()
            return
        }
        backup.renameTo(to)
        throw IOException(str(R.string.xb_rename_failed, from.name))
    }

    // ---------- Состояние кусков: «grabbit-parts 1», размер и ETag, затем «начало конец скачано» ----------

    private fun writeState(rf: RemoteFile, segs: List<Seg>) {
        if (stopped && !part.exists()) return
        val text = buildString {
            append("grabbit-parts 1\n").append(rf.size).append(' ').append(stateTag(rf)).append('\n')
            segs.forEach { append(it.start).append(' ').append(it.end).append(' ').append(it.done.get()).append('\n') }
        }
        runCatching {
            val tmp = File(state.path + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(state)) { state.delete(); tmp.renameTo(state) }
        }
    }

    /** ETag или Last-Modified без пробелов — одним словом в строке состояния. */
    private fun stateTag(rf: RemoteFile) = (rf.validator ?: "-").replace(Regex("\\s+"), "_")

    /** (размер, ETag, куски) или null. */
    private fun readState(): Triple<Long, String, List<Seg>>? = runCatching {
        val lines = state.readLines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.firstOrNull() != "grabbit-parts 1") return null
        val head = lines[1].split(' ')
        val segs = lines.drop(2).map { l -> l.split(' ').let { p -> Seg(p[0].toLong(), p[1].toLong(), p[2].toLong()) } }
        Triple(head[0].toLong(), head.getOrElse(1) { "-" }, segs)
    }.getOrNull()

    companion object {
        /** Файлы меньше — одним соединением: несколько только замедлят начало */
        const val SPLIT_MIN = 4L shl 20
        /** Кусок не меньше 2 МБ */
        private const val SEG_MIN = 2L shl 20
        /** Не больше, чем предлагает настройка «Соединений на файл»: 16 быстрых потоков ускоряют большие файлы */
        const val MAX_CONNECTIONS = 16
        private const val BUF = 64 * 1024
        private const val PROGRESS_MS = 250L
        /** N-09: предел цепочки переадресаций у самой загрузки. */
        private const val MAX_REDIRECTS = 10
    }
}

/** Идущие загрузки файлов: пауза и отмена останавливают их сразу (как процессы yt-dlp). */
internal object FileTransfers {
    private val active = ConcurrentHashMap<String, FileDownloader>()
    fun register(id: String, d: FileDownloader) { active[id] = d }
    fun unregister(id: String, d: FileDownloader) { active.remove(id, d) }
    fun stop(id: String) { active.remove(id)?.stop() }
}

/**
 * F-01: общий лимит скорости. Раньше «Ограничение скорости» действовало только на yt-dlp,
 * и файл по прямой ссылке качался на полной скорости.
 */
internal object RateLimit {
    /** «5M», «500K», «1.5M», «0» (без лимита) → байт в секунду. */
    fun parse(value: String): Long {
        val v = value.trim().lowercase()
        if (v.isEmpty() || v == "0" || v == "off") return 0
        val m = Regex("^([\\d]+(?:[.,]\\d+)?)\\s*([kmg]?)(?:i?b)?(?:/s)?$").find(v) ?: return 0
        val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return 0
        val mult = when (m.groupValues[2]) {
            "k" -> 1024.0
            "m" -> 1024.0 * 1024
            "g" -> 1024.0 * 1024 * 1024
            else -> 1.0
        }
        return (n * mult).toLong().coerceAtLeast(0)
    }

    /** Простой token bucket: спит, когда исчерпана секундная порция; прерывается [stop]. */
    class Throttle(private val bytesPerSec: Long) {
        private val lock = Any()
        private var allowance = bytesPerSec.toDouble()
        private var last = System.nanoTime()

        fun consume(read: Int) {
            if (bytesPerSec <= 0 || read <= 0) return
            synchronized(lock) {
                val now = System.nanoTime()
                allowance = (allowance + (now - last) / 1e9 * bytesPerSec).coerceAtMost(bytesPerSec.toDouble())
                last = now
                allowance -= read
                if (allowance < 0) {
                    val waitMs = (-allowance / bytesPerSec * 1000).toLong().coerceIn(1, 1000)
                    Thread.sleep(waitMs)
                    allowance = 0.0
                    last = System.nanoTime()
                }
            }
        }
    }
}

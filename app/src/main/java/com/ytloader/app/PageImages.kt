package com.ytloader.app

import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Картинки страницы без видео (5.15): фото поста или статьи из og:image, twitter:image и
 * похожих меток — их ставят почти все сайты (соцсети, новости, Pinterest, блоги).
 */
object PageImages {
    private const val TAG = "Images"
    private const val MAX_HTML = 1_500_000
    private const val MAX_IMAGES = 20
    /** Так сайты отдают метки для превью ссылок даже тем, кому не показывают страницу без JS */
    private const val PREVIEW_UA = "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)"

    data class Page(val title: String?, val images: List<String>)

    private val META = Regex("<meta\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val LINK = Regex("<link\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val ATTR = Regex("([a-zA-Z_:.-]+)\\s*=\\s*(\"([^\"]*)\"|'([^']*)'|([^\\s\"'>]+))")
    private val CHARSET = Regex("charset\\s*=\\s*[\"']?([\\w-]+)", RegexOption.IGNORE_CASE)
    private val TITLE = Regex("<title[^>]*>([^<]{1,300})</title>", RegexOption.IGNORE_CASE)

    private fun attrs(tag: String): Map<String, String> =
        ATTR.findAll(tag).associate { m ->
            m.groupValues[1].lowercase() to (m.groups[3]?.value ?: m.groups[4]?.value ?: m.groups[5]?.value).orEmpty()
        }

    /** Картинки и заголовок из HTML; [base] — адрес страницы для относительных ссылок. */
    fun parse(html: String, base: String): Page {
        val og = ArrayList<String>()
        val tw = ArrayList<String>()
        val other = ArrayList<String>()
        var ogTitle: String? = null
        var twTitle: String? = null
        for (m in META.findAll(html)) {
            val a = attrs(m.value)
            val key = (a["property"] ?: a["name"] ?: a["itemprop"])?.lowercase() ?: continue
            val v = a["content"]?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            when (key) {
                "og:image", "og:image:url", "og:image:secure_url" -> og += v
                "twitter:image", "twitter:image:src" -> tw += v
                "image", "thumbnailurl" -> other += v
                "og:title" -> ogTitle = ogTitle ?: v
                "twitter:title" -> twTitle = twTitle ?: v
            }
        }
        for (m in LINK.findAll(html)) {
            val a = attrs(m.value)
            if (a["rel"]?.lowercase() == "image_src") a["href"]?.trim()?.takeIf { it.isNotEmpty() }?.let { other += it }
        }
        val raw = og.ifEmpty { tw.ifEmpty { other } }
        val images = raw.asSequence()
            .map { resolve(base, unescape(it)) }
            .filterNotNull()
            .filter { ok(it) }
            .map { upgrade(it) }
            .distinct()
            .take(MAX_IMAGES)
            .toList()
        val title = (ogTitle ?: twTitle ?: TITLE.find(html)?.groupValues?.get(1))
            ?.let { unescape(it).replace(Regex("\\s+"), " ").trim() }?.takeIf { it.isNotEmpty() }
        return Page(title, images)
    }

    private fun ok(u: String): Boolean {
        val l = u.lowercase().substringBefore('?')
        return (l.startsWith("http://") || l.startsWith("https://")) &&
            !l.endsWith(".ico") && !l.endsWith(".svg") && "favicon" !in l
    }

    private fun resolve(base: String, v: String): String? = runCatching {
        when {
            v.startsWith("//") -> base.substringBefore("//") + v
            v.startsWith("http://") || v.startsWith("https://") -> v
            else -> URI(base).resolve(v.replace(" ", "%20")).toString()
        }
    }.getOrNull()

    internal fun unescape(s: String): String = s
        .replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&#x2F;", "/").replace("&#47;", "/")
        .replace(Regex("&#(\\d+);")) { r -> r.groupValues[1].toIntOrNull()?.takeIf { it in 32..0x10FFFF }?.let { String(Character.toChars(it)) } ?: r.value }

    /** Картинка в полном размере там, где это видно по ссылке: X/Twitter (name=orig). */
    internal fun upgrade(u: String): String {
        if ("pbs.twimg.com/media/" in u) {
            val base = u.substringBefore('?')
            val q = u.substringAfter('?', "").split('&').filter { it.isNotEmpty() && !it.startsWith("name=") }
            return base + "?" + (q + "name=orig").joinToString("&")
        }
        return u
    }

    /** Pinterest отдаёт в метках уменьшенную копию — оригинал по тому же пути, если он есть. */
    private fun original(u: String): String {
        val m = Regex("^(https://i\\.pinimg\\.com/)\\d+x(?:\\d+)?/(.+)$").find(u) ?: return u
        val orig = m.groupValues[1] + "originals/" + m.groupValues[2]
        return if (exists(orig)) orig else u
    }

    private fun exists(u: String): Boolean = runCatching {
        val c = URL(u).openConnection() as HttpURLConnection
        c.requestMethod = "HEAD"; c.connectTimeout = 5000; c.readTimeout = 5000
        c.setRequestProperty("User-Agent", DownloadService.BROWSER_UA)
        try { c.responseCode in 200..299 } finally { c.disconnect() }
    }.getOrDefault(false)

    /** Страница и её картинки; null — не загрузилась или картинок нет. */
    fun fetch(url: String, ua: String? = null): Page? {
        var page: Page? = null
        for (agent in listOfNotNull(ua ?: DownloadService.BROWSER_UA, PREVIEW_UA)) {
            val html = runCatching { download(url, agent) }
                .onFailure { AppLog.d(TAG, "Страница не загрузилась (${agent.take(20)}…): ${it.message}") }.getOrNull() ?: continue
            val p = parse(html, url)
            if (p.images.isNotEmpty()) { page = p; break }
            if (page == null) page = p
        }
        val p = page?.takeIf { it.images.isNotEmpty() } ?: return null
        return p.copy(images = p.images.mapIndexed { i, u -> if (i < 3) original(u) else u })
    }

    private fun download(url: String, ua: String): String {
        var cur = FileProbe.normalize(url)
        repeat(6) {
            val c = URL(cur).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 10_000; c.readTimeout = 15_000
            c.setRequestProperty("User-Agent", ua)
            c.setRequestProperty("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8")
            c.setRequestProperty("Accept-Language", "ru,en;q=0.8")
            try {
                val code = c.responseCode
                if (code in 300..399) {
                    cur = URL(URL(cur), c.getHeaderField("Location") ?: error("redirect without Location")).toString()
                    return@repeat
                }
                if (code !in 200..299) throw HttpStatusException(code, "HTTP Error $code")
                val type = c.contentType.orEmpty().lowercase()
                if (type.isNotEmpty() && "html" !in type && "xml" !in type) error("not a page: $type")
                val bytes = c.inputStream.use { inp ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    while (out.size() < MAX_HTML) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
                // кодировка из заголовка, иначе из <meta charset> (старые сайты — windows-1251)
                val head = String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1)
                val charset = (CHARSET.find(type) ?: CHARSET.find(head))?.groupValues?.get(1)
                    ?.let { runCatching { charset(it) }.getOrNull() } ?: Charsets.UTF_8
                return String(bytes, charset)
            } finally {
                c.disconnect()
            }
        }
        error("too many redirects")
    }

    /**
     * Карточка для ссылки без видео: одна картинка — как файл, несколько — список с выбором.
     * null — картинок на странице нет.
     */
    fun info(url: String): MediaInfo? {
        val page = fetch(url) ?: return null
        val host = runCatching { URI(url).host }.getOrNull()?.removePrefix("www.")?.removePrefix("m.")
        val platform = Links.platform(url)
        AppLog.i(TAG, "На странице нет видео, картинок: ${page.images.size}")
        if (page.images.size == 1) {
            val img = page.images[0]
            val rf = runCatching { FileProbe.probe(img, mapOf("Referer" to url)) }.getOrNull()?.takeIf { it.kind != FileKind.PAGE }
                ?: RemoteFile(img, FileProbe.nameFromUrl(img).ifEmpty { "image.jpg" }, null, -1, false, FileKind.FILE)
            return MediaInfo(
                url = url, title = page.title ?: rf.name, uploader = host, thumbnail = img, duration = 0, views = 0,
                uploadDate = null, platform = platform, isLive = false, isPlaylist = false, entries = emptyList(),
                formats = emptyList(), audioSize = 0, file = rf.copy(kind = FileKind.FILE), images = true,
            )
        }
        return MediaInfo(
            url = url, title = page.title ?: host ?: url, uploader = host, thumbnail = page.images[0], duration = 0, views = 0,
            uploadDate = null, platform = platform, isLive = false, isPlaylist = true,
            entries = page.images.mapIndexed { i, u ->
                Entry(url = u, title = str(R.string.img_entry), thumbnail = u, duration = 0, episodeNo = i + 1)
            },
            formats = emptyList(), audioSize = 0, images = true,
        )
    }
}

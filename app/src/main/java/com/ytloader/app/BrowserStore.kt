package com.ytloader.app

import org.json.JSONArray
import org.json.JSONObject

/** Закладки и история встроенного браузера + его стартовая страница. */
object BrowserStore {
    data class Page(val url: String, val title: String)

    private const val HISTORY_MAX = 30
    private const val BOOKMARKS_MAX = 300

    /** Популярные видеосайты на стартовой странице. */
    val SITES = listOf(
        Page("https://m.youtube.com", "YouTube"),
        Page("https://vkvideo.ru", str(R.string.xa_platform_vk_video)),
        Page("https://rutube.ru", "Rutube"),
        Page("https://dzen.ru/video", str(R.string.xa_platform_dzen)),
        Page("https://www.twitch.tv", "Twitch"),
        Page("https://www.tiktok.com", "TikTok"),
        Page("https://www.instagram.com", "Instagram"),
        Page("https://x.com", "X"),
        Page("https://www.reddit.com", "Reddit"),
        Page("https://ok.ru/video", "OK"),
        Page("https://vimeo.com", "Vimeo"),
        Page("https://www.bilibili.tv", "Bilibili"),
        Page("https://soundcloud.com", "SoundCloud"),
        Page("https://coub.com", "Coub"),
        Page("https://kick.com", "Kick"),
        Page("https://streamable.com", "Streamable"),
        Page("https://www.dailymotion.com", "Dailymotion"),
        Page("https://www.facebook.com/watch", "Facebook"),
    )

    fun parse(json: String): List<Page> = runCatching {
        val a = JSONArray(json.ifEmpty { "[]" })
        (0 until a.length()).mapNotNull { i ->
            a.optJSONObject(i)?.let { o -> o.optString("u").takeIf { it.startsWith("http") }?.let { Page(it, o.optString("t")) } }
        }
    }.getOrDefault(emptyList())

    fun encode(list: List<Page>): String =
        JSONArray().apply { list.forEach { put(JSONObject().put("u", it.url).put("t", it.title)) } }.toString()

    @Synchronized fun bookmarks() = parse(Prefs.browserBookmarks)
    @Synchronized fun history() = parse(Prefs.browserHistory)

    @Synchronized fun isBookmarked(url: String) = bookmarks().any { same(it.url, url) }

    /** Добавить или убрать закладку. true — теперь в закладках. */
    @Synchronized
    fun toggleBookmark(url: String, title: String): Boolean {
        val list = bookmarks()
        return if (list.any { same(it.url, url) }) {
            Prefs.browserBookmarks = encode(list.filterNot { same(it.url, url) }); false
        } else {
            // P-12: у закладок есть предел — один JSON в настройках иначе растёт без границы
            Prefs.browserBookmarks = encode((listOf(Page(url, title.ifBlank { url })) + list).take(BOOKMARKS_MAX)); true
        }
    }

    @Synchronized
    fun removeBookmark(url: String) { Prefs.browserBookmarks = encode(bookmarks().filterNot { same(it.url, url) }) }

    @Synchronized
    fun addHistory(url: String, title: String) {
        if (!url.startsWith("http")) return
        Prefs.browserHistory = encode(pushHistory(history(), Page(url, title), HISTORY_MAX))
    }

    @Synchronized fun clearHistory() { Prefs.browserHistory = "" }

    internal fun pushHistory(list: List<Page>, p: Page, max: Int): List<Page> =
        (listOf(p) + list.filterNot { same(it.url, p.url) }).take(max)

    private fun same(a: String, b: String) = a.trimEnd('/') == b.trimEnd('/')

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    /** Стартовая страница: сайты, закладки, недавние. Тёмная или светлая — по системе. */
    fun startPage(dark: Boolean): String {
        val bg = if (dark) "#121117" else "#F6F4FA"
        val card = if (dark) "#1E1C26" else "#FFFFFF"
        val fg = if (dark) "#F3F1F8" else "#1B1A20"
        val dim = if (dark) "#A8A5B3" else "#66646E"
        fun tile(p: Page) = """<a class="tile" href="${esc(p.url)}"><span class="ic">${esc(p.title.take(1).uppercase())}</span><span>${esc(p.title)}</span></a>"""
        fun row(p: Page, removable: Boolean) = """<div class="row"><a class="link" href="${esc(p.url)}"><b>${esc(p.title.ifBlank { p.url })}</b><small>${esc(p.url.removePrefix("https://").removePrefix("http://").take(60))}</small></a>""" +
            (if (removable) """<a class="x" href="grabbit://remove?u=${java.net.URLEncoder.encode(p.url, "UTF-8")}">✕</a>""" else "") + "</div>"
        val bm = bookmarks()
        val hist = history().take(10)
        // P-12: HTML пересобирается целиком только когда данные действительно изменились
        val htmlKey = "$dark|" + bm.joinToString("\u0000") { it.url + it.title } + "|" + hist.joinToString("\u0000") { it.url + it.title }
        cachedHtml?.takeIf { cachedKey == htmlKey }?.let { return it }
        val html = buildString {
            append("""<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Grabbit</title><style>
body{margin:0;padding:18px 16px 40px;background:$bg;color:$fg;font-family:sans-serif}
h1{font-size:22px;margin:6px 0 4px}p.sub{color:$dim;margin:0 0 18px;font-size:14px}
h2{font-size:13px;text-transform:uppercase;letter-spacing:.06em;color:$dim;margin:22px 0 10px}
.grid{display:grid;grid-template-columns:repeat(4,1fr);gap:10px}
.tile{display:flex;flex-direction:column;align-items:center;gap:6px;text-decoration:none;color:$fg;font-size:12px;text-align:center}
.ic{width:52px;height:52px;border-radius:16px;background:$card;display:flex;align-items:center;justify-content:center;font-weight:700;font-size:20px;box-shadow:0 1px 3px rgba(0,0,0,.12)}
.row{display:flex;align-items:center;background:$card;border-radius:16px;margin-bottom:8px}
.link{flex:1;min-width:0;padding:12px 14px;text-decoration:none;color:$fg;display:flex;flex-direction:column}
.link b{font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}.link small{color:$dim;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.x{padding:12px 16px;color:$dim;text-decoration:none}
</style></head><body><h1>Grabbit 🐰</h1><p class="sub">""")
            append(esc(str(R.string.browser_start_podskazka)))
            append("""</p><div class="grid">""")
            SITES.forEach { append(tile(it)) }
            append("</div>")
            if (bm.isNotEmpty()) {
                append("<h2>${esc(str(R.string.browser_zakladki))}</h2>")
                bm.forEach { append(row(it, true)) }
            }
            if (hist.isNotEmpty()) {
                append("<h2>${esc(str(R.string.browser_nedavnie))}</h2>")
                hist.forEach { append(row(it, false)) }
            }
            append("</body></html>")
        }
        cachedKey = htmlKey
        cachedHtml = html
        return html
    }

    @Volatile private var cachedKey: String? = null
    @Volatile private var cachedHtml: String? = null
}

package com.ytloader.app.ui

import com.ytloader.app.str

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.ytloader.app.AppLog
import com.ytloader.app.Links
import com.ytloader.app.Prefs
import com.ytloader.app.R

/**
 * Вход в YouTube прямо в приложении: после входа cookies сайта сохраняются в cookies.txt,
 * и yt-dlp скачивает видео 18+, «только для спонсоров» и проходит проверку «Sign in to confirm».
 */
class LoginActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var toolbar: MaterialToolbar
    private var saved = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        EdgeToEdgeHelper.enable(this)
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        toolbar = MaterialToolbar(this).apply {
            title = str(R.string.login_vhod_v_youtube)
            subtitle = str(R.string.login_voydite_v_akkaunt_google)
            setNavigationIcon(R.drawable.ic_close)
            setNavigationOnClickListener { finish() }
            menu.add(0, 1, 0, str(R.string.adapter_gotovo)).setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { if (it.itemId == 1) { saveAndFinish(manual = true); true } else false }
        }
        val progress = LinearProgressIndicator(this).apply { isIndeterminate = false; max = 100 }
        web = WebView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toolbar, ViewGroup.LayoutParams.MATCH_PARENT, (56 * d).toInt())
            addView(progress, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
        EdgeToEdgeHelper.applyPaddingInsets(root, top = true, bottom = true, horizontal = true, includeIme = true)

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            // Google не пускает во встроенные браузеры с пометкой «wv» — убираем её
            userAgentString = WebSettings.getDefaultUserAgent(this@LoginActivity).replace("; wv", "")
        }
        web.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                progress.setProgressCompat(p, true)
                progress.visibility = if (p >= 100) View.INVISIBLE else View.VISIBLE
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = false
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                toolbar.subtitle = android.net.Uri.parse(url).host
            }
            override fun onPageFinished(view: WebView, url: String) {
                // вернулись на YouTube уже со входом — сохраняем сами (S-13: проверка хоста, не подстроки)
                if (!saved && isYoutube(url) && isLoggedIn()) saveAndFinish(manual = false)
            }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })
        if (savedInstanceState == null) {
            web.loadUrl("https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fm.youtube.com%2F")
        } else web.restoreState(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    private fun isLoggedIn(): Boolean {
        val c = CookieManager.getInstance().getCookie("https://www.youtube.com").orEmpty()
        return "LOGIN_INFO=" in c || "SAPISID=" in c || "__Secure-3PSID=" in c
    }

    private fun isYoutube(url: String): Boolean {
        val host = Links.host(url)
        return Links.matchesDomain(host, "youtube.com") || Links.matchesDomain(host, "youtube-nocookie.com")
    }

    private fun saveAndFinish(manual: Boolean) {
        val text = CookiesExport.netscape(CookieManager.getInstance(), LOGIN_SITES)
        if (!isLoggedIn()) {
            if (manual) Toast.makeText(this, str(R.string.login_vhod_esche_ne_vypolnen), Toast.LENGTH_SHORT).show()
            return
        }
        saved = true
        // S-11: заменяем только записи Google/YouTube, вход на других сайтах не стираем
        val file = Prefs.cookiesFile()
        val old = runCatching { file.readText() }.getOrDefault("")
        val merged = CookiesExport.merge(old, text, LOGIN_DOMAINS)
        val savedOk = runCatching {
            val tmp = java.io.File(file.parentFile, file.name + ".tmp")
            tmp.writeText(merged)
            if (!tmp.renameTo(file)) { file.delete(); check(tmp.renameTo(file)) }
        }.isSuccess
        if (!savedOk) AppLog.e("Login", str(R.string.audit_cookie_failed))
        // сессию из WebView убираем: иначе YouTube «обновит» её при просмотре во встроенном
        // браузере, и сохранённые cookies устареют («подтвердите, что вы не бот»). Так советует wiki yt-dlp
        CookiesExport.forget(CookieManager.getInstance(), LOGIN_SITES)
        CookieManager.getInstance().flush()
        val n = merged.lines().count { it.isNotBlank() && !it.startsWith("#") }
        AppLog.i("Login", "Вход в YouTube выполнен, сохранено cookies: $n")
        Toast.makeText(this, if (savedOk) str(R.string.login_vhod_vypolnen_cookies_sohraneny) else str(R.string.audit_cookie_failed),
            Toast.LENGTH_SHORT).show()
        setResult(RESULT_OK)
        finish()
    }

    override fun onDestroy() {
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }
}

private val LOGIN_SITES = listOf("https://www.youtube.com" to ".youtube.com", "https://accounts.google.com" to ".google.com")

/** Домены, записи которых заменяются при входе (S-11): остальные сайты остаются как были. */
private val LOGIN_DOMAINS = setOf(
    ".youtube.com", "youtube.com", "www.youtube.com",
    ".google.com", "google.com", "accounts.google.com",
)

/** Cookies из WebView в формате Netscape (cookies.txt), который понимает yt-dlp. */
object CookiesExport {
    /**
     * Удаляет cookies сайтов из WebView: у CookieManager нет удаления по домену, поэтому
     * каждую cookie перезаписываем просроченной — и для домена, и для самого хоста.
     */
    fun forget(cm: CookieManager, sites: List<Pair<String, String>>) {
        for ((url, domain) in sites) {
            val raw = cm.getCookie(url) ?: continue
            for (name in names(raw)) {
                val dead = "$name=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/; Secure"
                if (!name.startsWith("__Host-")) cm.setCookie(url, "$dead; Domain=$domain")
                cm.setCookie(url, dead)
            }
        }
    }

    /** Имена cookies из заголовка «a=1; b=2». */
    fun names(raw: String): List<String> =
        raw.split(';').mapNotNull { p -> p.trim().substringBefore('=').trim().takeIf { it.isNotEmpty() && '=' in p } }.distinct()

    fun netscape(cm: CookieManager, sites: List<Pair<String, String>>): String {
        val seen = HashSet<String>()
        return buildString {
            appendLine("# Netscape HTTP Cookie File")
            appendLine(str(R.string.login_grabbit_vhod_v_youtube))
            for ((url, domain) in sites) {
                val raw = cm.getCookie(url) ?: continue
                lines(raw, domain).forEach { if (seen.add(it.substringBefore('\t') + it.split('\t').getOrNull(5))) appendLine(it) }
            }
        }
    }

    /**
     * S-11/S-12: добавляет cookies сайтов к уже сохранённым. Заменяются только строки
     * перечисленных доменов, остальные сайты не трогаем, область cookie не расширяем.
     */
    fun merge(old: String, fresh: String, domains: Set<String>): String {
        val replaced = domains.map { it.lowercase() }.toSet()
        val keep = old.lines().filter { l ->
            l.isNotBlank() && !l.startsWith("#") && l.substringBefore('\t').lowercase() !in replaced
        }
        val add = fresh.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        return (listOf("# Netscape HTTP Cookie File") + keep + add).joinToString("\n") + "\n"
    }

    /** «a=1; b=2» → строки cookies.txt для домена (сессионные, без выдуманного срока на год). */
    fun lines(raw: String, domain: String): List<String> =
        raw.split(';').mapNotNull { part ->
            val p = part.trim()
            val eq = p.indexOf('=')
            if (eq <= 0) return@mapNotNull null
            val name = p.substring(0, eq).trim()
            val value = p.substring(eq + 1).trim()
            if (name.isEmpty() || value.isEmpty()) return@mapNotNull null
            listOf(domain, if (domain.startsWith(".")) "TRUE" else "FALSE", "/", "TRUE", "0", name, value).joinToString("\t")
        }

    /**
     * Импорт Netscape-файла (S-12, P-17): проверяем каждую строку, а не только наличие табуляции.
     * Непонятные строки отбрасываем, комментарии сохраняем. null — формат не распознан.
     */
    fun sanitizeNetscape(text: String, maxBytes: Int = 2 * 1024 * 1024): String? {
        if (text.toByteArray(Charsets.UTF_8).size > maxBytes) return null
        val rows = ArrayList<String>()
        var valid = 0
        text.replace("\r\n", "\n").lines().forEach { line ->
            val l = line.trim()
            if (l.isEmpty()) return@forEach
            if (l.startsWith("#")) { rows += l; return@forEach }
            val fields = l.split('\t')
            if (fields.size < 7) return@forEach
            val domain = fields[0].trim().removePrefix("#HttpOnly_").trim()
            if (domain.isEmpty() || domain.any { it.isWhitespace() }) return@forEach
            val name = fields[5].trim()
            val value = fields[6]
            if (name.isEmpty() || value.isEmpty()) return@forEach
            val path = fields[2].trim().ifEmpty { "/" }
            val expiry = fields[4].trim().toLongOrNull() ?: 0L
            rows += listOf(domain, fields[1].trim().ifEmpty { "FALSE" }, path, fields[3].trim().ifEmpty { "TRUE" },
                expiry.toString(), name, value).joinToString("\t")
            valid++
        }
        if (valid == 0) return null
        return (listOf("# Netscape HTTP Cookie File") + rows).joinToString("\n") + "\n"
    }

    /** S-15: домены, для которых есть сохранённые cookies в Netscape-файле. */
    fun domains(text: String): List<Pair<String, Int>> {
        val counts = LinkedHashMap<String, Int>()
        text.lineSequence().forEach { raw ->
            val l = raw.trim()
            if (l.isEmpty() || l.startsWith("#")) return@forEach
            val dom = l.substringBefore('\t').trim().removePrefix(".").lowercase()
            if (dom.isNotEmpty()) counts[dom] = (counts[dom] ?: 0) + 1
        }
        return counts.entries.sortedByDescending { it.value }.map { it.key to it.value }
    }

    /** S-15: удаляет cookies только выбранного домена и его поддоменов. */
    fun removeDomain(text: String, domain: String): String {
        val norm = domain.removePrefix(".").lowercase()
        val kept = text.lineSequence().filter { raw ->
            val l = raw.trim()
            if (l.isEmpty()) return@filter false
            if (l.startsWith("#")) return@filter true
            val dom = l.substringBefore('\t').trim().removePrefix(".").lowercase()
            dom != norm && !dom.endsWith(".$norm")
        }.toList()
        return if (kept.none { !it.startsWith("#") }) "" else kept.joinToString("\n") + "\n"
    }

    /** P-17: читаем импорт порциями и с пределом, а не «весь файл в память». */
    fun readLimited(input: java.io.InputStream, maxBytes: Int = 2 * 1024 * 1024): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > maxBytes) error("cookie file too large")
            out.write(buf, 0, n)
        }
        return out.toString("UTF-8")
    }
}

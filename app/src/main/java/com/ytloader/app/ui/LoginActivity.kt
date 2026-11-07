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
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(toolbar, ViewGroup.LayoutParams.MATCH_PARENT, (56 * d).toInt())
            addView(progress, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        })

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
                // вернулись на YouTube уже со входом — сохраняем сами
                if (!saved && "youtube.com" in url && isLoggedIn()) saveAndFinish(manual = false)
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

    private fun saveAndFinish(manual: Boolean) {
        val text = CookiesExport.netscape(CookieManager.getInstance(), LOGIN_SITES)
        if (!isLoggedIn()) {
            if (manual) Toast.makeText(this, str(R.string.login_vhod_esche_ne_vypolnen), Toast.LENGTH_SHORT).show()
            return
        }
        saved = true
        Prefs.cookiesFile().writeText(text)
        // сессию из WebView убираем: иначе YouTube «обновит» её при просмотре во встроенном
        // браузере, и сохранённые cookies устареют («подтвердите, что вы не бот»). Так советует wiki yt-dlp
        CookiesExport.forget(CookieManager.getInstance(), LOGIN_SITES)
        CookieManager.getInstance().flush()
        val n = text.lines().count { it.isNotBlank() && !it.startsWith("#") }
        AppLog.i("Login", "Вход в YouTube выполнен, сохранено cookies: $n")
        Toast.makeText(this, str(R.string.login_vhod_vypolnen_cookies_sohraneny), Toast.LENGTH_SHORT).show()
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
        val expires = System.currentTimeMillis() / 1000 + 365L * 24 * 3600
        val seen = HashSet<String>()
        return buildString {
            appendLine("# Netscape HTTP Cookie File")
            appendLine(str(R.string.login_grabbit_vhod_v_youtube))
            for ((url, domain) in sites) {
                val raw = cm.getCookie(url) ?: continue
                lines(raw, domain, expires).forEach { if (seen.add(it.substringBefore('\t') + it.split('\t').getOrNull(5))) appendLine(it) }
            }
        }
    }

    /** Добавляет cookies одного сайта к уже сохранённым: старые строки этого домена заменяются. */
    fun merge(old: String, fresh: String, domain: String): String {
        val keep = old.lines().filter { l ->
            l.isNotBlank() && !l.startsWith("#") && l.substringBefore('\t') != domain
        }
        val add = fresh.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        return (listOf("# Netscape HTTP Cookie File") + keep + add).joinToString("\n") + "\n"
    }

    /** «a=1; b=2» → строки cookies.txt для домена */
    fun lines(raw: String, domain: String, expires: Long): List<String> =
        raw.split(';').mapNotNull { part ->
            val p = part.trim()
            val eq = p.indexOf('=')
            if (eq <= 0) return@mapNotNull null
            val name = p.substring(0, eq).trim()
            val value = p.substring(eq + 1).trim()
            listOf(domain, "TRUE", "/", "TRUE", expires.toString(), name, value).joinToString("\t")
        }
}

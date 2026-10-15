package com.ytloader.app.ui

import com.ytloader.app.str

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.ytloader.app.AppLog
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.MediaSniffer
import com.ytloader.app.Prefs
import com.ytloader.app.R

/**
 * Встроенный браузер: любая страница → «Скачать страницу» (yt-dlp разбирает её сам)
 * или «Видео на странице» — потоки, которые страница загружает (HLS, DASH, MP4…).
 * «Сохранить вход» переносит cookies сайта в cookies.txt — закрытые видео качаются со входом.
 */
class BrowserActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var address: EditText
    private lateinit var foundBtn: MaterialButton
    private val sniffer = MediaSniffer()
    @Volatile private var pageUrl: String = ""
    @Volatile private var pageTitle: String = ""

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val close = iconButton(R.drawable.ic_close, str(R.string.browser_zakryt)) { finish() }
        address = EditText(this).apply {
            setSingleLine()
            hint = str(R.string.browser_adres_hint)
            imeOptions = EditorInfo.IME_ACTION_GO
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
            textSize = 15f
            setSelectAllOnFocus(true)
            background = getDrawable(R.drawable.bg_tab_pill)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnEditorActionListener { _, id, ev ->
                if (id == EditorInfo.IME_ACTION_GO || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { go(text.toString()); true } else false
            }
        }
        val menu = iconButton(R.drawable.ic_more, str(R.string.browser_menyu)) { showMenu(it) }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            addView(close, dp(44), dp(44))
            addView(address, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(menu, dp(44), dp(44))
        }
        val progress = LinearProgressIndicator(this).apply { max = 100 }
        web = WebView(this)

        val pageBtn = MaterialButton(this).apply {
            text = str(R.string.browser_skachat_stranicu)
            setIconResource(R.drawable.ic_download)
            setOnClickListener { downloadPage() }
        }
        foundBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = str(R.string.browser_video_na_stranice, 0)
            isEnabled = false
            setOnClickListener { showFound() }
        }
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(4), dp(10), dp(8))
            addView(pageBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            addView(foundBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(top, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(progress, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(FrameLayout(this@BrowserActivity).apply { addView(web) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bottom, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
        }
        applyUserAgent()
        web.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                progress.setProgressCompat(p, true)
                progress.visibility = if (p >= 100) View.INVISIBLE else View.VISIBLE
            }
            override fun onReceivedTitle(view: WebView, title: String?) { pageTitle = title.orEmpty() }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                // «✕» у закладки на стартовой странице
                if (u.scheme == "grabbit") {
                    u.getQueryParameter("u")?.let { com.ytloader.app.BrowserStore.removeBookmark(it) }
                    showStart()
                    return true
                }
                // intent://, market:// и т. п. — не наши, http(s) открываем здесь же
                if (u.scheme == "http" || u.scheme == "https") return false
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, u)) }
                return true
            }
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (url != pageUrl) sniffer.clear()
                pageUrl = url
                if (!address.hasFocus()) address.setText(if (isStart(url)) "" else url)
                updateFound()
            }
            override fun onPageFinished(view: WebView, url: String) {
                pageUrl = url
                if (!address.hasFocus()) address.setText(if (isStart(url)) "" else url)
                if (isStart(url)) return
                com.ytloader.app.BrowserStore.addHistory(url, view.title.orEmpty())
                // видео в плеерах страницы появляются после загрузки скриптов — смотрим сразу и чуть позже
                scanPage()
                view.postDelayed({ scanPage() }, 2500)
            }
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                // ничего не подменяем — только замечаем видеопотоки, которые запрашивает страница
                if (sniffer.offer(request.url.toString(), request.requestHeaders?.get("Accept"))) runOnUiThread { updateFound() }
                return null
            }
        }
        // сайт отдал файл на скачивание — качаем его сами, с Referer страницы
        web.setDownloadListener { url, _, _, mime, _ ->
            val m = mime.orEmpty()
            if (m.startsWith("video/") || m.startsWith("audio/") || MediaSniffer.kindOf(url) != null) enqueue(url, null)
            else runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })

        if (savedInstanceState != null) web.restoreState(savedInstanceState)
        else intent.getStringExtra(EXTRA_URL)?.let { go(it) } ?: showStart()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onDestroy() {
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }

    private fun iconButton(icon: Int, desc: String, click: (View) -> Unit) = ImageButton(this).apply {
        setImageResource(icon)
        contentDescription = desc
        val tv = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
        setBackgroundResource(tv.resourceId)
        imageTintList = android.content.res.ColorStateList.valueOf(
            com.google.android.material.color.MaterialColors.getColor(this@BrowserActivity, com.google.android.material.R.attr.colorOnSurface, 0)
        )
        setOnClickListener(click)
    }

    /** Адрес или поисковый запрос. */
    private fun go(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        val url = when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            !t.contains(' ') && t.contains('.') -> "https://$t"
            else -> SEARCH + Uri.encode(t)
        }
        address.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(address.windowToken, 0)
        web.loadUrl(url)
    }

    private fun isStart(url: String?) = url.orEmpty().startsWith(START_BASE)

    /** Стартовая страница: популярные сайты, закладки, недавние. */
    private fun showStart() {
        val dark = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        web.loadDataWithBaseURL(START_BASE, com.ytloader.app.BrowserStore.startPage(dark), "text/html", "utf-8", null)
    }

    /** Ищет на странице <video>/<audio>, og:video и встроенные плееры (YouTube, VK, Rutube…). */
    private fun scanPage() {
        if (isDestroyed || isStart(pageUrl)) return
        web.evaluateJavascript(MediaSniffer.SCAN_JS) { result ->
            var added = false
            MediaSniffer.parseScan(result).forEach { (u, hint) -> if (sniffer.offerFromPage(u, hint)) added = true }
            if (added) updateFound()
        }
    }

    /** Мобильная версия сайта или «Версия для ПК» (некоторые сайты показывают видео только там). */
    private fun applyUserAgent() {
        val desktop = Prefs.browserDesktop
        web.settings.userAgentString = if (desktop) DESKTOP_UA
        // часть сайтов не показывает видео встроенным браузерам с пометкой «wv»
        else WebSettings.getDefaultUserAgent(this).replace("; wv", "")
    }

    private fun updateFound() {
        val n = sniffer.items().size
        foundBtn.text = str(R.string.browser_video_na_stranice, n)
        foundBtn.isEnabled = n > 0
    }

    /** Страницу целиком — в главный экран: yt-dlp сам найдёт видео и покажет качества. */
    private fun downloadPage() {
        val url = web.url ?: pageUrl
        if (!url.startsWith("http")) return
        startActivity(
            Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_URL, url)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
    }

    private fun showFound() {
        scanPage()
        val items = sniffer.items()
        if (items.isEmpty()) return
        MaterialAlertDialogBuilder(this)
            .setTitle(str(R.string.browser_naydeno_na_stranice))
            .setItems(items.map { it.label }.toTypedArray()) { _, w -> enqueue(items[w].url, items[w]) }
            .setNegativeButton(str(R.string.dl_otmena), null)
            .show()
    }

    private fun enqueue(url: String, item: MediaSniffer.Item?) {
        // встроенный плеер YouTube/VK/Rutube… — через главный экран: yt-dlp покажет качества
        if (item?.embed == true) {
            startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_URL, url).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
            return
        }
        val host = Uri.parse(pageUrl).host.orEmpty().removePrefix("www.").removePrefix("m.")
        val title = pageTitle.ifBlank { host.ifEmpty { str(R.string.home_video) } }
        val n = sniffer.items().size
        val task = DownloadTask(
            url = url,
            title = if (n > 1 && item != null) "$title (${sniffer.items().indexOf(item) + 1})" else title,
            thumbnail = null,
            platform = host.substringBeforeLast('.').substringAfterLast('.').replaceFirstChar { it.uppercase() }.ifEmpty { str(R.string.home_video) },
            quality = item?.kind ?: str(R.string.browser_kak_na_sayte),
            selector = "bv*+ba/b",
            audioOnly = false,
            referer = pageUrl.takeIf { it.startsWith("http") },
        )
        if (DownloadRepo.tasks.value.any { it.url == url && it.isActive }) {
            Toast.makeText(this, str(R.string.home_eto_video_uzhe_skachivaetsya), Toast.LENGTH_SHORT).show()
            return
        }
        DownloadRepo.add(listOf(task))
        DownloadService.start(this)
        AppLog.i("Browser", "В очередь со страницы $pageUrl: $url")
        Toast.makeText(this, str(R.string.home_zagruzka_nachalas), Toast.LENGTH_SHORT).show()
    }

    private fun showMenu(anchor: View) {
        val pm = androidx.appcompat.widget.PopupMenu(this, anchor)
        val url = web.url ?: pageUrl
        val onPage = url.startsWith("http") && !isStart(url)
        pm.menu.add(0, 4, 0, str(R.string.browser_domoy))
        pm.menu.add(0, 1, 0, str(R.string.browser_obnovit))
        if (onPage) {
            val marked = com.ytloader.app.BrowserStore.isBookmarked(url)
            pm.menu.add(0, 5, 0, str(if (marked) R.string.browser_ubrat_zakladku else R.string.browser_v_zakladki))
            pm.menu.add(0, 2, 0, str(R.string.browser_sohranit_vhod))
            pm.menu.add(0, 3, 0, str(R.string.browser_otkryt_v_brauzere))
        }
        pm.menu.add(0, 6, 0, str(R.string.browser_versiya_pk)).apply { isCheckable = true; isChecked = Prefs.browserDesktop }
        pm.menu.add(0, 7, 0, str(R.string.browser_ochistit_istoriyu))
        pm.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> web.reload()
                2 -> saveLogin()
                3 -> runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                4 -> showStart()
                5 -> {
                    val now = com.ytloader.app.BrowserStore.toggleBookmark(url, web.title.orEmpty())
                    Toast.makeText(this, str(if (now) R.string.browser_dobavleno_v_zakladki else R.string.browser_zakladka_ubrana), Toast.LENGTH_SHORT).show()
                }
                6 -> {
                    Prefs.browserDesktop = !Prefs.browserDesktop
                    applyUserAgent()
                    if (onPage) web.reload()
                }
                7 -> {
                    com.ytloader.app.BrowserStore.clearHistory()
                    web.clearHistory()
                    Toast.makeText(this, str(R.string.browser_istoriya_ochishena), Toast.LENGTH_SHORT).show()
                    if (!onPage) showStart()
                }
            }
            true
        }
        pm.show()
    }

    /** Cookies текущего сайта → cookies.txt (к остальным сайтам): yt-dlp качает «со входом». */
    private fun saveLogin() {
        val url = web.url ?: pageUrl
        val host = Uri.parse(url).host ?: return
        val domain = "." + host.removePrefix("www.").removePrefix("m.")
        val cm = CookieManager.getInstance()
        cm.flush()
        val fresh = CookiesExport.netscape(cm, listOf("https://$host" to domain))
        val added = fresh.lines().count { it.isNotBlank() && !it.startsWith("#") }
        if (added == 0) {
            Toast.makeText(this, str(R.string.browser_net_vhoda), Toast.LENGTH_SHORT).show()
            return
        }
        val file = Prefs.cookiesFile()
        val old = runCatching { file.readText() }.getOrDefault("")
        file.writeText(CookiesExport.merge(old, fresh, domain))
        AppLog.i("Browser", "Сохранён вход для $domain: $added cookies")
        Toast.makeText(this, str(R.string.browser_vhod_sohranen, domain.removePrefix(".")), Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_URL = "url"
        private const val START_BASE = "https://grabbit.local/"
        private const val DESKTOP_UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0 Safari/537.36"
        private const val SEARCH = "https://yandex.ru/search/?text="
    }
}

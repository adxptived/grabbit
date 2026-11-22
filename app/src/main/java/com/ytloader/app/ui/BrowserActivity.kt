package com.ytloader.app.ui

import com.ytloader.app.str

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.LayoutInflater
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
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.snackbar.Snackbar
import com.ytloader.app.AppLog
import com.ytloader.app.BrowserStore
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.Links
import com.ytloader.app.MediaSniffer
import com.ytloader.app.Prefs
import com.ytloader.app.R
import com.ytloader.app.databinding.ActivityBrowserBinding
import com.ytloader.app.databinding.ItemFoundBinding
import com.ytloader.app.databinding.SheetFoundBinding

/**
 * Встроенный браузер: любая страница → «Скачать страницу» (yt-dlp разбирает её сам)
 * или найденные на странице видео — потоки, плееры, встроенные ролики.
 * «Сохранить вход» переносит cookies сайта в cookies.txt — закрытые видео качаются со входом.
 */
class BrowserActivity : AppCompatActivity() {

    private lateinit var b: ActivityBrowserBinding
    private lateinit var web: WebView
    private val sniffer = MediaSniffer()
    @Volatile private var pageUrl: String = ""
    @Volatile private var pageTitle: String = ""
    private var shownFound = 0
    private var barHidden = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityBrowserBinding.inflate(layoutInflater)
        setContentView(b.root)
        web = WebView(this)
        b.webHolder.addView(web, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        b.closeBtn.setOnClickListener { finish() }
        b.menuBtn.setOnClickListener { showMenu(it) }
        b.backBtn.setOnClickListener { if (web.canGoBack()) web.goBack() else showStart() }
        b.forwardBtn.setOnClickListener { if (web.canGoForward()) web.goForward() }
        b.pageBtn.setOnClickListener { downloadPage() }
        b.foundBtn.setOnClickListener { showFound() }

        b.address.setOnEditorActionListener { _, id, ev ->
            if (id == EditorInfo.IME_ACTION_GO || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { go(b.address.text.toString()); true } else false
        }
        b.address.setOnFocusChangeListener { _, focus ->
            b.addressClear.visibility = if (focus && b.address.text.isNotEmpty()) View.VISIBLE else View.GONE
            if (focus) showBar(true)
            updateSiteIcon()
        }
        b.address.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) {
                b.addressClear.visibility = if (b.address.hasFocus() && !e.isNullOrEmpty()) View.VISIBLE else View.GONE
            }
        })
        b.addressClear.setOnClickListener { b.address.setText("") }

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
                b.pageProgress.setProgressCompat(p, true)
                b.pageProgress.visibility = if (p >= 100) View.INVISIBLE else View.VISIBLE
            }
            override fun onReceivedTitle(view: WebView, title: String?) { pageTitle = title.orEmpty() }

            // видео на весь экран: плеер сайта отдаёт свой вид — показываем его поверх всего, в горизонтали
            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (fullView != null) { callback.onCustomViewHidden(); return }
                fullView = view
                fullCallback = callback
                (window.decorView as ViewGroup).addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                view.setBackgroundColor(android.graphics.Color.BLACK)
                androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
                    hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                    systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
                requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }

            override fun onHideCustomView() = exitFullscreen()
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                // «✕» у закладки на стартовой странице. Любая другая страница вызвать это не может
                if (u.scheme == "grabbit") {
                    if (isStart(view.url)) {
                        u.getQueryParameter("u")?.let { BrowserStore.removeBookmark(it) }
                        showStart()
                    } else AppLog.w("Browser", "grabbit:// не со стартовой страницы — игнорирую: ${view.url}")
                    return true
                }
                if (u.scheme == "http" || u.scheme == "https") return false
                // intent:// — разбираем сами: ACTION_VIEW с такой ссылкой не срабатывает
                if (u.scheme == "intent") { openIntentLink(u.toString()); return true }
                // market://, tg:// и т. п. — во внешнем приложении
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, u)) }
                return true
            }
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                // страница ошибки: адрес в строке остаётся тем, что не открылся
                if (url.startsWith(ERROR_BASE)) { updateNav(); return }
                if (url != pageUrl) sniffer.clear()
                pageUrl = url
                showAddress(url)
                updateFound()
                updateNav()
                showBar(true)
            }
            override fun onPageFinished(view: WebView, url: String) {
                if (url.startsWith(ERROR_BASE)) return
                pageUrl = url
                showAddress(url)
                updateNav()
                if (isStart(url)) return
                BrowserStore.addHistory(url, view.title.orEmpty())
                // видео в плеерах страницы появляются после загрузки скриптов — смотрим сразу и чуть позже
                scanPage()
                view.postDelayed({ scanPage() }, 2500)
            }
            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                // сайты-приложения (YouTube, VK) меняют адрес без перезагрузки страницы
                if (url != pageUrl && !isStart(url)) {
                    pageUrl = url
                    showAddress(url)
                    view.postDelayed({ scanPage() }, 1500)
                }
                updateNav()
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                // только сама страница (а не картинка или реклама внутри неё)
                if (!request.isForMainFrame) return
                val failed = request.url.toString()
                if (isStart(failed) || failed.startsWith(ERROR_BASE)) return
                showErrorPage(failed, error.description?.toString().orEmpty())
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                // ничего не подменяем — только замечаем видеопотоки, которые запрашивает страница
                if (sniffer.offer(request.url.toString(), request.requestHeaders?.get("Accept"))) runOnUiThread { updateFound() }
                return null
            }
        }
        // панель прячется при прокрутке вниз и возвращается при прокрутке вверх — страница видна целиком
        web.setOnLongClickListener { onLongPress() }
        web.setOnScrollChangeListener { _, _, y, _, oldY ->
            val dy = y - oldY
            if (dy > 12) showBar(false) else if (dy < -12 || y == 0) showBar(true)
        }
        // сайт отдал файл на скачивание — качаем его сами, с Referer страницы
        web.setDownloadListener { url, _, disposition, mime, length ->
            val m = mime.orEmpty()
            when {
                m.startsWith("video/") || m.startsWith("audio/") || MediaSniffer.kindOf(url) != null -> enqueue(url, null)
                // 5.15: архив, документ, APK… — качаем сами (с cookies и Referer страницы), а не отдаём
                // системе: так видно прогресс, работает пауза и докачка
                url.startsWith("http") -> enqueueFile(url, android.webkit.URLUtil.guessFileName(url, disposition, mime), m, length)
                else -> runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    fullView != null -> exitFullscreen()
                    b.address.hasFocus() -> { b.address.clearFocus(); hideKeyboard(); showAddress(pageUrl) }
                    web.canGoBack() -> web.goBack()
                    else -> finish()
                }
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

    // ---------- Адресная строка и панель ----------

    private fun showAddress(url: String) {
        if (b.address.hasFocus()) return
        // в строке — только сайт и путь, без «https://»; полный адрес — при нажатии
        b.address.setText(if (isStart(url)) "" else url.removePrefix("https://").removePrefix("http://").removePrefix("www."))
        updateSiteIcon()
    }

    private fun updateSiteIcon() {
        val secure = pageUrl.startsWith("https://") && !isStart(pageUrl)
        b.siteIcon.setImageResource(if (secure && !b.address.hasFocus()) R.drawable.ic_lock else R.drawable.ic_search)
    }

    private fun updateNav() {
        b.backBtn.alpha = if (web.canGoBack() || !isStart(pageUrl)) 1f else 0.35f
        b.forwardBtn.isEnabled = web.canGoForward()
        b.forwardBtn.alpha = if (web.canGoForward()) 1f else 0.35f
        b.pageBtn.isEnabled = pageUrl.startsWith("http") && !isStart(pageUrl)
    }

    private fun showBar(show: Boolean) {
        if (show == !barHidden) return
        barHidden = !show
        val bar = b.bottomBar
        val dy = if (show) 0f else (bar.height + (bar.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin * 2).toFloat()
        bar.animate().translationY(dy).setDuration(220).setInterpolator(MainActivity.EASE).start()
    }

    private fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(b.address.windowToken, 0)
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
        b.address.clearFocus()
        hideKeyboard()
        web.loadUrl(url)
    }

    private fun isStart(url: String?) = url.orEmpty().let { it.startsWith(START_BASE) && !it.startsWith(ERROR_BASE) }

    /** Стартовая страница: популярные сайты, закладки, недавние. */
    private var fullView: View? = null
    private var fullCallback: android.webkit.WebChromeClient.CustomViewCallback? = null

    private fun exitFullscreen() {
        val v = fullView ?: return
        (window.decorView as ViewGroup).removeView(v)
        fullView = null
        fullCallback?.onCustomViewHidden()
        fullCallback = null
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
            .show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    /**
     * Долгое нажатие на ссылку, картинку или видео: скачать через Grabbit (с выбором качества),
     * открыть, скопировать. Так можно скачать ролик из ленты, не открывая его страницу.
     */
    private fun onLongPress(): Boolean {
        val hit = web.hitTestResult
        val url = hit.extra?.takeIf { it.startsWith("http") } ?: return false
        val isLink = hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE || hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
        val isMedia = MediaSniffer.kindOf(url) != null
        // 5.15: картинка (в том числе картинка-ссылка) — «Сохранить картинку»
        val isImage = hit.type == WebView.HitTestResult.IMAGE_TYPE || hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
        if (!isLink && !isMedia && !isImage) return false
        web.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        val items = mutableListOf<Pair<String, () -> Unit>>()
        if (isImage) {
            // у картинки-ссылки в extra — адрес картинки, а не ссылки
            items += str(R.string.browser_lp_save_image) to {
                enqueueFile(url, com.ytloader.app.FileProbe.nameFromUrl(url).ifEmpty { "image.jpg" }, "image/*", -1, image = true)
            }
            if (hit.type == WebView.HitTestResult.IMAGE_TYPE) {
                items += str(R.string.browser_lp_otkryt) to { web.loadUrl(url) }
                com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                    .setTitle(url.removePrefix("https://").removePrefix("http://").take(80))
                    .setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }
                    .show()
                return true
            }
        }
        if (isMedia) items += str(R.string.browser_lp_skachat_fayl) to { enqueue(url, null) }
        else items += str(R.string.browser_lp_skachat) to {
            startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_URL, url).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        items += str(R.string.browser_lp_otkryt) to { web.loadUrl(url) }
        items += str(R.string.browser_skopirovat_ssylku) to {
            (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                .setPrimaryClip(android.content.ClipData.newPlainText("url", url))
            snack(str(R.string.task_ssylka_skopirovana))
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(url.removePrefix("https://").removePrefix("http://").take(80))
            .setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }
            .show()
        return true
    }

    /** Страница не открылась: понятное объяснение и «Повторить» вместо системной ошибки WebView. */
    private fun showErrorPage(failedUrl: String, description: String) {
        val dark = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val bg = if (dark) "#121117" else "#F6F4FA"
        val fg = if (dark) "#F3F1F8" else "#1B1A20"
        val dim = if (dark) "#A8A5B3" else "#66646E"
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        val offline = description.contains("INTERNET_DISCONNECTED", true) || description.contains("NAME_NOT_RESOLVED", true)
        val title = str(if (offline) R.string.browser_err_net else R.string.browser_err_title)
        val hint = str(if (offline) R.string.browser_err_net_hint else R.string.browser_err_hint)
        val html = """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<style>body{margin:0;min-height:90vh;display:flex;flex-direction:column;align-items:center;justify-content:center;text-align:center;
padding:24px;box-sizing:border-box;background:$bg;color:$fg;font-family:sans-serif}
.e{font-size:56px}h1{font-size:20px;margin:12px 0 6px}p{color:$dim;font-size:14px;max-width:320px;line-height:1.4}
small{color:$dim;font-size:12px;word-break:break-all;margin-top:8px}
a{display:inline-block;margin-top:18px;padding:12px 26px;border-radius:22px;background:#6D4AFF;color:#fff;text-decoration:none;font-weight:600}</style>
</head><body><div class="e">${if (offline) "📡" else "🐰"}</div><h1>${esc(title)}</h1><p>${esc(hint)}</p>
<small>${esc(failedUrl.take(120))} · ${esc(description)}</small><a href="${esc(failedUrl)}">${esc(str(R.string.browser_err_retry))}</a></body></html>"""
        web.loadDataWithBaseURL(ERROR_BASE, html, "text/html", "utf-8", failedUrl)
    }

    private fun showStart() {
        val dark = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        web.loadDataWithBaseURL(START_BASE, BrowserStore.startPage(dark), "text/html", "utf-8", null)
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
        web.settings.userAgentString = if (Prefs.browserDesktop) DESKTOP_UA
        // часть сайтов не показывает видео встроенным браузерам с пометкой «wv»
        else WebSettings.getDefaultUserAgent(this).replace("; wv", "")
    }

    /** Кнопка «N видео»: появляется с «пружинкой», когда на странице что-то нашлось. */
    private fun updateFound() {
        val n = sniffer.items().size
        val btn = b.foundBtn
        if (n == 0) {
            btn.visibility = View.GONE
            shownFound = 0
            return
        }
        btn.text = str(R.string.browser_n_video, n)
        if (n > shownFound) {
            if (btn.visibility != View.VISIBLE) {
                btn.visibility = View.VISIBLE
                btn.scaleX = 0.6f; btn.scaleY = 0.6f; btn.alpha = 0f
                btn.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(260)
                    .setInterpolator(android.view.animation.OvershootInterpolator(2f)).start()
                btn.performHapticFeedback(HapticFeedbackConstants.CONFIRM.takeIf { android.os.Build.VERSION.SDK_INT >= 30 }
                    ?: HapticFeedbackConstants.VIRTUAL_KEY)
            } else {
                btn.animate().scaleX(1.08f).scaleY(1.08f).setDuration(110).withEndAction {
                    btn.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
                }.start()
            }
            showBar(true)
        }
        shownFound = n
    }

    /** Страницу целиком — в главный экран: yt-dlp сам найдёт видео и покажет качества. */
    private fun downloadPage() {
        val url = web.url ?: pageUrl
        if (!url.startsWith("http") || isStart(url)) return
        startActivity(
            Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_URL, url)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
    }

    /** Шторка со всем, что нашлось на странице. */
    private fun showFound() {
        scanPage()
        val items = sniffer.items()
        if (items.isEmpty()) return
        val dlg = BottomSheetDialog(this)
        val sb = SheetFoundBinding.inflate(layoutInflater)
        sb.foundTitle.text = str(R.string.browser_naydeno_n, items.size)
        sb.foundList.layoutManager = LinearLayoutManager(this)
        sb.foundList.adapter = FoundAdapter(items) { item ->
            dlg.dismiss()
            enqueue(item.url, item)
        }
        dlg.setContentView(sb.root)
        dlg.show()
    }

    private class FoundAdapter(
        private val items: List<MediaSniffer.Item>,
        private val onPick: (MediaSniffer.Item) -> Unit,
    ) : RecyclerView.Adapter<FoundAdapter.VH>() {
        class VH(val b: ItemFoundBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(ItemFoundBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val it = items[position]
            h.b.kindIcon.setImageResource(
                when {
                    it.embed -> R.drawable.ic_video_library
                    it.kind.startsWith(str(R.string.adapter_zvuk_2)) ||
                        it.kind.startsWith(str(R.string.xa_kind_audio_ext, "").trim()) -> R.drawable.ic_music
                    else -> R.drawable.ic_play
                }
            )
            h.b.kind.text = when (it.kind) {
                "HLS" -> str(R.string.browser_kind_hls)
                "DASH" -> str(R.string.browser_kind_dash)
                else -> it.kind
            }
            h.b.source.text = it.label.substringAfter(" · ")
            h.b.action.text = str(if (it.embed) R.string.browser_vybrat_kachestvo else R.string.browser_skachat)
            h.b.action.setOnClickListener { _ -> onPick(it) }
            h.b.root.setOnClickListener { _ -> onPick(it) }
        }
    }

    /**
     * intent://…#Intent;scheme=…;package=…;S.browser_fallback_url=…;end. Только открытие ссылки
     * в приложении: компонент, селектор и флаги доступа к файлам со страницы не принимаем.
     * Приложения нет — открываем browser_fallback_url или страницу приложения в магазине.
     */
    private fun openIntentLink(url: String) {
        val intent = runCatching { Intent.parseUri(url, Intent.URI_INTENT_SCHEME) }.getOrNull() ?: return
        intent.addCategory(Intent.CATEGORY_BROWSABLE)
        intent.component = null
        intent.selector = null
        intent.flags = 0
        val fallback = intent.getStringExtra("browser_fallback_url")
        if (runCatching { startActivity(intent) }.isSuccess) return
        when {
            fallback != null && (fallback.startsWith("https://") || fallback.startsWith("http://")) -> web.loadUrl(fallback)
            intent.`package` != null -> runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${intent.`package`}")))
            }
            else -> snack(str(R.string.browser_net_prilozheniya))
        }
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
            platform = Links.platform(pageUrl),
            quality = item?.kind ?: str(R.string.browser_kak_na_sayte),
            selector = "bv*+ba/b",
            audioOnly = false,
            referer = pageUrl.takeIf { it.startsWith("http") },
            userAgent = web.settings.userAgentString,
        )
        if (DownloadRepo.tasks.value.any { it.url == url && it.isActive }) {
            snack(str(R.string.home_eto_video_uzhe_skachivaetsya))
            return
        }
        // D14: cookies страницы для адреса видео — CDN часто проверяет сессию
        runCatching { android.webkit.CookieManager.getInstance().getCookie(url) }.getOrNull()
            ?.takeIf { it.isNotBlank() }?.let { DownloadRepo.saveCookie(task.id, it) }
        DownloadRepo.add(listOf(task))
        DownloadService.start(this)
        AppLog.i("Browser", "В очередь со страницы $pageUrl: $url")
        b.root.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        Snackbar.make(b.browserRoot, str(R.string.home_zagruzka_nachalas), Snackbar.LENGTH_LONG)
            .setAnchorView(b.bottomBar)
            .setAction(str(R.string.home_smotret)) {
                startActivity(Intent(this, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_OPEN_DOWNLOADS, true).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
            .show()
    }

    /**
     * 5.15: файл со страницы (архив, документ, APK, картинка) — своим загрузчиком с cookies,
     * User-Agent и Referer страницы: многие сайты отдают файл только так.
     */
    private fun enqueueFile(url: String, fileName: String, mime: String, length: Long, image: Boolean = false) {
        if (DownloadRepo.tasks.value.any { it.url == url && it.isActive }) {
            snack(str(R.string.file_already))
            return
        }
        val name = com.ytloader.app.FileProbe.sanitize(fileName).ifEmpty { "file" }
        val title = if (image && pageTitle.isNotBlank()) pageTitle else name
        val task = DownloadTask(
            url = url, title = title, thumbnail = url.takeIf { image },
            platform = Links.platform(pageUrl.takeIf { it.startsWith("http") } ?: url),
            quality = if (image && com.ytloader.app.FileProbe.extOf(name).isEmpty()) str(R.string.ft_image)
            else com.ytloader.app.FileProbe.qualityLabel(name, mime.takeIf { it.contains('/') && !it.endsWith("*") }),
            selector = "", audioOnly = false, job = "file",
            referer = pageUrl.takeIf { it.startsWith("http") },
            userAgent = web.settings.userAgentString,
            expectedSize = length.coerceAtLeast(0),
        )
        runCatching { android.webkit.CookieManager.getInstance().getCookie(url) }.getOrNull()
            ?.takeIf { it.isNotBlank() }?.let { DownloadRepo.saveCookie(task.id, it) }
        DownloadRepo.add(listOf(task))
        DownloadService.start(this)
        AppLog.i("Browser", "Файл со страницы $pageUrl: $name")
        b.root.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        Snackbar.make(b.browserRoot, if (image) str(R.string.browser_image_started) else str(R.string.browser_file_started, name), Snackbar.LENGTH_LONG)
            .setAnchorView(b.bottomBar)
            .setAction(str(R.string.home_smotret)) {
                startActivity(Intent(this, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_OPEN_DOWNLOADS, true).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
            .show()
    }

    private fun snack(text: String) {
        showBar(true)
        Snackbar.make(b.browserRoot, text, Snackbar.LENGTH_SHORT).setAnchorView(b.bottomBar).show()
    }

    private fun showMenu(anchor: View) {
        val pm = androidx.appcompat.widget.PopupMenu(this, anchor)
        val url = web.url ?: pageUrl
        val onPage = url.startsWith("http") && !isStart(url)
        pm.menu.add(0, 4, 0, str(R.string.browser_domoy))
        pm.menu.add(0, 1, 0, str(R.string.browser_obnovit))
        if (onPage) {
            val marked = BrowserStore.isBookmarked(url)
            pm.menu.add(0, 5, 0, str(if (marked) R.string.browser_ubrat_zakladku else R.string.browser_v_zakladki))
            pm.menu.add(0, 2, 0, str(R.string.browser_sohranit_vhod))
            pm.menu.add(0, 8, 0, str(R.string.browser_skopirovat_ssylku))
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
                    val now = BrowserStore.toggleBookmark(url, web.title.orEmpty())
                    snack(str(if (now) R.string.browser_dobavleno_v_zakladki else R.string.browser_zakladka_ubrana))
                }
                6 -> {
                    Prefs.browserDesktop = !Prefs.browserDesktop
                    applyUserAgent()
                    if (onPage) web.reload()
                    snack(str(if (Prefs.browserDesktop) R.string.browser_pk_vkl else R.string.browser_pk_vykl))
                }
                7 -> {
                    BrowserStore.clearHistory()
                    web.clearHistory()
                    snack(str(R.string.browser_istoriya_ochishena))
                    if (!onPage) showStart()
                }
                8 -> {
                    (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                        .setPrimaryClip(android.content.ClipData.newPlainText("url", url))
                    snack(str(R.string.task_ssylka_skopirovana))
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
            snack(str(R.string.browser_net_vhoda))
            return
        }
        val file = Prefs.cookiesFile()
        val old = runCatching { file.readText() }.getOrDefault("")
        file.writeText(CookiesExport.merge(old, fresh, domain))
        AppLog.i("Browser", "Сохранён вход для $domain: $added cookies")
        snack(str(R.string.browser_vhod_sohranen, domain.removePrefix(".")))
    }

    companion object {
        const val EXTRA_URL = "url"
        private const val START_BASE = "https://grabbit.local/"
        private const val ERROR_BASE = "https://grabbit.local/error/"
        private const val DESKTOP_UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0 Safari/537.36"
        private const val SEARCH = "https://yandex.ru/search/?text="
    }
}

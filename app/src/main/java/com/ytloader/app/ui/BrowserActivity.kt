package com.ytloader.app.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.ytloader.app.AppLog
import com.ytloader.app.BrowserStore
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.FileProbe
import com.ytloader.app.Links
import com.ytloader.app.MediaSniffer
import com.ytloader.app.Prefs
import com.ytloader.app.R
import com.ytloader.app.databinding.ActivityBrowserBinding
import com.ytloader.app.databinding.ItemFoundBinding
import com.ytloader.app.databinding.SheetFoundBinding
import com.ytloader.app.str
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Встроенный браузер: edge-to-edge (U-21), WebView lifecycle (U-12),
 * токен поколения сканирования и живая шторка найденных потоков (U-13),
 * подтверждение опасных файлов и пояснение сохранения cookies (X-14, S-15).
 */
@Suppress("TooManyFunctions")
class BrowserActivity : AppCompatActivity() {

    private lateinit var b: ActivityBrowserBinding
    private lateinit var web: WebView
    private val sniffer = MediaSniffer()
    internal val foundFlow = MutableStateFlow<List<MediaSniffer.Item>>(emptyList())
    private val scanGen = AtomicLong(0L)
    @Volatile private var pageUrl: String = ""
    @Volatile private var pageTitle: String = ""
    @Volatile private var lastFailedUrl: String = ""
    private var shownFound = 0
    private var barHidden = false

    private val notifCoordinator = NotificationPermissionCoordinator(this) { msg, action, open ->
        showBar(true)
        SnackbarHost.make(this, b.browserRoot, msg, Snackbar.LENGTH_LONG, anchor = b.bottomBar)
            .setAction(action) { open() }
            .show()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        EdgeToEdgeHelper.enable(this)
        super.onCreate(savedInstanceState)
        b = ActivityBrowserBinding.inflate(layoutInflater)
        setContentView(b.root)

        EdgeToEdgeHelper.applyPaddingInsets(b.browserHeader, top = true, horizontal = true)
        EdgeToEdgeHelper.applyPaddingInsets(b.webHolder, bottom = true, horizontal = true, includeIme = true)
        EdgeToEdgeHelper.applyBottomMargin(b.bottomBar)

        web = WebView(this)
        b.webHolder.addView(web, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        bindControls()
        configureWebView()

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

    override fun onResume() {
        super.onResume()
        if (::web.isInitialized) {
            web.onResume()
            CookieManager.getInstance().setAcceptThirdPartyCookies(web, Prefs.browserThirdPartyCookies)
        }
    }

    override fun onPause() {
        if (::web.isInitialized) web.onPause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::web.isInitialized) web.saveState(outState)
    }

    override fun onDestroy() {
        if (::web.isInitialized) {
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
        }
        super.onDestroy()
    }

    private fun bindControls() {
        b.closeBtn.setOnClickListener { finish() }
        b.menuBtn.setOnClickListener { showMenu(it) }
        b.backBtn.setOnClickListener { if (web.canGoBack()) web.goBack() else showStart() }
        b.forwardBtn.setOnClickListener { if (web.canGoForward()) web.goForward() }
        b.pageBtn.setOnClickListener { downloadPage() }
        b.foundBtn.setOnClickListener { showFound() }
        b.browserErrRetryBtn.setOnClickListener {
            b.browserErrorOverlay.visibility = View.GONE
            if (lastFailedUrl.isNotEmpty()) web.loadUrl(lastFailedUrl) else showStart()
        }
        b.browserOpenExternalBtn.setOnClickListener {
            val url = lastFailedUrl.ifEmpty { pageUrl }
            if (url.startsWith("http")) runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        }
        b.address.setOnEditorActionListener { _, id, ev ->
            if (id == EditorInfo.IME_ACTION_GO || ev?.keyCode == KeyEvent.KEYCODE_ENTER) {
                go(b.address.text.toString())
                true
            } else {
                false
            }
        }
        b.address.setOnFocusChangeListener { _, focus ->
            b.addressClear.visibility = if (focus && b.address.text.isNotEmpty()) View.VISIBLE else View.GONE
            if (focus) showBar(true)
            updateSiteIcon()
        }
        b.address.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
            override fun afterTextChanged(e: Editable?) {
                b.addressClear.visibility = if (b.address.hasFocus() && !e.isNullOrEmpty()) View.VISIBLE else View.GONE
            }
        })
        b.addressClear.setOnClickListener { b.address.setText("") }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, Prefs.browserThirdPartyCookies)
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
        web.webChromeClient = createChromeClient()
        web.webViewClient = createWebViewClient()
        web.setOnLongClickListener { onLongPress() }
        web.setOnScrollChangeListener { _, _, y, _, oldY ->
            val dy = y - oldY
            if (dy > 12) showBar(false) else if (dy < -12 || y == 0) showBar(true)
        }
        web.setDownloadListener { url, _, disposition, mime, length ->
            val m = mime.orEmpty()
            when {
                m.startsWith("video/") || m.startsWith("audio/") || MediaSniffer.kindOf(url) != null -> enqueue(url, null)
                url.startsWith("http") -> confirmAndEnqueueFile(url, URLUtil.guessFileName(url, disposition, mime), m, length)
                else -> runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            }
        }
    }

    private fun createChromeClient() = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView, p: Int) {
            b.pageProgress.setProgressCompat(p, true)
            b.pageProgress.visibility = if (p >= 100) View.INVISIBLE else View.VISIBLE
        }

        override fun onReceivedTitle(view: WebView, title: String?) { pageTitle = title.orEmpty() }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (fullView != null) { callback.onCustomViewHidden(); return }
            fullView = view
            fullCallback = callback
            (window.decorView as ViewGroup).addView(
                view,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            view.setBackgroundColor(Color.BLACK)
            WindowCompat.getInsetsController(window, window.decorView).apply {
                hide(WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }

        override fun onHideCustomView() = exitFullscreen()
    }

    private fun createWebViewClient() = object : WebViewClient() {
        @Suppress("ReturnCount")
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val u = request.url
            if (u.scheme == "grabbit") {
                if (isStart(view.url)) {
                    u.getQueryParameter("u")?.let { BrowserStore.removeBookmark(it) }
                    showStart()
                } else AppLog.w("Browser", "grabbit:// не со стартовой страницы — игнорирую: ${view.url}")
                return true
            }
            if (u.scheme == "http" || u.scheme == "https") return false
            if (u.scheme == "intent") {
                if (!request.hasGesture()) {
                    AppLog.w("Browser", "intent:// без жеста пользователя — игнорирую: ${u.host}")
                    return true
                }
                openIntentLink(u.toString())
                return true
            }
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, u)) }
            return true
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            if (url.startsWith(ERROR_BASE)) { updateNav(); return }
            b.browserErrorOverlay.visibility = View.GONE
            if (url != pageUrl) {
                scanGen.incrementAndGet()
                sniffer.clear()
                foundFlow.value = emptyList()
            }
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
            val gen = scanGen.get()
            scanPage(gen)
            view.postDelayed({ if (isScanCurrent(gen, scanGen.get())) scanPage(gen) }, 2500)
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            if (url != pageUrl && !isStart(url)) {
                val gen = scanGen.incrementAndGet()
                pageUrl = url
                showAddress(url)
                view.postDelayed({ if (isScanCurrent(gen, scanGen.get())) scanPage(gen) }, 1500)
            }
            updateNav()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            val failed = request.url.toString()
            if (isStart(failed) || failed.startsWith(ERROR_BASE)) return
            showErrorOverlay(failed, error.description?.toString().orEmpty())
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val gen = scanGen.get()
            val reqUrl = request.url.toString()
            val accept = request.requestHeaders?.get("Accept")
            if (isScanCurrent(gen, scanGen.get()) && sniffer.offer(reqUrl, accept)) {
                runOnUiThread { if (!isDestroyed && !isFinishing && isScanCurrent(gen, scanGen.get())) updateFound() }
            }
            return null
        }
    }

    private fun showAddress(url: String) {
        if (b.address.hasFocus()) return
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
        val dur = Motion.duration(this, 220L)
        if (dur == 0L) bar.translationY = dy
        else bar.animate().translationY(dy).setDuration(dur).setInterpolator(Motion.EASE).start()
    }

    private fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(b.address.windowToken, 0)
    }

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
        scanGen.incrementAndGet()
        web.loadUrl(url)
    }

    private fun isStart(url: String?) = url.orEmpty().let { it.startsWith(START_BASE) && !it.startsWith(ERROR_BASE) }

    private var fullView: View? = null
    private var fullCallback: WebChromeClient.CustomViewCallback? = null

    private fun exitFullscreen() {
        val v = fullView ?: return
        (window.decorView as ViewGroup).removeView(v)
        fullView = null
        fullCallback?.onCustomViewHidden()
        fullCallback = null
        WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    private fun onLongPress(): Boolean {
        if (isDestroyed || isFinishing) return false
        val hit = web.hitTestResult
        val url = hit.extra?.takeIf { it.startsWith("http") } ?: return false
        val isLink = hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE || hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
        val isMedia = MediaSniffer.kindOf(url) != null
        val isImage = hit.type == WebView.HitTestResult.IMAGE_TYPE || hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
        if (!isLink && !isMedia && !isImage) return false
        web.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        val items = buildLongPressMenu(url, hit.type, isImage, isMedia)
        MaterialAlertDialogBuilder(this)
            .setTitle(url.removePrefix("https://").removePrefix("http://").take(80))
            .setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }
            .show()
        return true
    }

    private fun buildLongPressMenu(url: String, hitType: Int, isImage: Boolean, isMedia: Boolean): List<Pair<String, () -> Unit>> {
        val items = mutableListOf<Pair<String, () -> Unit>>()
        if (isImage) {
            items += str(R.string.browser_lp_save_image) to {
                enqueueFile(url, FileProbe.nameFromUrl(url).ifEmpty { "image.jpg" }, "image/*", -1, image = true)
            }
            if (hitType == WebView.HitTestResult.IMAGE_TYPE) {
                items += str(R.string.browser_lp_otkryt) to { web.loadUrl(url) }
                return items
            }
        }
        if (isMedia) {
            items += str(R.string.browser_lp_skachat_fayl) to { enqueue(url, null) }
        } else {
            items += str(R.string.browser_lp_skachat) to {
                startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_URL, url).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
        }
        items += str(R.string.browser_lp_otkryt) to { web.loadUrl(url) }
        items += str(R.string.browser_skopirovat_ssylku) to {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("url", url))
            snack(str(R.string.task_ssylka_skopirovana))
        }
        return items
    }

    private fun showErrorOverlay(failedUrl: String, description: String) {
        lastFailedUrl = failedUrl
        val offline = description.contains("INTERNET_DISCONNECTED", true) || description.contains("NAME_NOT_RESOLVED", true)
        b.browserErrTitle.text = str(if (offline) R.string.browser_err_net else R.string.browser_err_title)
        b.browserErrHint.text = str(if (offline) R.string.browser_err_net_hint else R.string.browser_err_hint)
        b.browserErrDetail.text = str(R.string.browser_err_host_label, failedUrl.take(120), description)
        b.browserOpenExternalBtn.visibility = if (failedUrl.startsWith("http")) View.VISIBLE else View.GONE
        b.browserErrorOverlay.visibility = View.VISIBLE
        b.pageProgress.visibility = View.INVISIBLE
        updateNav()
    }

    private fun showStart() {
        b.browserErrorOverlay.visibility = View.GONE
        scanGen.incrementAndGet()
        sniffer.clear()
        foundFlow.value = emptyList()
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        web.loadDataWithBaseURL(START_BASE, BrowserStore.startPage(dark), "text/html", "utf-8", null)
    }

    private fun scanPage(expectedGen: Long = scanGen.get()) {
        if (isDestroyed || isFinishing || isStart(pageUrl)) return
        web.evaluateJavascript(MediaSniffer.SCAN_JS) { result ->
            if (isDestroyed || isFinishing || !isScanCurrent(expectedGen, scanGen.get())) return@evaluateJavascript
            var added = false
            MediaSniffer.parseScan(result).forEach { (u, hint) ->
                if (sniffer.offerFromPage(u, hint)) added = true
            }
            if (added) updateFound()
        }
    }

    private fun applyUserAgent() {
        web.settings.userAgentString = if (Prefs.browserDesktop) DESKTOP_UA
        else WebSettings.getDefaultUserAgent(this).replace("; wv", "")
    }

    private fun updateFound() {
        val list = sniffer.items()
        foundFlow.value = list
        val n = list.size
        val btn = b.foundBtn
        if (n == 0) {
            btn.visibility = View.GONE
            shownFound = 0
            return
        }
        btn.text = str(R.string.browser_n_video, n)
        if (n > shownFound) {
            animateFoundBadge(btn)
            showBar(true)
        }
        shownFound = n
    }

    private fun animateFoundBadge(btn: View) {
        val dur = Motion.duration(this, 260L)
        if (btn.visibility != View.VISIBLE) {
            btn.visibility = View.VISIBLE
            if (dur > 0L) {
                btn.scaleX = 0.6f; btn.scaleY = 0.6f; btn.alpha = 0f
                btn.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(dur)
                    .setInterpolator(OvershootInterpolator(2f)).start()
            }
            btn.performHapticFeedback(
                HapticFeedbackConstants.CONFIRM.takeIf { Build.VERSION.SDK_INT >= 30 }
                    ?: HapticFeedbackConstants.VIRTUAL_KEY,
            )
        } else if (dur > 0L) {
            btn.animate().scaleX(1.08f).scaleY(1.08f).setDuration(110).withEndAction {
                btn.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
            }.start()
        }
    }

    private fun downloadPage() {
        val url = web.url ?: pageUrl
        if (!url.startsWith("http") || isStart(url)) return
        startActivity(
            Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_URL, url)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
    }

    private fun showFound() {
        scanPage(scanGen.get())
        if (sniffer.items().isEmpty()) return
        if (!supportFragmentManager.isStateSaved && supportFragmentManager.findFragmentByTag("found_sheet") == null) {
            FoundBottomSheet().show(supportFragmentManager, "found_sheet")
        }
    }

    internal fun onFoundItemPicked(item: MediaSniffer.Item) {
        enqueue(item.url, item)
    }

    class FoundBottomSheet : BottomSheetDialogFragment() {

        private var _sb: SheetFoundBinding? = null
        private val sb get() = _sb!!

        override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
            _sb = SheetFoundBinding.inflate(inflater, container, false)
            return sb.root
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            EdgeToEdgeHelper.applyPaddingInsets(sb.foundList, bottom = true)
            val host = activity as? BrowserActivity ?: run { dismissAllowingStateLoss(); return }
            val adapter = FoundAdapter { item ->
                dismissAllowingStateLoss()
                host.onFoundItemPicked(item)
            }
            sb.foundList.layoutManager = LinearLayoutManager(requireContext())
            sb.foundList.adapter = adapter
            viewLifecycleOwner.lifecycleScope.launch {
                viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    host.foundFlow.collect { items ->
                        sb.foundTitle.text = str(R.string.browser_naydeno_n, items.size)
                        adapter.submit(items)
                    }
                }
            }
        }

        override fun onDestroyView() {
            _sb = null
            super.onDestroyView()
        }
    }

    private class FoundAdapter(
        private val onPick: (MediaSniffer.Item) -> Unit,
    ) : ListAdapter<MediaSniffer.Item, FoundAdapter.VH>(DIFF) {
        class VH(val b: ItemFoundBinding) : RecyclerView.ViewHolder(b.root)

        fun submit(newItems: List<MediaSniffer.Item>) {
            submitList(newItems.toList())
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(ItemFoundBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(h: VH, position: Int) {
            val it = getItem(position)
            h.b.kindIcon.setImageResource(
                when {
                    it.embed -> R.drawable.ic_video_library
                    it.kind.startsWith(str(R.string.adapter_zvuk_2)) ||
                        it.kind.startsWith(str(R.string.xa_kind_audio_ext, "").trim()) -> R.drawable.ic_music
                    else -> R.drawable.ic_play
                },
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

        private companion object {
            val DIFF = object : DiffUtil.ItemCallback<MediaSniffer.Item>() {
                override fun areItemsTheSame(old: MediaSniffer.Item, new: MediaSniffer.Item) = old.url == new.url
                override fun areContentsTheSame(old: MediaSniffer.Item, new: MediaSniffer.Item) = old == new
            }
        }
    }

    private fun openIntentLink(url: String) {
        val parsed = runCatching { Intent.parseUri(url, Intent.URI_INTENT_SCHEME) }.getOrNull() ?: return
        val data = parsed.data
        val scheme = data?.scheme?.lowercase()
        val fallback = parsed.getStringExtra("browser_fallback_url")
        val pkg = parsed.`package`
        fun fallbackPage() {
            when {
                fallback != null && (fallback.startsWith("https://") || fallback.startsWith("http://")) -> web.loadUrl(fallback)
                pkg != null -> runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg"))) }
                else -> snack(str(R.string.browser_net_prilozheniya))
            }
        }
        if (data == null || scheme == null || scheme !in intentSchemes) {
            AppLog.w("Browser", "intent:// со схемой «${scheme ?: "?"}» не разрешён")
            fallbackPage()
            return
        }
        val intent = Intent(Intent.ACTION_VIEW, data).addCategory(Intent.CATEGORY_BROWSABLE)
        if (pkg != null) intent.setPackage(pkg)
        if (runCatching { startActivity(intent) }.isSuccess) return
        fallbackPage()
    }

    private val intentSchemes = setOf("http", "https", "mailto", "tel", "market", "tg", "whatsapp", "sms")

    private fun enqueue(url: String, item: MediaSniffer.Item?) {
        if (item?.embed == true) {
            startActivity(
                Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_URL, url).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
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
        val cookieSaved = addBrowserTask(task) ?: return
        DownloadService.start(this)
        AppLog.i("Browser", "В очередь со страницы $pageUrl: $url")
        b.root.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        showBar(true)
        SnackbarHost.make(
            this,
            b.browserRoot,
            str(if (cookieSaved) R.string.home_zagruzka_nachalas else R.string.audit_cookie_failed),
            Snackbar.LENGTH_LONG,
            anchor = b.bottomBar,
        )
            .setAction(str(R.string.home_smotret)) {
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .putExtra(MainActivity.EXTRA_OPEN_DOWNLOADS, true)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            }
            .show()
        notifCoordinator.requestIfNeeded()
    }

    private fun confirmAndEnqueueFile(url: String, fileName: String, mime: String, length: Long) {
        if (isDestroyed || isFinishing) return
        val ext = FileProbe.extOf(fileName).lowercase()
        val dangerous = ext in DANGEROUS_EXTS || mime.equals("application/vnd.android.package-archive", ignoreCase = true)
        if (!dangerous) {
            enqueueFile(url, fileName, mime, length)
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(str(R.string.browser_apk_confirm_title))
            .setMessage(str(R.string.browser_apk_confirm_text, FileProbe.sanitize(fileName).ifEmpty { url }))
            .setPositiveButton(str(R.string.browser_skachat)) { _, _ -> enqueueFile(url, fileName, mime, length) }
            .setNegativeButton(str(R.string.dl_otmena), null)
            .show()
    }

    private fun enqueueFile(url: String, fileName: String, mime: String, length: Long, image: Boolean = false) {
        val name = FileProbe.sanitize(fileName).ifEmpty { "file" }
        val title = if (image && pageTitle.isNotBlank()) pageTitle else name
        val task = DownloadTask(
            url = url,
            title = title,
            thumbnail = url.takeIf { image },
            platform = Links.platform(pageUrl.takeIf { it.startsWith("http") } ?: url),
            quality = if (image && FileProbe.extOf(name).isEmpty()) str(R.string.ft_image)
            else FileProbe.qualityLabel(name, mime.takeIf { it.contains('/') && !it.endsWith("*") }),
            selector = "",
            audioOnly = false,
            job = "file",
            referer = pageUrl.takeIf { it.startsWith("http") },
            userAgent = web.settings.userAgentString,
            expectedSize = length.coerceAtLeast(0),
        )
        val cookieSaved = addBrowserTask(task) ?: return
        DownloadService.start(this)
        AppLog.i("Browser", "Файл со страницы $pageUrl: $name")
        b.root.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        showBar(true)
        val message = if (image) str(R.string.browser_image_started) else str(R.string.browser_file_started, name)
        SnackbarHost.make(
            this,
            b.browserRoot,
            if (cookieSaved) message else str(R.string.audit_cookie_failed),
            Snackbar.LENGTH_LONG,
            anchor = b.bottomBar,
        )
            .setAction(str(R.string.home_smotret)) {
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .putExtra(MainActivity.EXTRA_OPEN_DOWNLOADS, true)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            }
            .show()
        notifCoordinator.requestIfNeeded()
    }

    private fun addBrowserTask(task: DownloadTask): Boolean? {
        val header = runCatching { CookieManager.getInstance().getCookie(task.url) }.getOrNull()?.takeIf { it.isNotBlank() }
        val cookieSaved = header == null || DownloadRepo.saveCookie(task.id, header)
        val result = DownloadRepo.add(listOf(task))
        if (result.added.isEmpty()) {
            DownloadRepo.cookieFile(task.id).delete()
            snack(str(R.string.audit_already_queued, result.skipped.size))
            return null
        }
        return cookieSaved
    }

    private fun snack(text: String) {
        showBar(true)
        SnackbarHost.make(this, b.browserRoot, text, Snackbar.LENGTH_SHORT, anchor = b.bottomBar).show()
    }

    private fun showMenu(anchor: View) {
        val pm = PopupMenu(this, anchor)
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
        pm.setOnMenuItemClickListener { item -> handleMenuItem(item.itemId, url, onPage); true }
        pm.show()
    }

    private fun handleMenuItem(id: Int, url: String, onPage: Boolean) {
        when (id) {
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
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("url", url))
                snack(str(R.string.task_ssylka_skopirovana))
            }
        }
    }

    private fun saveLogin() {
        val url = web.url ?: pageUrl
        val host = Uri.parse(url).host ?: return
        val baseHost = host.removePrefix("www.").removePrefix("m.")
        val domain = ".$baseHost"
        val cm = CookieManager.getInstance()
        cm.flush()
        val fresh = CookiesExport.netscape(cm, listOf("https://$host" to domain))
        val added = fresh.lines().count { it.isNotBlank() && !it.startsWith("#") }
        if (added == 0) {
            snack(str(R.string.browser_net_vhoda))
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(str(R.string.browser_login_explain_title, baseHost))
            .setMessage(resources.getQuantityString(R.plurals.browser_login_explain_text, added, baseHost, added))
            .setPositiveButton(str(R.string.adapter_gotovo)) { _, _ ->
                val file = Prefs.cookiesFile()
                val old = runCatching { file.readText() }.getOrDefault("")
                file.writeText(CookiesExport.merge(old, fresh, setOf(domain, baseHost, "www.$baseHost")))
                AppLog.i("Browser", "Сохранён вход для $domain: $added cookies")
                snack(str(R.string.browser_vhod_sohranen, baseHost))
            }
            .setNegativeButton(str(R.string.dl_otmena), null)
            .show()
    }

    companion object {
        const val EXTRA_URL = "url"
        private const val START_BASE = "https://grabbit.local/"
        private const val ERROR_BASE = "https://grabbit.local/error/"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0 Safari/537.36"
        private const val SEARCH = "https://yandex.ru/search/?text="
        private val DANGEROUS_EXTS = setOf("apk", "xapk", "apkm", "apks", "exe", "msi", "bat", "sh", "bin")

        internal fun isScanCurrent(captured: Long, current: Long): Boolean = captured == current
    }
}

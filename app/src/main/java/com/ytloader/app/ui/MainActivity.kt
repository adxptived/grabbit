package com.ytloader.app.ui

import com.ytloader.app.str

import android.Manifest
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.appcompat.widget.PopupMenu
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.ytloader.app.AppLog
import com.ytloader.app.AppUpdater
import com.ytloader.app.BuildConfig
import com.ytloader.app.Saver
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.Engine
import com.ytloader.app.Formats
import com.ytloader.app.InfoFetcher
import com.ytloader.app.MediaInfo
import com.ytloader.app.Prefs
import com.ytloader.app.QualityOption
import com.ytloader.app.R
import com.ytloader.app.Status
import com.ytloader.app.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_OPEN_DOWNLOADS = "open_downloads"
        /** Виджет / плитка: взять ссылку из буфера обмена */
        const val EXTRA_PASTE = "paste"
        /** Встроенный браузер: открыть эту страницу */
        const val EXTRA_URL = "url"
        private const val KEY_TAB = "tab"
        private const val KEY_HISTORY_SEARCH_OPEN = "history_search_open"
        /** Время последнего проверенного содержимого буфера обмена (U1) */
        @Volatile internal var lastClipStamp = 0L

        /** Общая кривая анимаций: мягкий старт и плавный «доезд» */
        internal val EASE = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
    }

    internal lateinit var b: ActivityMainBinding
    internal var info: MediaInfo? = null
    internal var previewUrl: String? = null
    internal var options: List<QualityOption> = emptyList()
    internal var entriesAdapter: EntriesAdapter? = null
    internal lateinit var tasksAdapter: TasksAdapter
    internal lateinit var gridAdapter: GridAdapter
    internal val vm: MainViewModel by viewModels()
    internal lateinit var hero: HeroController
    internal val heroReady get() = ::hero.isInitialized

    internal val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** 5.15: «Файл с телефона…» — видео и звук для MP3, сжатия и фрагмента */
    internal val localPicker =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> onLocalPicked(uris) }

    internal val deleteConsentLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            TaskActions.finishDeleteConsent(this, result.resultCode == RESULT_OK)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.logsBtn.setOnClickListener { pressBounce(it); openScreen(LogsActivity::class.java) }
        b.browserBtn.setOnClickListener { pressBounce(it); openScreen(BrowserActivity::class.java) }
        b.welcomeBrowserBtn.setOnClickListener { pressBounce(it); openScreen(BrowserActivity::class.java) }
        b.settingsBtn.setOnClickListener { pressBounce(it); openScreen(SettingsActivity::class.java) }

        b.urlInput.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEARCH || id == EditorInfo.IME_ACTION_GO) { fetch(); true } else false
        }
        b.fetchBtn.setOnClickListener { fetch() }
        b.quickQueueBtn.setOnClickListener {
            val urls = extractUrls(b.urlInput.text?.toString().orEmpty())
            if (urls.isEmpty()) b.urlLayout.error = getString(R.string.home_vstavte_ssylku_ili_napishite)
            else askBatch(urls)
        }
        b.downloadBtn.setOnClickListener { pressBounce(it); enqueue() }
        b.downloadBtn.setOnLongClickListener { askSchedule(); true }
        b.laterBtn.setOnClickListener { pressBounce(it); askSchedule() }
        b.clearBtn.setOnClickListener { showListMenu(it) }
        setupHistoryTools()
        b.filterGroup.setOnCheckedStateChangeListener { _, _ -> renderTasks(DownloadRepo.tasks.value) }
        b.kindGroup.setOnCheckedStateChangeListener { _, _ -> renderTasks(DownloadRepo.tasks.value) }
        b.statusPanel.setOnClickListener { }
        b.miniBar.setOnClickListener { openTab(R.id.nav_downloads) }
        b.emptyFindBtn.setOnClickListener {
            if (DownloadRepo.tasks.value.isEmpty()) {
                openTab(R.id.nav_home)
                b.urlInput.requestFocus()
            } else {
                b.historySearch.setText("")
                b.filterGroup.check(R.id.fAll)
                b.kindGroup.check(R.id.kAny)
                hideKeyboard()
            }
        }
        b.panelCancelBtn.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(str(R.string.main_otmenit_vse_zagruzki))
                .setPositiveButton(str(R.string.dl_otmenit_vse)) { _, _ -> DownloadRepo.cancelAll() }
                .setNegativeButton(str(R.string.main_net), null)
                .show()
        }
        b.selectAllBtn.setOnClickListener {
            val adapter = entriesAdapter ?: return@setOnClickListener
            val allChecked = info?.entries?.all { it.checked } == true
            adapter.setAll(!allChecked)
        }
        b.qualityGroup.setOnCheckedStateChangeListener { g, ids ->
            updateQualityHint(); syncQuickGroup()
            ids.firstOrNull()?.let { id -> g.findViewById<View>(id)?.let { pressBounce(it) } }
        }

        b.engineUpdateBtn.setOnClickListener { updateEngine() }
        // подписи в рядах кнопок — целиком и одного размера (узкий экран, крупный шрифт)
        fitTextRow(listOf(b.coverChip, b.clipChip, b.subsChip, b.openChip), maxSp = 12f)
        fitTextRow(listOf(b.quickBest, b.quickEco, b.quickAudio), maxSp = 14f)
        fitTextRow(listOf(b.modeVideoLabel, b.modeAudioLabel), maxSp = 15f)
        setupFriendlyUi()
        setupTabs()
        hero = HeroController(
            scroll = b.scroll,
            content = b.homeContent,
            spacer = b.heroSpacer,
            collapsible = listOf(b.heroTitle, b.heroMode, b.heroFooter),
            anchor = b.urlLayout,
            blockEnd = listOf(b.fetchBtn, b.quickQueueBtn, b.heroFooter),
            bottomReserve = {
                if (b.navCard.visibility == View.VISIBLE) b.navCard.height + (16 * resources.displayMetrics.density).toInt() else 0
            },
        )
        renderRecents()
        b.clipChip.addOnCheckedChangeListener { _, on ->
            b.clipSection.visibility = if (on) View.VISIBLE else View.GONE
            b.clipPrecise.visibility = b.clipSection.visibility
        }
        b.coverChip.setOnClickListener { saveCover() }
        b.subsChip.setOnClickListener { pressBounce(it); askSubtitles() }
        b.openChip.setOnClickListener {
            // пока карточка грузится — открываем известную ссылку, не дожидаясь форматов
            (info?.url ?: previewUrl)?.let { runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it))) } }
        }
        b.searchList.layoutManager = LinearLayoutManager(this)
        // «Видео» / «Сериалы и плейлисты»: тот же запрос заново, но другого вида
        b.searchKindGroup.setOnCheckedStateChangeListener { _, ids ->
            val series = ids.firstOrNull() == R.id.searchKindSeries
            val q = (vm.screen.value as? MainViewModel.Screen.Results)?.query ?: return@setOnCheckedStateChangeListener
            if (series != vm.searchSeries) vm.search(q, series)
        }

        b.entriesList.layoutManager = LinearLayoutManager(this)
        tasksAdapter = TasksAdapter(
            onPrimary = { TaskActions.primary(this, it) },
            onSecondary = ::onTaskSecondary,
            onClick = { TaskSheet.newInstance(it.id).show(supportFragmentManager, "task") },
        )
        // сетка готовых файлов: тап — открыть, долгое нажатие — то же меню, что у строки
        gridAdapter = GridAdapter(
            onClick = { TaskActions.open(this, it) },
            onSecondary = ::onTaskSecondary,
        )
        b.tasksList.layoutManager = LinearLayoutManager(this)
        b.tasksList.itemAnimator = androidx.recyclerview.widget.DefaultItemAnimator().apply {
            supportsChangeAnimations = false   // без мигания при обновлении процентов
            addDuration = 240; removeDuration = 200; moveDuration = 240
        }
        b.tasksList.adapter = tasksAdapter
        setupSwipe()
        // размер списка не зависит от содержимого — RecyclerView не пересчитывает разметку экрана
        b.tasksList.setHasFixedSize(true)
        b.tasksList.setItemViewCacheSize(12)
        b.tasksList.layoutAnimation = android.view.animation.AnimationUtils.loadLayoutAnimation(this, R.anim.list_rise)

        observe()
        resumeInterruptedDownloads()
        if (savedInstanceState == null) handleIntent(intent)
        // после выгрузки из памяти возвращаемся на ту же вкладку
        if (savedInstanceState?.getInt(KEY_TAB) == R.id.nav_downloads) b.root.post { openTab(R.id.nav_downloads) }
        showStartupDialog()
    }

    /**
     * U2: не больше одного диалога за запуск, по важности: отчёт о сбое → знакомство →
     * новая версия. Разрешение на уведомления — не здесь, а при первой загрузке.
     */
    internal fun showStartupDialog() {
        when {
            offerCrashReport() -> Unit
            !Prefs.onboarded -> showOnboarding()
            else -> checkAppUpdate()
        }
    }

    override fun onDestroy() {
        if (::hero.isInitialized) hero.release()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TAB, currentTab)
        outState.putBoolean(KEY_HISTORY_SEARCH_OPEN, b.historySearchLayout.visibility == View.VISIBLE)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        b.historySearchLayout.visibility =
            if (savedInstanceState.getBoolean(KEY_HISTORY_SEARCH_OPEN)) View.VISIBLE else View.GONE
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    internal fun observe() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DownloadRepo.tasks.collect { list ->
                        // список загрузок пересчитываем, только когда его видно
                        if (currentTab != R.id.nav_home) renderTasks(list)
                        renderPanel(list)
                        announceFinished(list)
                    }
                }
                launch { vm.screen.collect(::render) }
                launch {
                    Engine.state.collect { s ->
                        val app = "v${BuildConfig.VERSION_NAME}"
                        b.headerSubtitle.text = when (s) {
                            is Engine.State.Loading -> str(R.string.main_zapusk_dvizhka, app)
                            is Engine.State.Updating -> str(R.string.main_obnovlenie_yt_dlp, app)
                            is Engine.State.Ready -> app

                            is Engine.State.Failed -> str(R.string.main_oshibka_dvizhka_sm_logi, app)
                        }
                        renderEngineBanner(s)
                        if (s is Engine.State.Ready && vm.screen.value is MainViewModel.Screen.Loading) showStatus(null)
                    }
                }
            }
        }
    }

    /** Прошлый запуск закончился падением — предлагаем отправить отчёт. true — диалог показан. */
    internal fun offerCrashReport(): Boolean {
        if (!com.ytloader.app.CrashReport.pending()) return false
        MaterialAlertDialogBuilder(this)
            .setTitle(str(R.string.main_grabbit_zakrylsya_s_oshibkoy))
            .setMessage(str(R.string.main_otpravte_otchet_razrabotchiku_tak))
            .setPositiveButton(str(R.string.main_otpravit)) { _, _ ->
                com.ytloader.app.CrashReport.dismiss()
                ReportShare.share(this)
            }
            .setNegativeButton(str(R.string.main_ne_otpravlyat)) { _, _ -> com.ytloader.app.CrashReport.dismiss() }
            .setOnCancelListener { com.ytloader.app.CrashReport.dismiss() }
            .show()
        return true
    }

    /** Приложение закрылось во время загрузок — продолжаем их, как только история прочитана. */
    internal fun resumeInterruptedDownloads() {
        lifecycleScope.launch {
            DownloadRepo.loaded.first { it }
            val resumed = if (Prefs.autoResume) DownloadRepo.resumeInterrupted() else 0
            // запланированные загрузки, время которых уже пришло, пока приложение было закрыто
            if (resumed > 0 || DownloadRepo.hasQueued()) DownloadService.start(this@MainActivity)
        }
    }

    /**
     * U2: разрешение на уведомления спрашиваем один раз — при первой загрузке и с пояснением,
     * зачем оно (прогресс и «готово»), а не системным окном поверх знакомства с приложением.
     */
    internal fun askNotificationsOnce() {
        if (Build.VERSION.SDK_INT < 33 || Prefs.notifAsked || isFinishing) return
        Prefs.notifAsked = true
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        MaterialAlertDialogBuilder(this)
            .setIcon(R.drawable.ic_notify)
            .setTitle(str(R.string.notif_ask_title))
            .setMessage(str(R.string.notif_ask_text))
            .setPositiveButton(str(R.string.notif_ask_ok)) { _, _ -> notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }
            .setNegativeButton(str(R.string.notif_ask_no), null)
            .show()
    }

    // ---------- Ввод ссылки ----------

    internal fun handleIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_DOWNLOADS, false) == true) {
            intent.removeExtra(EXTRA_OPEN_DOWNLOADS)
            openTab(R.id.nav_downloads)
            return
        }
        if (intent?.getBooleanExtra(EXTRA_PASTE, false) == true) {
            intent.removeExtra(EXTRA_PASTE)
            openTab(R.id.nav_home)
            // буфер обмена читается только когда окно в фокусе — см. onWindowFocusChanged
            if (hasWindowFocus()) pasteFromClipboard() else pendingPaste = true
            return
        }
        intent?.getStringExtra(EXTRA_URL)?.let { url ->
            intent.removeExtra(EXTRA_URL)
            openTab(R.id.nav_home)
            b.urlInput.setText(url)
            fetch()
            return
        }
        // 5.15: прислали видео или звук (галерея, файлы, мессенджер) — обработать без интернета
        if (intent?.action == Intent.ACTION_SEND || intent?.action == Intent.ACTION_SEND_MULTIPLE) {
            val streams = sharedStreams(intent)
            if (streams.isNotEmpty()) {
                intent.action = null
                receiveShared(streams)
                return
            }
        }
        if (intent?.action != Intent.ACTION_SEND) return
        val shared = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val urls = extractUrls(shared)
        if (urls.isEmpty()) return
        b.urlInput.setText(if (urls.size > 1) urls.joinToString(" ") else urls[0])
        intent.action = null
        fetch(autoEnqueue = Prefs.quickShare)
    }

    internal var historyQuery = ""
    /** Ключ последней отрисованной сетки: не пересобираем галерею на каждом тике прогресса. */

    internal var lastOfferedClip: String? = null

    internal var pendingPaste = false

    /**
     * U1: буфер читаем, только если его содержимое сменилось с прошлой проверки. Время копирования
     * (Android 8+) хранится на весь процесс — после поворота экрана тоже не перечитываем.
     */
    private fun clipChanged(desc: android.content.ClipDescription): Boolean {
        if (Build.VERSION.SDK_INT < 26) return true
        val stamp = desc.timestamp
        if (stamp != 0L && stamp == lastClipStamp) return false
        lastClipStamp = stamp
        return true
    }

    /** Android 12+: система уже классифицировала текст — если на ссылку не похоже, не читаем. */
    private fun mayBeLink(desc: android.content.ClipDescription): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        if (desc.classificationStatus != android.content.ClipDescription.CLASSIFICATION_COMPLETE) return true
        return desc.getConfidenceScore(android.view.textclassifier.TextClassifier.TYPE_URL) >= 0.5f
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && pendingPaste) { pendingPaste = false; pasteFromClipboard(); return }
        if (!hasFocus || !Prefs.clipboardSuggest) return
        // буфер обмена на некоторых прошивках бросает исключения — не падаем из-за него
        val text = runCatching {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            // описание буфера читается без системного тоста «вставлено из буфера» — само содержимое нет (U1)
            val desc = cm.primaryClipDescription ?: return
            if (!clipChanged(desc)) return
            if (!desc.hasMimeType("text/plain") && !desc.hasMimeType("text/uri-list") && !desc.hasMimeType("text/html")) return
            if (!mayBeLink(desc)) return
            cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        }.getOrNull().orEmpty()
        val url = extractUrl(text) ?: return
        if (url == lastOfferedClip || url == b.urlInput.text?.toString()) return
        lastOfferedClip = url
        b.clipCardUrl.text = url
        b.clipCard.reveal()
        // U1: без автопредзагрузки — ссылка уходит в сеть, только когда пользователь нажмёт «Открыть»
        b.clipCardOpen.setOnClickListener {
            b.clipCard.visibility = View.GONE
            b.urlInput.setText(url)
            fetch()
        }
        // сразу в очередь, не открывая карточку и не дожидаясь ответа сайта
        b.clipCardDownload.setOnClickListener {
            b.clipCard.visibility = View.GONE
            com.ytloader.app.Recents.addLink(url, null)
            queueDefault(url)
        }
    }

    // ---------- Новое в 2.4 ----------

    internal fun renderEngineBanner(s: Engine.State) {
        val outdated = s is Engine.State.Ready && Engine.isOutdated()
        val failed = s is Engine.State.Failed
        b.engineBanner.visibility = if (outdated || failed) View.VISIBLE else View.GONE
        b.engineUpdateBtn.isEnabled = s !is Engine.State.Updating
        b.engineBannerText.text = when {
            failed -> str(R.string.main_dvizhok_ne_zapustilsya_otkroyte)
            outdated -> str(R.string.main_yt_dlp_ustarel_dn, Prefs.ytdlpVersion, Engine.versionAgeDays())
            else -> ""
        }
    }

    internal fun updateEngine() {
        b.engineUpdateBtn.isEnabled = false
        b.engineBannerText.text = str(R.string.main_obnovlyayu_yt_dlp_do)
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { Engine.update(applicationContext) } }
            b.engineUpdateBtn.isEnabled = true
            r.onSuccess { snack(it); renderEngineBanner(Engine.state.value) }
                .onFailure {
                    b.engineBannerText.text = str(R.string.main_ne_udalos_obnovit, DownloadService.humanError(it.message ?: ""))
                }
        }
    }

    internal fun checkAppUpdate() {
        if (!Prefs.checkAppUpdates) return
        if (System.currentTimeMillis() - Prefs.lastAppUpdateCheck < 6 * 60 * 60 * 1000L) return
        lifecycleScope.launch {
            val rel = withContext(Dispatchers.IO) { runCatching { AppUpdater.check() }.getOrNull() } ?: return@launch
            if (rel.version != Prefs.skippedVersion && !isFinishing) UpdateDialog.show(this@MainActivity, rel)
        }
    }

    // ---------- Дружелюбный интерфейс (2.7) ----------

    internal fun setupFriendlyUi() {
        // стартовый экран: режим «видео / звук» и недавние
        b.modeVideo.setOnClickListener { setStartMode("video", it) }
        b.modeAudio.setOnClickListener { setStartMode("audio", it) }
        renderStartMode()
        b.recentClear.setOnClickListener {
            com.ytloader.app.Recents.clear()
            renderRecents()
        }

        // поле ввода: пусто — кнопка «Вставить», есть текст — «Очистить»
        b.urlInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) {
                updateEndIcon()
                // ссылку вставили в поле — получаем информацию, пока пользователь тянется к кнопке
                extractUrl(e?.toString().orEmpty())?.let { vm.prefetch(it, delayMs = 400) }
            }
        })
        updateEndIcon()

        b.clipCardClose.setOnClickListener { b.clipCard.visibility = View.GONE }

        // ошибки
        b.errRetry.setOnClickListener { hideError(); fetch() }
        b.errUpdate.setOnClickListener { hideError(); updateEngine() }
        b.errLogs.setOnClickListener { startActivity(Intent(this, LogsActivity::class.java)) }

        // быстрый выбор качества
        listOf(b.quickBest, b.quickEco, b.quickAudio).forEach { v ->
            v.setOnClickListener {
                pressBounce(v)
                val idx = when (v.id) {
                    R.id.quickBest -> options.indexOfFirst { !it.audioOnly }
                    R.id.quickEco -> options.indexOfFirst { !it.audioOnly && it.height in 1..480 }
                        .takeIf { it >= 0 } ?: options.indexOfLast { !it.audioOnly }
                    R.id.quickAudio -> options.indexOfFirst { it.audioOnly }
                    else -> -1
                }
                if (idx >= 0) (b.qualityGroup.getChildAt(idx) as? Chip)?.isChecked = true
                markQuick(v.id)
            }
        }

    }

    internal var knownDone: Set<String>? = null

    internal fun showOnboarding() {
        MaterialAlertDialogBuilder(this)
            .setIcon(R.drawable.ic_launcher)
            .setTitle(str(R.string.main_privet_eto_grabbit))
            .setMessage(
                str(R.string.main_skachivaet_video_i_muzyku) +
                    str(R.string.main_skopiruyte_ssylku_i_nazhmite) +
                    str(R.string.main_mozhno_napisat_nazvanie_naydem) +
                    str(R.string.main_vyberite_kachestvo_luchshee_ekonomno) +
                    str(R.string.main_fayly_poyavyatsya_v_zagruzki) +
                    str(R.string.main_zagruzki_idut_v_fone)
            )
            .setPositiveButton(str(R.string.main_nachat)) { _, _ -> Prefs.onboarded = true }
            .setOnCancelListener { Prefs.onboarded = true }
            .show()
    }

    // ---------- Мини-панель загрузки ----------


    internal val swipeDetector by lazy {
        android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: android.view.MotionEvent?, e2: android.view.MotionEvent, vx: Float, vy: Float): Boolean {
                val start = e1 ?: return false
                val dx = e2.x - start.x
                val dy = e2.y - start.y
                val d = resources.displayMetrics.density
                if (kotlin.math.abs(dx) < 90 * d || kotlin.math.abs(dx) < kotlin.math.abs(dy) * 1.8f) return false
                if (kotlin.math.abs(vx) < 500) return false
                if (startedInHorizontalScroller(start)) return false
                if (dx < 0 && currentTab == R.id.nav_home) { openTab(R.id.nav_downloads); return true }
                if (dx > 0 && currentTab != R.id.nav_home) { openTab(R.id.nav_home); return true }
                return false
            }
        })
    }

    /** Жест начался на ленте фильтров — её листают по горизонтали, экран не переключаем. */
    internal fun startedInHorizontalScroller(e: android.view.MotionEvent): Boolean {
        val r = android.graphics.Rect()
        if (b.downloadsPane.visibility == View.VISIBLE && b.filterScroll.getGlobalVisibleRect(r) &&
            r.contains(e.rawX.toInt(), e.rawY.toInt())) return true
        return false
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        swipeDetector.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    // ---------- Вкладки ----------

    internal fun setupTabs() {
        // клавиатура открыта — прячем нижнее меню, чтобы оно не наезжало на экран
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            // сначала стандартная обработка (отступ под строку состояния), иначе шапка уезжает под часы
            val result = androidx.core.view.ViewCompat.onApplyWindowInsets(v, insets)
            val ime = insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())
            b.navCard.visibility = if (ime) View.GONE else View.VISIBLE
            updateNavFade()
            if (ime) b.miniBar.visibility = View.GONE else renderMiniBar(DownloadRepo.tasks.value)
            result
        }
        b.navHome.isSelected = true
        b.navHome.setOnClickListener { pressBounce(it); openTab(R.id.nav_home) }
        b.navDownloads.setOnClickListener { pressBounce(it); openTab(R.id.nav_downloads) }
        // подсказка при долгом нажатии: у пунктов меню только значки
        androidx.appcompat.widget.TooltipCompat.setTooltipText(b.navHome, str(R.string.browser_skachat))
        androidx.appcompat.widget.TooltipCompat.setTooltipText(b.navDownloads, str(R.string.dl_zagruzki))
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentTab != R.id.nav_home) openTab(R.id.nav_home)
                else { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
            }
        })
    }

    internal fun openTab(id: Int) {
        if (currentTab == id) {
            // повторное нажатие — наверх
            if (id == R.id.nav_home) b.scroll.smoothScrollTo(0, 0) else b.tasksList.smoothScrollToPosition(0)
            b.navHome.isSelected = id == R.id.nav_home
            b.navDownloads.isSelected = id != R.id.nav_home
            return
        }
        showTab(id)
    }

    internal var currentTab = R.id.nav_home

    internal fun showTab(id: Int) {
        val home = id == R.id.nav_home
        currentTab = id
        if (!home) {
            renderTasks(DownloadRepo.tasks.value)
            // один раз подсказываем про свайп, когда есть что удалять
            if (!Prefs.swipeHintShown && DownloadRepo.tasks.value.any { it.status == com.ytloader.app.Status.DONE }) {
                Prefs.swipeHintShown = true
                b.root.postDelayed({ snack(str(R.string.del_svaypom)) }, 600)
            }
        }
        b.navHome.isSelected = home
        b.navDownloads.isSelected = !home
        updateNavFade(animate = true)
        val show = if (home) b.scroll else b.downloadsPane
        val hide = if (home) b.downloadsPane else b.scroll
        b.navCard.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        val dx = (if (home) -1 else 1) * 24 * resources.displayMetrics.density
        // быстрое повторное переключение: прерываем прошлые анимации, иначе их
        // завершение могло спрятать только что показанный экран
        show.animate().cancel()
        hide.animate().cancel()
        if (hide.visibility == View.VISIBLE) {
            hide.animate().alpha(0f).translationX(-dx).setStartDelay(0).setDuration(140)
                .setInterpolator(EASE).withLayer().withEndAction {
                    hide.visibility = View.GONE
                    hide.translationX = 0f
                    hide.alpha = 1f
                }.start()
        }
        if (show.visibility != View.VISIBLE) {
            show.alpha = 0f
            show.translationX = dx
            show.visibility = View.VISIBLE
        }
        show.animate().alpha(1f).translationX(0f).setStartDelay(50).setDuration(260)
            .setInterpolator(EASE).withLayer().start()
        if (!home) hideKeyboard()
        renderMiniBar(DownloadRepo.tasks.value)
    }

    /**
     * Затухание под меню — на вкладке «Загрузки»: строки списка гаснут в фон, а не просвечивают под кнопками.
     * На главной его нет — кнопка «Скачать» в карточке не должна тускнеть.
     */
    internal fun updateNavFade(animate: Boolean = false) {
        val f = b.navFade
        val show = currentTab != R.id.nav_home && b.navCard.visibility == View.VISIBLE
        f.animate().cancel()
        if (show) {
            if (f.visibility != View.VISIBLE) { f.alpha = 0f; f.visibility = View.VISIBLE }
            if (animate) f.animate().alpha(1f).setDuration(260).start() else f.alpha = 1f
        } else if (f.visibility == View.VISIBLE) {
            if (animate) f.animate().alpha(0f).setDuration(140).withEndAction { f.visibility = View.GONE }.start()
            else f.visibility = View.GONE
        }
    }

    internal fun openScreen(cls: Class<*>) {
        val opts = androidx.core.app.ActivityOptionsCompat.makeCustomAnimation(this, R.anim.slide_in_right, R.anim.hold)
        startActivity(Intent(this, cls), opts.toBundle())
    }

    /** Лёгкая «пружинка» при нажатии. */
    internal fun pressBounce(v: View) {
        v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(80).withEndAction {
            v.animate().scaleX(1f).scaleY(1f).setDuration(220)
                .setInterpolator(android.view.animation.OvershootInterpolator(2.5f)).start()
        }.start()
    }

    /** Плавное появление блока снизу. */
    /** Задержка появления содержимого, пока стартовый блок уезжает наверх. */
    internal var revealDelay = 0L

    internal fun View.reveal() {
        if (visibility == View.VISIBLE && alpha == 1f) return
        animate().cancel()
        alpha = 0f
        translationY = 24 * resources.displayMetrics.density
        visibility = View.VISIBLE
        // withLayer: карточка рисуется один раз в текстуру, анимация не перерисовывает содержимое
        animate().alpha(1f).translationY(0f).setStartDelay(revealDelay).setDuration(380)
            .setInterpolator(EASE).withLayer().start()
    }

    // ---------- Помощники ----------

    internal fun showStatus(text: String?) {
        b.statusText.text = text
        b.statusText.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    /** Плашка в виде серой полупрозрачной «таблетки» по центру, над нижним меню. */
    internal fun snackbar(text: String, len: Int): Snackbar {
        val sb = Snackbar.make(b.root, text, len).setAnchorView(b.navCard)
            .setAnimationMode(Snackbar.ANIMATION_MODE_FADE)
            .setTextColor(ContextCompat.getColor(this, R.color.toast_text))
            .setActionTextColor(ContextCompat.getColor(this, R.color.toast_action))
        val v = sb.view
        v.background = ContextCompat.getDrawable(this, R.drawable.bg_toast_pill)
        v.backgroundTintList = null
        v.elevation = 0f
        (v.layoutParams as? androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams)?.let { lp ->
            lp.width = android.view.ViewGroup.LayoutParams.WRAP_CONTENT   // по ширине текста, не на весь экран
            lp.gravity = android.view.Gravity.CENTER_HORIZONTAL or android.view.Gravity.BOTTOM
            v.layoutParams = lp
        }
        v.findViewById<android.widget.TextView>(com.google.android.material.R.id.snackbar_text)?.apply {
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
        }
        return sb
    }

    internal fun snack(text: String) = snackbar(text, Snackbar.LENGTH_SHORT).show()

    internal fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(b.urlInput.windowToken, 0)
        b.urlInput.clearFocus()
    }

}

package com.ytloader.app.ui

import android.Manifest
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Parcelable
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.InputMethodManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.TooltipCompat
import androidx.core.app.ActivityOptionsCompat
import androidx.core.graphics.Insets
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.ytloader.app.AppUpdater
import com.ytloader.app.BuildConfig
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.Engine
import com.ytloader.app.MediaInfo
import com.ytloader.app.Prefs
import com.ytloader.app.QualityOption
import com.ytloader.app.R
import com.ytloader.app.Saver
import com.ytloader.app.TaskOps
import com.ytloader.app.databinding.ActivityMainBinding
import com.ytloader.app.databinding.IncludeClipCardBinding
import com.ytloader.app.databinding.IncludeClipSectionBinding
import com.ytloader.app.databinding.IncludeEngineBannerBinding
import com.ytloader.app.databinding.IncludeErrorCardBinding
import com.ytloader.app.databinding.IncludeSearchSectionBinding
import com.ytloader.app.databinding.IncludeSelectionBarBinding
import com.ytloader.app.databinding.IncludeUpdateBannerBinding
import com.ytloader.app.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Suppress("TooManyFunctions")
class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_OPEN_DOWNLOADS = "open_downloads"
        const val EXTRA_OPEN_HOME = "open_home"
        const val EXTRA_PASTE = "paste"
        const val EXTRA_URL = "url"
        private const val KEY_TAB = "tab"
        private const val KEY_HISTORY_SEARCH_OPEN = "history_search_open"
        private const val KEY_LIST_STATE = "tasks_list_state"
        internal const val EXTRA_GUIDE = "open_guide"
        @Volatile internal var lastClipStamp = 0L
        internal val EASE = Motion.EASE
    }

    internal lateinit var b: ActivityMainBinding
    internal var info: MediaInfo? = null
    internal var previewUrl: String? = null
    internal var options: List<QualityOption> = emptyList()
    internal var selectedOptionIdx: Int = 0
    internal var entriesAdapter: EntriesAdapter? = null
    internal lateinit var tasksAdapter: TasksAdapter
    internal lateinit var gridAdapter: GridAdapter
    internal val vm: MainViewModel by viewModels()
    internal lateinit var hero: HeroController
    internal val heroReady get() = ::hero.isInitialized
    internal var showAllRecents = false
    internal var imeVisible = false
    internal var useRail = false
    internal var currentTab = R.id.nav_home
    internal var railStartInsetPx = 0
    internal var navBottomInset = Insets.NONE
    internal var pendingListState: Parcelable? = null
    internal var historyQuery = ""
    internal var lastOfferedClip: String? = null
    internal var pendingPaste = false
    internal var knownDone: Set<String>? = null
    internal var revealDelay = 0L
    /** Задача, временно скрытая из списка после свайпа до решения в шторке удаления. */
    internal var swipedAwayTaskId: String? = null

    internal var engineBannerB: IncludeEngineBannerBinding? = null
    internal var updateBannerB: IncludeUpdateBannerBinding? = null
    internal var clipCardB: IncludeClipCardBinding? = null
    internal var errorCardB: IncludeErrorCardBinding? = null
    internal var searchSectionB: IncludeSearchSectionBinding? = null
    internal var clipSectionB: IncludeClipSectionBinding? = null
    internal var selectionBarB: IncludeSelectionBarBinding? = null

    internal val swipeDetector by lazy { createTabSwipeDetector() }

    internal val notifCoordinator = NotificationPermissionCoordinator(this) { msg, action, open ->
        snackbar(msg, Snackbar.LENGTH_LONG).setAction(action) { open() }.show()
    }

    internal val localPicker =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> onLocalPicked(uris) }

    internal val deleteConsentLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            TaskActions.finishDeleteConsent(this, result.resultCode == RESULT_OK)
        }

    private var pendingRelinkTaskId: String? = null
    private var announcedUpdateVersion: String? = null
    private var activeSnackbar: Snackbar? = null
    private val relinkPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val tid = pendingRelinkTaskId
        pendingRelinkTaskId = null
        if (uri != null && tid != null) {
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val info = com.ytloader.app.FileIntegrity.queryRelinkInfo(this, uri)
            DownloadRepo.relinkFile(tid, info.uriString, info.displayPath, info.fileSize)
            snack(str(R.string.integrity_relink_done))
        }
    }

    internal fun launchRelinkPicker(taskId: String) {
        pendingRelinkTaskId = taskId
        runCatching { relinkPicker.launch(arrayOf("*/*")) }
    }

    private val storagePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onResume() {
        super.onResume()
        AppUpdater.resumePendingInstall(this)
        if (Prefs.onboarded) checkAppUpdate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        EdgeToEdgeHelper.enable(this)
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        if (savedInstanceState == null && Saver.needsStoragePermission(this)) explainStorageAccess()

        setupHeaderAndInputs()
        setupLists()
        setupFriendlyUi()
        setupTabs()
        setupHero()
        setupInsets()
        updateAdaptiveLayout()
        renderRecents()
        observe()
        resumeInterruptedDownloads()
        if (savedInstanceState == null) handleIntent(intent)
        if (savedInstanceState?.getInt(KEY_TAB) == R.id.nav_downloads) b.root.post { openTab(R.id.nav_downloads) }
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_GUIDE, false)) showOnboarding()
        else if (!intent.getBooleanExtra(EXTRA_GUIDE, false)) showStartupDialog()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateAdaptiveLayout()
    }

    private fun explainStorageAccess() {
        if (isFinishing || isDestroyed) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.audit_storage_title)
            .setMessage(R.string.audit_storage_explanation)
            .setPositiveButton(R.string.audit_choose_folder) { _, _ -> openScreen(SettingsActivity::class.java) }
            .setNegativeButton(R.string.audit_storage_allow) { _, _ ->
                storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
            .show()
    }

    private fun setupHeaderAndInputs() {
        b.browserBtn.setOnClickListener { pressBounce(it); openScreen(BrowserActivity::class.java) }
        b.settingsBtn.setOnClickListener { pressBounce(it); openScreen(SettingsActivity::class.java) }
        b.subscriptionsBtn.setOnClickListener { pressBounce(it); openSubscriptionsSheet() }
        TooltipCompat.setTooltipText(b.settingsBtn, str(R.string.ui_main_nastroyki))
        TooltipCompat.setTooltipText(b.subscriptionsBtn, str(R.string.subs_menu))
        TooltipCompat.setTooltipText(b.browserBtn, str(R.string.browser_nazvanie))
        setupHomeInputs()
        setupDownloadsInputs()
    }

    private fun setupLists() {
        b.entriesList.layoutManager = LinearLayoutManager(this)
        tasksAdapter = TasksAdapter(
            onPrimary = { TaskActions.primary(this, it) },
            onSecondary = ::onTaskSecondary,
            onClick = { openTaskDetails(it.id) },
            onToggleSelect = { vm.toggleTaskSelection(it.id) },
            onMoveQueued = ::moveQueuedByStep,
        )
        gridAdapter = GridAdapter(
            onClick = { TaskActions.open(this, it) },
            onSecondary = ::onTaskSecondary,
            onToggleSelect = { vm.toggleTaskSelection(it.id) },
        )
        b.tasksList.layoutManager = LinearLayoutManager(this)
        b.tasksList.itemAnimator = null
        b.tasksList.adapter = tasksAdapter
        setupSwipe()
        b.tasksList.setHasFixedSize(true)
        b.tasksList.setItemViewCacheSize(12)
        // Queue/Library are a filter switch, not a new screen. A layout animation
        // here causes the list to flash/disappear while DiffUtil swaps sections.
        b.tasksList.layoutAnimation = null
    }

    private fun setupHero() {
        hero = HeroController(
            scroll = b.scroll,
            content = b.homeContent,
            spacer = b.heroSpacer,
            collapsible = listOf(b.heroTitle, b.heroControlsRow, b.heroFooter),
            anchor = b.urlLayout,
            blockEnd = listOf(b.urlLayout, b.fetchRow, b.heroControlsRow, b.heroFooter),
            bottomReserve = {
                val d = resources.displayMetrics.density
                var reserve = 0
                if (!imeVisible && b.navCard.visibility == View.VISIBLE) {
                    reserve += (b.navCard.height.takeIf { it > 0 } ?: (64 * d).toInt()) + (16 * d).toInt()
                }
                if (!imeVisible && b.miniBar.visibility == View.VISIBLE) {
                    reserve += (b.miniBar.height.takeIf { it > 0 } ?: (68 * d).toInt()) + (14 * d).toInt()
                }
                reserve
            },
        )
    }

    private fun setupInsets() {
        EdgeToEdgeHelper.applyPaddingInsets(b.appBar, top = true, horizontal = true)
        ViewCompat.setOnApplyWindowInsetsListener(b.navRail) { v, insets ->
            val mask = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            val bars = insets.getInsets(mask)
            val startInset = if (v.layoutDirection == View.LAYOUT_DIRECTION_RTL) bars.right else bars.left
            v.setPaddingRelative(startInset, 0, 0, bars.bottom)
            if (railStartInsetPx != startInset) {
                railStartInsetPx = startInset
                if (useRail) updateAdaptiveLayout()
            }
            insets
        }
        ViewCompat.requestApplyInsets(b.navRail)
        EdgeToEdgeHelper.applyPaddingInsets(b.scroll, bottom = true, includeIme = true)
        EdgeToEdgeHelper.applyPaddingInsets(b.tasksList, bottom = true, includeIme = true)
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            val ime = insets.isVisible(WindowInsetsCompat.Type.ime())
            navBottomInset = insets.getInsets(WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.displayCutout())
            if (imeVisible != ime) {
                imeVisible = ime
                updateNavVisibility()
                renderMiniBar(DownloadRepo.tasks.value)
                b.scroll.requestLayout()
                if (ime && hero.isCentered) {
                    b.scroll.post { b.scroll.smoothScrollTo(0, 0) }
                }
            }
            applyFloatingBarInsets()
            insets
        }
        ViewCompat.requestApplyInsets(b.root)
    }

    internal fun applyFloatingBarInsets() {
        val d = resources.displayMetrics.density
        (b.navCard.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            lp.bottomMargin = (14 * d).toInt() + navBottomInset.bottom
            b.navCard.layoutParams = lp
        }
        (b.navFade.layoutParams)?.let { lp ->
            val h = (112 * d).toInt() + navBottomInset.bottom
            if (lp.height != h) {
                lp.height = h
                b.navFade.layoutParams = lp
            }
        }
        (b.playlistDownloadBtn.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            lp.bottomMargin = (12 * d).toInt() + navBottomInset.bottom
            b.playlistDownloadBtn.layoutParams = lp
        }
        (b.miniBar.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val navH = b.navCard.height.takeIf { it > 0 } ?: (64 * d).toInt()
            val baseBottom = if (useRail) (16 * d).toInt() else navH + (26 * d).toInt()
            val hMargin = (20 * d).toInt() + (if (useRail) navBottomInset.left else 0)
            lp.bottomMargin = baseBottom + navBottomInset.bottom
            lp.marginStart = hMargin
            b.miniBar.layoutParams = lp
        }
    }

    internal fun launchLocalPicker() {
        hideKeyboard()
        runCatching { localPicker.launch(arrayOf("*/*")) }
            .onFailure { snack(str(R.string.local_err_picker)) }
    }

    // ---------- Lazy ViewStub accessors (P-16) ----------

    private fun inflateOrFind(
        stub: android.view.ViewStub,
        parent: ViewGroup,
        @androidx.annotation.IdRes inflatedId: Int,
    ): View = if (stub.parent != null) stub.inflate() else requireNotNull(parent.findViewById(inflatedId))

    internal fun engineBanner(): IncludeEngineBannerBinding = engineBannerB ?: IncludeEngineBannerBinding.bind(
        inflateOrFind(b.engineBannerStub, b.homeContent, R.id.engineBanner),
    ).also { eb ->
        engineBannerB = eb
        eb.engineUpdateBtn.setOnClickListener { updateEngine() }
    }

    internal fun updateBanner(): IncludeUpdateBannerBinding = updateBannerB ?: IncludeUpdateBannerBinding.bind(
        inflateOrFind(b.updateBannerStub, b.homeContent, R.id.updateBanner),
    ).also { ub -> updateBannerB = ub }

    internal fun clipCard(): IncludeClipCardBinding = clipCardB ?: IncludeClipCardBinding.bind(
        inflateOrFind(b.clipCardStub, b.homeInputCol, R.id.clipCard),
    ).also { cb ->
        clipCardB = cb
        cb.clipCardClose.setOnClickListener { cb.clipCard.visibility = View.GONE }
    }

    internal fun errorCard(): IncludeErrorCardBinding = errorCardB ?: IncludeErrorCardBinding.bind(
        inflateOrFind(b.errorCardStub, b.homeResultCol, R.id.errorCard),
    ).also { eb ->
        errorCardB = eb
        eb.errRetry.setOnClickListener { hideError(); fetch() }
        eb.errLogs.setOnClickListener { startActivity(Intent(this, LogsActivity::class.java)) }
    }

    internal fun searchSection(): IncludeSearchSectionBinding = searchSectionB ?: IncludeSearchSectionBinding.bind(
        inflateOrFind(b.searchSectionStub, b.homeResultCol, R.id.searchSection),
    ).also { sb ->
        searchSectionB = sb
        sb.searchList.layoutManager = LinearLayoutManager(this)
        sb.searchKindGroup.setOnCheckedStateChangeListener { _, ids ->
            val series = ids.firstOrNull() == R.id.searchKindSeries
            val q = (vm.screen.value as? MainViewModel.Screen.Results)?.query ?: return@setOnCheckedStateChangeListener
            if (series != vm.searchSeries) vm.search(q, series)
        }
    }

    internal fun clipSection(): IncludeClipSectionBinding = clipSectionB ?: IncludeClipSectionBinding.bind(
        inflateOrFind(b.clipSectionStub, b.infoCard, R.id.clipContainer),
    ).also { cs ->
        clipSectionB = cs
        setupClipSectionBindings(cs)
    }

    internal fun selectionBar(): IncludeSelectionBarBinding = selectionBarB ?: IncludeSelectionBarBinding.bind(
        inflateOrFind(b.selectionBarStub, b.downloadsPane, R.id.selectionBar),
    ).also { sb ->
        selectionBarB = sb
        setupSelectionBarActions(sb)
    }

    internal fun isPlaylistScreen() = currentTab == R.id.nav_home && info?.isPlaylist == true

    internal fun updateNavVisibility() {
        val nested = isPlaylistScreen()
        val home = currentTab == R.id.nav_home
        b.headerBack.visibility = if (nested) View.VISIBLE else View.GONE
        b.headerLogo.visibility = if (home && !nested) View.VISIBLE else View.GONE
        b.headerTitle.text = when {
            nested -> info?.title?.ifBlank { null } ?: str(R.string.home_playlist_title)
            home -> str(R.string.app_name)
            else -> str(R.string.dl_zagruzki)
        }
        b.headerSubtitle.visibility = if (home && !nested && Engine.state.value !is Engine.State.Ready) View.VISIBLE else View.GONE
        listOf(b.browserBtn, b.subscriptionsBtn, b.settingsBtn).forEach {
            it.visibility = if (nested) View.GONE else View.VISIBLE
        }
        b.navCard.visibility = if (nested || useRail || imeVisible) View.GONE else View.VISIBLE
        b.navRail.visibility = if (useRail && !nested) View.VISIBLE else View.GONE
        val showPlaylistAction = nested && !imeVisible && b.downloadBtn.isEnabled
        b.playlistDownloadBtn.visibility = if (showPlaylistAction) View.VISIBLE else View.GONE
        // Reserve viewport space, not just trailing padding: no episode can sit behind the button.
        val d = resources.displayMetrics.density
        val actionSpace = if (showPlaylistAction) (76 * d).toInt() + navBottomInset.bottom else 0
        (b.scroll.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            if (lp.bottomMargin != actionSpace) {
                lp.bottomMargin = actionSpace
                b.scroll.layoutParams = lp
            }
        }
        updateNavFade()
        renderUpdateBanner()
        syncActiveSnackbarAnchor()
    }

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
        b.tasksList.layoutManager?.onSaveInstanceState()?.let { outState.putParcelable(KEY_LIST_STATE, it) }
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        b.historySearchLayout.visibility =
            if (savedInstanceState.getBoolean(KEY_HISTORY_SEARCH_OPEN)) View.VISIBLE else View.GONE
        @Suppress("DEPRECATION")
        pendingListState = savedInstanceState.getParcelable(KEY_LIST_STATE)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_GUIDE, false)) showOnboarding() else handleIntent(intent)
    }

    internal fun observe() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DownloadRepo.tasks.collect { list ->
                        renderPanel(list)
                        announceFinished(list)
                    }
                }
                launch {
                    DownloadRepo.tasks.collectLatest { list ->
                        if (currentTab != R.id.nav_home) {
                            val params = currentDownloadsFilterParams()
                            val visible = visibleDownloadTasks(list)
                            val model = withContext(Dispatchers.Default) { DownloadsFilter.compute(visible, params) }
                            applyDownloadsModel(model, visible)
                        }
                    }
                }
                launch { vm.selectedTaskIds.collect(::onTaskSelectionChanged) }
                launch {
                    TaskOps.events.collect { event ->
                        when (event) {
                            is TaskOps.Event.Toast -> snack(event.message)
                            is TaskOps.Event.NeedDeleteConsent -> TaskActions.handleConsentEvent(this@MainActivity, event)
                            is TaskOps.Event.EngineUpdated -> renderEngineBanner(Engine.state.value)
                            is TaskOps.Event.CacheCleared -> Unit
                        }
                    }
                }
                launch { vm.screen.collect(::render) }
                launch { Engine.state.collect(::renderEngineHeaderState) }
                observeAppUpdates(this)
            }
        }
    }

    private fun renderEngineHeaderState(s: Engine.State) {
        val app = "v${BuildConfig.VERSION_NAME}"
        val hideSub = s is Engine.State.Ready || isPlaylistScreen() || currentTab != R.id.nav_home
        b.headerSubtitle.visibility = if (hideSub) View.GONE else View.VISIBLE
        b.headerSubtitle.text = when (s) {
            is Engine.State.Loading -> str(R.string.main_zapusk_dvizhka, app)
            is Engine.State.Updating -> str(R.string.main_obnovlenie_yt_dlp, app)
            is Engine.State.Ready -> app
            is Engine.State.Failed -> str(R.string.main_oshibka_dvizhka_sm_logi, app)
        }
        renderEngineBanner(s)
        if (s is Engine.State.Ready && vm.screen.value is MainViewModel.Screen.Loading) showStatus(null)
    }

    private fun observeAppUpdates(scope: kotlinx.coroutines.CoroutineScope) {
        scope.launch { AppUpdater.availableRelease.collect { renderUpdateBanner() } }
        scope.launch { AppUpdater.downloadState.collect { renderUpdateBanner() } }
    }

    internal fun offerCrashReport(): Boolean {
        if (isFinishing || isDestroyed || !com.ytloader.app.CrashReport.pending()) return false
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

    internal fun resumeInterruptedDownloads() {
        lifecycleScope.launch {
            DownloadRepo.loaded.first { it }
            if (isFinishing || isDestroyed) return@launch
            val resumed = if (Prefs.autoResume) DownloadRepo.resumeInterrupted() else 0
            Prefs.missedSchedule.takeIf { it.isNotBlank() }?.let { reason ->
                Prefs.missedSchedule = ""
                MaterialAlertDialogBuilder(this@MainActivity).setMessage(reason)
                    .setPositiveButton(android.R.string.ok, null).show()
            }
            if (resumed > 0 || DownloadRepo.hasQueued()) DownloadService.start(this@MainActivity)
        }
    }

    internal fun handleIntent(intent: Intent?) {
        intent ?: return
        when {
            intent.getBooleanExtra(EXTRA_OPEN_HOME, false) -> {
                intent.removeExtra(EXTRA_OPEN_HOME)
                openTab(R.id.nav_home)
            }
            intent.getBooleanExtra(EXTRA_OPEN_DOWNLOADS, false) -> {
                intent.removeExtra(EXTRA_OPEN_DOWNLOADS)
                openTab(R.id.nav_downloads)
            }
            intent.getBooleanExtra(EXTRA_PASTE, false) -> {
                intent.removeExtra(EXTRA_PASTE)
                openTab(R.id.nav_home)
                if (hasWindowFocus()) pasteFromClipboard() else pendingPaste = true
            }
            intent.hasExtra(EXTRA_URL) -> intent.getStringExtra(EXTRA_URL)?.let { url ->
                intent.removeExtra(EXTRA_URL)
                openTab(R.id.nav_home)
                b.urlInput.setText(url)
                fetch()
            }
            else -> handleShareIntent(intent)
        }
    }

    private fun handleShareIntent(intent: Intent) {
        if (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE) {
            val streams = sharedStreams(intent)
            if (streams.isNotEmpty()) {
                intent.action = null
                receiveShared(streams)
                return
            }
        }
        if (intent.action != Intent.ACTION_SEND) return
        val urls = extractUrls(intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty())
        if (urls.isEmpty()) return
        b.urlInput.setText(if (urls.size > 1) urls.joinToString(" ") else urls[0])
        intent.action = null
        fetch(autoEnqueue = Prefs.quickShare)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && pendingPaste) {
            pendingPaste = false
            pasteFromClipboard()
        } else if (hasFocus && Prefs.clipboardSuggest) {
            readClipboardSuggestion()?.let(::showClipboardSuggestion)
        }
    }

    internal fun checkAppUpdate() {
        if (!Prefs.checkAppUpdates) return
        if (System.currentTimeMillis() - Prefs.lastAppUpdateCheck < 6 * 60 * 60 * 1000L) return
        lifecycleScope.launch {
            val rel = withContext(Dispatchers.IO) { runCatching { AppUpdater.check() }.getOrNull() } ?: return@launch
            if (!shouldShowUpdateSnackbar(rel)) return@launch
            announcedUpdateVersion = rel.version
            snackbar(str(R.string.update_banner_title, rel.version), Snackbar.LENGTH_LONG)
                .setAction(str(R.string.update_obnovit)) { UpdateDialog.show(this@MainActivity, rel) }
                .show()
        }
    }

    private fun shouldShowUpdateSnackbar(rel: AppUpdater.Release): Boolean {
        if (isFinishing || isDestroyed || currentTab == R.id.nav_home) return false
        return rel.version != Prefs.skippedVersion && announcedUpdateVersion != rel.version
    }

    internal fun showOnboarding() {
        if (!supportFragmentManager.isStateSaved && supportFragmentManager.findFragmentByTag("welcome") == null) {
            WelcomeSheet().show(supportFragmentManager, "welcome")
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (canHandleTabSwipe(ev)) swipeDetector.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    internal fun openScreen(cls: Class<*>) {
        if (Motion.reduced(this)) {
            startActivity(Intent(this, cls))
        } else {
            val opts = ActivityOptionsCompat.makeCustomAnimation(this, R.anim.slide_in_right, R.anim.hold)
            startActivity(Intent(this, cls), opts.toBundle())
        }
    }

    internal fun pressBounce(v: View) {
        val d1 = Motion.duration(this, 80L)
        val d2 = Motion.duration(this, 220L)
        if (d1 == 0L || d2 == 0L) return
        v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(d1).withEndAction {
            v.animate().scaleX(1f).scaleY(1f).setDuration(d2)
                .setInterpolator(OvershootInterpolator(2.5f)).start()
        }.start()
    }

    internal fun View.reveal() {
        if (visibility == View.VISIBLE && alpha == 1f) return
        animate().cancel()
        val dur = Motion.duration(this@MainActivity, 380L)
        if (dur == 0L) {
            alpha = 1f
            translationY = 0f
            visibility = View.VISIBLE
            return
        }
        alpha = 0f
        translationY = 24 * resources.displayMetrics.density
        visibility = View.VISIBLE
        animate().alpha(1f).translationY(0f).setStartDelay(revealDelay).setDuration(dur)
            .setInterpolator(EASE).withLayer().start()
    }

    /**
     * Появление сверху вниз: для плашки над заголовком, чтобы она не проезжала по тексту.
     */
    internal fun View.revealFromAbove() {
        if (visibility == View.VISIBLE && alpha == 1f) return
        animate().cancel()
        val dur = Motion.duration(this@MainActivity, 300L)
        if (dur == 0L) {
            alpha = 1f
            translationY = 0f
            visibility = View.VISIBLE
            return
        }
        alpha = 0f
        translationY = -12 * resources.displayMetrics.density
        visibility = View.VISIBLE
        animate().alpha(1f).translationY(0f).setDuration(dur).setInterpolator(EASE).withLayer().start()
    }

    internal fun showStatus(text: String?) {
        b.statusText.text = text
        b.statusText.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    internal fun currentSnackbarAnchor(): View? = when {
        b.playlistDownloadBtn.visibility == View.VISIBLE -> b.playlistDownloadBtn
        b.miniBar.visibility == View.VISIBLE -> b.miniBar
        b.navCard.visibility == View.VISIBLE -> b.navCard
        else -> null
    }

    internal fun syncActiveSnackbarAnchor() {
        val sb = activeSnackbar?.takeIf { it.isShownOrQueued } ?: return
        val target = if (imeVisible) null else currentSnackbarAnchor()
        if (target == null) {
            sb.setAnchorView(null)
        } else if (target.isAttachedToWindow && target.visibility == View.VISIBLE) {
            sb.setAnchorView(target)
        }
    }

    internal fun snackbar(text: String, len: Int): Snackbar =
        SnackbarHost.make(
            ctx = this,
            container = b.root,
            text = text,
            length = len,
            anchor = currentSnackbarAnchor(),
            imeVisible = imeVisible,
            bottomInsetPx = navBottomInset.bottom,
        ).also { activeSnackbar = it }

    internal fun snack(text: String) = snackbar(text, Snackbar.LENGTH_SHORT).show()

    internal fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(b.urlInput.windowToken, 0)
        b.urlInput.clearFocus()
    }
}

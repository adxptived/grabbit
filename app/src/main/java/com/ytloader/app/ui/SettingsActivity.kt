@file:Suppress("TooManyFunctions")

package com.ytloader.app.ui

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.text.format.DateUtils
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.AnimationUtils
import android.webkit.CookieManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.os.bundleOf
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.ytloader.app.App
import com.ytloader.app.AppLog
import com.ytloader.app.AppUpdater
import com.ytloader.app.BuildConfig
import com.ytloader.app.CacheCleaner
import com.ytloader.app.CrashReport
import com.ytloader.app.Engine
import com.ytloader.app.Formats
import com.ytloader.app.NetProxy
import com.ytloader.app.Prefs
import com.ytloader.app.R
import com.ytloader.app.Saver
import com.ytloader.app.Scheduler
import com.ytloader.app.databinding.ActivitySettingsBinding
import com.ytloader.app.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

/**
 * Экран настроек (U-21, U-26, §8.6): edge-to-edge, горизонтальный свайп между
 * категориями на <840dp и двухпанельный master-detail на >=840dp.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var b: ActivitySettingsBinding
    internal var currentCategoryKey: String? = null
        private set
    internal var isTwoPane: Boolean = false
        private set

    private val categorySwipe by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                val start = e1 ?: return false
                val dx = e2.x - start.x
                val dy = e2.y - start.y
                val d = resources.displayMetrics.density
                val horizontal = abs(dx) >= 90 * d && abs(dx) >= abs(dy) * 1.8f && abs(vx) >= 500
                if (isTwoPane || currentCategoryKey == null || !horizontal) return false
                val rtl = resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
                val step = if (rtl) (if (dx > 0) 1 else -1) else (if (dx < 0) 1 else -1)
                val cats = SettingsCategories.list
                val curIdx = cats.indexOfFirst { it.key == currentCategoryKey }
                val nextIdx = (curIdx + step).coerceIn(0, cats.lastIndex)
                val moved = curIdx >= 0 && nextIdx != curIdx
                if (moved) showCategory(cats[nextIdx].key, animate = true, fromSwipe = true, swipeDir = step)
                return moved
            }
        })
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        if (!Motion.reduced(this)) overridePendingTransition(R.anim.hold, R.anim.slide_out_right)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        categorySwipe.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        EdgeToEdgeHelper.enable(this)
        super.onCreate(savedInstanceState)
        b = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(b.root)
        EdgeToEdgeHelper.applyPaddingInsets(b.settingsRoot, top = true, bottom = true, horizontal = true, includeIme = true)

        b.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!isTwoPane && currentCategoryKey != null) showHome() else finish()
            }
        })
        currentCategoryKey = savedInstanceState?.getString(KEY_CATEGORY)
        applyResponsiveLayout()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyResponsiveLayout()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_CATEGORY, currentCategoryKey)
    }

    private fun applyResponsiveLayout() {
        isTwoPane = WindowBounds.widthDp(this) >= 840
        b.settingsDetailCard.visibility = if (isTwoPane) View.VISIBLE else View.GONE
        val d = resources.displayMetrics.density
        (b.settingsCard.layoutParams as? LinearLayout.LayoutParams)?.apply {
            if (isTwoPane) {
                width = 0
                weight = 0.85f
                marginEnd = (10 * d).toInt()
            } else {
                width = ViewGroup.LayoutParams.MATCH_PARENT
                weight = 0f
                marginEnd = 0
            }
        }?.also { b.settingsCard.layoutParams = it }

        if (isTwoPane) {
            val activeKey = currentCategoryKey ?: SettingsCategories.list.first().key
            currentCategoryKey = activeKey
            setCardFill(true)
            supportFragmentManager.popBackStackImmediate(null, androidx.fragment.app.FragmentManager.POP_BACK_STACK_INCLUSIVE)
            supportFragmentManager.beginTransaction()
                .replace(R.id.container, SettingsHomeFragment())
                .replace(R.id.detailContainer, createCategoryFragment(activeKey, animate = false, highlightKey = null))
                .commitNowAllowingStateLoss()
            b.toolbar.title = str(SettingsCategories.titleOf(activeKey))
        } else {
            val key = currentCategoryKey
            if (key == null) showHome(animate = false)
            else showCategory(key, animate = false)
        }
    }

    private fun setCardFill(fill: Boolean) {
        val h = if (fill) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        b.settingsCard.layoutParams.height = h
        b.container.layoutParams.height = h
    }

    fun showHome(animate: Boolean = true) {
        currentCategoryKey = null
        if (isTwoPane) return
        setCardFill(false)
        b.toolbar.title = str(R.string.ui_main_nastroyki)
        if (supportFragmentManager.backStackEntryCount > 0) {
            supportFragmentManager.popBackStack()
            return
        }
        supportFragmentManager.beginTransaction().apply {
            if (animate && !Motion.reduced(this@SettingsActivity)) {
                setCustomAnimations(R.anim.settings_in_left, R.anim.settings_out_right)
            }
            setReorderingAllowed(true)
            replace(R.id.container, SettingsHomeFragment())
        }.commit()
    }

    fun showCategory(
        key: String,
        animate: Boolean = true,
        fromSwipe: Boolean = false,
        swipeDir: Int = 1,
        highlightKey: String? = null,
    ) {
        currentCategoryKey = key
        setCardFill(true)
        b.toolbar.title = str(SettingsCategories.titleOf(key))
        val f = createCategoryFragment(key, animate && !Motion.reduced(this), highlightKey)
        if (isTwoPane) {
            supportFragmentManager.beginTransaction()
                .setReorderingAllowed(true)
                .replace(R.id.detailContainer, f)
                .commit()
            (supportFragmentManager.findFragmentById(R.id.container) as? SettingsHomeFragment)?.renderList()
            return
        }
        val tx = supportFragmentManager.beginTransaction().setReorderingAllowed(true)
        if (animate && !Motion.reduced(this)) {
            if (fromSwipe && swipeDir < 0) {
                tx.setCustomAnimations(R.anim.settings_in_left, R.anim.settings_out_right, R.anim.settings_in_left, R.anim.settings_out_right)
            } else {
                tx.setCustomAnimations(R.anim.settings_in_right, R.anim.settings_out_left, R.anim.settings_in_left, R.anim.settings_out_right)
            }
        }
        tx.replace(R.id.container, f)
        if (!fromSwipe && supportFragmentManager.backStackEntryCount == 0) tx.addToBackStack(key)
        tx.commit()
    }

    private fun createCategoryFragment(key: String, animate: Boolean, highlightKey: String?) =
        SettingsFragment().apply {
            arguments = bundleOf(
                PreferenceFragmentCompat.ARG_PREFERENCE_ROOT to key,
                SettingsFragment.ARG_ANIMATE to animate,
                SettingsFragment.ARG_HIGHLIGHT to highlightKey,
            )
        }

    private companion object {
        const val KEY_CATEGORY = "category"
    }
}

@Suppress("TooManyFunctions")
class SettingsFragment : PreferenceFragmentCompat() {

    companion object {
        const val ARG_ANIMATE = "animate"
        const val ARG_HIGHLIGHT = "highlight"
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (arguments?.getBoolean(ARG_ANIMATE) == true && savedInstanceState == null && !Motion.reduced(requireContext())) {
            listView.layoutAnimation = AnimationUtils.loadLayoutAnimation(requireContext(), R.anim.list_rise)
        }
        listView.overScrollMode = View.OVER_SCROLL_NEVER
        listView.isVerticalScrollBarEnabled = false
        listView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        val side = (8 * resources.displayMetrics.density).toInt()
        listView.setPadding(side, 0, side, 0)
        setDivider(null)
        setDividerHeight(0)
        arguments?.getString(ARG_HIGHLIGHT)?.let { key ->
            listView.post { scrollToPreference(key) }
        }
    }

    override fun onCreateAdapter(screen: androidx.preference.PreferenceScreen): androidx.recyclerview.widget.RecyclerView.Adapter<*> =
        object : androidx.preference.PreferenceGroupAdapter(screen) {
            override fun onBindViewHolder(holder: androidx.preference.PreferenceViewHolder, position: Int) {
                super.onBindViewHolder(holder, position)
                val row = holder.itemView
                if (getItem(position) is androidx.preference.PreferenceCategory) return
                val ctx = row.context
                val d = row.resources.displayMetrics.density
                val radius = 20f * d
                val first = position == 0 || getItem(position - 1) is androidx.preference.PreferenceCategory
                val last = position == itemCount - 1 || getItem(position + 1) is androidx.preference.PreferenceCategory
                val top = if (first) radius else 0f
                val bottom = if (last) radius else 0f
                val fill = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadii = floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom)
                    setColor(androidx.core.content.ContextCompat.getColor(ctx, R.color.glass_fill))
                }
                row.background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(com.google.android.material.color.MaterialColors.getColor(row, androidx.appcompat.R.attr.colorControlHighlight)),
                    fill, null,
                )
            }
        }

    private val login = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        refreshCookies()
    }

    private val pickTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri ?: return@registerForActivityResult
        val ctx = requireContext()
        runCatching {
            ctx.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }.onFailure { toast(str(R.string.settings_ne_udalos_poluchit_dostup)); return@registerForActivityResult }
        Prefs.treeUri.takeIf { it.isNotEmpty() && it != uri.toString() }?.let { old ->
            runCatching {
                ctx.contentResolver.releasePersistableUriPermission(
                    Uri.parse(old),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
        }
        Prefs.treeUri = uri.toString()
        AppLog.i("Settings", "Папка сохранения: ${Saver.treeLabel(ctx, uri.toString())}")
        refreshLocation()
    }

    private val pickCookies = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importCookies(uri)
    }

    private val exportSettingsDoc = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) performSettingsExport(uri)
    }

    private val importSettingsDoc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) performSettingsImportPreview(uri)
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.preferences, rootKey)
        bindDownloadPreferences()
        bindNetworkAndPermissions()
        bindAccountPreferences()
        bindEngineAndMaintenance()
        bindAboutPreferences()
        bindPhase6Preferences(
            exportSettings = { exportSettingsDoc.launch("grabbit-settings.json") },
            importSettings = { importSettingsDoc.launch(arrayOf("application/json", "*/*")) },
        )
        refreshAllDynamicSummaries()
    }

    private fun bindDownloadPreferences() {
        findPreference<Preference>("download_profiles")?.setOnPreferenceClickListener {
            if (!parentFragmentManager.isStateSaved && parentFragmentManager.findFragmentByTag("profiles_sheet") == null) {
                ProfilesSheet().apply { onProfileChanged = { refreshDownloadProfileSummary() } }
                    .show(parentFragmentManager, "profiles_sheet")
            }
            true
        }
        findPreference<MultiSelectListPreference>("sponsorblock_categories")?.setOnPreferenceChangeListener { _, newValue ->
            @Suppress("UNCHECKED_CAST")
            refreshSponsorBlockSummary((newValue as? Set<String>).orEmpty())
            true
        }
        findPreference<Preference>("theme")?.setOnPreferenceChangeListener { _, v ->
            App.applyTheme(v as String)
            true
        }
        findPreference<Preference>("save_location")?.setOnPreferenceClickListener {
            showSaveLocationDialog()
            true
        }
    }

    private fun bindNetworkAndPermissions() {
        findPreference<EditTextPreference>("proxy_url")?.apply {
            setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI }
            setOnPreferenceChangeListener { _, value -> validateProxy(value.toString().trim(), allowEmpty = !Prefs.proxyEnabled) }
        }
        findPreference<Preference>("proxy_enabled")?.setOnPreferenceChangeListener { _, value ->
            value == false || validateProxy(Prefs.proxyUrl, allowEmpty = false)
        }
        findPreference<Preference>("perm_notifications")?.setOnPreferenceClickListener {
            openNotificationSettings()
            true
        }
        findPreference<Preference>("background_help")?.setOnPreferenceClickListener {
            val i = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            val ok = runCatching { startActivity(i) }.isSuccess ||
                runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }.isSuccess
            if (ok) toast(str(R.string.settings_fon_toast))
            true
        }
        findPreference<Preference>("perm_exact_alarm")?.setOnPreferenceClickListener {
            if (Build.VERSION.SDK_INT >= 31) {
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${requireContext().packageName}")),
                    )
                }
            }
            true
        }
    }

    private fun bindAccountPreferences() {
        findPreference<Preference>("yt_login")?.setOnPreferenceClickListener {
            login.launch(Intent(requireContext(), LoginActivity::class.java))
            true
        }
        findPreference<Preference>("cookies_import")?.setOnPreferenceClickListener {
            pickCookies.launch(arrayOf("text/plain", "*/*"))
            true
        }
        findPreference<Preference>("cookies_sessions")?.setOnPreferenceClickListener {
            showSavedCookieSessionsDialog()
            true
        }
        findPreference<Preference>("cookies_clear")?.setOnPreferenceClickListener {
            Prefs.cookiesFile().delete()
            AppLog.i("Settings", "Файл cookies.txt удалён")
            toast(str(R.string.settings_cookies_udaleny))
            refreshCookies()
            true
        }
        findPreference<Preference>("browser_data_clear")?.setOnPreferenceClickListener {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            AppLog.i("Settings", "Cookies встроенного браузера очищены")
            toast(str(R.string.pref_browser_data_cleared))
            true
        }
    }

    private fun bindEngineAndMaintenance() {
        listOf("fragments", "retries").forEach { key ->
            findPreference<EditTextPreference>(key)?.setOnBindEditTextListener {
                it.inputType = InputType.TYPE_CLASS_NUMBER
            }
        }
        findPreference<Preference>("update_now")?.setOnPreferenceClickListener { p ->
            val app = context?.applicationContext ?: return@setOnPreferenceClickListener true
            p.isEnabled = false
            p.summary = str(R.string.settings_obnovlyayu)
            lifecycleScope.launch {
                val r = withContext(Dispatchers.IO) {
                    runCatching { Engine.awaitReady(); Engine.update(app) }
                }
                if (!isAdded || context == null) return@launch
                p.isEnabled = true
                p.summary = r.getOrElse { str(R.string.settings_oshibka, it.message?.take(120)) }
            }
            true
        }
        findPreference<Preference>("check_youtube")?.setOnPreferenceClickListener { p ->
            runYoutubeCheck(p)
            true
        }
        findPreference<Preference>("clear_cache")?.setOnPreferenceClickListener { p ->
            val app = context?.applicationContext ?: return@setOnPreferenceClickListener true
            p.isEnabled = false
            p.summary = str(R.string.settings_ochischayu)
            lifecycleScope.launch {
                val freed = withContext(Dispatchers.IO) { runCatching { CacheCleaner.clear(app) }.getOrDefault(0L) }
                if (!isAdded || context == null) return@launch
                p.isEnabled = true
                toast(if (freed > 0) str(R.string.settings_osvobozhdeno, Formats.bytes(freed)) else str(R.string.settings_kesh_uzhe_pust))
                refreshCacheSize()
            }
            true
        }
        findPreference<Preference>("open_logs")?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), LogsActivity::class.java))
            true
        }
    }

    private fun bindAboutPreferences() {
        findPreference<Preference>("send_report")?.apply {
            val n = CrashReport.count()
            if (n > 0) summary = str(R.string.report_opisanie_n, n)
            setOnPreferenceClickListener { (activity as? AppCompatActivity)?.let { ReportShare.share(it) }; true }
        }
        findPreference<Preference>("about")?.summary =
            str(R.string.settings_versiya_ndvizhok_yt_dlp, BuildConfig.VERSION_NAME)
        findPreference<Preference>("check_app_now")?.apply {
            AppUpdater.availableRelease.value?.let { summary = str(R.string.settings_dostupna_versiya, it.version) }
            setOnPreferenceClickListener { p ->
                p.summary = str(R.string.settings_proveryayu)
                lifecycleScope.launch {
                    val r = withContext(Dispatchers.IO) { runCatching { AppUpdater.check() } }
                    if (!isAdded || context == null) return@launch
                    r.onSuccess { rel ->
                        if (rel == null) p.summary = str(R.string.settings_u_vas_poslednyaya_versiya, BuildConfig.VERSION_NAME)
                        else {
                            AppUpdater.revealRelease(rel)
                            p.summary = str(R.string.settings_dostupna_versiya, rel.version)
                            (activity as? AppCompatActivity)?.let { UpdateDialog.show(it, rel) }
                        }
                    }.onFailure { p.summary = str(R.string.settings_ne_udalos_proverit, it.message?.take(80)) }
                }
                true
            }
        }
        findPreference<Preference>("github_token")?.setOnPreferenceClickListener { showGithubTokenDialog(); true }
        findPreference<Preference>("open_github")?.setOnPreferenceClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/${AppUpdater.REPO}/releases")))
            true
        }
    }

    private fun showSaveLocationDialog() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(str(R.string.settings_kuda_sohranyat))
            .setItems(arrayOf(str(R.string.settings_zagruzki_po_umolchaniyu), str(R.string.settings_vybrat_papku_v_t))) { _, which ->
                if (which == 0) {
                    Prefs.treeUri.takeIf { it.isNotEmpty() }?.let { old ->
                        runCatching {
                            requireContext().contentResolver.releasePersistableUriPermission(
                                Uri.parse(old),
                                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                            )
                        }
                    }
                    Prefs.treeUri = ""
                    refreshLocation()
                } else {
                    runCatching { pickTree.launch(null) }.onFailure { toast(str(R.string.settings_vybor_papki_nedostupen_na)) }
                }
            }
            .show()
    }

    private fun showSavedCookieSessionsDialog() {
        val file = Prefs.cookiesFile()
        val text = if (file.exists()) runCatching { file.readText() }.getOrDefault("") else ""
        val domains = CookiesExport.domains(text)
        if (domains.isEmpty()) {
            toast(str(R.string.pref_cookies_sessions_none))
            return
        }
        val labels = domains.map { (dom, count) -> str(R.string.pref_cookies_domain_row, dom, count) }.toTypedArray()
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(str(R.string.pref_cookies_sessions))
            .setItems(labels) { _, which ->
                val targetDomain = domains[which].first
                val updated = CookiesExport.removeDomain(text, targetDomain)
                if (updated.isBlank()) file.delete() else file.writeText(updated)
                toast(str(R.string.pref_cookies_domain_removed, targetDomain))
                refreshCookies()
            }
            .setNegativeButton(str(R.string.dl_otmena), null)
            .show()
    }

    private fun runYoutubeCheck(p: Preference) {
        p.isEnabled = false
        val old = p.summary
        p.summary = str(R.string.settings_check_yt_running)
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching { Engine.awaitReady(); Engine.checkYoutube() }
            }
            p.isEnabled = true
            p.summary = old
            if (!isAdded) return@launch
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(str(R.string.settings_check_yt_title))
                .setMessage(r.getOrElse { str(R.string.settings_oshibka, it.message?.take(200)) })
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun showGithubTokenDialog() {
        val input = TextInputEditText(requireContext()).apply {
            hint = "github_pat_…"
            setText(AppUpdater.token)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = FrameLayout(requireContext()).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(str(R.string.settings_token_github))
            .setMessage(str(R.string.settings_dlya_zakrytogo_repozitoriya_github))
            .setView(box)
            .setPositiveButton(str(R.string.settings_sohranit)) { _, _ ->
                AppUpdater.token = input.text?.toString().orEmpty()
                refreshToken()
                toast(if (AppUpdater.token.isEmpty()) str(R.string.settings_token_udalen) else str(R.string.settings_token_sohranen))
            }
            .setNeutralButton(str(R.string.dl_udalit)) { _, _ ->
                AppUpdater.token = ""
                refreshToken()
            }
            .setNegativeButton(str(R.string.dl_otmena), null)
            .show()
    }

    private fun openNotificationSettings() {
        val ctx = requireContext()
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
        }
        runCatching { startActivity(intent) }
    }

    private fun refreshAllDynamicSummaries() {
        refreshSponsorBlockSummary(Prefs.sponsorBlockCategories)
        refreshDownloadProfileSummary()
        refreshPhase6Summaries()
        refreshVersion()
        refreshCookies()
        refreshCacheSize()
        refreshToken()
        refreshLocation()
    }

    private fun refreshDownloadProfileSummary() {
        findPreference<Preference>("download_profiles")?.summary =
            com.ytloader.app.DownloadProfiles.active()?.name ?: str(R.string.profiles_summary_none)
    }

    private fun refreshSponsorBlockSummary(selected: Set<String>) {
        val pref = findPreference<MultiSelectListPreference>("sponsorblock_categories") ?: return
        val values = resources.getStringArray(R.array.sponsorblock_cat_values)
        val names = resources.getStringArray(R.array.sponsorblock_cat_names)
        val labels = values.indices.filter { values[it] in selected }.map { names[it] }
        pref.summary = labels.joinToString(", ").ifEmpty { names.take(2).joinToString(", ") }
    }

    private fun refreshLocation() {
        val tree = Prefs.treeUri
        val label = tree.takeIf { it.isNotEmpty() }?.let { Saver.treeLabel(requireContext(), it) }
        findPreference<Preference>("save_location")?.summary = label ?: str(R.string.settings_zagruzki, Prefs.folder)
        findPreference<Preference>("folder")?.isVisible = label == null
    }

    private fun refreshToken() {
        findPreference<Preference>("github_token")?.summary =
            if (AppUpdater.token.isEmpty()) str(R.string.settings_ne_zadan_nuzhen_chtoby)
            else str(R.string.settings_zadan) + AppUpdater.token.takeLast(4)
    }

    private fun refreshCacheSize() {
        val ctx = context?.applicationContext ?: return
        lifecycleScope.launch {
            val size = withContext(Dispatchers.IO) { runCatching { CacheCleaner.size(ctx) }.getOrDefault(0L) }
            if (!isAdded || context == null) return@launch
            findPreference<Preference>("clear_cache")?.summary =
                if (size > 0) str(R.string.settings_zanyato_prevyu_kartinki_dannye, Formats.bytes(size))
                else str(R.string.settings_kesh_pust)
        }
    }

    private fun refreshVersion() {
        val v = Prefs.ytdlpVersion
        findPreference<Preference>("update_now")?.summary =
            if (v.isNotEmpty()) str(R.string.settings_tekuschaya_versiya_yt_dlp, v) + (if (Engine.isOutdated()) str(R.string.settings_ustarela_obnovite) else "")
            else str(R.string.settings_versiya_esche_ne_opredelena)
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionsStatus()
        refreshCookies()
    }

    private fun refreshPermissionsStatus() {
        val ctx = context ?: return
        val notifOk = NotificationManagerCompat.from(ctx).areNotificationsEnabled()
        findPreference<Preference>("perm_notifications")?.summary =
            str(if (notifOk) R.string.pref_perm_granted else R.string.pref_perm_denied)

        val pm = ctx.getSystemService(PowerManager::class.java)
        val batteryFree = pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true
        findPreference<Preference>("background_help")?.summary =
            str(if (batteryFree) R.string.settings_fon_ok else R.string.settings_fon_limited)

        val exactPref = findPreference<Preference>("perm_exact_alarm")
        if (exactPref != null) {
            exactPref.isVisible = Build.VERSION.SDK_INT >= 31
            exactPref.summary = str(if (Scheduler.canExact(ctx)) R.string.pref_perm_exact_ok else R.string.pref_perm_exact_denied)
        }
    }

    private fun refreshCookies() {
        val f = Prefs.cookiesFile()
        val has = f.exists() && f.length() > 0
        val text = if (has) runCatching { f.readText() }.getOrDefault("") else ""
        val domains = if (has) CookiesExport.domains(text) else emptyList()
        val totalEntries = domains.sumOf { it.second }
        findPreference<Preference>("cookies_sessions")?.apply {
            isEnabled = domains.isNotEmpty()
            summary = if (domains.isNotEmpty()) {
                val domainsText = resources.getQuantityString(R.plurals.pref_cookies_domains_count, domains.size, domains.size)
                val entriesText = resources.getQuantityString(R.plurals.pref_cookies_entries_count, totalEntries, totalEntries)
                str(R.string.pref_cookies_sessions_sum, domainsText, entriesText)
            } else {
                str(R.string.pref_cookies_sessions_none)
            }
        }
        findPreference<Preference>("cookies_clear")?.apply {
            isEnabled = has
            summary = if (has) {
                str(
                    R.string.settings_cookies_since,
                    DateUtils.getRelativeTimeSpanString(f.lastModified(), System.currentTimeMillis(), DateUtils.DAY_IN_MILLIS),
                    f.length() / 1024,
                )
            } else {
                str(R.string.settings_ne_zagruzheny)
            }
        }
    }

    private fun importCookies(uri: Uri) {
        val app = context?.applicationContext ?: return
        lifecycleScope.launch {
            val normalized = withContext(Dispatchers.IO) {
                runCatching {
                    val text = app.contentResolver.openInputStream(uri)?.use { CookiesExport.readLimited(it) }
                        ?: error("no stream")
                    CookiesExport.sanitizeNetscape(text)
                }.getOrNull()
            }
            if (!isAdded || context == null) return@launch
            if (normalized == null) {
                toast(str(R.string.settings_eto_ne_pohozhe_na))
                return@launch
            }
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val file = Prefs.cookiesFile()
                    val tmp = File(file.parentFile, file.name + ".tmp")
                    tmp.writeText(normalized)
                    if (!tmp.renameTo(file)) { file.delete(); check(tmp.renameTo(file)) }
                    true
                }.getOrDefault(false)
            }
            if (!isAdded || context == null) return@launch
            if (!ok) {
                AppLog.e("Settings", "Ошибка импорта cookies")
                toast(str(R.string.settings_ne_udalos_prochitat_fayl))
            } else {
                AppLog.i("Settings", "Cookies загружены: ${normalized.lines().count { it.isNotBlank() && !it.startsWith("#") }} записей")
                toast(str(R.string.settings_cookies_zagruzheny))
            }
            refreshCookies()
        }
    }

    private fun validateProxy(address: String, allowEmpty: Boolean): Boolean {
        if ((allowEmpty && address.isEmpty()) || NetProxy.parse(address) != null) return true
        toast(str(R.string.pref_proxy_invalid))
        return false
    }

    private fun toast(s: String) = Toast.makeText(requireContext(), s, Toast.LENGTH_SHORT).show()
}

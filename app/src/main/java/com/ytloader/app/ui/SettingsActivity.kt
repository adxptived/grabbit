package com.ytloader.app.ui

import com.ytloader.app.str

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.ytloader.app.App
import com.ytloader.app.AppLog
import com.ytloader.app.BuildConfig
import com.ytloader.app.Engine
import com.ytloader.app.Prefs
import com.ytloader.app.R
import com.ytloader.app.databinding.ActivitySettingsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(R.anim.hold, R.anim.slide_out_right)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.toolbar.setNavigationOnClickListener { finish() }

        // вкладки = разделы настроек (PreferenceScreen в preferences.xml)
        TABS.forEachIndexed { i, (_, title) ->
            val tab = android.widget.TextView(this).apply {
                text = title
                gravity = android.view.Gravity.CENTER
                textSize = 14f
                maxLines = 1
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(androidx.core.content.ContextCompat.getColorStateList(this@SettingsActivity, R.color.seg_fg))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    it.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                    selectTab(i, true)
                }
            }
            b.tabRow.addView(tab, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        val start = (savedInstanceState?.getInt("tab") ?: 0).coerceIn(0, TABS.lastIndex)
        // подсветка встаёт под выбранную вкладку, как только известна ширина панели
        b.tabRow.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or_, _ ->
            if (r - l != or_ - ol) placeIndicator(current, animate = false)
        }
        selectTab(start, animate = false, replace = savedInstanceState == null)
    }

    private var current = 0

    private fun placeIndicator(pos: Int, animate: Boolean) {
        val w = b.tabRow.width / TABS.size
        if (w <= 0) return
        val ind = b.tabIndicator
        if (ind.layoutParams.width != w) ind.layoutParams = ind.layoutParams.apply { width = w }
        val x = (w * pos).toFloat()
        ind.animate().cancel()
        if (animate) ind.animate().translationX(x).setDuration(320).setInterpolator(EASE).start()
        else ind.translationX = x
    }

    private fun selectTab(pos: Int, animate: Boolean, replace: Boolean = true) {
        if (animate && pos == current) return
        val forward = pos > current
        current = pos
        for (i in 0 until b.tabRow.childCount) b.tabRow.getChildAt(i).isSelected = i == pos
        placeIndicator(pos, animate)
        if (replace) show(pos, animate, forward)
    }

    private lateinit var b: ActivitySettingsBinding

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("tab", current)
    }

    private fun show(pos: Int, animate: Boolean, forward: Boolean) {
        val f = SettingsFragment().apply {
            arguments = androidx.core.os.bundleOf(
                PreferenceFragmentCompat.ARG_PREFERENCE_ROOT to TABS[pos].first,
                SettingsFragment.ARG_ANIMATE to animate,
            )
        }
        supportFragmentManager.beginTransaction().apply {
            // содержимое въезжает с той стороны, куда переключили
            if (animate) setCustomAnimations(
                if (forward) R.anim.settings_in_right else R.anim.settings_in_left,
                if (forward) R.anim.settings_out_left else R.anim.settings_out_right,
            )
            setReorderingAllowed(true)
            replace(R.id.container, f)
        }.commit()
    }

    // свайп влево/вправо по настройкам — соседняя вкладка
    private val swipe by lazy {
        android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: android.view.MotionEvent?, e2: android.view.MotionEvent, vx: Float, vy: Float): Boolean {
                val s = e1 ?: return false
                val dx = e2.x - s.x
                val dy = e2.y - s.y
                val d = resources.displayMetrics.density
                if (kotlin.math.abs(dx) < 80 * d || kotlin.math.abs(dx) < kotlin.math.abs(dy) * 1.8f || kotlin.math.abs(vx) < 500) return false
                val next = (current + if (dx < 0) 1 else -1).coerceIn(0, TABS.lastIndex)
                if (next == current) return false
                selectTab(next, true)
                return true
            }
        })
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        swipe.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    companion object {
        private val EASE = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
        val TABS = listOf(
            "tab_main" to str(R.string.settings_zagruzka),
            "tab_app" to str(R.string.settings_tab_app),
            "tab_pro" to str(R.string.settings_tab_pro),
        )
    }
}

class SettingsFragment : PreferenceFragmentCompat() {

    companion object {
        const val ARG_ANIMATE = "animate"
    }

    override fun onViewCreated(view: android.view.View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // при переключении вкладки пункты появляются друг за другом
        if (arguments?.getBoolean(ARG_ANIMATE) == true && savedInstanceState == null) {
            listView.layoutAnimation = android.view.animation.AnimationUtils.loadLayoutAnimation(requireContext(), R.anim.list_rise)
        }
        listView.overScrollMode = android.view.View.OVER_SCROLL_NEVER
        // без полоски прокрутки справа в карточке настроек
        listView.isVerticalScrollBarEnabled = false
    }

    private val login = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        refreshCookies()
    }

    private val pickTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        val ctx = requireContext()
        runCatching {
            ctx.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }.onFailure { toast(str(R.string.settings_ne_udalos_poluchit_dostup)); return@registerForActivityResult }
        // доступ к прежней папке больше не нужен
        Prefs.treeUri.takeIf { it.isNotEmpty() && it != uri.toString() }?.let { old ->
            runCatching { ctx.contentResolver.releasePersistableUriPermission(Uri.parse(old), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        }
        Prefs.treeUri = uri.toString()
        AppLog.i("Settings", "Папка сохранения: ${com.ytloader.app.Saver.treeLabel(ctx, uri.toString())}")
        refreshLocation()
    }

    private val pickCookies = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importCookies(uri)
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.preferences, rootKey)

        listOf("fragments", "retries").forEach { key ->
            findPreference<EditTextPreference>(key)?.setOnBindEditTextListener {
                it.inputType = InputType.TYPE_CLASS_NUMBER
            }
        }

        findPreference<Preference>("theme")?.setOnPreferenceChangeListener { _, v ->
            App.applyTheme(v as String); true
        }

        findPreference<Preference>("cookies_import")?.setOnPreferenceClickListener {
            pickCookies.launch(arrayOf("text/plain", "*/*")); true
        }
        findPreference<Preference>("save_location")?.setOnPreferenceClickListener {
            com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
                .setTitle(str(R.string.settings_kuda_sohranyat))
                .setItems(arrayOf(str(R.string.settings_zagruzki_po_umolchaniyu), str(R.string.settings_vybrat_papku_v_t))) { _, which ->
                    if (which == 0) {
                        Prefs.treeUri.takeIf { it.isNotEmpty() }?.let { old ->
                            runCatching { requireContext().contentResolver.releasePersistableUriPermission(Uri.parse(old), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
                        }
                        Prefs.treeUri = ""
                        refreshLocation()
                    } else runCatching { pickTree.launch(null) }.onFailure { toast(str(R.string.settings_vybor_papki_nedostupen_na)) }
                }
                .show()
            true
        }

        findPreference<Preference>("yt_login")?.setOnPreferenceClickListener {
            login.launch(Intent(requireContext(), LoginActivity::class.java)); true
        }
        findPreference<Preference>("cookies_clear")?.setOnPreferenceClickListener {
            Prefs.cookiesFile().delete()
            // и выход из аккаунта во встроенном браузере
            android.webkit.CookieManager.getInstance().removeAllCookies(null)
            AppLog.i("Settings", "Cookies удалены")
            toast(str(R.string.settings_cookies_udaleny))
            refreshCookies(); true
        }

        findPreference<Preference>("update_now")?.setOnPreferenceClickListener { p ->
            p.isEnabled = false
            p.summary = str(R.string.settings_obnovlyayu)
            lifecycleScope.launch {
                val r = withContext(Dispatchers.IO) {
                    runCatching { Engine.awaitReady(); Engine.update(requireContext().applicationContext) }
                }
                p.isEnabled = true
                p.summary = r.getOrElse { str(R.string.settings_oshibka, it.message?.take(120)) }
            }
            true
        }

        // «Проверить YouTube»: один пробный запрос и понятный итог вместо гадания по логам
        findPreference<Preference>("check_youtube")?.setOnPreferenceClickListener { p ->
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
                com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
                    .setTitle(str(R.string.settings_check_yt_title))
                    .setMessage(r.getOrElse { str(R.string.settings_oshibka, it.message?.take(200)) })
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
            true
        }

        findPreference<Preference>("clear_cache")?.setOnPreferenceClickListener { p ->
            p.isEnabled = false
            p.summary = str(R.string.settings_ochischayu)
            lifecycleScope.launch {
                val ctx = requireContext().applicationContext
                val freed = withContext(Dispatchers.IO) { runCatching { com.ytloader.app.CacheCleaner.clear(ctx) }.getOrDefault(0L) }
                p.isEnabled = true
                toast(if (freed > 0) str(R.string.settings_osvobozhdeno, com.ytloader.app.Formats.bytes(freed)) else str(R.string.settings_kesh_uzhe_pust))
                refreshCacheSize()
            }
            true
        }

        findPreference<Preference>("open_logs")?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), LogsActivity::class.java)); true
        }

        findPreference<Preference>("send_report")?.apply {
            val n = com.ytloader.app.CrashReport.count()
            if (n > 0) summary = str(R.string.report_opisanie_n, n)
            setOnPreferenceClickListener { (activity as? AppCompatActivity)?.let { ReportShare.share(it) }; true }
        }

        findPreference<Preference>("about")?.summary =
            str(R.string.settings_versiya_ndvizhok_yt_dlp, BuildConfig.VERSION_NAME)

        findPreference<Preference>("check_app_now")?.setOnPreferenceClickListener { p ->
            p.summary = str(R.string.settings_proveryayu)
            lifecycleScope.launch {
                val r = withContext(Dispatchers.IO) { runCatching { com.ytloader.app.AppUpdater.check() } }
                r.onSuccess { rel ->
                    if (rel == null) p.summary = str(R.string.settings_u_vas_poslednyaya_versiya, BuildConfig.VERSION_NAME)
                    else {
                        p.summary = str(R.string.settings_dostupna_versiya, rel.version)
                        (activity as? AppCompatActivity)?.let { UpdateDialog.show(it, rel) }
                    }
                }.onFailure { p.summary = str(R.string.settings_ne_udalos_proverit, it.message?.take(80)) }
            }
            true
        }
        findPreference<Preference>("github_token")?.setOnPreferenceClickListener { p ->
            val input = com.google.android.material.textfield.TextInputEditText(requireContext()).apply {
                hint = "github_pat_…"
                setText(com.ytloader.app.AppUpdater.token)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            val box = android.widget.FrameLayout(requireContext()).apply {
                val pad = (20 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad / 2, pad, 0)
                addView(input)
            }
            com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
                .setTitle(str(R.string.settings_token_github))
                .setMessage(str(R.string.settings_dlya_zakrytogo_repozitoriya_github))
                .setView(box)
                .setPositiveButton(str(R.string.settings_sohranit)) { _, _ ->
                    com.ytloader.app.AppUpdater.token = input.text?.toString().orEmpty()
                    refreshToken()
                    toast(if (com.ytloader.app.AppUpdater.token.isEmpty()) str(R.string.settings_token_udalen) else str(R.string.settings_token_sohranen))
                }
                .setNeutralButton(str(R.string.dl_udalit)) { _, _ ->
                    com.ytloader.app.AppUpdater.token = ""
                    refreshToken()
                }
                .setNegativeButton(str(R.string.dl_otmena), null)
                .show()
            true
        }

        findPreference<Preference>("open_github")?.setOnPreferenceClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/${com.ytloader.app.AppUpdater.REPO}/releases")))
            true
        }
        // «Работа в фоне»: экономия батареи у части производителей останавливает загрузки с выключенным экраном
        findPreference<Preference>("background_help")?.setOnPreferenceClickListener {
            val i = Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            val ok = runCatching { startActivity(i) }.isSuccess ||
                runCatching { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) }.isSuccess
            if (ok) toast(str(R.string.settings_fon_toast))
            true
        }
        refreshVersion()
        refreshCookies()
        refreshCacheSize()
        refreshToken()
        refreshLocation()
    }

    private fun refreshLocation() {
        val tree = Prefs.treeUri
        val label = tree.takeIf { it.isNotEmpty() }?.let { com.ytloader.app.Saver.treeLabel(requireContext(), it) }
        findPreference<Preference>("save_location")?.summary = label ?: str(R.string.settings_zagruzki, Prefs.folder)
        // своя папка выбрана — подпапка в «Загрузках» не используется
        findPreference<Preference>("folder")?.isVisible = label == null
    }

    private fun refreshToken() {
        findPreference<Preference>("github_token")?.summary =
            if (com.ytloader.app.AppUpdater.token.isEmpty()) str(R.string.settings_ne_zadan_nuzhen_chtoby)
            else str(R.string.settings_zadan) + com.ytloader.app.AppUpdater.token.takeLast(4)
    }

    private fun refreshCacheSize() {
        val ctx = context?.applicationContext ?: return
        lifecycleScope.launch {
            val size = withContext(Dispatchers.IO) { runCatching { com.ytloader.app.CacheCleaner.size(ctx) }.getOrDefault(0L) }
            findPreference<Preference>("clear_cache")?.summary =
                if (size > 0) str(R.string.settings_zanyato_prevyu_kartinki_dannye, com.ytloader.app.Formats.bytes(size))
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
        refreshBackground()
    }

    private fun refreshBackground() {
        val ctx = context ?: return
        val pm = ctx.getSystemService(android.os.PowerManager::class.java)
        val free = pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true
        findPreference<Preference>("background_help")?.summary =
            if (free) str(R.string.settings_fon_ok) else str(R.string.settings_fon_limited)
    }

    private fun refreshCookies() {
        val f = Prefs.cookiesFile()
        val has = f.exists() && f.length() > 0
        findPreference<Preference>("cookies_clear")?.apply {
            isEnabled = has
            // когда выполнен вход — чтобы было видно, не устарели ли cookies (проверка — «Проверить YouTube»)
            summary = if (has) str(R.string.settings_cookies_since,
                android.text.format.DateUtils.getRelativeTimeSpanString(f.lastModified(), System.currentTimeMillis(),
                    android.text.format.DateUtils.DAY_IN_MILLIS), f.length() / 1024)
            else str(R.string.settings_ne_zagruzheny)
        }
    }

    private fun importCookies(uri: Uri) {
        try {
            val text = requireContext().contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }
            if (!text.contains("\t") || text.length < 20) {
                toast(str(R.string.settings_eto_ne_pohozhe_na))
                return
            }
            Prefs.cookiesFile().writeText(text)
            AppLog.i("Settings", "Cookies загружены: ${text.lines().count { it.isNotBlank() && !it.startsWith("#") }} записей")
            toast(str(R.string.settings_cookies_zagruzheny))
        } catch (e: Exception) {
            AppLog.e("Settings", "Ошибка импорта cookies", e)
            toast(str(R.string.settings_ne_udalos_prochitat_fayl))
        }
        refreshCookies()
    }

    private fun toast(s: String) = Toast.makeText(requireContext(), s, Toast.LENGTH_SHORT).show()
}

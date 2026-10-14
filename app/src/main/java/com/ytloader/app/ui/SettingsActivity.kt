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
        val d = resources.displayMetrics.density
        TABS.forEachIndexed { i, (_, title) ->
            val tab = android.widget.TextView(this).apply {
                text = title
                gravity = android.view.Gravity.CENTER
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(androidx.core.content.ContextCompat.getColorStateList(this@SettingsActivity, R.color.seg_fg))
                setBackgroundResource(R.drawable.bg_tab_pill)
                setPadding((18 * d).toInt(), 0, (18 * d).toInt(), 0)
                isClickable = true
                isFocusable = true
                setOnClickListener { selectTab(i, true) }
            }
            b.tabRow.addView(tab, android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, (40 * d).toInt()
            ).apply { if (i > 0) marginStart = (8 * d).toInt() })
        }
        val start = savedInstanceState?.getInt("tab") ?: 0
        selectTab(start, false, replace = savedInstanceState == null)
    }

    private var current = 0

    private fun selectTab(pos: Int, animate: Boolean, replace: Boolean = true) {
        current = pos
        for (i in 0 until b.tabRow.childCount) b.tabRow.getChildAt(i).isSelected = i == pos
        val v = b.tabRow.getChildAt(pos)
        v.post { b.tabScroll.smoothScrollTo((v.left - (b.tabScroll.width - v.width) / 2).coerceAtLeast(0), 0) }
        if (replace) show(pos, animate)
    }

    private lateinit var b: ActivitySettingsBinding

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("tab", current)
    }

    private fun show(pos: Int, animate: Boolean) {
        val f = SettingsFragment().apply {
            arguments = androidx.core.os.bundleOf(PreferenceFragmentCompat.ARG_PREFERENCE_ROOT to TABS[pos].first)
        }
        supportFragmentManager.beginTransaction().apply {
            if (animate) setCustomAnimations(R.anim.fade_in, R.anim.fade_out)
            replace(R.id.container, f)
        }.commit()
    }

    companion object {
        val TABS = listOf(
            "tab_download" to str(R.string.settings_zagruzka),
            "tab_speed" to str(R.string.settings_skorost),
            "tab_file" to str(R.string.settings_fayl),
            "tab_look" to str(R.string.settings_vid),
            "tab_account" to str(R.string.settings_akkaunt),
            "tab_engine" to str(R.string.settings_dvizhok),
            "tab_about" to str(R.string.settings_o_programme),
        )
    }
}

class SettingsFragment : PreferenceFragmentCompat() {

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

    private fun refreshCookies() {
        val f = Prefs.cookiesFile()
        val has = f.exists() && f.length() > 0
        findPreference<Preference>("cookies_clear")?.apply {
            isEnabled = has
            summary = if (has) str(R.string.settings_zagruzheny_kb, f.length() / 1024) else str(R.string.settings_ne_zagruzheny)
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

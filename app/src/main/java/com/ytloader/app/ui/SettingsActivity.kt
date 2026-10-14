package com.ytloader.app.ui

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
            "tab_download" to "Загрузка",
            "tab_speed" to "Скорость",
            "tab_file" to "Файл",
            "tab_look" to "Вид",
            "tab_account" to "Аккаунт",
            "tab_engine" to "Движок",
            "tab_about" to "О программе",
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
        }.onFailure { toast("Не удалось получить доступ к папке"); return@registerForActivityResult }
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
                .setTitle("Куда сохранять")
                .setItems(arrayOf("«Загрузки» (по умолчанию)", "Выбрать папку… (в т.ч. SD-карта)")) { _, which ->
                    if (which == 0) {
                        Prefs.treeUri.takeIf { it.isNotEmpty() }?.let { old ->
                            runCatching { requireContext().contentResolver.releasePersistableUriPermission(Uri.parse(old), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
                        }
                        Prefs.treeUri = ""
                        refreshLocation()
                    } else runCatching { pickTree.launch(null) }.onFailure { toast("Выбор папки недоступен на этом телефоне") }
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
            toast("Cookies удалены")
            refreshCookies(); true
        }

        findPreference<Preference>("update_now")?.setOnPreferenceClickListener { p ->
            p.isEnabled = false
            p.summary = "Обновляю…"
            lifecycleScope.launch {
                val r = withContext(Dispatchers.IO) {
                    runCatching { Engine.awaitReady(); Engine.update(requireContext().applicationContext) }
                }
                p.isEnabled = true
                p.summary = r.getOrElse { "Ошибка: ${it.message?.take(120)}" }
            }
            true
        }

        findPreference<Preference>("clear_cache")?.setOnPreferenceClickListener { p ->
            p.isEnabled = false
            p.summary = "Очищаю…"
            lifecycleScope.launch {
                val ctx = requireContext().applicationContext
                val freed = withContext(Dispatchers.IO) { runCatching { com.ytloader.app.CacheCleaner.clear(ctx) }.getOrDefault(0L) }
                p.isEnabled = true
                toast(if (freed > 0) "Освобождено ${com.ytloader.app.Formats.bytes(freed)}" else "Кэш уже пуст")
                refreshCacheSize()
            }
            true
        }

        findPreference<Preference>("open_logs")?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), LogsActivity::class.java)); true
        }

        findPreference<Preference>("about")?.summary =
            "Версия ${BuildConfig.VERSION_NAME}\nДвижок: yt-dlp + ffmpeg (youtubedl-android)"

        findPreference<Preference>("check_app_now")?.setOnPreferenceClickListener { p ->
            p.summary = "Проверяю…"
            lifecycleScope.launch {
                val r = withContext(Dispatchers.IO) { runCatching { com.ytloader.app.AppUpdater.check() } }
                r.onSuccess { rel ->
                    if (rel == null) p.summary = "У вас последняя версия (${BuildConfig.VERSION_NAME})"
                    else {
                        p.summary = "Доступна версия ${rel.version}"
                        (activity as? AppCompatActivity)?.let { UpdateDialog.show(it, rel) }
                    }
                }.onFailure { p.summary = "Не удалось проверить: ${it.message?.take(80)}" }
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
                .setTitle("Токен GitHub")
                .setMessage("Для закрытого репозитория: github.com → Settings → Developer settings → Fine-grained tokens, доступ «Contents: Read» к репозиторию с приложением. Токен хранится только на телефоне и не попадает в резервные копии.")
                .setView(box)
                .setPositiveButton("Сохранить") { _, _ ->
                    com.ytloader.app.AppUpdater.token = input.text?.toString().orEmpty()
                    refreshToken()
                    toast(if (com.ytloader.app.AppUpdater.token.isEmpty()) "Токен удалён" else "Токен сохранён")
                }
                .setNeutralButton("Удалить") { _, _ ->
                    com.ytloader.app.AppUpdater.token = ""
                    refreshToken()
                }
                .setNegativeButton("Отмена", null)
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
        findPreference<Preference>("save_location")?.summary = label ?: "«Загрузки» / ${Prefs.folder}"
        // своя папка выбрана — подпапка в «Загрузках» не используется
        findPreference<Preference>("folder")?.isVisible = label == null
    }

    private fun refreshToken() {
        findPreference<Preference>("github_token")?.summary =
            if (com.ytloader.app.AppUpdater.token.isEmpty()) "Не задан — нужен, чтобы обновляться из закрытого репозитория"
            else "Задан · ••••" + com.ytloader.app.AppUpdater.token.takeLast(4)
    }

    private fun refreshCacheSize() {
        val ctx = context?.applicationContext ?: return
        lifecycleScope.launch {
            val size = withContext(Dispatchers.IO) { runCatching { com.ytloader.app.CacheCleaner.size(ctx) }.getOrDefault(0L) }
            findPreference<Preference>("clear_cache")?.summary =
                if (size > 0) "Занято ${com.ytloader.app.Formats.bytes(size)}: превью, картинки, данные о видео, недокачанные части ошибок"
                else "Кэш пуст"
        }
    }

    private fun refreshVersion() {
        val v = Prefs.ytdlpVersion
        findPreference<Preference>("update_now")?.summary =
            if (v.isNotEmpty()) "Текущая версия yt-dlp: $v" + (if (Engine.isOutdated()) " — устарела, обновите!" else "")
            else "Версия ещё не определена"
    }

    private fun refreshCookies() {
        val f = Prefs.cookiesFile()
        val has = f.exists() && f.length() > 0
        findPreference<Preference>("cookies_clear")?.apply {
            isEnabled = has
            summary = if (has) "Загружены (${f.length() / 1024} КБ)" else "Не загружены"
        }
    }

    private fun importCookies(uri: Uri) {
        try {
            val text = requireContext().contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }
            if (!text.contains("\t") || text.length < 20) {
                toast("Это не похоже на cookies.txt (формат Netscape)")
                return
            }
            Prefs.cookiesFile().writeText(text)
            AppLog.i("Settings", "Cookies загружены: ${text.lines().count { it.isNotBlank() && !it.startsWith("#") }} записей")
            toast("Cookies загружены")
        } catch (e: Exception) {
            AppLog.e("Settings", "Ошибка импорта cookies", e)
            toast("Не удалось прочитать файл")
        }
        refreshCookies()
    }

    private fun toast(s: String) = Toast.makeText(requireContext(), s, Toast.LENGTH_SHORT).show()
}

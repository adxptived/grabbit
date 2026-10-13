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
        val b = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.toolbar.setNavigationOnClickListener { finish() }
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().replace(R.id.container, SettingsFragment()).commit()
        }
    }
}

class SettingsFragment : PreferenceFragmentCompat() {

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
        findPreference<Preference>("cookies_clear")?.setOnPreferenceClickListener {
            Prefs.cookiesFile().delete()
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
        findPreference<Preference>("open_github")?.setOnPreferenceClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/${com.ytloader.app.AppUpdater.REPO}/releases")))
            true
        }
        refreshVersion()
        refreshCookies()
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

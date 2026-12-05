package com.ytloader.app.ui

import android.content.Context
import android.content.res.XmlResourceParser
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.card.MaterialCardView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.ytloader.app.AppUpdater
import com.ytloader.app.BuildConfig
import com.ytloader.app.Prefs
import com.ytloader.app.R
import com.ytloader.app.Saver
import com.ytloader.app.databinding.FragmentSettingsHomeBinding
import com.ytloader.app.databinding.ItemSettingsCategoryBinding
import com.ytloader.app.str

/**
 * Главный экран настроек (X-11): живые значения на карточках категорий
 * и мгновенный поиск по всем пунктам.
 */
class SettingsHomeFragment : Fragment() {

    private var _b: FragmentSettingsHomeBinding? = null
    private val b get() = _b!!
    private val index by lazy { buildPreferenceIndex(requireContext()) }
    private var query = ""

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = FragmentSettingsHomeBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        b.settingsSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim().orEmpty()
                renderList()
            }
        })
        renderList()
    }

    override fun onResume() {
        super.onResume()
        if (_b != null) renderList()
    }

    internal fun renderList() {
        b.categoryList.removeAllViews()
        val host = activity as? SettingsActivity
        if (query.isEmpty()) {
            renderCategories(host)
        } else {
            renderSearchResults(host, query)
        }
    }

    private fun renderCategories(host: SettingsActivity?) {
        val selected = host?.currentCategoryKey
        fun section(title: Int, vararg keys: String) = addSection(title).also { rows ->
            keys.forEach { key -> addCategory(SettingsCategories.list.first { it.key == key }, host, selected, rows) }
        }
        val downloads = section(R.string.dl_zagruzki, "cat_download", "cat_storage", "cat_network")
        section(R.string.settings_group_behavior, "cat_appearance", "cat_behavior")
        section(R.string.settings_group_system, "cat_account", "cat_engine", "cat_maintenance")
        val about = addSection(R.string.settings_o_programme)
        if (host != null) {
            addShortcut(downloads, R.string.profiles_menu, R.string.settings_profiles_summary, R.drawable.ic_quality) {
                val fm = host.supportFragmentManager
                if (!fm.isStateSaved && fm.findFragmentByTag("profiles_sheet") == null) ProfilesSheet().show(fm, "profiles_sheet")
            }
            addShortcut(about, R.string.menu_welcome, R.string.settings_guide_summary, R.drawable.ic_view_list) {
                startActivity(android.content.Intent(host, MainActivity::class.java).putExtra(MainActivity.EXTRA_GUIDE, true))
            }
        }
        addCategory(SettingsCategories.list.first { it.key == "cat_about" }, host, selected, about)
    }

    private fun addSection(title: Int): LinearLayout {
        val heading = TextView(requireContext()).apply {
            text = getString(title)
            androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
            setTextColor(ContextCompat.getColor(context, R.color.c_on_surface_variant))
            textSize = 12f
            setPadding(dp(16), dp(16), dp(16), dp(6))
        }
        b.categoryList.addView(heading)
        val rows = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        val panel = MaterialCardView(requireContext()).apply {
            radius = dp(20).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(ContextCompat.getColor(context, R.color.glass_fill))
            strokeWidth = dp(1)
            strokeColor = ContextCompat.getColor(context, R.color.glass_stroke)
            addView(rows)
        }
        b.categoryList.addView(panel, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(8), 0, dp(8), 0) })
        return rows
    }

    private fun addCategory(c: SettingsCategories.Category, host: SettingsActivity?, selected: String?, parent: ViewGroup) {
        val item = ItemSettingsCategoryBinding.inflate(layoutInflater, parent, false)
        item.categoryIcon.setImageResource(c.iconRes)
        item.categoryTitle.setText(c.titleRes)
        item.categorySubtitle.text = liveSubtitle(requireContext(), c)
        if (host?.isTwoPane == true && c.key == selected) item.root.setBackgroundColor(ContextCompat.getColor(requireContext(), R.color.nav_pill))
        item.root.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); host?.showCategory(c.key) }
        parent.addView(item.root)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun addShortcut(parent: ViewGroup, title: Int, subtitle: Int, icon: Int, action: () -> Unit) {
        val item = ItemSettingsCategoryBinding.inflate(layoutInflater, parent, false)
        item.categoryIcon.setImageResource(icon)
        item.categoryTitle.setText(title)
        item.categorySubtitle.setText(subtitle)
        item.root.setOnClickListener { action() }
        parent.addView(item.root)
    }

    private fun renderSearchResults(host: SettingsActivity?, q: String) {
        val matches = index.filter { entry ->
            entry.title.contains(q, ignoreCase = true) ||
                entry.summary.contains(q, ignoreCase = true) ||
                entry.catTitle.contains(q, ignoreCase = true)
        }
        if (matches.isEmpty()) {
            val empty = TextView(requireContext()).apply {
                text = str(R.string.settings_search_no_results, q)
                setPadding(36, 48, 36, 48)
                setTextColor(ContextCompat.getColor(context, R.color.c_on_surface_variant))
            }
            b.categoryList.addView(empty)
            return
        }
        matches.forEach { entry ->
            val item = ItemSettingsCategoryBinding.inflate(layoutInflater, b.categoryList, false)
            item.categoryIcon.setImageResource(entry.catIconRes)
            item.categoryTitle.text = entry.title
            item.categorySubtitle.text = listOfNotNull(
                entry.catTitle,
                entry.summary.takeIf { it.isNotEmpty() },
            ).joinToString(" · ")
            item.root.setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                host?.showCategory(entry.catKey, highlightKey = entry.prefKey)
            }
            b.categoryList.addView(item.root)
        }
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

    private data class PrefSearchEntry(
        val catKey: String,
        val catTitle: String,
        val catIconRes: Int,
        val prefKey: String,
        val title: String,
        val summary: String,
    )

    private fun buildPreferenceIndex(ctx: Context): List<PrefSearchEntry> {
        val out = ArrayList<PrefSearchEntry>()
        val parser = ctx.resources.getXml(R.xml.preferences)
        val appNs = "http://schemas.android.com/apk/res-auto"
        var curCat: SettingsCategories.Category? = null
        var event = parser.eventType
        while (event != XmlResourceParser.END_DOCUMENT) {
            if (event == XmlResourceParser.START_TAG) {
                val tag = parser.name
                val key = readXmlAttr(ctx, parser, appNs, "key")
                val title = readXmlAttr(ctx, parser, appNs, "title")
                val summary = readXmlAttr(ctx, parser, appNs, "summary")
                val isLeaf = tag != "PreferenceCategory" && tag != "PreferenceScreen"
                val hasTitle = key.isNotEmpty() && title.isNotEmpty()
                if (tag == "PreferenceScreen" && parser.depth == 2 && key.isNotEmpty()) {
                    curCat = SettingsCategories.list.firstOrNull { it.key == key }
                } else if (curCat != null && isLeaf && hasTitle) {
                    out += PrefSearchEntry(
                        catKey = curCat.key,
                        catTitle = ctx.getString(curCat.titleRes),
                        catIconRes = curCat.iconRes,
                        prefKey = key,
                        title = title,
                        summary = summary,
                    )
                }
            }
            event = parser.next()
        }
        return out
    }

    private fun readXmlAttr(ctx: Context, parser: XmlResourceParser, ns: String, name: String): String {
        val resId = parser.getAttributeResourceValue(ns, name, 0)
        return if (resId != 0) runCatching { ctx.getString(resId) }.getOrDefault("")
        else parser.getAttributeValue(ns, name).orEmpty()
    }

    private fun liveSubtitle(ctx: Context, c: SettingsCategories.Category): String = when (c.key) {
        "cat_download" -> downloadSubtitle()
        "cat_storage" -> Prefs.treeUri.takeIf { it.isNotEmpty() }?.let { Saver.treeLabel(ctx, it) }
            ?: str(R.string.settings_zagruzki, Prefs.folder)
        "cat_appearance" -> appearanceSubtitle()
        "cat_behavior" -> str(c.subtitleRes)
        "cat_network" -> networkSubtitle()
        "cat_account" -> accountSubtitle()
        "cat_engine" -> listOfNotNull(
            Prefs.ytdlpVersionOrEmpty().ifEmpty { null },
            Prefs.speedProfile.replaceFirstChar { it.uppercase() },
        ).joinToString(" · ")
        "cat_about" -> AppUpdater.availableRelease.value?.let { str(R.string.settings_update_badge, it.version) }
            ?: "v${BuildConfig.VERSION_NAME}"
        else -> str(c.subtitleRes)
    }

    private fun downloadSubtitle() = listOf(
        if (Prefs.defaultQuality == "audio") str(R.string.ui_main_tolko_zvuk) else "${Prefs.defaultQuality}p",
        Prefs.container.uppercase(),
        Prefs.audioFormat.uppercase(),
    ).joinToString(" · ")

    private fun appearanceSubtitle() = when (Prefs.theme) {
        "dark" -> str(R.string.settings_cat_theme_dark)
        "light" -> str(R.string.settings_cat_theme_light)
        else -> str(R.string.settings_cat_theme_system)
    }

    private fun networkSubtitle() = buildString {
        append("${Prefs.parallel}x")
        if (Prefs.wifiOnly) append(" · Wi-Fi")
        if (Prefs.proxyEnabled) append(" · Proxy")
    }

    private fun accountSubtitle(): String {
        val file = Prefs.cookiesFile()
        val hasText = file.exists() && file.length() > 0
        val sites = if (hasText) CookiesExport.domains(runCatching { file.readText() }.getOrDefault("")).size else 0
        return if (sites > 0) {
            requireContext().resources.getQuantityString(R.plurals.settings_cat_cookies_on, sites, sites)
        } else {
            str(R.string.settings_cat_cookies_off)
        }
    }
}

object SettingsCategories {
    data class Category(
        val key: String,
        val titleRes: Int,
        val subtitleRes: Int,
        val iconRes: Int,
    )

    val list = listOf(
        Category("cat_download", R.string.settings_zagruzka, R.string.pref_kachestvo_i_format, R.drawable.ic_download),
        Category("cat_storage", R.string.adapter_sohranenie, R.string.settings_kuda_sohranyat, R.drawable.ic_folder),
        Category("cat_appearance", R.string.pref_oformlenie, R.string.pref_tema, R.drawable.ic_palette),
        Category("cat_behavior", R.string.pref_cat_behavior, R.string.pref_behavior_sub, R.drawable.ic_notify),
        Category("cat_network", R.string.pref_ochered_i_set, R.string.pref_odnovremennyh_zagruzok, R.drawable.ic_network),
        Category("cat_account", R.string.settings_akkaunt, R.string.fix_login, R.drawable.ic_lock),
        Category("cat_engine", R.string.pref_dvizhok_yt_dlp, R.string.settings_skorost, R.drawable.ic_settings),
        Category("cat_maintenance", R.string.pref_obsluzhivanie, R.string.fix_clear_cache, R.drawable.ic_cache),
        Category("cat_about", R.string.settings_o_programme, R.string.pref_proverit_obnovleniya_prilozheniya, R.drawable.ic_info),
    )

    fun titleOf(key: String): Int = list.firstOrNull { it.key == key }?.titleRes ?: R.string.ui_main_nastroyki
}

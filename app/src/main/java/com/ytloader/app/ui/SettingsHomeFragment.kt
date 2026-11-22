package com.ytloader.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.ytloader.app.R
import com.ytloader.app.databinding.FragmentSettingsHomeBinding
import com.ytloader.app.databinding.ItemSettingsCategoryBinding

/** Главный экран настроек: категории-карточки, каждая открывает свой раздел. */
class SettingsHomeFragment : Fragment() {

    private var _b: FragmentSettingsHomeBinding? = null
    private val b get() = _b!!

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = FragmentSettingsHomeBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        SettingsCategories.list.forEach { c ->
            val item = ItemSettingsCategoryBinding.inflate(layoutInflater, b.categoryList, false)
            item.categoryIcon.setImageResource(c.iconRes)
            item.categoryTitle.setText(c.titleRes)
            item.categorySubtitle.setText(c.subtitleRes)
            item.root.setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                (activity as? SettingsActivity)?.showCategory(c.key)
            }
            b.categoryList.addView(item.root)
        }
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

}

/** Единый список категорий — используется и главным экраном, и Activity для заголовка. */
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
        Category("cat_network", R.string.pref_ochered_i_set, R.string.pref_odnovremennyh_zagruzok, R.drawable.ic_network),
        Category("cat_account", R.string.settings_akkaunt, R.string.fix_login, R.drawable.ic_lock),
        Category("cat_engine", R.string.pref_dvizhok_yt_dlp, R.string.settings_skorost, R.drawable.ic_settings),
        Category("cat_maintenance", R.string.pref_obsluzhivanie, R.string.fix_clear_cache, R.drawable.ic_cache),
        Category("cat_about", R.string.settings_o_programme, R.string.pref_proverit_obnovleniya_prilozheniya, R.drawable.ic_info),
    )

    fun titleOf(key: String): Int = list.firstOrNull { it.key == key }?.titleRes ?: R.string.ui_main_nastroyki
}

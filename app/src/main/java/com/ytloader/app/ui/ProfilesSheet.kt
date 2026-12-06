package com.ytloader.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.ytloader.app.DownloadProfile
import com.ytloader.app.DownloadProfiles
import com.ytloader.app.Prefs
import com.ytloader.app.R
import com.ytloader.app.databinding.SheetProfilesBinding
import com.ytloader.app.str
import java.util.UUID

/** Нижний лист выбора, создания и удаления профилей загрузок (Фаза 6 P1). */
class ProfilesSheet : BottomSheetDialogFragment() {

    private var _b: SheetProfilesBinding? = null
    private val b get() = _b!!
    internal var onProfileChanged: (() -> Unit)? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetProfilesBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        EdgeToEdgeHelper.applyPaddingInsets(view, bottom = true, includeIme = true)
        renderProfiles()
        b.saveProfileBtn.setOnClickListener { saveCurrentProfile() }
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

    private fun renderProfiles() {
        val list = DownloadProfiles.all()
        val activeId = Prefs.activeProfileId
        b.profilesList.removeAllViews()
        list.forEach { p -> b.profilesList.addView(buildProfileCard(p, p.id == activeId)) }
    }

    private fun buildProfileCard(p: DownloadProfile, active: Boolean): View {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        val card = MaterialCardView(ctx).apply {
            radius = 18 * d
            cardElevation = 0f
            strokeWidth = ((if (active) 2f else 1f) * d).toInt()
            strokeColor = ContextCompat.getColor(ctx, if (active) R.color.c_primary else R.color.glass_stroke)
            setCardBackgroundColor(ContextCompat.getColor(ctx, if (active) R.color.nav_pill else R.color.pill_off_card))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = (8 * d).toInt() }
            setOnClickListener { applyAndNotify(p) }
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            val pad = (14 * d).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val infoCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        infoCol.addView(TextView(ctx).apply {
            text = if (active) str(R.string.profile_name_badge_fmt, p.name, str(R.string.profiles_active_badge)) else p.name
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        infoCol.addView(TextView(ctx).apply {
            text = describeProfile(p)
            textSize = 12f
        })
        row.addView(infoCol)
        if (!p.builtIn) {
            row.addView(
                MaterialButton(ctx, null, com.google.android.material.R.attr.materialIconButtonStyle).apply {
                    setIconResource(R.drawable.ic_delete)
                    contentDescription = str(R.string.dl_udalit)
                    setOnClickListener {
                        DownloadProfiles.deleteCustom(p.id)
                        Toast.makeText(ctx, str(R.string.profiles_deleted, p.name), Toast.LENGTH_SHORT).show()
                        onProfileChanged?.invoke()
                        renderProfiles()
                    }
                },
            )
        }
        card.addView(row)
        return card
    }

    private fun describeProfile(p: DownloadProfile): String = buildList {
        val qLabel = when {
            p.defaultQuality == "audio" -> p.audioFormat.uppercase()
            p.defaultQuality.toIntOrNull() != null -> "${p.defaultQuality}p ${p.container.uppercase()}"
            else -> "${str(R.string.ui_main_luchshee)} ${p.container.uppercase()}"
        }
        add(qLabel)
        add(p.folder)
        if (p.wifiOnly) add(str(R.string.cond_wifi))
    }.joinToString(" · ")

    private fun applyAndNotify(p: DownloadProfile) {
        DownloadProfiles.apply(p)
        Toast.makeText(requireContext(), str(R.string.profiles_applied, p.name), Toast.LENGTH_SHORT).show()
        onProfileChanged?.invoke()
        (activity as? MainActivity)?.let { act -> act.renderStartMode() }
        dismissAllowingStateLoss()
    }

    private fun saveCurrentProfile() {
        val raw = b.profileNameInput.text?.toString()?.trim().orEmpty()
        if (raw.isBlank()) {
            b.profileNameLayout.error = str(R.string.profiles_save_hint)
            return
        }
        b.profileNameLayout.error = null
        val custom = DownloadProfiles.captureCurrent(UUID.randomUUID().toString(), raw)
        DownloadProfiles.saveCustom(custom)
        DownloadProfiles.apply(custom)
        b.profileNameInput.setText("")
        Toast.makeText(requireContext(), str(R.string.profiles_saved, custom.name), Toast.LENGTH_SHORT).show()
        onProfileChanged?.invoke()
        renderProfiles()
    }
}

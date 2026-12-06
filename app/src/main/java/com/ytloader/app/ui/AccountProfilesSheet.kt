package com.ytloader.app.ui

import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.ytloader.app.AccountProfiles
import com.ytloader.app.NetProxy
import com.ytloader.app.R
import com.ytloader.app.SiteAccountProfile
import com.ytloader.app.databinding.SheetAccountProfilesBinding
import com.ytloader.app.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/** Лист настройки аккаунтов (cookies + прокси + срок действия) по сайтам (Фаза 6 P2). */
class AccountProfilesSheet : BottomSheetDialogFragment() {

    private var _b: SheetAccountProfilesBinding? = null
    private val b get() = _b!!
    private var pendingCookieProfileId: String? = null
    internal var onChanged: (() -> Unit)? = null

    private val pickSiteCookie = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val pid = pendingCookieProfileId
        pendingCookieProfileId = null
        if (uri != null && pid != null) attachCookieFile(pid, uri)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetAccountProfilesBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        EdgeToEdgeHelper.applyPaddingInsets(view, bottom = true, includeIme = true)
        b.accAddBtn.setOnClickListener { addProfile() }
        renderList()
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

    private fun renderList() {
        val ctx = requireContext()
        val profiles = AccountProfiles.list(ctx)
        val now = System.currentTimeMillis()
        b.accList.removeAllViews()
        profiles.forEach { p -> b.accList.addView(buildProfileCard(p, now)) }
    }

    private fun buildProfileCard(p: SiteAccountProfile, now: Long): View {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        val card = MaterialCardView(ctx).apply {
            radius = 18 * d
            cardElevation = 0f
            strokeWidth = (1 * d).toInt()
            strokeColor = ContextCompat.getColor(ctx, R.color.glass_stroke)
            setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.pill_off_card))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = (8 * d).toInt() }
        }
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (14 * d).toInt()
            setPadding(pad, pad, pad, pad)
        }
        body.addView(TextView(ctx).apply {
            text = str(R.string.account_profile_title_fmt, p.label, p.host)
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        val status = when {
            AccountProfiles.isExpired(p, now) -> str(R.string.acc_expired)
            AccountProfiles.isExpiringSoon(p, now) -> str(R.string.acc_expiring)
            else -> str(R.string.acc_ok)
        }
        body.addView(TextView(ctx).apply {
            text = p.proxyUrl.takeIf { it.isNotBlank() }?.let { str(R.string.account_profile_proxy_fmt, status, it) } ?: status
            textSize = 12f
        })
        body.addView(buildCardActions(p, d))
        card.addView(body)
        return card
    }

    private fun buildCardActions(p: SiteAccountProfile, d: Float): LinearLayout {
        val ctx = requireContext()
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = (6 * d).toInt() }

            addView(
                MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = str(R.string.pref_zagruzit_cookies_txt)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        pendingCookieProfileId = p.id
                        pickSiteCookie.launch(arrayOf("text/plain", "*/*"))
                    }
                },
            )
            addView(
                MaterialButton(ctx, null, com.google.android.material.R.attr.materialIconButtonStyle).apply {
                    setIconResource(R.drawable.ic_delete)
                    contentDescription = str(R.string.dl_udalit)
                    setOnClickListener {
                        AccountProfiles.delete(ctx, p.id)
                        onChanged?.invoke()
                        renderList()
                    }
                },
            )
        }
    }

    private fun addProfile() {
        val ctx = requireContext()
        val host = AccountProfiles.normalizeHost(b.accHostInput.text?.toString().orEmpty())
        if (host.isBlank()) {
            b.accHostLayout.error = str(R.string.acc_host_hint)
            return
        }
        b.accHostLayout.error = null
        val proxy = b.accProxyInput.text?.toString()?.trim().orEmpty()
        if (proxy.isNotEmpty() && NetProxy.parse(proxy) == null) {
            b.accProxyLayout.error = str(R.string.pref_proxy_invalid)
            return
        }
        b.accProxyLayout.error = null
        val label = b.accLabelInput.text?.toString()?.trim().orEmpty().ifBlank { host }
        val item = SiteAccountProfile(
            id = UUID.randomUUID().toString(),
            host = host,
            label = label,
            proxyUrl = proxy,
            expiresAtMs = System.currentTimeMillis() + 30L * 24L * 3600_000L,
        )
        AccountProfiles.upsert(ctx, item)
        b.accHostInput.setText("")
        b.accLabelInput.setText("")
        b.accProxyInput.setText("")
        onChanged?.invoke()
        renderList()
    }

    private fun attachCookieFile(profileId: String, uri: Uri) {
        val app = context?.applicationContext ?: return
        lifecycleScope.launch {
            val normalized = withContext(Dispatchers.IO) {
                runCatching {
                    val raw = app.contentResolver.openInputStream(uri)?.use { CookiesExport.readLimited(it) } ?: return@withContext null
                    CookiesExport.sanitizeNetscape(raw)
                }.getOrNull()
            }
            val activeCtx = context
            if (!isAdded || _b == null || activeCtx == null) return@launch
            if (normalized == null) {
                Toast.makeText(activeCtx, str(R.string.settings_eto_ne_pohozhe_na), Toast.LENGTH_SHORT).show()
                return@launch
            }
            val fileName = "$profileId.txt"
            withContext(Dispatchers.IO) {
                val f = AccountProfiles.siteCookieFile(app, fileName)
                f.parentFile?.mkdirs()
                f.writeText(normalized)
                val existing = AccountProfiles.list(app).firstOrNull { it.id == profileId } ?: return@withContext
                AccountProfiles.upsert(
                    app,
                    existing.copy(
                        cookieFileName = fileName,
                        expiresAtMs = System.currentTimeMillis() + 30L * 24L * 3600_000L,
                    ),
                )
            }
            val ctxNow = context
            if (!isAdded || _b == null || ctxNow == null) return@launch
            Toast.makeText(ctxNow, str(R.string.settings_cookies_zagruzheny), Toast.LENGTH_SHORT).show()
            onChanged?.invoke()
            renderList()
        }
    }
}

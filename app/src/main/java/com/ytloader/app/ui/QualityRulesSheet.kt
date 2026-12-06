package com.ytloader.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.ytloader.app.Prefs
import com.ytloader.app.QualityRule
import com.ytloader.app.QualityRules
import com.ytloader.app.R
import com.ytloader.app.databinding.SheetQualityRulesBinding
import com.ytloader.app.str
import java.util.UUID

/** Лист настройки правил выбора качества по домену и длительности (Фаза 6 P2). */
class QualityRulesSheet : BottomSheetDialogFragment() {

    private var _b: SheetQualityRulesBinding? = null
    private val b get() = _b!!
    internal var onChanged: (() -> Unit)? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetQualityRulesBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        EdgeToEdgeHelper.applyPaddingInsets(view, bottom = true, includeIme = true)
        b.ruleAddBtn.setOnClickListener { addRule() }
        renderList()
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

    private fun renderList() {
        val ctx = requireContext()
        val rules = QualityRules.parse()
        b.rulesList.removeAllViews()
        rules.forEach { r -> b.rulesList.addView(buildRuleCard(ctx, r)) }
    }

    private fun buildRuleCard(ctx: android.content.Context, r: QualityRule): View {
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
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            val pad = (14 * d).toInt()
            setPadding(pad, pad, pad, pad)
        }
        row.addView(
            TextView(ctx).apply {
                text = QualityRules.describe(r)
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        row.addView(
            MaterialButton(ctx, null, com.google.android.material.R.attr.materialIconButtonStyle).apply {
                setIconResource(R.drawable.ic_delete)
                contentDescription = str(R.string.dl_udalit)
                setOnClickListener {
                    val updated = QualityRules.parse().filterNot { it.id == r.id }
                    Prefs.qualityRulesJson = QualityRules.encode(updated)
                    onChanged?.invoke()
                    renderList()
                }
            },
        )
        card.addView(row)
        return card
    }

    private fun addRule() {
        val host = b.ruleDomainInput.text?.toString()?.trim().orEmpty()
        val height = b.ruleHeightInput.text?.toString()?.toIntOrNull() ?: 720
        val maxDur = b.ruleDurInput.text?.toString()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val rule = QualityRule(
            id = UUID.randomUUID().toString(),
            domainPattern = host,
            maxDurationSec = maxDur,
            audioOnly = height <= 0,
            preferredHeight = if (height <= 0) 0 else height.coerceIn(144, 2160),
        )
        Prefs.qualityRulesJson = QualityRules.encode(QualityRules.parse() + rule)
        b.ruleDomainInput.setText("")
        onChanged?.invoke()
        renderList()
    }
}

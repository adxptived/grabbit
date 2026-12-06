package com.ytloader.app.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.ytloader.app.AttentionCenter
import com.ytloader.app.AttentionCenter.Category
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.R
import com.ytloader.app.TaskOps
import com.ytloader.app.databinding.SheetAttentionBinding
import com.ytloader.app.str
import kotlinx.coroutines.launch

/** Нижний лист «Центра внимания» для массового разбора ошибок и условий ожидания (Фаза 6 P1). */
class AttentionCenterSheet : BottomSheetDialogFragment() {

    private var _b: SheetAttentionBinding? = null
    private val b get() = _b!!

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetAttentionBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        EdgeToEdgeHelper.applyPaddingInsets(view, bottom = true)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadRepo.tasks.collect { list -> renderSummary(list) }
            }
        }
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

    private fun renderSummary(all: List<DownloadTask>) {
        val summary = AttentionCenter.summarize(all)
        b.attEmpty.visibility = if (summary.totalCount == 0) View.VISIBLE else View.GONE
        b.attContainer.removeAllViews()
        if (summary.totalCount == 0) return
        Category.entries.forEach { cat ->
            val group = summary.byCategory[cat].orEmpty()
            if (group.isNotEmpty()) b.attContainer.addView(buildCategoryCard(cat, group))
        }
    }

    private fun buildCategoryCard(cat: Category, items: List<DownloadTask>): View {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        val card = MaterialCardView(ctx).apply {
            radius = 20 * d
            cardElevation = 0f
            strokeWidth = (1 * d).toInt()
            strokeColor = ContextCompat.getColor(ctx, R.color.glass_stroke)
            setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.pill_off_card))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = (10 * d).toInt() }
        }
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val p = (14 * d).toInt()
            setPadding(p, p, p, p)
        }
        val countText = resources.getQuantityString(R.plurals.attention_items_count, items.size, items.size)
        body.addView(
            TextView(ctx).apply {
                text = getString(categoryTitleRes(cat), countText)
                textSize = 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            },
        )
        items.take(3).forEach { t -> body.addView(buildItemRow(t, d)) }
        body.addView(buildActionButton(cat, items, d))
        card.addView(body)
        return card
    }

    private fun buildItemRow(t: DownloadTask, d: Float): View = TextView(requireContext()).apply {
        text = getString(R.string.bullet_item_fmt, t.title)
        textSize = 13f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        setPadding(0, (4 * d).toInt(), 0, (2 * d).toInt())
        setOnClickListener {
            if (!parentFragmentManager.isStateSaved) {
                TaskSheet.newInstance(t.id).show(parentFragmentManager, "task")
                dismissAllowingStateLoss()
            }
        }
    }

    private fun buildActionButton(cat: Category, items: List<DownloadTask>, d: Float): MaterialButton =
        MaterialButton(
            android.view.ContextThemeWrapper(
                requireContext(),
                com.google.android.material.R.style.Widget_Material3_Button_TonalButton,
            ),
            null,
            0,
        ).apply {
            text = str(categoryActionRes(cat))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = (8 * d).toInt() }
            setOnClickListener { applyCategoryFix(cat, items) }
        }

    private fun categoryTitleRes(cat: Category): Int = when (cat) {
        Category.AUTH_EXPIRED -> R.string.attention_cat_auth
        Category.NO_SPACE -> R.string.attention_cat_space
        Category.DEST_ERROR -> R.string.attention_cat_dest
        Category.WAIT_WIFI -> R.string.attention_cat_wifi
        Category.WAIT_CONDITION -> R.string.attention_cat_condition
        Category.MISSING_FILE -> R.string.attention_cat_missing
        Category.OTHER_ERROR -> R.string.attention_cat_other
    }

    private fun categoryActionRes(cat: Category): Int = when (cat) {
        Category.AUTH_EXPIRED -> R.string.attention_act_login
        Category.NO_SPACE -> R.string.attention_act_clear_cache
        Category.DEST_ERROR -> R.string.dl_podrobnee
        Category.WAIT_WIFI -> R.string.attention_act_allow_mobile
        Category.WAIT_CONDITION -> R.string.attention_act_start_now
        Category.MISSING_FILE -> R.string.attention_act_clean_missing
        Category.OTHER_ERROR -> R.string.attention_act_retry
    }

    private fun applyCategoryFix(cat: Category, items: List<DownloadTask>) {
        val app = requireContext().applicationContext
        when (cat) {
            Category.AUTH_EXPIRED -> startActivity(Intent(requireContext(), LoginActivity::class.java))
            Category.NO_SPACE -> TaskOps.clearCache(app)
            Category.DEST_ERROR -> {
                items.firstOrNull()?.let { t ->
                    if (!parentFragmentManager.isStateSaved) TaskSheet.newInstance(t.id).show(parentFragmentManager, "task")
                }
                dismissAllowingStateLoss()
            }
            Category.WAIT_WIFI -> {
                items.forEach { DownloadRepo.allowMobile(it.id) }
                DownloadService.start(app)
            }
            Category.WAIT_CONDITION -> {
                items.forEach { DownloadRepo.startNow(it.id) }
                DownloadService.start(app)
            }
            Category.MISSING_FILE -> DownloadRepo.removeMissingFiles()
            Category.OTHER_ERROR -> {
                items.forEach { DownloadRepo.resume(it.id) }
                DownloadService.start(app)
            }
        }
    }
}

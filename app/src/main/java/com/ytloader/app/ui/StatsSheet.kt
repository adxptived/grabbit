package com.ytloader.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.R as M
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.Formats
import com.ytloader.app.R
import com.ytloader.app.StatsCalculator
import com.ytloader.app.databinding.SheetStatsBinding
import com.ytloader.app.str

/** Дашборд статистики загрузок, экономии от сжатия и частых ошибок (Фаза 6 P3). */
class StatsSheet : BottomSheetDialogFragment() {

    private var _b: SheetStatsBinding? = null
    private val b get() = _b!!

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetStatsBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        EdgeToEdgeHelper.applyPaddingInsets(view, bottom = true)
        val summary = StatsCalculator.compute(DownloadRepo.tasks.value)
        if (summary.completedCount == 0 && summary.errorCount == 0) {
            b.statsEmpty.visibility = View.VISIBLE
            return
        }
        renderKpis(summary)
        renderBreakdown(summary)
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

    private fun renderKpis(s: StatsCalculator.Summary) {
        val kpis = buildList {
            add(str(R.string.stats_completed) to s.completedCount.toString())
            add(str(R.string.stats_total_size) to Formats.bytes(s.totalBytes))
            if (s.avgSpeedBps > 0L) add(str(R.string.stats_avg_speed) to DownloadService.speedText(s.avgSpeedBps))
            if (s.compressionSavedBytes > 0L) {
                add(str(R.string.stats_saved_compress) to Formats.bytes(s.compressionSavedBytes))
            }
            add(str(R.string.stats_errors_rate) to "${s.errorRatePct}% (${s.errorCount})")
        }
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        b.statsGrid.removeAllViews()
        kpis.chunked(2).forEach { pair ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = (8 * d).toInt() }
            }
            pair.forEachIndexed { i, (label, value) ->
                row.addView(buildKpiTile(label, value, d, addEndMargin = i == 0 && pair.size == 2))
            }
            if (pair.size == 1) {
                row.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = (8 * d).toInt() })
            }
            b.statsGrid.addView(row)
        }
    }

    private fun buildKpiTile(label: String, value: String, d: Float, addEndMargin: Boolean): View {
        val ctx = requireContext()
        val labelColor = MaterialColors.getColor(b.statsGrid, M.attr.colorOnSurfaceVariant)
        return MaterialCardView(ctx).apply {
            radius = 18 * d
            cardElevation = 0f
            strokeWidth = (1 * d).toInt()
            strokeColor = ContextCompat.getColor(ctx, R.color.glass_stroke)
            setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.pill_off_card))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (addEndMargin) marginEnd = (8 * d).toInt()
            }
            addView(
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    val p = (12 * d).toInt()
                    setPadding(p, p, p, p)
                    addView(TextView(ctx).apply { text = label; textSize = 12f; setTextColor(labelColor) })
                    addView(
                        TextView(ctx).apply {
                            text = value
                            textSize = 18f
                            setTypeface(typeface, android.graphics.Typeface.BOLD)
                        },
                    )
                },
            )
        }
    }

    private fun renderBreakdown(s: StatsCalculator.Summary) {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        b.statsBreakdown.removeAllViews()
        if (s.topPlatforms.isNotEmpty()) {
            b.statsBreakdown.addView(sectionHeader(str(R.string.stats_platforms), d))
            s.topPlatforms.forEach { p ->
                b.statsBreakdown.addView(rowText("${p.platform}: ${p.count} (${Formats.bytes(p.bytes)})", d))
            }
        }
        if (s.topErrors.isNotEmpty()) {
            b.statsBreakdown.addView(sectionHeader(str(R.string.stats_top_errors), d))
            s.topErrors.forEach { e ->
                b.statsBreakdown.addView(rowText("• ${e.reason} (${e.count})", d))
            }
        }
    }

    private fun sectionHeader(title: String, d: Float): View = TextView(requireContext()).apply {
        text = title
        textSize = 14f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, (12 * d).toInt(), 0, (4 * d).toInt())
    }

    private fun rowText(line: String, d: Float): View = TextView(requireContext()).apply {
        text = line
        textSize = 13f
        setPadding(0, (3 * d).toInt(), 0, (3 * d).toInt())
    }
}

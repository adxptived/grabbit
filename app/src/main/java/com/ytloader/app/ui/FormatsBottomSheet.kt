package com.ytloader.app.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.os.StatFs
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.fragment.app.activityViewModels
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.ytloader.app.Formats
import com.ytloader.app.Prefs
import com.ytloader.app.QualityOption
import com.ytloader.app.R
import com.ytloader.app.databinding.ItemFormatRowBinding
import com.ytloader.app.databinding.ItemFormatSectionBinding
import com.ytloader.app.databinding.SheetFormatsBinding
import com.ytloader.app.str

/**
 * Шторка «Все форматы» (X-02, §8.3 FormatRow): сгруппированные карточки с рейтингом качества,
 * частотой кадров, кодеком, совместимостью, размером и явным индикатором выбора.
 */
class FormatsBottomSheet : BottomSheetDialogFragment() {

    private var _b: SheetFormatsBinding? = null
    private val b get() = _b!!
    private val vm: MainViewModel by activityViewModels()

    private sealed interface RowItem {
        data class Section(val iconRes: Int, val titleRes: Int) : RowItem
        data class Option(val option: QualityOption) : RowItem
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetFormatsBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.setDimAmount(0.58f)
        (dialog as? BottomSheetDialog)?.behavior?.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        EdgeToEdgeHelper.applyPaddingInsets(b.formatsList, bottom = true)
        b.formatsCloseBtn.setOnClickListener { dismissAllowingStateLoss() }

        val loaded = (vm.screen.value as? MainViewModel.Screen.Loaded)?.info
            ?: (activity as? MainActivity)?.info
        val url = loaded?.url ?: requireArguments().getString(ARG_URL).orEmpty()
        val options = when {
            loaded == null -> Formats.presets()
            loaded.isPlaylist -> Formats.presets()
            else -> Formats.forVideo(loaded)
        }
        val selectedSelector = vm.savedQuality(url)?.selector
            ?: (activity as? MainActivity)?.selectedOption()?.selector
        val selectedOption = options.firstOrNull { it.selector == selectedSelector }
            ?: (activity as? MainActivity)?.selectedOption()?.let { cur ->
                options.firstOrNull { it.audioOnly == cur.audioOnly && it.height == cur.height }
            }

        bindHeaderSubtitle()

        val rows = buildRows(options)
        b.formatsList.layoutManager = LinearLayoutManager(requireContext())
        b.formatsList.adapter = FormatRowAdapter(rows, selectedOption) { picked ->
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            vm.saveQuality(url, picked)
            (activity as? MainActivity)?.applyFormatFromSheet(url, picked)
            dismissAllowingStateLoss()
        }

        val selectedPos = rows.indexOfFirst { it is RowItem.Option && it.option == selectedOption }
        if (selectedPos > 0) {
            b.formatsList.post { _b?.formatsList?.scrollToPosition(selectedPos) }
        }
    }

    private fun bindHeaderSubtitle() {
        val container = Prefs.container.uppercase()
        val free = runCatching { StatFs(requireContext().cacheDir.absolutePath).availableBytes }.getOrDefault(-1L)
        b.formatsSubtitle.text = if (free >= 0) {
            str(R.string.formats_free_space_sub, container, Formats.bytes(free))
        } else {
            str(R.string.formats_sheet_subtitle_container, container)
        }
    }

    private fun buildRows(options: List<QualityOption>): List<RowItem> = buildList {
        val videos = options.filter { !it.audioOnly }
        val audios = options.filter { it.audioOnly }
        if (videos.isNotEmpty()) {
            add(RowItem.Section(R.drawable.ic_video_small, R.string.formats_section_video))
            videos.forEach { add(RowItem.Option(it)) }
        }
        if (audios.isNotEmpty()) {
            add(RowItem.Section(R.drawable.ic_music, R.string.formats_section_audio))
            audios.forEach { add(RowItem.Option(it)) }
        }
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

    private class FormatRowAdapter(
        private val rows: List<RowItem>,
        private val selectedOption: QualityOption?,
        private val onPick: (QualityOption) -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        class SectionVH(val b: ItemFormatSectionBinding) : RecyclerView.ViewHolder(b.root)
        class OptionVH(val b: ItemFormatRowBinding) : RecyclerView.ViewHolder(b.root)

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is RowItem.Section -> TYPE_SECTION
            is RowItem.Option -> TYPE_OPTION
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == TYPE_SECTION) {
                SectionVH(ItemFormatSectionBinding.inflate(inflater, parent, false))
            } else {
                OptionVH(ItemFormatRowBinding.inflate(inflater, parent, false))
            }
        }

        override fun getItemCount() = rows.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is RowItem.Section -> bindSection(holder as SectionVH, row)
                is RowItem.Option -> bindOption(holder as OptionVH, row.option)
            }
        }

        private fun bindSection(h: SectionVH, row: RowItem.Section) {
            val ctx = h.b.root.context
            val sizePx = (16 * ctx.resources.displayMetrics.density).toInt()
            val icon = ContextCompat.getDrawable(ctx, row.iconRes)?.mutate()?.apply {
                setBounds(0, 0, sizePx, sizePx)
            }
            h.b.formatSectionTitle.setCompoundDrawablesRelative(icon, null, null, null)
            h.b.formatSectionTitle.text = str(row.titleRes)
        }

        private fun bindOption(h: OptionVH, opt: QualityOption) {
            val ctx = h.b.root.context
            val dp = ctx.resources.displayMetrics.density
            val selected = opt == selectedOption

            val (baseLabel, fpsText) = splitLabelAndFps(opt)
            h.b.formatTitle.text = baseLabel
            h.b.formatFpsBadge.text = fpsText.orEmpty()
            h.b.formatFpsBadge.visibility = if (fpsText == null) View.GONE else View.VISIBLE

            h.b.formatSub.text = buildOptionSub(opt)
            bindCompat(h.b, opt)
            bindTierBadge(h.b, opt, selected)
            bindSelectionLook(h.b, opt, selected, dp)

            val sizeText = Formats.sizeText(opt.size)
            h.b.formatSize.text = sizeText.orEmpty()
            h.b.formatSize.visibility = if (sizeText == null) View.GONE else View.VISIBLE

            h.b.formatCard.setOnClickListener { onPick(opt) }
        }

        private fun bindCompat(b: ItemFormatRowBinding, opt: QualityOption) {
            val compat = when {
                opt.audioOnly -> null
                opt.codec == "H.264" -> str(R.string.formats_compat_h264) to R.color.c_success
                opt.codec != null -> str(R.string.formats_compat_alt) to R.color.c_warning
                else -> null
            }
            b.formatCompat.visibility = if (compat == null) View.GONE else View.VISIBLE
            if (compat != null) {
                b.formatCompat.text = compat.first
                b.formatCompat.setTextColor(ContextCompat.getColor(b.root.context, compat.second))
            }
        }

        private fun bindTierBadge(b: ItemFormatRowBinding, opt: QualityOption, selected: Boolean) {
            val ctx = b.root.context
            val bg = ContextCompat.getColor(ctx, if (selected) R.color.c_primary else R.color.c_surface_variant)
            val fg = ContextCompat.getColor(ctx, if (selected) R.color.c_on_primary else R.color.c_on_surface)
            b.formatTierWrap.backgroundTintList = ColorStateList.valueOf(bg)
            if (opt.audioOnly) {
                b.formatTierText.visibility = View.GONE
                b.formatTierIcon.visibility = View.VISIBLE
                b.formatTierIcon.imageTintList = ColorStateList.valueOf(fg)
            } else {
                b.formatTierIcon.visibility = View.GONE
                b.formatTierText.visibility = View.VISIBLE
                b.formatTierText.text = tierTag(opt.height)
                b.formatTierText.setTextColor(fg)
            }
        }

        private fun bindSelectionLook(b: ItemFormatRowBinding, opt: QualityOption, selected: Boolean, dp: Float) {
            val ctx = b.root.context
            b.formatCard.strokeWidth = ((if (selected) 2f else 1f) * dp).toInt()
            b.formatCard.strokeColor = ContextCompat.getColor(ctx, if (selected) R.color.c_primary else R.color.glass_stroke)
            b.formatCard.setCardBackgroundColor(
                ContextCompat.getColor(ctx, if (selected) R.color.c_primary_container else R.color.pill_off_card),
            )
            val titleColor = ContextCompat.getColor(ctx, if (selected) R.color.c_on_primary_container else R.color.c_on_surface)
            b.formatTitle.setTextColor(titleColor)
            b.formatSize.setTextColor(titleColor)
            b.formatCheckWrap.setBackgroundResource(if (selected) R.drawable.bg_format_check_on else R.drawable.bg_format_check_off)
            b.formatCheckIcon.visibility = if (selected) View.VISIBLE else View.GONE
            ViewCompat.setStateDescription(b.formatCard, if (selected) str(R.string.formats_selected_badge) else null)
            b.formatCard.contentDescription = listOfNotNull(
                opt.label,
                buildOptionSub(opt),
                Formats.sizeText(opt.size),
                if (selected) str(R.string.formats_selected_badge) else null,
            ).joinToString(", ")
        }

        private fun buildOptionSub(opt: QualityOption): String = if (opt.audioOnly) {
            Prefs.audioFormat.uppercase()
        } else {
            listOfNotNull(Prefs.container.uppercase(), opt.codec).joinToString(" · ")
        }

        private fun splitLabelAndFps(opt: QualityOption): Pair<String, String?> {
            if (opt.audioOnly || opt.height <= 0) return opt.label to null
            val match = LABEL_FPS_RE.matchEntire(opt.label) ?: return opt.label to null
            return match.groupValues[1] to str(R.string.formats_fps_fmt, match.groupValues[2])
        }

        private fun tierTag(height: Int): String = when {
            height <= 0 -> str(R.string.formats_tier_best)
            height >= 2160 -> "4K"
            height >= 1440 -> "2K"
            height >= 1080 -> "FHD"
            height >= 720 -> "HD"
            else -> str(R.string.formats_tier_sd)
        }

        private companion object {
            const val TYPE_SECTION = 0
            const val TYPE_OPTION = 1
            val LABEL_FPS_RE = Regex("^(\\d+p)(\\d+)$")
        }
    }

    companion object {
        private const val ARG_URL = "url"

        fun newInstance(url: String) = FormatsBottomSheet().apply {
            arguments = Bundle().apply { putString(ARG_URL, url) }
        }
    }
}

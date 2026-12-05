package com.ytloader.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.activityViewModels
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.ytloader.app.Formats
import com.ytloader.app.QualityOption
import com.ytloader.app.R
import com.ytloader.app.databinding.ItemFormatRowBinding
import com.ytloader.app.databinding.SheetFormatsBinding
import com.ytloader.app.str

/**
 * Шторка «Все форматы» (X-02, §8.3 FormatRow): подробный список разрешений, кодеков,
 * совместимости и размеров, отделённый от трёх простых пресетов на карточке.
 */
class FormatsBottomSheet : BottomSheetDialogFragment() {

    private var _b: SheetFormatsBinding? = null
    private val b get() = _b!!
    private val vm: MainViewModel by activityViewModels()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetFormatsBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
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
        b.formatsList.layoutManager = LinearLayoutManager(requireContext())
        b.formatsList.adapter = FormatRowAdapter(options, selectedSelector) { picked ->
            vm.saveQuality(url, picked)
            (activity as? MainActivity)?.applyFormatFromSheet(url, picked)
            dismissAllowingStateLoss()
        }
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

    private class FormatRowAdapter(
        private val items: List<QualityOption>,
        private val selectedSelector: String?,
        private val onPick: (QualityOption) -> Unit,
    ) : RecyclerView.Adapter<FormatRowAdapter.VH>() {

        class VH(val b: ItemFormatRowBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(ItemFormatRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val opt = items[position]
            h.b.formatRadio.isChecked = opt.selector == selectedSelector
            h.b.formatTitle.text = opt.label
            h.b.formatSub.text = opt.sub
            val compat = when {
                opt.audioOnly -> null
                opt.codec == "H.264" -> str(R.string.formats_compat_h264) to R.color.c_success
                opt.codec != null -> str(R.string.formats_compat_alt) to R.color.c_warning
                else -> null
            }
            h.b.formatCompat.visibility = if (compat == null) View.GONE else View.VISIBLE
            if (compat != null) {
                h.b.formatCompat.text = compat.first
                h.b.formatCompat.setTextColor(ContextCompat.getColor(h.b.root.context, compat.second))
            }
            h.b.root.setOnClickListener { onPick(opt) }
        }
    }

    companion object {
        private const val ARG_URL = "url"

        fun newInstance(url: String) = FormatsBottomSheet().apply {
            arguments = Bundle().apply { putString(ARG_URL, url) }
        }
    }
}

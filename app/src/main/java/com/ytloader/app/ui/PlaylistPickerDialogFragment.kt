package com.ytloader.app.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.edit
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.chip.Chip
import com.ytloader.app.Entry
import com.ytloader.app.Formats
import com.ytloader.app.MediaInfo
import com.ytloader.app.Prefs
import com.ytloader.app.R
import com.ytloader.app.databinding.DialogPlaylistPickerBinding
import com.ytloader.app.str
import kotlinx.coroutines.launch

/**
 * Полноэкранный выбор серий плейлиста/сериала (X-10, U-04, N-06, N-19, N-20, N-21):
 * поиск, фильтр по сезонам, диапазон номеров, догрузка, повтор сбойных сезонов, итог выбора.
 */
@Suppress("TooManyFunctions")
class PlaylistPickerDialogFragment : DialogFragment() {

    private var _b: DialogPlaylistPickerBinding? = null
    private val b get() = _b!!
    private val vm: MainViewModel by activityViewModels()
    private var selectedSeason = 0
    private var query = ""
    private lateinit var adapter: EntriesAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NORMAL, R.style.AppTheme)
        selectedSeason = savedInstanceState?.getInt(KEY_SEASON, 0) ?: 0
        query = savedInstanceState?.getString(KEY_QUERY).orEmpty()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = DialogPlaylistPickerBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        EdgeToEdgeHelper.applyPaddingInsets(b.pickerToolbar, top = true, horizontal = true)
        EdgeToEdgeHelper.applyPaddingInsets(b.root, bottom = true, horizontal = true, includeIme = true)
        b.pickerToolbar.setNavigationOnClickListener { dismissAllowingStateLoss() }
        b.pickerSearch.setText(query)

        adapter = EntriesAdapter(
            items = emptyList(),
            selectedUrls = emptySet(),
            onToggle = { entry ->
                val cur = currentPlaylist() ?: return@EntriesAdapter
                vm.toggleEntrySelected(cur, entry.url)
                renderPlaylist(cur)
            },
            onRetrySeason = { entry ->
                b.pickerTruncatedText.text = str(R.string.home_zagruzhayu)
                b.pickerTruncatedBar.visibility = View.VISIBLE
                b.pickerLoadMoreBtn.visibility = View.GONE
                vm.retryFailedSeason(entry) { ok ->
                    if (!ok && isAdded) (activity as? MainActivity)?.snack(str(R.string.playlist_season_failed))
                }
            },
        )
        b.pickerList.layoutManager = LinearLayoutManager(requireContext())
        b.pickerList.adapter = adapter

        b.pickerSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString().orEmpty()
                currentPlaylist()?.let(::renderPlaylist)
            }
        })

        b.pickerSeriesFolder.isChecked = Prefs.seriesFolder
        b.pickerSeriesFolder.setOnCheckedChangeListener { _, checked ->
            PreferenceManager.getDefaultSharedPreferences(requireContext()).edit { putBoolean("series_folder", checked) }
        }

        b.rangeApplyBtn.setOnClickListener { applyRangeSelection() }
        b.pickerToggleAllBtn.setOnClickListener { toggleAllVisible() }
        b.pickerLoadMoreBtn.setOnClickListener {
            b.pickerLoadMoreBtn.isEnabled = false
            vm.loadMorePlaylist { ok, _ ->
                if (isAdded && _b != null) b.pickerLoadMoreBtn.isEnabled = true
                if (!ok && isAdded) (activity as? MainActivity)?.snack(str(R.string.home_ne_poluchilos_otkryt_video))
            }
        }
        b.pickerDownloadBtn.setOnClickListener {
            dismissAllowingStateLoss()
            (activity as? MainActivity)?.enqueue()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.screen.collect { s ->
                    if (s is MainViewModel.Screen.Loaded && s.info.isPlaylist) renderPlaylist(s.info)
                }
            }
        }
    }

    private fun currentPlaylist(): MediaInfo? =
        ((vm.screen.value as? MainViewModel.Screen.Loaded)?.info ?: (activity as? MainActivity)?.info)
            ?.takeIf { it.isPlaylist }

    private fun visibleEntries(info: MediaInfo): List<Entry> = info.entries.filter { e ->
        val matchesSeason = selectedSeason == 0 || e.seasonNo == selectedSeason
        val matchesQuery = query.isBlank() || e.title.contains(query, ignoreCase = true)
        matchesSeason && matchesQuery
    }

    private fun renderPlaylist(info: MediaInfo) {
        b.pickerToolbar.title = info.title
        bindSeasons(info)
        val filtered = visibleEntries(info)
        val selected = vm.selectedEntries(info)
        adapter.update(filtered, selected)

        val selectable = filtered.filter { !it.failedSeason }
        val allChecked = selectable.isNotEmpty() && selectable.all { it.url in selected }
        b.pickerToggleAllBtn.text = str(if (allChecked) R.string.home_snyat_vse else R.string.home_vybrat_vse)

        val count = info.entries.count { !it.failedSeason && it.url in selected }
        val estBytes = estimateTotalBytes(info, count)
        val sizeText = Formats.sizeText(estBytes) ?: "—"
        b.pickerDownloadBtn.isEnabled = count > 0
        b.pickerDownloadBtn.text = if (count > 0) str(R.string.playlist_summary_download, count, sizeText)
        else str(R.string.home_nichego_ne_vybrano)

        b.pickerTruncatedBar.visibility = if (info.truncated) View.VISIBLE else View.GONE
        b.pickerLoadMoreBtn.visibility = if (info.truncated) View.VISIBLE else View.GONE
        if (info.truncated) {
            b.pickerTruncatedText.text = str(R.string.playlist_truncated_banner, info.entries.size, maxOf(info.total, info.entries.size))
        }
        (activity as? MainActivity)?.updateDownloadButton()
    }

    private fun bindSeasons(info: MediaInfo) {
        val seasons = info.entries.mapNotNull { e ->
            e.seasonNo.takeIf { it > 0 }?.let { it to (e.season ?: str(R.string.playlist_season_n, it)) }
        }.distinctBy { it.first }
        if (seasons.size <= 1) {
            b.seasonScroll.visibility = View.GONE
            return
        }
        b.seasonScroll.visibility = View.VISIBLE
        if (b.seasonGroup.childCount == seasons.size + 1) return
        b.seasonGroup.removeAllViews()
        val inflater = layoutInflater
        fun addSeasonChip(seasonNo: Int, title: String) {
            val chip = (inflater.inflate(R.layout.chip_pill, b.seasonGroup, false) as Chip).apply {
                id = View.generateViewId()
                text = title
                tag = seasonNo
                isCheckable = true
                isChecked = selectedSeason == seasonNo
            }
            b.seasonGroup.addView(chip)
        }
        addSeasonChip(0, str(R.string.playlist_season_all))
        seasons.forEach { (no, name) -> addSeasonChip(no, name) }
        b.seasonGroup.setOnCheckedStateChangeListener { group, ids ->
            val checked = ids.firstOrNull()?.let { group.findViewById<Chip>(it)?.tag as? Int } ?: 0
            if (selectedSeason != checked) {
                selectedSeason = checked
                currentPlaylist()?.let(::renderPlaylist)
            }
        }
    }

    private fun toggleAllVisible() {
        val info = currentPlaylist() ?: return
        val visible = visibleEntries(info).filter { !it.failedSeason }
        val selected = vm.selectedEntries(info).toMutableSet()
        val allChecked = visible.isNotEmpty() && visible.all { it.url in selected }
        if (allChecked) visible.forEach { selected.remove(it.url) }
        else visible.forEach { selected.add(it.url) }
        vm.saveSelectedEntries(info.url, selected)
        renderPlaylist(info)
    }

    private fun applyRangeSelection() {
        val info = currentPlaylist() ?: return
        val from = b.rangeFrom.text?.toString()?.toIntOrNull() ?: 1
        val to = b.rangeTo.text?.toString()?.toIntOrNull() ?: info.entries.size
        val low = minOf(from, to)
        val high = maxOf(from, to)
        val visible = visibleEntries(info).filter { !it.failedSeason }
        val next = vm.selectedEntries(info).toMutableSet()
        visible.forEachIndexed { idx, entry ->
            val no = entry.episodeNo.takeIf { it > 0 } ?: (idx + 1)
            if (no in low..high) next.add(entry.url) else next.remove(entry.url)
        }
        vm.saveSelectedEntries(info.url, next)
        renderPlaylist(info)
    }

    private fun estimateTotalBytes(info: MediaInfo, selectedCount: Int): Long {
        if (selectedCount <= 0) return 0L
        val selectedOpt = (activity as? MainActivity)?.selectedOption()
        val chosenOptionSize = selectedOpt?.size?.takeIf { it > 0 } ?: 0L
        if (chosenOptionSize > 0L) return chosenOptionSize * selectedCount
        val totalMinutes = info.entries.filter { it.url in vm.selectedEntries(info) }.sumOf { it.duration.coerceAtLeast(60L) } / 60L
        val perMinBytes = if (selectedOpt?.audioOnly == true) 1_500_000L else 12_000_000L
        return totalMinutes * perMinBytes
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_SEASON, selectedSeason)
        outState.putString(KEY_QUERY, query)
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

    companion object {
        private const val KEY_SEASON = "season"
        private const val KEY_QUERY = "query"
    }
}

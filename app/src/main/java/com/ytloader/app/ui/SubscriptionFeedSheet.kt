package com.ytloader.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.ytloader.app.DownloadRepo
import com.ytloader.app.Entry
import com.ytloader.app.R
import com.ytloader.app.SubscriptionsRepo
import com.ytloader.app.databinding.ItemSubFeedEntryBinding
import com.ytloader.app.databinding.SheetSubFeedBinding
import com.ytloader.app.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Шторка ручного выбора видео после проверки канала или синхронизации базы. */
class SubscriptionFeedSheet : BottomSheetDialogFragment() {

    private var _b: SheetSubFeedBinding? = null
    private val b get() = _b!!
    private val selectedUrls = LinkedHashSet<String>()
    private var entries: List<Entry> = emptyList()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetSubFeedBinding.inflate(inflater, container, false)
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
        EdgeToEdgeHelper.applyPaddingInsets(view, bottom = true)
        val args = requireArguments()
        val subId = args.getString(ARG_SUB_ID).orEmpty()
        val subTitle = args.getString(ARG_SUB_TITLE).orEmpty()
        val platform = args.getString(ARG_PLATFORM).orEmpty().ifBlank { "YouTube" }
        val firstSync = args.getBoolean(ARG_FIRST_SYNC, false)
        val totalSeen = args.getInt(ARG_TOTAL_SEEN, 0)
        val maxPrecheck = args.getInt(ARG_MAX_PRECHECK, 2).coerceAtLeast(1)
        val cached = if (!firstSync) SubscriptionsRepo.pendingInspection(subId)?.newEntries else null
        entries = cached?.takeIf { it.isNotEmpty() } ?: decodeEntries(args.getString(ARG_ENTRIES_JSON).orEmpty())
        if (subId.isEmpty() || entries.isEmpty()) {
            dismissAllowingStateLoss()
            return
        }

        if (firstSync) {
            b.feedTitle.text = str(R.string.subs_feed_first_title)
            b.feedSubtitle.text = resources.getQuantityString(R.plurals.subs_feed_first_sub, totalSeen, totalSeen)
            b.feedSkipBtn.text = str(R.string.browser_zakryt)
        } else {
            b.feedTitle.text = str(R.string.subs_feed_new_title, entries.size)
            b.feedSubtitle.text = str(R.string.subs_feed_new_sub, subTitle)
            entries.take(maxPrecheck).forEach { selectedUrls.add(it.url) }
            b.feedSkipBtn.text = str(R.string.subs_feed_mark_seen)
        }

        b.feedCloseBtn.setOnClickListener { dismissAllowingStateLoss() }
        b.feedSkipBtn.setOnClickListener {
            if (firstSync) dismissAllowingStateLoss() else markSeenAndClose(subId)
        }
        b.feedDownloadBtn.setOnClickListener { downloadSelectedAndClose(subId, platform) }

        b.feedList.layoutManager = LinearLayoutManager(requireContext())
        b.feedList.adapter = FeedAdapter()
        updateDownloadButton()
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

    private fun updateDownloadButton() {
        val count = selectedUrls.size
        b.feedDownloadBtn.text = str(R.string.subs_feed_download_n, count)
        b.feedDownloadBtn.isEnabled = count > 0
    }

    private fun markSeenAndClose(subId: String) {
        b.feedSkipBtn.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                val sub = DownloadRepo.database()?.subscriptions()?.find(subId) ?: return@withContext
                SubscriptionsRepo.markEntriesSeen(sub, entries)
            }
            if (!isAdded) return@launch
            parentFragmentManager.setFragmentResult(SubscriptionSettingsSheet.RESULT_KEY, Bundle.EMPTY)
            Toast.makeText(
                requireContext(),
                resources.getQuantityString(R.plurals.subs_sync_baseline_done, entries.size, entries.size),
                Toast.LENGTH_SHORT,
            ).show()
            dismissAllowingStateLoss()
        }
    }

    private fun downloadSelectedAndClose(subId: String, platform: String) {
        val picked = entries.filter { it.url in selectedUrls }
        if (picked.isEmpty()) return
        val app = context?.applicationContext ?: return
        b.feedDownloadBtn.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            val added = withContext(Dispatchers.IO) {
                val sub = DownloadRepo.database()?.subscriptions()?.find(subId) ?: return@withContext 0
                val count = SubscriptionsRepo.enqueueEntries(app, sub, platform, picked, startService = true)
                SubscriptionsRepo.markEntriesSeen(sub, entries, addedCount = count)
                count
            }
            if (!isAdded) return@launch
            parentFragmentManager.setFragmentResult(SubscriptionSettingsSheet.RESULT_KEY, Bundle.EMPTY)
            Toast.makeText(requireContext(), str(R.string.subs_feed_queued_n, added), Toast.LENGTH_SHORT).show()
            dismissAllowingStateLoss()
        }
    }

    private inner class FeedVH(val b: ItemSubFeedEntryBinding) : RecyclerView.ViewHolder(b.root)

    private inner class FeedAdapter : RecyclerView.Adapter<FeedVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            FeedVH(ItemSubFeedEntryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = entries.size

        override fun onBindViewHolder(h: FeedVH, position: Int) {
            val e = entries[position]
            h.b.title.text = e.title
            val dur = formatDuration(e.duration)
            h.b.duration.text = dur
            h.b.duration.visibility = if (dur.isEmpty()) View.GONE else View.VISIBLE
            h.b.thumb.showThumb(e.thumbnail, e.url)
            h.b.check.isChecked = e.url in selectedUrls
            h.b.root.setOnClickListener {
                if (!selectedUrls.add(e.url)) selectedUrls.remove(e.url)
                h.b.check.isChecked = e.url in selectedUrls
                updateDownloadButton()
            }
        }
    }

    companion object {
        private const val ARG_SUB_ID = "sub_id"
        private const val ARG_SUB_TITLE = "sub_title"
        private const val ARG_PLATFORM = "platform"
        private const val ARG_FIRST_SYNC = "first_sync"
        private const val ARG_TOTAL_SEEN = "total_seen"
        private const val ARG_MAX_PRECHECK = "max_precheck"
        private const val ARG_ENTRIES_JSON = "entries_json"
        private const val MAX_BUNDLE_ENTRIES = 50

        internal fun newInstance(inspection: SubscriptionsRepo.CheckInspection, firstSync: Boolean): SubscriptionFeedSheet {
            val list = (if (firstSync) inspection.recentEntries else inspection.newEntries).take(MAX_BUNDLE_ENTRIES)
            val arr = JSONArray()
            list.forEach { e ->
                arr.put(
                    JSONObject().apply {
                        put("url", e.url)
                        put("title", e.title)
                        put("thumbnail", e.thumbnail ?: "")
                        put("duration", e.duration)
                    },
                )
            }
            return SubscriptionFeedSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_SUB_ID, inspection.sub.id)
                    putString(ARG_SUB_TITLE, inspection.sub.title)
                    putString(ARG_PLATFORM, inspection.platform)
                    putBoolean(ARG_FIRST_SYNC, firstSync)
                    putInt(ARG_TOTAL_SEEN, inspection.totalSeen)
                    putInt(ARG_MAX_PRECHECK, inspection.sub.maxPerCheck)
                    putString(ARG_ENTRIES_JSON, arr.toString())
                }
            }
        }

        private fun decodeEntries(json: String): List<Entry> = runCatching {
            val arr = JSONArray(json)
            List(arr.length()) { idx ->
                val o = arr.getJSONObject(idx)
                Entry(
                    url = o.getString("url"),
                    title = o.optString("title", ""),
                    thumbnail = o.optString("thumbnail").takeIf { it.isNotBlank() },
                    duration = o.optLong("duration", 0L),
                )
            }
        }.getOrDefault(emptyList())
    }
}

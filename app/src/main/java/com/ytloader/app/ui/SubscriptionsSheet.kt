package com.ytloader.app.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import coil.load
import coil.transform.CircleCropTransformation
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.ytloader.app.R
import com.ytloader.app.SubscriptionPreviewCache
import com.ytloader.app.SubscriptionsRepo
import com.ytloader.app.data.SubscriptionEntity
import com.ytloader.app.databinding.ItemSubscriptionBinding
import com.ytloader.app.databinding.SheetSubscriptionsBinding
import com.ytloader.app.str
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Лист управления подписками на каналы и плейлисты с настройкой базовой линии. */
class SubscriptionsSheet : BottomSheetDialogFragment() {

    private var _b: SheetSubscriptionsBinding? = null
    private val b get() = _b!!
    private var reloadJob: kotlinx.coroutines.Job? = null
    private var checkAllRunning = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetSubscriptionsBinding.inflate(inflater, container, false)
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
        EdgeToEdgeHelper.applyPaddingInsets(view, bottom = true, includeIme = true)
        b.subsCloseBtn.setOnClickListener { dismissAllowingStateLoss() }
        b.subAddBtn.setOnClickListener { addFromInput() }
        b.subsCheckAllBtn.setOnClickListener { checkAllChannels() }
        b.subUrlInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                addFromInput()
                true
            } else {
                false
            }
        }
        parentFragmentManager.setFragmentResultListener(SubscriptionSettingsSheet.RESULT_KEY, viewLifecycleOwner) { _, _ ->
            reload()
        }
        reload()
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

    private fun isUiReady(): Boolean = _b != null && isAdded

    private suspend fun <T> fetchWithFallback(fallback: T, block: suspend () -> T): T =
        withContext(Dispatchers.IO) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                com.ytloader.app.AppLog.w("Subscriptions", "Avatar cache: ${e.message}")
                fallback
            }
        }

    private fun reload() {
        val app = context?.applicationContext ?: return
        reloadJob?.cancel()
        reloadJob = viewLifecycleOwner.lifecycleScope.launch {
            val list = storage { SubscriptionsRepo.list() } ?: return@launch
            if (!isUiReady()) return@launch
            updateHeaderStats(list)
            b.subsEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            b.subsList.removeAllViews()

            val rows = list.map { sub ->
                val itemB = ItemSubscriptionBinding.inflate(layoutInflater, b.subsList, false)
                bindSubscriptionRow(itemB, sub)
                b.subsList.addView(itemB.root)
                sub to itemB
            }
            val cache = SubscriptionPreviewCache(app)
            val cached = withContext(Dispatchers.IO) { rows.map { (sub, _) -> cache.read(sub.url) } }
            if (!isUiReady()) return@launch
            rows.zip(cached).forEach { (pair, preview) -> bindPreview(pair.first, pair.second, preview) }
            rows.zip(cached).forEach { (pair, preview) ->
                if (preview.avatar != null) return@forEach
                val fetched = fetchWithFallback(preview) { cache.fill(pair.first.url) }
                if (!isUiReady()) return@forEach
                bindPreview(pair.first, pair.second, fetched)
            }
        }
    }

    private fun updateHeaderStats(list: List<SubscriptionEntity>) {
        val activeCount = list.count { it.enabled }
        b.subsSubtitle.text = resources.getQuantityString(R.plurals.subs_sheet_subtitle, list.size, list.size, activeCount)
        b.subsSubtitle.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        b.subsCheckAllBtn.visibility = if (list.size >= 2) View.VISIBLE else View.GONE
    }

    private fun bindPreview(
        sub: SubscriptionEntity,
        itemB: ItemSubscriptionBinding,
        preview: SubscriptionPreviewCache.Preview,
    ) {
        val showPreview = SubscriptionsRepo.isPlaceholderTitle(sub.title, sub.url) && !preview.title.isNullOrBlank()
        itemB.subTitle.text = if (showPreview) preview.title else sub.title
        itemB.subAvatar.load(preview.avatar ?: sub.url) {
            fallback(R.drawable.thumb_subs)
            error(R.drawable.thumb_subs)
            transformations(CircleCropTransformation())
        }
    }

    private fun bindSubscriptionRow(itemB: ItemSubscriptionBinding, sub: SubscriptionEntity) {
        itemB.subTitle.text = sub.title
        itemB.subStatus.text = formatStatusLine(sub)
        itemB.subError.text = sub.lastError.orEmpty()
        itemB.subError.visibility = if (sub.lastError.isNullOrBlank()) View.GONE else View.VISIBLE

        itemB.subEnabledSwitch.setOnCheckedChangeListener(null)
        itemB.subEnabledSwitch.isChecked = sub.enabled
        itemB.subEnabledSwitch.setOnCheckedChangeListener { _, value ->
            viewLifecycleOwner.lifecycleScope.launch {
                storage { SubscriptionsRepo.toggleEnabled(sub.id, value) }
                if (isUiReady()) reload()
            }
        }

        itemB.subModePill.text = str(if (sub.autoDownload) R.string.subs_mode_auto else R.string.subs_mode_manual)
        itemB.subQualityPill.text = qualityPillLabel(sub.qualityPreset)
        val policyParts = buildList {
            add(str(R.string.subs_max_fmt, sub.maxPerCheck))
            add(str(R.string.subs_check_interval, sub.intervalHours))
            if (sub.skipShorts) add(str(R.string.subs_no_shorts_pill))
        }
        itemB.subPolicyPill.text = policyParts.joinToString(" · ")

        itemB.subCard.setOnClickListener { openSettingsSheet(sub.id) }
        itemB.subSettingsBtn.setOnClickListener { openSettingsSheet(sub.id) }
        bindCheckActionButton(itemB, sub)
    }

    private fun bindCheckActionButton(itemB: ItemSubscriptionBinding, sub: SubscriptionEntity) {
        val ctx = itemB.root.context
        val pending = SubscriptionsRepo.pendingInspection(sub.id)?.takeIf { it.newEntries.isNotEmpty() }
        if (pending != null) {
            val bg = ContextCompat.getColor(ctx, R.color.c_primary)
            val fg = ContextCompat.getColor(ctx, R.color.c_on_primary)
            itemB.subCheckBtn.text = str(R.string.subs_open_new_n, pending.newEntries.size)
            itemB.subCheckBtn.setIconResource(R.drawable.ic_download)
            itemB.subCheckBtn.backgroundTintList = ColorStateList.valueOf(bg)
            itemB.subCheckBtn.setTextColor(fg)
            itemB.subCheckBtn.iconTint = ColorStateList.valueOf(fg)
            itemB.subCheckBtn.setOnClickListener { openFeedSheet(pending, firstSync = false) }
        } else {
            val bg = ContextCompat.getColor(ctx, R.color.c_primary_container)
            val fg = ContextCompat.getColor(ctx, R.color.c_on_primary_container)
            itemB.subCheckBtn.text = str(R.string.subs_check_now)
            itemB.subCheckBtn.setIconResource(R.drawable.ic_retry)
            itemB.subCheckBtn.backgroundTintList = ColorStateList.valueOf(bg)
            itemB.subCheckBtn.setTextColor(fg)
            itemB.subCheckBtn.iconTint = ColorStateList.valueOf(fg)
            itemB.subCheckBtn.setOnClickListener { inspectSingleChannel(itemB, sub) }
        }
    }

    private fun formatStatusLine(sub: SubscriptionEntity): String {
        if (!SubscriptionsRepo.hasBaseline(sub)) return str(R.string.subs_status_pending)
        val count = SubscriptionsRepo.seenCount(sub)
        val base = if (sub.lastCheckedAt > 0L) {
            val rel = DateUtils.getRelativeTimeSpanString(
                sub.lastCheckedAt,
                System.currentTimeMillis(),
                DateUtils.MINUTE_IN_MILLIS,
            ).toString()
            resources.getQuantityString(R.plurals.subs_status_synced, count, count, rel)
        } else {
            resources.getQuantityString(R.plurals.subs_status_synced_never, count, count)
        }
        val extra = if (sub.lastAddedCount > 0) str(R.string.subs_last_added_fmt, sub.lastAddedCount) else ""
        return base + extra
    }

    private fun qualityPillLabel(preset: String): String = when (preset) {
        "default" -> str(R.string.subs_q_default)
        "best" -> str(R.string.subs_q_best)
        "audio" -> str(R.string.subs_q_audio)
        else -> "${preset}p"
    }

    private fun inspectSingleChannel(itemB: ItemSubscriptionBinding, sub: SubscriptionEntity) {
        itemB.subCheckBtn.isEnabled = false
        itemB.subCheckBtn.text = str(R.string.subs_checking)
        viewLifecycleOwner.lifecycleScope.launch {
            val res = try {
                SubscriptionsRepo.inspectChannel(sub)
            } finally {
                if (isUiReady()) {
                    itemB.subCheckBtn.isEnabled = true
                    itemB.subCheckBtn.text = str(R.string.subs_check_now)
                }
            }
            if (!isUiReady()) return@launch
            handleInspectionResult(res)
            reload()
        }
    }

    private fun handleInspectionResult(res: SubscriptionsRepo.CheckInspection) {
        val ctx = context ?: return
        when {
            res.error != null -> Toast.makeText(ctx, res.error, Toast.LENGTH_SHORT).show()
            res.isFirstSync && res.recentEntries.isNotEmpty() -> openFeedSheet(res, firstSync = true)
            res.isFirstSync -> Toast.makeText(
                ctx,
                resources.getQuantityString(R.plurals.subs_sync_baseline_done, res.totalSeen, res.totalSeen),
                Toast.LENGTH_SHORT,
            ).show()
            res.newEntries.isNotEmpty() -> openFeedSheet(res, firstSync = false)
            else -> Toast.makeText(ctx, str(R.string.subs_checked_none), Toast.LENGTH_SHORT).show()
        }
    }

    private fun addFromInput() {
        val app = context?.applicationContext ?: return
        val raw = b.subUrlInput.text?.toString()?.trim().orEmpty()
        if (!SubscriptionsRepo.validUrl(raw)) {
            b.subUrlLayout.error = str(R.string.subs_add_hint)
            return
        }
        b.subUrlLayout.error = null
        b.subAddBtn.isEnabled = false
        b.subAddBtn.text = str(R.string.subs_checking)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val saved = storage { SubscriptionsRepo.addOrUpdate(raw, raw, "web", autoDownload = false) }
                if (!isUiReady() || saved == null) return@launch
                b.subUrlInput.setText("")
                val inspection = SubscriptionsRepo.inspectChannel(saved)
                if (!isUiReady()) return@launch
                if (inspection.error == null && inspection.totalSeen > 0) {
                    context?.let {
                        Toast.makeText(
                            it,
                            resources.getQuantityString(R.plurals.subs_first_synced_toast, inspection.totalSeen, inspection.totalSeen),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                } else {
                    context?.let { Toast.makeText(it, str(R.string.subs_saved), Toast.LENGTH_SHORT).show() }
                }
                reload()
            } finally {
                _b?.subAddBtn?.apply {
                    isEnabled = true
                    text = str(R.string.subs_add_btn)
                }
            }
        }
    }

    private fun checkAllChannels() {
        val app = context?.applicationContext ?: return
        if (checkAllRunning) {
            Toast.makeText(app, str(R.string.subs_check_all_busy), Toast.LENGTH_SHORT).show()
            return
        }
        checkAllRunning = true
        b.subsCheckAllBtn.isEnabled = false
        b.subsCheckAllBtn.text = str(R.string.subs_checking)
        viewLifecycleOwner.lifecycleScope.launch {
            var checked = 0
            var foundNew = 0
            val manualWithNew = mutableListOf<SubscriptionsRepo.CheckInspection>()
            try {
                val list = storage { SubscriptionsRepo.list() }.orEmpty().filter { it.enabled }
                for (sub in list) {
                    if (sub.autoDownload) {
                        val r = SubscriptionsRepo.checkNow(app, sub, previewOnly = false)
                        if (r.error == null) { checked++; foundNew += r.addedCount }
                    } else {
                        val r = SubscriptionsRepo.inspectChannel(sub)
                        if (r.error == null) {
                            checked++
                            foundNew += r.newEntries.size
                            if (r.newEntries.isNotEmpty()) manualWithNew.add(r)
                        }
                    }
                }
            } finally {
                checkAllRunning = false
                _b?.subsCheckAllBtn?.apply {
                    isEnabled = true
                    text = str(R.string.subs_check_all)
                }
            }
            if (!isUiReady()) return@launch
            reload()
            Toast.makeText(
                requireContext(),
                resources.getQuantityString(R.plurals.subs_check_all_done, checked, checked, foundNew),
                Toast.LENGTH_SHORT,
            ).show()
            if (manualWithNew.size == 1) {
                openFeedSheet(manualWithNew.first(), firstSync = false)
            }
        }
    }

    private fun openSettingsSheet(subId: String) {
        if (!isAdded || parentFragmentManager.isStateSaved) return
        if (parentFragmentManager.findFragmentByTag("sub_settings") == null) {
            SubscriptionSettingsSheet.newInstance(subId).show(parentFragmentManager, "sub_settings")
        }
    }

    private fun openFeedSheet(inspection: SubscriptionsRepo.CheckInspection, firstSync: Boolean) {
        if (!isAdded || parentFragmentManager.isStateSaved) return
        if (parentFragmentManager.findFragmentByTag("sub_feed") == null) {
            SubscriptionFeedSheet.newInstance(inspection, firstSync).show(parentFragmentManager, "sub_feed")
        }
    }

    private suspend fun <T> storage(action: () -> T): T? = try {
        withContext(Dispatchers.IO) { action() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        com.ytloader.app.AppLog.w("Subscriptions", "Database operation failed: ${e.message}")
        context?.let { Toast.makeText(it, str(R.string.subs_error_save), Toast.LENGTH_SHORT).show() }
        null
    }
}

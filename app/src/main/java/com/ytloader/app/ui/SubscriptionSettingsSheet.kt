package com.ytloader.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import coil.load
import coil.transform.CircleCropTransformation
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.ytloader.app.DownloadRepo
import com.ytloader.app.R
import com.ytloader.app.SubscriptionPreviewCache
import com.ytloader.app.SubscriptionsRepo
import com.ytloader.app.data.SubscriptionEntity
import com.ytloader.app.databinding.SheetSubscriptionSettingsBinding
import com.ytloader.app.str
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** Экран индивидуальных настроек канала/плейлиста для подписок. */
class SubscriptionSettingsSheet : BottomSheetDialogFragment() {

    private var _b: SheetSubscriptionSettingsBinding? = null
    private val b get() = _b!!
    private var currentSub: SubscriptionEntity? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetSubscriptionSettingsBinding.inflate(inflater, container, false)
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
        val id = arguments?.getString(ARG_SUB_ID).orEmpty()
        if (id.isEmpty()) {
            dismissAllowingStateLoss()
            return
        }
        setupChipLabels()
        b.subSetCloseBtn.setOnClickListener { dismissAllowingStateLoss() }
        b.subSetSaveBtn.setOnClickListener { saveChanges() }
        b.subSetSyncBtn.setOnClickListener { syncBaselineNow() }
        b.subSetUnsubscribeBtn.setOnClickListener { confirmDelete() }

        val app = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val data = withContext(Dispatchers.IO) {
                val sub = DownloadRepo.database()?.subscriptions()?.find(id) ?: return@withContext null
                sub to SubscriptionPreviewCache(app).read(sub.url)
            }
            if (_b == null || !isAdded) return@launch
            if (data == null) {
                dismissAllowingStateLoss()
                return@launch
            }
            val (loaded, preview) = data
            bindSubscription(loaded, preview)
            if (preview.avatar == null) {
                val filled = runCatching {
                    withContext(Dispatchers.IO) { SubscriptionPreviewCache(app).fill(loaded.url) }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    com.ytloader.app.AppLog.w("Subscriptions", "Avatar cache: ${err.message}")
                }.getOrNull()
                if (filled != null && _b != null && isAdded) applyPreviewUpdate(loaded, filled)
            }
        }
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

    private fun setupChipLabels() {
        MAX_CHIPS.forEach { (chipId, count) ->
            b.root.findViewById<com.google.android.material.chip.Chip>(chipId).text = str(R.string.subs_max_fmt, count)
        }
        INTERVAL_CHIPS.forEach { (chipId, hours) ->
            b.root.findViewById<com.google.android.material.chip.Chip>(chipId).text = str(R.string.subs_check_interval, hours)
        }
    }

    private fun bindSubscription(sub: SubscriptionEntity, preview: SubscriptionPreviewCache.Preview) {
        currentSub = sub
        b.subSetAvatar.load(preview.avatar ?: sub.url) {
            fallback(R.drawable.thumb_subs)
            error(R.drawable.thumb_subs)
            transformations(CircleCropTransformation())
        }
        b.subSetUrl.text = sub.url
        val resolvedName = if (SubscriptionsRepo.isPlaceholderTitle(sub.title, sub.url) && !preview.title.isNullOrBlank()) {
            preview.title
        } else {
            sub.title
        }
        b.subSetNameInput.setText(resolvedName)
        b.subSetEnabledSwitch.isChecked = sub.enabled
        b.subSetModeGroup.check(if (sub.autoDownload) R.id.chipModeAuto else R.id.chipModeManual)

        val qualityChip = QUALITY_CHIPS.firstOrNull { it.second == sub.qualityPreset }?.first ?: R.id.chipQDefault
        b.subSetQualityGroup.check(qualityChip)

        val maxChip = MAX_CHIPS.minByOrNull { kotlin.math.abs(it.second - sub.maxPerCheck) }?.first ?: R.id.chipMax2
        b.subSetMaxGroup.check(maxChip)

        val intChip = INTERVAL_CHIPS.minByOrNull { kotlin.math.abs(it.second - sub.intervalHours) }?.first ?: R.id.chipInt6
        b.subSetIntervalGroup.check(intChip)

        b.subSetSkipShorts.isChecked = sub.skipShorts
        b.subSetSubfolder.isChecked = sub.useSubfolder
        bindBaselineInfo(sub)
    }

    private fun applyPreviewUpdate(sub: SubscriptionEntity, preview: SubscriptionPreviewCache.Preview) {
        if (preview.avatar != null) {
            b.subSetAvatar.load(preview.avatar) {
                fallback(R.drawable.thumb_subs)
                error(R.drawable.thumb_subs)
                transformations(CircleCropTransformation())
            }
        }
        val typed = b.subSetNameInput.text?.toString()?.trim().orEmpty()
        if ((typed.isEmpty() || SubscriptionsRepo.isPlaceholderTitle(typed, sub.url)) && !preview.title.isNullOrBlank()) {
            b.subSetNameInput.setText(preview.title)
        }
    }

    private fun bindBaselineInfo(sub: SubscriptionEntity) {
        val seenCount = SubscriptionsRepo.seenCount(sub)
        if (SubscriptionsRepo.hasBaseline(sub)) {
            val stamp = sub.baselineAt.takeIf { it > 0L } ?: sub.lastCheckedAt
            val formatted = if (stamp > 0L) {
                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(stamp))
            } else "—"
            b.subSetBaselineInfo.text = resources.getQuantityString(R.plurals.subs_baseline_synced, seenCount, seenCount, formatted)
        } else {
            b.subSetBaselineInfo.text = str(R.string.subs_baseline_pending)
        }
    }

    private fun saveChanges() {
        val sub = currentSub ?: return
        val settings = SubscriptionsRepo.ChannelSettings(
            title = b.subSetNameInput.text?.toString()?.trim()?.ifBlank { sub.title } ?: sub.title,
            enabled = b.subSetEnabledSwitch.isChecked,
            autoDownload = b.subSetModeGroup.checkedChipId == R.id.chipModeAuto,
            intervalHours = INTERVAL_CHIPS.firstOrNull { it.first == b.subSetIntervalGroup.checkedChipId }?.second ?: 6,
            qualityPreset = QUALITY_CHIPS.firstOrNull { it.first == b.subSetQualityGroup.checkedChipId }?.second ?: "default",
            maxPerCheck = MAX_CHIPS.firstOrNull { it.first == b.subSetMaxGroup.checkedChipId }?.second ?: 2,
            skipShorts = b.subSetSkipShorts.isChecked,
            useSubfolder = b.subSetSubfolder.isChecked,
        )

        b.subSetSaveBtn.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            val res = try {
                withContext(Dispatchers.IO) {
                    runCatching { SubscriptionsRepo.saveChannelSettings(sub.id, settings) }
                }
            } finally {
                _b?.subSetSaveBtn?.isEnabled = true
            }
            res.exceptionOrNull()?.let { err ->
                if (err is CancellationException) throw err
                com.ytloader.app.AppLog.w("Subscriptions", "Save settings failed: ${err.message}")
            }
            if (_b == null || !isAdded) return@launch
            val ctx = context ?: return@launch
            if (res.isSuccess) {
                parentFragmentManager.setFragmentResult(RESULT_KEY, Bundle.EMPTY)
                Toast.makeText(ctx, str(R.string.subs_saved), Toast.LENGTH_SHORT).show()
                dismissAllowingStateLoss()
            } else {
                Toast.makeText(ctx, str(R.string.subs_error_save), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun syncBaselineNow() {
        val sub = currentSub ?: return
        b.subSetSyncBtn.isEnabled = false
        b.subSetSyncBtn.text = str(R.string.subs_checking)
        viewLifecycleOwner.lifecycleScope.launch {
            val res = try {
                SubscriptionsRepo.syncBaselineNow(sub)
            } finally {
                _b?.subSetSyncBtn?.apply {
                    isEnabled = true
                    text = str(R.string.subs_sync_baseline_btn)
                }
            }
            if (_b == null || !isAdded) return@launch
            val ctx = context ?: return@launch
            if (res.error != null) {
                Toast.makeText(ctx, res.error, Toast.LENGTH_SHORT).show()
            } else {
                currentSub = res.sub
                val typed = b.subSetNameInput.text?.toString()?.trim().orEmpty()
                if (typed.isEmpty() || SubscriptionsRepo.isPlaceholderTitle(typed, res.sub.url)) {
                    b.subSetNameInput.setText(res.sub.title)
                }
                bindBaselineInfo(res.sub)
                parentFragmentManager.setFragmentResult(RESULT_KEY, Bundle.EMPTY)
                Toast.makeText(
                    ctx,
                    resources.getQuantityString(R.plurals.subs_sync_baseline_done, res.totalSeen, res.totalSeen),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun confirmDelete() {
        val sub = currentSub ?: return
        val ctx = context ?: return
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.subs_unsubscribe)
            .setMessage(str(R.string.subs_unsubscribe_confirm, sub.title))
            .setNegativeButton(R.string.dl_otmena, null)
            .setPositiveButton(R.string.subs_unsubscribe) { _, _ -> performDelete(sub) }
            .show()
    }

    private fun performDelete(sub: SubscriptionEntity) {
        val app = context?.applicationContext ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    SubscriptionsRepo.delete(sub.id)
                    SubscriptionPreviewCache(app).remove(sub.url)
                }
            }
            if (!isAdded) return@launch
            parentFragmentManager.setFragmentResult(RESULT_KEY, Bundle.EMPTY)
            dismissAllowingStateLoss()
        }
    }

    companion object {
        const val RESULT_KEY = "sub_updated"
        private const val ARG_SUB_ID = "sub_id"

        private val QUALITY_CHIPS = listOf(
            R.id.chipQDefault to "default",
            R.id.chipQBest to "best",
            R.id.chipQ1080 to "1080",
            R.id.chipQ720 to "720",
            R.id.chipQ480 to "480",
            R.id.chipQAudio to "audio",
        )

        private val MAX_CHIPS = listOf(
            R.id.chipMax1 to 1,
            R.id.chipMax2 to 2,
            R.id.chipMax3 to 3,
            R.id.chipMax5 to 5,
        )

        private val INTERVAL_CHIPS = listOf(
            R.id.chipInt1 to 1,
            R.id.chipInt3 to 3,
            R.id.chipInt6 to 6,
            R.id.chipInt12 to 12,
            R.id.chipInt24 to 24,
        )

        fun newInstance(subId: String) = SubscriptionSettingsSheet().apply {
            arguments = Bundle().apply { putString(ARG_SUB_ID, subId) }
        }
    }
}

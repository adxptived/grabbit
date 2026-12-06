package com.ytloader.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.snackbar.Snackbar
import com.ytloader.app.Chapter
import com.ytloader.app.ChaptersHelper
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.R
import com.ytloader.app.databinding.SheetChaptersBinding
import com.ytloader.app.str

/** Лист выбора глав для скачивания или быстрой нарезки готового файла без перекодирования (Фаза 6 P2). */
class ChaptersBottomSheet : BottomSheetDialogFragment() {

    private var _b: SheetChaptersBinding? = null
    private val b get() = _b!!
    private var selectedIndices = LinkedHashSet<Int>()
    private var chapters: List<Chapter> = emptyList()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetChaptersBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        EdgeToEdgeHelper.applyPaddingInsets(view, bottom = true)
        val taskId = arguments?.getString(ARG_TASK_ID)
        chapters = resolveChapters(taskId)
        if (chapters.isEmpty()) {
            dismissAllowingStateLoss()
            return
        }
        val saved = savedInstanceState?.getIntArray(KEY_SELECTED)
        selectedIndices = if (saved != null) {
            saved.toCollection(LinkedHashSet())
        } else {
            chapters.indices.toCollection(LinkedHashSet())
        }
        renderList()
        updateConfirmLabel(taskId != null)
        b.chaptersSelectAllBtn.setOnClickListener { toggleAll(taskId != null) }
        b.chaptersConfirmBtn.setOnClickListener { submitSelected(taskId) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putIntArray(KEY_SELECTED, selectedIndices.toIntArray())
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

    private fun resolveChapters(taskId: String?): List<Chapter> {
        if (taskId != null) {
            val task = DownloadRepo.get(taskId) ?: return emptyList()
            return ChaptersHelper.parseFromInfoJson(task.infoJson)
        }
        return (activity as? MainActivity)?.info?.chapters.orEmpty()
    }

    private fun renderList() {
        val ctx = requireContext()
        val splitMode = arguments?.getString(ARG_TASK_ID) != null
        b.chaptersList.removeAllViews()
        chapters.forEachIndexed { idx, ch ->
            b.chaptersList.addView(
                MaterialCheckBox(ctx).apply {
                    val span = "${formatDuration(ch.startSec).ifEmpty { "0:00" }}–${formatDuration(ch.endSec)}"
                    text = getString(R.string.chapter_item_title_fmt, ch.title, span)
                    isChecked = idx in selectedIndices
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) selectedIndices.add(idx) else selectedIndices.remove(idx)
                        updateConfirmLabel(splitMode)
                    }
                },
            )
        }
    }

    private fun toggleAll(splitMode: Boolean) {
        if (selectedIndices.size == chapters.size) selectedIndices.clear()
        else selectedIndices.addAll(chapters.indices)
        renderList()
        updateConfirmLabel(splitMode)
    }

    private fun updateConfirmLabel(splitMode: Boolean) {
        val n = selectedIndices.size
        val cnt = resources.getQuantityString(R.plurals.chapters_count, n, n)
        b.chaptersConfirmBtn.text = getString(if (splitMode) R.string.chapters_split_btn else R.string.chapters_download_btn, cnt)
        b.chaptersConfirmBtn.isEnabled = n > 0
    }

    private fun buildSubmissionTasks(taskId: String?, chosen: List<Chapter>, act: MainActivity): List<DownloadTask> {
        if (taskId != null) {
            return DownloadRepo.get(taskId)?.let { ChaptersHelper.buildSplitTasks(it, chosen) }.orEmpty()
        }
        val info = act.info
        val opt = act.selectedOption()
        return if (info != null && opt != null) ChaptersHelper.buildDownloadTasks(info, opt, chosen) else emptyList()
    }

    private fun submitSelected(taskId: String?) {
        val chosen = chapters.filterIndexed { i, _ -> i in selectedIndices }
        val act = activity as? MainActivity ?: return
        val tasks = if (chosen.isNotEmpty()) buildSubmissionTasks(taskId, chosen, act) else emptyList()
        if (tasks.isEmpty()) return
        val added = DownloadRepo.add(tasks).added
        if (added.isNotEmpty()) {
            DownloadService.start(act)
            act.renderMiniBar(DownloadRepo.tasks.value)
            act.snackbar(str(R.string.home_v_ochered_dobavleno, added.size), Snackbar.LENGTH_LONG)
                .setAction(str(R.string.home_smotret)) { act.openTab(R.id.nav_downloads) }
                .show()
        }
        dismissAllowingStateLoss()
    }

    companion object {
        private const val ARG_TASK_ID = "task_id"
        private const val KEY_SELECTED = "selected"

        fun forHome() = ChaptersBottomSheet()

        fun forTask(taskId: String) = ChaptersBottomSheet().apply {
            arguments = Bundle().apply { putString(ARG_TASK_ID, taskId) }
        }
    }
}

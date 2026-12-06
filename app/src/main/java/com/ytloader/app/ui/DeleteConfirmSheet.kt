package com.ytloader.app.ui

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import coil.load
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadTask
import com.ytloader.app.Formats
import com.ytloader.app.R
import com.ytloader.app.TaskOps
import com.ytloader.app.ThumbCache
import com.ytloader.app.databinding.SheetDeleteBinding
import com.ytloader.app.str

/**
 * Шторка подтверждения удаления готового файла с сохранением состояния при повороте (U-10).
 *
 * Если шторку открыли свайпом, строку временно прячут из списка (иначе ItemTouchHelper
 * оставляет её сдвинутой). При отмене задача возвращается на место.
 */
class DeleteConfirmSheet : BottomSheetDialogFragment() {

    private var _b: SheetDeleteBinding? = null
    private val b get() = _b!!
    private var restoreOnDismiss = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetDeleteBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        EdgeToEdgeHelper.applyPaddingInsets(view, bottom = true)
        val taskId = arguments?.getString(ARG_ID) ?: run { dismissAllowingStateLoss(); return }
        restoreOnDismiss = arguments?.getBoolean(ARG_RESTORE_ON_DISMISS) == true
        val t = DownloadRepo.get(taskId) ?: run { dismissAllowingStateLoss(); return }

        b.delThumb.load(ThumbCache.model(t)) { crossfade(true) }
        b.delTitle.text = t.title
        b.delMeta.text = listOfNotNull(t.fileSize.takeIf { it > 0 }?.let { Formats.bytes(it) }, t.savedPath)
            .joinToString(" · ")
        b.delPhone.text = t.fileSize.takeIf { it > 0 }?.let { str(R.string.del_s_telefona_razmer, Formats.bytes(it)) }
            ?: str(R.string.del_s_telefona)

        b.delPhone.setOnClickListener {
            val ctx = requireContext().applicationContext
            dismissAllowingStateLoss()
            TaskOps.deleteTasks(ctx, listOf(t))
        }
        b.delList.setOnClickListener {
            val ctx = requireContext().applicationContext
            val host = activity as? MainActivity
            DownloadRepo.remove(t.id)
            dismissAllowingStateLoss()
            host?.snack(str(R.string.del_ubrano_fayl_ostalsya))
                ?: android.widget.Toast.makeText(ctx, str(R.string.del_ubrano_fayl_ostalsya), android.widget.Toast.LENGTH_SHORT).show()
        }
        b.delCancel.setOnClickListener { dismissAllowingStateLoss() }
    }

    override fun onDismiss(dialog: DialogInterface) {
        if (restoreOnDismiss) (activity as? MainActivity)?.finishSwipeDelete()
        super.onDismiss(dialog)
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

    companion object {
        private const val ARG_ID = "id"
        private const val ARG_RESTORE_ON_DISMISS = "restore_on_dismiss"

        fun newInstance(taskId: String) = DeleteConfirmSheet().apply {
            arguments = Bundle().apply { putString(ARG_ID, taskId) }
        }

        /** Шторка после свайпа: при закрытии строку нужно вернуть в список. */
        fun newInstanceSwiped(t: DownloadTask): DeleteConfirmSheet = DeleteConfirmSheet().apply {
            arguments = Bundle().apply {
                putString(ARG_ID, t.id)
                putBoolean(ARG_RESTORE_ON_DISMISS, true)
            }
        }
    }
}

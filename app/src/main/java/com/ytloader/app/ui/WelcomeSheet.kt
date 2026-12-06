package com.ytloader.app.ui

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.ytloader.app.Prefs
import com.ytloader.app.R
import com.ytloader.app.databinding.SheetWelcomeBinding

/**
 * Короткий онбординг с тремя прямыми действиями вместо длинного диалога (X-12).
 */
class WelcomeSheet : BottomSheetDialogFragment() {

    private var _b: SheetWelcomeBinding? = null
    private val b get() = _b!!

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetWelcomeBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        EdgeToEdgeHelper.applyPaddingInsets(view, bottom = true)
        b.welcomePasteBtn.setOnClickListener {
            Prefs.onboarded = true
            dismissAllowingStateLoss()
            (activity as? MainActivity)?.pasteFromClipboard()
        }
        b.welcomeSearchBtn.setOnClickListener {
            Prefs.onboarded = true
            dismissAllowingStateLoss()
            (activity as? MainActivity)?.let { act ->
                act.openTab(R.id.nav_home)
                act.b.urlInput.requestFocus()
            }
        }
        b.welcomeFileBtn.setOnClickListener {
            Prefs.onboarded = true
            dismissAllowingStateLoss()
            (activity as? MainActivity)?.launchLocalPicker()
        }
    }

    override fun onDismiss(dialog: DialogInterface) {
        Prefs.onboarded = true
        super.onDismiss(dialog)
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }
}

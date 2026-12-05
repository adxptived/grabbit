package com.ytloader.app.ui

import android.app.Dialog
import android.os.Bundle
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.activityViewModels
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.ytloader.app.MediaInfo
import com.ytloader.app.R
import com.ytloader.app.SubTrack
import com.ytloader.app.str

/**
 * Выбор одной или нескольких дорожек субтитров (.srt / .txt) с сохранением состояния (U-10, N-17).
 */
class SubtitlesPickerDialogFragment : DialogFragment() {

    private val vm: MainViewModel by activityViewModels()
    private var checked: BooleanArray = BooleanArray(0)

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val loaded = (vm.screen.value as? MainViewModel.Screen.Loaded)?.info
            ?: (activity as? MainActivity)?.info
        val tracks = loaded?.subtitles.orEmpty()
        checked = savedInstanceState?.getBooleanArray(KEY_CHECKED)?.takeIf { it.size == tracks.size }
            ?: BooleanArray(tracks.size) { it == 0 }

        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(str(R.string.subs_title))
            .setMultiChoiceItems(tracks.map { it.name }.toTypedArray(), checked) { _, which, isChecked ->
                if (which in checked.indices) checked[which] = isChecked
            }
            .setPositiveButton(str(R.string.subs_srt)) { _, _ -> enqueueSelected(loaded, tracks, "subs") }
            .setNeutralButton(str(R.string.subs_txt)) { _, _ -> enqueueSelected(loaded, tracks, "text") }
            .setNegativeButton(str(R.string.dl_otmena), null)
            .create()
    }

    private fun enqueueSelected(info: MediaInfo?, tracks: List<SubTrack>, job: String) {
        val act = activity as? MainActivity ?: return
        if (info == null) return
        val picked = tracks.filterIndexed { index, _ -> checked.getOrElse(index) { false } }
            .ifEmpty { listOfNotNull(tracks.firstOrNull()) }
        act.addSubsTasks(info, picked, job)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBooleanArray(KEY_CHECKED, checked)
    }

    companion object {
        private const val KEY_CHECKED = "checked"
    }
}

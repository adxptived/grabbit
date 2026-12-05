package com.ytloader.app.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.ytloader.app.DownloadRepo
import com.ytloader.app.Status
import com.ytloader.app.TaskOps
import com.ytloader.app.databinding.SheetTaskBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Планшетная правая панель подробностей загрузки (>=840dp Master-Detail, Фаза 6 P3). */
class TaskDetailFragment : Fragment() {

    private var _b: SheetTaskBinding? = null
    private val b get() = _b!!
    private val taskId get() = requireArguments().getString(ARG_ID)
    private val binder = TaskDetailBinder(this, { taskId }) {
        val host = activity
        if (host is MainActivity) host.clearDownloadsDetail() else host?.finish()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetTaskBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        b.taskDragHandle.visibility = View.GONE
        b.logsBtn.setOnClickListener { startActivity(Intent(requireContext(), LogsActivity::class.java)) }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DownloadRepo.tasks.map { l -> l.find { it.id == taskId } }.distinctUntilChanged().collect { binder.bind(b) }
                }
                launch {
                    TaskOps.busyEngineUpdate.collect { if (_b != null) { binder.clearFixCache(); binder.bind(b) } }
                }
                launch {
                    TaskOps.events.collect { ev ->
                        if (_b != null && ev is TaskOps.Event.EngineUpdated && ev.taskId == taskId) {
                            binder.clearFixCache()
                            binder.bind(b)
                        }
                    }
                }
                launch {
                    while (true) {
                        delay(1000)
                        val t = taskId?.let { DownloadRepo.get(it) } ?: continue
                        if (t.status == Status.RUNNING || t.status == Status.QUEUED) binder.bind(b)
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        binder.reset()
        _b = null
        super.onDestroyView()
    }

    companion object {
        private const val ARG_ID = "id"

        fun newInstance(id: String) = TaskDetailFragment().apply { arguments = bundleOf(ARG_ID to id) }
    }
}

package com.ytloader.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.datepicker.CalendarConstraints
import com.google.android.material.datepicker.DateValidatorPointForward
import com.google.android.material.datepicker.MaterialDatePicker
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.R
import com.ytloader.app.ScheduleConditionSpec
import com.ytloader.app.Scheduler
import com.ytloader.app.Status
import com.ytloader.app.databinding.SheetScheduleBinding
import com.ytloader.app.str
import java.util.Calendar
import java.util.TimeZone

/**
 * Расписание с датой и временем, понятной строкой «Завтра, 02:00» и переносом
 * существующих запланированных задач (X-05, U-10).
 */
class SchedulePickerDialogFragment : BottomSheetDialogFragment() {

    private var _b: SheetScheduleBinding? = null
    private val b get() = _b!!
    private var selectedAt: Long = 0L
    private var condWifi: Boolean = false
    private var condCharging: Boolean = false
    private var winStart: Int = -1
    private var winEnd: Int = -1

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetScheduleBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        EdgeToEdgeHelper.applyPaddingInsets(view, bottom = true)
        val taskId = arguments?.getString(ARG_TASK_ID)
        restoreSelection(taskId, savedInstanceState)
        setupConditionViews()
        updatePreview()
        setupExactAlarmHint()
        setupPresetButtons(taskId)
    }

    private fun restoreSelection(taskId: String?, savedInstanceState: Bundle?) {
        val existingTask = taskId?.let { DownloadRepo.get(it) }
        selectedAt = savedInstanceState?.getLong(KEY_AT, 0L)?.takeIf { it > 0L }
            ?: arguments?.getLong(ARG_INITIAL_AT, 0L)?.takeIf { it > 0L }
            ?: nextTomorrowNight()
        condWifi = savedInstanceState?.getBoolean(KEY_WIFI) ?: (existingTask?.requireWifi == true)
        condCharging = savedInstanceState?.getBoolean(KEY_CHARGING) ?: (existingTask?.requireCharging == true)
        winStart = savedInstanceState?.getInt(KEY_WIN_START) ?: (existingTask?.windowStartHour ?: -1)
        winEnd = savedInstanceState?.getInt(KEY_WIN_END) ?: (existingTask?.windowEndHour ?: -1)
    }

    private fun setupExactAlarmHint() {
        val exactOk = Build.VERSION.SDK_INT < 31 || Scheduler.canExact(requireContext())
        b.schedExactHint.visibility = if (exactOk) View.GONE else View.VISIBLE
        b.schedExactBtn.visibility = if (exactOk) View.GONE else View.VISIBLE
        b.schedExactBtn.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 31) {
                runCatching {
                    val uri = Uri.parse("package:${requireContext().packageName}")
                    startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, uri))
                }
            }
        }
    }

    private fun setupPresetButtons(taskId: String?) {
        b.sched30m.setOnClickListener { selectedAt = System.currentTimeMillis() + 30 * 60_000L; updatePreview() }
        b.sched1h.setOnClickListener { selectedAt = System.currentTimeMillis() + 60 * 60_000L; updatePreview() }
        b.schedTonight.setOnClickListener { selectedAt = nextClockTime(23, 0); updatePreview() }
        b.schedTomorrowNight.setOnClickListener { selectedAt = nextTomorrowNight(); updatePreview() }
        b.schedCustom.setOnClickListener { pickDateThenTime() }
        b.schedConfirm.setOnClickListener { confirmSchedule(taskId) }
    }

    private fun confirmSchedule(taskId: String?) {
        val spec = currentConditionSpec()
        val hasCond = spec.requireWifi || spec.requireCharging || spec.hasWindow
        val targetAt = when {
            selectedAt > 0L -> selectedAt.coerceAtLeast(System.currentTimeMillis() + 60_000L)
            hasCond -> 0L
            else -> System.currentTimeMillis() + 60_000L
        }
        if (taskId != null) rescheduleTask(taskId, targetAt, spec)
        else (activity as? MainActivity)?.enqueueWithConditions(targetAt, spec)
        dismissAllowingStateLoss()
    }

    private fun setupConditionViews() {
        b.schedCondWifi.isChecked = condWifi
        b.schedCondCharging.isChecked = condCharging
        b.schedCondWifi.setOnCheckedChangeListener { _, v -> condWifi = v }
        b.schedCondCharging.setOnCheckedChangeListener { _, v -> condCharging = v }
        val checkedChip = when {
            winStart == 23 && winEnd == 7 -> R.id.schedWinNight
            winStart == 9 && winEnd == 18 -> R.id.schedWinDay
            else -> R.id.schedWinAny
        }
        b.schedWindowGroup.check(checkedChip)
        b.schedWindowGroup.setOnCheckedStateChangeListener { _, ids ->
            when (ids.firstOrNull()) {
                R.id.schedWinNight -> { winStart = 23; winEnd = 7 }
                R.id.schedWinDay -> { winStart = 9; winEnd = 18 }
                else -> { winStart = -1; winEnd = -1 }
            }
        }
    }

    private fun currentConditionSpec(): ScheduleConditionSpec = ScheduleConditionSpec(
        requireWifi = condWifi,
        requireCharging = condCharging,
        windowStartHour = winStart,
        windowEndHour = winEnd,
    )

    private fun rescheduleTask(taskId: String, targetAt: Long, spec: ScheduleConditionSpec) {
        val whenText = Scheduler.timeText(targetAt)
        DownloadRepo.update(taskId) {
            it.copy(
                status = Status.QUEUED,
                startAt = targetAt,
                requireWifi = spec.requireWifi,
                requireCharging = spec.requireCharging,
                windowStartHour = spec.windowStartHour,
                windowEndHour = spec.windowEndHour,
                message = if (targetAt > 0L) str(R.string.sched_nachnetsya, whenText) else str(R.string.dl_v_ocheredi),
            )
        }
        val app = requireContext().applicationContext
        Scheduler.arm(app)
        if (targetAt <= System.currentTimeMillis()) DownloadService.start(app)
        (activity as? MainActivity)?.let {
            it.snack(str(R.string.sched_rescheduled, whenText))
            it.notifCoordinator.requestIfNeeded(explicitSchedule = targetAt > System.currentTimeMillis())
        }
    }

    private fun pickDateThenTime() {
        val fm = parentFragmentManager
        if (fm.isStateSaved || fm.findFragmentByTag("sched_date") != null) return
        val constraints = CalendarConstraints.Builder()
            .setValidator(DateValidatorPointForward.now())
            .build()
        val datePicker = MaterialDatePicker.Builder.datePicker()
            .setTitleText(str(R.string.sched_kogda_nachat))
            .setSelection(selectedAt)
            .setCalendarConstraints(constraints)
            .build()
        datePicker.addOnPositiveButtonClickListener { utcMillis ->
            if (!isAdded || parentFragmentManager.isStateSaved || parentFragmentManager.findFragmentByTag("sched_time") != null) {
                return@addOnPositiveButtonClickListener
            }
            val utcCal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = utcMillis }
            val current = Calendar.getInstance().apply { timeInMillis = selectedAt }
            val timePicker = MaterialTimePicker.Builder()
                .setTimeFormat(TimeFormat.CLOCK_24H)
                .setHour(current.get(Calendar.HOUR_OF_DAY))
                .setMinute(current.get(Calendar.MINUTE))
                .setTitleText(str(R.string.sched_kogda_nachat))
                .build()
            timePicker.addOnPositiveButtonClickListener {
                val chosen = Calendar.getInstance().apply {
                    set(utcCal.get(Calendar.YEAR), utcCal.get(Calendar.MONTH), utcCal.get(Calendar.DAY_OF_MONTH))
                    set(Calendar.HOUR_OF_DAY, timePicker.hour)
                    set(Calendar.MINUTE, timePicker.minute)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
                selectedAt = chosen.coerceAtLeast(System.currentTimeMillis() + 60_000L)
                updatePreview()
            }
            timePicker.show(parentFragmentManager, "sched_time")
        }
        datePicker.show(fm, "sched_date")
    }

    private fun nextClockTime(hour: Int, minute: Int): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, minute)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        if (timeInMillis <= System.currentTimeMillis() + 60_000L) add(Calendar.DAY_OF_MONTH, 1)
    }.timeInMillis

    private fun nextTomorrowNight(): Long = Calendar.getInstance().apply {
        add(Calendar.DAY_OF_MONTH, 1)
        set(Calendar.HOUR_OF_DAY, 2)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun updatePreview() {
        _b?.schedPreview?.text = str(R.string.sched_preview, Scheduler.timeText(selectedAt))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(KEY_AT, selectedAt)
        outState.putBoolean(KEY_WIFI, condWifi)
        outState.putBoolean(KEY_CHARGING, condCharging)
        outState.putInt(KEY_WIN_START, winStart)
        outState.putInt(KEY_WIN_END, winEnd)
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

    companion object {
        private const val ARG_TASK_ID = "task_id"
        private const val ARG_INITIAL_AT = "initial_at"
        private const val KEY_AT = "selected_at"
        private const val KEY_WIFI = "cond_wifi"
        private const val KEY_CHARGING = "cond_charging"
        private const val KEY_WIN_START = "win_start"
        private const val KEY_WIN_END = "win_end"

        fun newInstance(taskId: String? = null, initialAt: Long = 0L) = SchedulePickerDialogFragment().apply {
            arguments = Bundle().apply {
                if (taskId != null) putString(ARG_TASK_ID, taskId)
                putLong(ARG_INITIAL_AT, initialAt)
            }
        }
    }
}

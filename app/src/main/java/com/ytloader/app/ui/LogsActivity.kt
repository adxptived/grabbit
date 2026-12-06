package com.ytloader.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.ytloader.app.AppLog
import com.ytloader.app.R
import com.ytloader.app.databinding.ActivityLogsBinding
import com.ytloader.app.databinding.ItemLogEntryBinding
import com.ytloader.app.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Просмотр логов (P-19, X-13, U-17, U-21): разбор и фильтрация на Dispatchers.Default,
 * список с раскрываемыми записями, фильтр по уровням и тегам, «Копировать видимое» / «Экспортировать всё».
 */
class LogsActivity : AppCompatActivity() {

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        if (!Motion.reduced(this)) overridePendingTransition(R.anim.hold, R.anim.slide_out_right)
    }

    private lateinit var b: ActivityLogsBinding
    private lateinit var adapter: LogAdapter
    private var parsedEntries: List<LogParser.Entry> = emptyList()
    private var visibleEntries: List<LogParser.Entry> = emptyList()
    private var selectedTag: String? = null
    private var searchQuery: String = ""
    private var filterJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        EdgeToEdgeHelper.enable(this)
        super.onCreate(savedInstanceState)
        b = ActivityLogsBinding.inflate(layoutInflater)
        setContentView(b.root)
        EdgeToEdgeHelper.applyPaddingInsets(b.logsRoot, top = true, horizontal = true)
        EdgeToEdgeHelper.applyPaddingInsets(b.logList, bottom = true, includeIme = true)

        adapter = LogAdapter()
        b.logList.layoutManager = LinearLayoutManager(this)
        b.logList.adapter = adapter

        b.toolbar.setNavigationOnClickListener { finish() }
        b.toolbar.setOnMenuItemClickListener {
            when (it.itemId) {
                R.id.action_refresh -> load()
                R.id.action_copy -> copyVisible()
                R.id.action_share -> exportAll()
                R.id.action_report -> ReportShare.share(this)
                R.id.action_clear -> confirmClear()
            }
            true
        }
        b.filterGroup.setOnCheckedStateChangeListener { _, _ -> applyFilters() }
        b.logSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
            override fun afterTextChanged(e: Editable?) {
                searchQuery = e?.toString()?.trim().orEmpty()
                applyFilters()
            }
        })
        load()
    }

    private fun load() {
        filterJob?.cancel()
        lifecycleScope.launch {
            val entries = withContext(Dispatchers.IO) {
                val raw = AppLog.read()
                withContext(Dispatchers.Default) { LogParser.parse(raw) }
            }
            parsedEntries = entries
            rebuildTagChips(entries)
            applyFilters()
        }
    }

    private fun rebuildTagChips(entries: List<LogParser.Entry>) {
        val tags = entries.map { it.tag }.distinct()
        b.tagGroup.setOnCheckedStateChangeListener(null)
        b.tagGroup.removeAllViews()
        if (tags.size <= 1) {
            b.tagScroll.visibility = View.GONE
            selectedTag = null
            return
        }
        b.tagScroll.visibility = View.VISIBLE
        val inflater = LayoutInflater.from(b.tagGroup.context)
        fun addTagChip(tag: String?, label: String) {
            val chip = (inflater.inflate(R.layout.chip_pill, b.tagGroup, false) as Chip).apply {
                id = View.generateViewId()
                text = label
                this.tag = tag
                isCheckable = true
                isChecked = selectedTag == tag
            }
            b.tagGroup.addView(chip)
        }
        addTagChip(null, str(R.string.logs_tag_all))
        tags.forEach { t -> addTagChip(t, t) }
        b.tagGroup.setOnCheckedStateChangeListener { group, ids ->
            selectedTag = ids.firstOrNull()?.let { group.findViewById<Chip>(it)?.tag as? String }
            applyFilters()
        }
    }

    private fun applyFilters() {
        filterJob?.cancel()
        val levelFilter = when (b.filterGroup.checkedChipId) {
            R.id.filterErrors -> LogParser.LevelFilter.ERROR_ONLY
            R.id.filterWarn -> LogParser.LevelFilter.WARN_OR_ERROR
            else -> LogParser.LevelFilter.ALL
        }
        val snapshot = parsedEntries
        val tag = selectedTag
        val q = searchQuery
        filterJob = lifecycleScope.launch {
            val filtered = withContext(Dispatchers.Default) {
                LogParser.filter(snapshot, levelFilter, tag, q)
            }
            visibleEntries = filtered
            adapter.submitList(filtered) {
                if (b.autoScrollChip.isChecked && filtered.isNotEmpty()) {
                    b.logList.scrollToPosition(filtered.lastIndex)
                }
            }
            b.logEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
            if (filtered.isEmpty()) {
                b.logEmpty.text = str(
                    if (levelFilter != LogParser.LevelFilter.ALL) R.string.logs_oshibok_net else R.string.logs_log_pust,
                )
            }
        }
    }

    private fun copyVisible() {
        if (visibleEntries.isEmpty()) {
            Toast.makeText(this, str(R.string.logs_log_pust), Toast.LENGTH_SHORT).show()
            return
        }
        val text = LogParser.formatVisible(visibleEntries)
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("logs", text))
        Toast.makeText(this, str(R.string.logs_logi_skopirovany), Toast.LENGTH_SHORT).show()
    }

    private fun exportAll() {
        lifecycleScope.launch {
            val f = withContext(Dispatchers.IO) { AppLog.export() }
            if (isFinishing || isDestroyed) return@launch
            if (f == null || f.length() == 0L) {
                Toast.makeText(this@LogsActivity, str(R.string.logs_log_pust), Toast.LENGTH_SHORT).show()
                return@launch
            }
            runCatching {
                val uri = FileProvider.getUriForFile(this@LogsActivity, "$packageName.files", f)
                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_SUBJECT, str(R.string.logs_grabbit_logi))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(Intent.createChooser(send, str(R.string.logs_otpravit_logi)))
            }.onFailure {
                Toast.makeText(this@LogsActivity, str(R.string.report_ne_udalos), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun confirmClear() {
        MaterialAlertDialogBuilder(this)
            .setTitle(str(R.string.logs_ochistit_logi))
            .setPositiveButton(str(R.string.home_ochistit)) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { AppLog.clear() }
                    load()
                }
            }
            .setNegativeButton(str(R.string.dl_otmena), null)
            .show()
    }

    private class LogAdapter : ListAdapter<LogParser.Entry, LogAdapter.VH>(DIFF) {

        class VH(val b: ItemLogEntryBinding) : RecyclerView.ViewHolder(b.root)

        private val expandedIds = HashSet<Int>()

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(ItemLogEntryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(h: VH, position: Int) {
            val e = getItem(position)
            val ctx = h.b.root.context
            h.b.logLevel.text = e.level.toString()
            h.b.logTag.text = e.tag
            h.b.logTime.text = e.time
            h.b.logMessage.text = e.message

            val msgColor = when (e.level) {
                'E' -> ContextCompat.getColor(ctx, R.color.c_error)
                'W' -> ContextCompat.getColor(ctx, R.color.c_warning)
                else -> ContextCompat.getColor(ctx, R.color.c_on_surface)
            }
            h.b.logLevel.setTextColor(msgColor)
            h.b.logMessage.setTextColor(msgColor)

            val expanded = e.id in expandedIds
            h.b.logMessage.maxLines = if (expanded) Int.MAX_VALUE else 3
            h.b.logDetails.text = e.details
            h.b.logDetails.visibility = if (expanded && e.details.isNotEmpty()) View.VISIBLE else View.GONE

            h.b.root.setOnClickListener {
                if (e.details.isEmpty() && e.message.length < 100) return@setOnClickListener
                if (!expandedIds.add(e.id)) expandedIds.remove(e.id)
                val pos = h.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) notifyItemChanged(pos)
            }
        }

        private companion object {
            val DIFF = object : DiffUtil.ItemCallback<LogParser.Entry>() {
                override fun areItemsTheSame(a: LogParser.Entry, b: LogParser.Entry) = a.id == b.id
                override fun areContentsTheSame(a: LogParser.Entry, b: LogParser.Entry) = a == b
            }
        }
    }
}

internal object LogParser {

    enum class LevelFilter { ALL, WARN_OR_ERROR, ERROR_ONLY }

    data class Entry(
        val id: Int,
        val time: String,
        val level: Char,
        val tag: String,
        val message: String,
        val details: String,
    )

    private val HEADER_RE = Regex("^(\\d\\d\\.\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3}) ([DIWE])/([^:]+):\\s?(.*)$")

    fun parse(raw: String): List<Entry> {
        if (raw.isBlank()) return emptyList()
        val out = ArrayList<Entry>()
        var curTime = ""
        var curLevel = 'I'
        var curTag = "App"
        var curMsg = ""
        val extra = StringBuilder()
        var hasEntry = false

        fun flush() {
            if (!hasEntry) return
            out += Entry(out.size, curTime, curLevel, curTag, curMsg, extra.toString().trimEnd())
            extra.setLength(0)
        }

        raw.lineSequence().forEach { line ->
            val m = HEADER_RE.matchEntire(line)
            when {
                m != null -> {
                    flush()
                    curTime = m.groupValues[1]
                    curLevel = m.groupValues[2].firstOrNull() ?: 'I'
                    curTag = m.groupValues[3]
                    curMsg = m.groupValues[4]
                    hasEntry = true
                }
                line.isNotBlank() && !hasEntry -> {
                    curTime = ""
                    curLevel = 'I'
                    curTag = "Log"
                    curMsg = line
                    hasEntry = true
                }
                line.isNotBlank() -> {
                    if (extra.isNotEmpty()) extra.append('\n')
                    extra.append(line)
                }
            }
        }
        flush()
        return out
    }

    fun filter(
        entries: List<Entry>,
        levelFilter: LevelFilter,
        tag: String?,
        query: String,
    ): List<Entry> = entries.filter { e ->
        val matchesLevel = when (levelFilter) {
            LevelFilter.ALL -> true
            LevelFilter.WARN_OR_ERROR -> e.level == 'W' || e.level == 'E'
            LevelFilter.ERROR_ONLY -> e.level == 'E'
        }
        val matchesTag = tag == null || e.tag == tag
        val matchesQuery = query.isEmpty() ||
            e.message.contains(query, ignoreCase = true) ||
            e.tag.contains(query, ignoreCase = true) ||
            e.details.contains(query, ignoreCase = true) ||
            e.time.contains(query, ignoreCase = true)
        matchesLevel && matchesTag && matchesQuery
    }

    fun formatVisible(entries: List<Entry>, maxChars: Int = 60_000): String {
        val sb = StringBuilder()
        for (e in entries) {
            if (e.time.isNotEmpty()) {
                sb.append(e.time).append(' ').append(e.level).append('/').append(e.tag).append(": ")
            }
            sb.append(e.message)
            if (e.details.isNotEmpty()) sb.append('\n').append(e.details)
            sb.append('\n')
        }
        return if (sb.length <= maxChars) sb.toString() else sb.substring(sb.length - maxChars)
    }
}

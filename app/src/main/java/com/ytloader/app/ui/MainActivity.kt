package com.ytloader.app.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import coil.load
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.ytloader.app.AppLog
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.Engine
import com.ytloader.app.Formats
import com.ytloader.app.InfoFetcher
import com.ytloader.app.MediaInfo
import com.ytloader.app.QualityOption
import com.ytloader.app.R
import com.ytloader.app.Status
import com.ytloader.app.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private var info: MediaInfo? = null
    private var options: List<QualityOption> = emptyList()
    private var entriesAdapter: EntriesAdapter? = null
    private var fetchJob: Job? = null
    private lateinit var tasksAdapter: TasksAdapter

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.toolbar.setOnMenuItemClickListener {
            when (it.itemId) {
                R.id.action_settings -> startActivity(Intent(this, SettingsActivity::class.java))
                R.id.action_logs -> startActivity(Intent(this, LogsActivity::class.java))
            }
            true
        }

        b.urlLayout.setEndIconOnClickListener { pasteFromClipboard() }
        b.urlInput.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_GO) { fetch(); true } else false
        }
        b.fetchBtn.setOnClickListener { fetch() }
        b.downloadBtn.setOnClickListener { enqueue() }
        b.clearBtn.setOnClickListener { DownloadRepo.clearFinished() }
        b.selectAllBtn.setOnClickListener {
            val adapter = entriesAdapter ?: return@setOnClickListener
            val allChecked = info?.entries?.all { it.checked } == true
            adapter.setAll(!allChecked)
        }
        b.qualityGroup.setOnCheckedStateChangeListener { _, _ -> updateQualityHint() }

        b.entriesList.layoutManager = LinearLayoutManager(this)
        tasksAdapter = TasksAdapter(onAction = ::onTaskAction, onClick = ::onTaskClick, onLongClick = ::onTaskLongClick)
        b.tasksList.layoutManager = LinearLayoutManager(this)
        b.tasksList.itemAnimator = null
        b.tasksList.adapter = tasksAdapter

        observe()
        askNotificationPermission()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun observe() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DownloadRepo.tasks.collect { list ->
                        tasksAdapter.submitList(list.reversed())
                        b.emptyText.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                        val active = list.count { it.status == Status.RUNNING || it.status == Status.QUEUED }
                        b.downloadsTitle.text = if (active > 0) "Загрузки · активно $active" else "Загрузки"
                        b.clearBtn.visibility = if (list.any { it.status != Status.RUNNING && it.status != Status.QUEUED }) View.VISIBLE else View.GONE
                    }
                }
                launch {
                    Engine.state.collect { s ->
                        b.toolbar.subtitle = when (s) {
                            is Engine.State.Loading -> "Запуск движка…"
                            is Engine.State.Updating -> "Обновление yt-dlp…"
                            is Engine.State.Ready -> if (s.version.isNotEmpty()) "yt-dlp ${s.version}" else null
                            is Engine.State.Failed -> "Ошибка движка — см. логи"
                        }
                    }
                }
            }
        }
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    // ---------- Ввод ссылки ----------

    private fun handleIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val url = extractUrl(intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()) ?: return
        b.urlInput.setText(url)
        intent.action = null
        fetch()
    }

    private fun extractUrl(text: String): String? = Regex("https?://\\S+").find(text)?.value?.trimEnd(')', ']', '.', ',')

    private fun pasteFromClipboard() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        val url = extractUrl(text)
        if (url == null) {
            snack("В буфере обмена нет ссылки")
        } else {
            b.urlInput.setText(url)
            fetch()
        }
    }

    // ---------- Получение информации ----------

    private fun fetch() {
        val url = extractUrl(b.urlInput.text?.toString().orEmpty())
        if (url == null) {
            b.urlLayout.error = "Вставьте ссылку, начинающуюся с http"
            return
        }
        b.urlLayout.error = null
        hideKeyboard()
        fetchJob?.cancel()

        b.infoCard.visibility = View.GONE
        b.fetchProgress.visibility = View.VISIBLE
        b.fetchBtn.isEnabled = false
        showStatus(if (Engine.state.value is Engine.State.Ready) "Ищу видео…" else "Жду запуска движка…")

        fetchJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    Engine.awaitReady()
                    InfoFetcher.fetch(url)
                }
            }
            b.fetchProgress.visibility = View.GONE
            b.fetchBtn.isEnabled = true
            result.onSuccess { showInfo(it); showStatus(null) }
                .onFailure {
                    AppLog.e("Info", "Не удалось получить информацию: $url", it)
                    showStatus(DownloadService.humanError(it.message ?: it.toString()) + "\nПодробности — в логах.")
                }
        }
    }

    private fun showInfo(i: MediaInfo) {
        info = i
        b.infoCard.visibility = View.VISIBLE
        b.thumb.load(i.thumbnail) { crossfade(true) }
        b.titleText.text = i.title

        b.platformBadge.text = i.platform
        b.platformBadge.backgroundTintList = android.content.res.ColorStateList.valueOf(
            ContextCompat.getColor(this, when (i.platform) {
                "Twitch" -> R.color.twitch
                "YouTube" -> R.color.youtube
                else -> R.color.badge_bg
            })
        )
        val dur = when {
            i.isLive -> "● LIVE"
            i.isPlaylist -> "${i.entries.size} видео"
            else -> formatDuration(i.duration)
        }
        b.durationBadge.text = dur
        b.durationBadge.visibility = if (dur.isEmpty()) View.GONE else View.VISIBLE

        b.metaText.text = listOfNotNull(
            i.uploader,
            i.views.takeIf { it > 0 }?.let { formatViews(it) },
            i.uploadDate?.takeIf { it.length == 8 }?.let { "${it.substring(6, 8)}.${it.substring(4, 6)}.${it.substring(0, 4)}" },
        ).joinToString(" · ")

        options = if (i.isPlaylist) Formats.presets() else Formats.forVideo(i)
        b.qualityGroup.removeAllViews()
        options.forEachIndexed { idx, o ->
            val chip = Chip(this, null, com.google.android.material.R.attr.chipStyle).apply {
                id = View.generateViewId()
                text = o.label
                isCheckable = true
                tag = idx
                setEnsureMinTouchTargetSize(false)
            }
            b.qualityGroup.addView(chip)
        }
        (b.qualityGroup.getChildAt(Formats.defaultIndex(options)) as? Chip)?.isChecked = true
        updateQualityHint()

        if (i.isPlaylist && i.entries.isNotEmpty()) {
            b.entriesSection.visibility = View.VISIBLE
            entriesAdapter = EntriesAdapter(i.entries) { updateDownloadButton() }
            b.entriesList.adapter = entriesAdapter
        } else {
            b.entriesSection.visibility = View.GONE
            entriesAdapter = null
        }
        if (i.isLive) showStatus("Это прямой эфир. Скачается с текущего момента — лучше дождаться записи (VOD).")
        updateDownloadButton()
    }

    private fun selectedOption(): QualityOption? {
        val chip = b.qualityGroup.findViewById<Chip>(b.qualityGroup.checkedChipId) ?: return null
        return options.getOrNull(chip.tag as Int)
    }

    private fun updateQualityHint() {
        b.qualityHint.text = selectedOption()?.sub.orEmpty()
    }

    private fun updateDownloadButton() {
        val i = info ?: return
        if (i.isPlaylist) {
            val n = i.entries.count { it.checked }
            b.entriesTitle.text = "Эпизоды · выбрано $n из ${i.entries.size}"
            b.selectAllBtn.text = if (i.entries.all { it.checked }) "Снять все" else "Выбрать все"
            b.downloadBtn.text = if (n > 0) "Скачать ($n)" else "Ничего не выбрано"
            b.downloadBtn.isEnabled = n > 0
        } else {
            b.downloadBtn.text = "Скачать"
            b.downloadBtn.isEnabled = true
        }
    }

    // ---------- Загрузка ----------

    private fun enqueue() {
        val i = info ?: return
        val o = selectedOption() ?: run { snack("Выберите качество"); return }
        val quality = if (o.audioOnly) "Звук ${o.sub.substringBefore(" ·")}" else o.label
        val tasks = if (i.isPlaylist) {
            i.entries.filter { it.checked }.map { e ->
                DownloadTask(
                    url = e.url, title = e.title, thumbnail = e.thumbnail ?: i.thumbnail,
                    platform = i.platform, quality = quality, selector = o.selector, audioOnly = o.audioOnly
                )
            }
        } else listOf(
            DownloadTask(
                url = i.url, title = i.title, thumbnail = i.thumbnail,
                platform = i.platform, quality = quality, selector = o.selector, audioOnly = o.audioOnly
            )
        )
        if (tasks.isEmpty()) return
        DownloadRepo.add(tasks)
        DownloadService.start(this)
        snack(if (tasks.size == 1) "Загрузка началась" else "В очередь добавлено: ${tasks.size}")
        b.scroll.post { b.scroll.smoothScrollTo(0, b.downloadsHeader.top) }
    }

    private fun onTaskAction(t: DownloadTask) {
        when (t.status) {
            Status.QUEUED, Status.RUNNING -> DownloadRepo.cancel(t.id)
            Status.DONE -> openFile(t)
            Status.ERROR, Status.CANCELED -> {
                DownloadRepo.retry(t.id)
                DownloadService.start(this)
            }
        }
    }

    private fun onTaskClick(t: DownloadTask) {
        when (t.status) {
            Status.DONE -> openFile(t)
            Status.ERROR -> MaterialAlertDialogBuilder(this)
                .setTitle("Ошибка загрузки")
                .setMessage("${t.message}\n\n${t.error.orEmpty().take(1500)}")
                .setPositiveButton("Повторить") { _, _ -> onTaskAction(t) }
                .setNeutralButton("Логи") { _, _ -> startActivity(Intent(this, LogsActivity::class.java)) }
                .setNegativeButton("Закрыть", null)
                .show()
            else -> {}
        }
    }

    private fun onTaskLongClick(t: DownloadTask) {
        val items = buildList {
            if (t.status == Status.DONE) add("Открыть" to { openFile(t) })
            if (t.status == Status.DONE) add("Поделиться" to { shareFile(t) })
            add("Скопировать ссылку" to {
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText("url", t.url))
                snack("Ссылка скопирована")
            })
            add("Убрать из списка" to { DownloadRepo.remove(t.id) })
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(t.title)
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .show()
    }

    private fun openFile(t: DownloadTask) {
        val uri = t.resultUri ?: return
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), t.mime ?: "video/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (e: ActivityNotFoundException) {
            snack("Нет приложения для открытия. Файл: ${t.savedPath}")
        }
    }

    private fun shareFile(t: DownloadTask) {
        val uri = t.resultUri ?: return
        val send = Intent(Intent.ACTION_SEND).setType(t.mime ?: "video/*")
            .putExtra(Intent.EXTRA_STREAM, Uri.parse(uri))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Поделиться"))
    }

    // ---------- Помощники ----------

    private fun showStatus(text: String?) {
        b.statusText.text = text
        b.statusText.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    private fun snack(text: String) = Snackbar.make(b.root, text, Snackbar.LENGTH_SHORT).show()

    private fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(b.urlInput.windowToken, 0)
        b.urlInput.clearFocus()
    }

    private fun formatViews(v: Long): String = when {
        v >= 1_000_000_000 -> "%.1f млрд просмотров".format(v / 1e9)
        v >= 1_000_000 -> "%.1f млн просмотров".format(v / 1e6)
        v >= 1_000 -> "%.0f тыс. просмотров".format(v / 1e3)
        else -> "$v просмотров"
    }
}

package com.ytloader.app.ui

import android.Manifest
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
import androidx.appcompat.widget.PopupMenu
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
import com.ytloader.app.Prefs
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
        b.clearBtn.setOnClickListener { showListMenu(it) }
        b.filterGroup.setOnCheckedStateChangeListener { _, _ -> renderTasks(DownloadRepo.tasks.value) }
        b.statusPanel.setOnClickListener { b.scroll.smoothScrollTo(0, b.downloadsHeader.top) }
        b.panelCancelBtn.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Отменить все загрузки?")
                .setPositiveButton("Отменить всё") { _, _ -> DownloadRepo.cancelAll() }
                .setNegativeButton("Нет", null)
                .show()
        }
        b.selectAllBtn.setOnClickListener {
            val adapter = entriesAdapter ?: return@setOnClickListener
            val allChecked = info?.entries?.all { it.checked } == true
            adapter.setAll(!allChecked)
        }
        b.qualityGroup.setOnCheckedStateChangeListener { _, _ -> updateQualityHint() }

        b.entriesList.layoutManager = LinearLayoutManager(this)
        tasksAdapter = TasksAdapter(
            onPrimary = { TaskActions.primary(this, it) },
            onSecondary = ::onTaskSecondary,
            onClick = { TaskSheet.newInstance(it.id).show(supportFragmentManager, "task") },
        )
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
                        renderTasks(list)
                        renderPanel(list)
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

    private fun onTaskSecondary(t: DownloadTask, anchor: View) {
        if (t.isActive || t.status == Status.PAUSED) {
            DownloadRepo.cancel(t.id)
            return
        }
        val pm = PopupMenu(this, anchor)
        val m = pm.menu
        if (t.status == Status.DONE) {
            m.add(0, 1, 0, "Открыть")
            m.add(0, 2, 0, "Поделиться")
        }
        m.add(0, 3, 0, "Подробнее")
        m.add(0, 4, 0, "Скопировать ссылку")
        m.add(0, 5, 0, "Скачать снова")
        m.add(0, 6, 0, "Убрать из списка")
        if (t.status == Status.DONE) m.add(0, 7, 0, "Удалить файл с телефона")
        pm.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> TaskActions.open(this, t)
                2 -> TaskActions.share(this, t)
                3 -> TaskSheet.newInstance(t.id).show(supportFragmentManager, "task")
                4 -> TaskActions.copyLink(this, t)
                5 -> {
                    DownloadRepo.add(listOf(t.copy(
                        id = java.util.UUID.randomUUID().toString(), status = Status.QUEUED, stage = com.ytloader.app.Stage.WAITING,
                        progress = 0f, partProgress = 0f, part = 0, message = "В очереди", error = null,
                        createdAt = System.currentTimeMillis(), startedAt = 0, finishedAt = 0,
                        resultUri = null, savedPath = null, fileSize = 0, downloaded = 0, total = 0,
                    )))
                    DownloadService.start(this)
                }
                6 -> DownloadRepo.remove(t.id)
                7 -> MaterialAlertDialogBuilder(this)
                    .setTitle("Удалить файл?")
                    .setMessage(t.savedPath)
                    .setPositiveButton("Удалить") { _, _ -> TaskActions.deleteFile(this, t) }
                    .setNegativeButton("Отмена", null)
                    .show()
            }
            true
        }
        pm.show()
    }

    private fun showListMenu(anchor: View) {
        val list = DownloadRepo.tasks.value
        val pm = PopupMenu(this, anchor)
        val m = pm.menu
        if (list.any { it.isActive }) m.add(0, 1, 0, "Поставить всё на паузу")
        if (list.any { it.status == Status.PAUSED }) m.add(0, 2, 0, "Продолжить все")
        if (list.any { it.status == Status.ERROR }) m.add(0, 3, 0, "Повторить с ошибками")
        if (list.any { it.isFinished }) m.add(0, 4, 0, "Очистить завершённые")
        if (list.any { it.isActive || it.status == Status.PAUSED }) m.add(0, 5, 0, "Отменить всё")
        if (m.size() == 0) m.add(0, 0, 0, "Список пуст").isEnabled = false
        pm.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> DownloadRepo.pauseAll()
                2 -> { DownloadRepo.resumeAll(); DownloadService.start(this) }
                3 -> { DownloadRepo.retryFailed(); DownloadService.start(this) }
                4 -> DownloadRepo.clearFinished()
                5 -> DownloadRepo.cancelAll()
            }
            true
        }
        pm.show()
    }

    private fun renderTasks(list: List<DownloadTask>) {
        val active = list.count { it.isActive || it.status == Status.PAUSED }
        val done = list.count { it.status == Status.DONE }
        val failed = list.count { it.status == Status.ERROR || it.status == Status.CANCELED }
        b.fActive.text = if (active > 0) "Активные · $active" else "Активные"
        b.fDone.text = if (done > 0) "Готовые · $done" else "Готовые"
        b.fFailed.text = if (failed > 0) "Ошибки · $failed" else "Ошибки"
        b.filterGroup.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE

        val filtered = when (b.filterGroup.checkedChipId) {
            R.id.fActive -> list.filter { it.isActive || it.status == Status.PAUSED }
            R.id.fDone -> list.filter { it.status == Status.DONE }
            R.id.fFailed -> list.filter { it.status == Status.ERROR || it.status == Status.CANCELED }
            else -> list
        }
        // активные сверху, затем новые
        tasksAdapter.submitList(filtered.sortedWith(compareBy<DownloadTask> { order(it.status) }.thenByDescending { it.createdAt }))
        b.emptyText.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        b.emptyText.text = if (list.isEmpty())
            "Здесь появятся ваши загрузки.\nСовет: в YouTube или Twitch нажмите «Поделиться» → YT Loader"
        else "В этой категории пусто"
    }

    private fun order(s: Status) = when (s) {
        Status.RUNNING -> 0; Status.QUEUED -> 1; Status.PAUSED -> 2; else -> 3
    }

    private fun renderPanel(list: List<DownloadTask>) {
        val running = list.filter { it.status == Status.RUNNING }
        val queued = list.count { it.status == Status.QUEUED }
        val paused = list.count { it.status == Status.PAUSED }
        val active = running.size + queued
        if (active == 0 && paused == 0) {
            b.statusPanel.visibility = View.GONE
            b.downloadsTitle.text = "Загрузки"
            return
        }
        b.statusPanel.visibility = View.VISIBLE
        b.downloadsTitle.text = if (active > 0) "Загрузки · активно $active" else "Загрузки"

        if (active == 0) {
            b.panelTitle.text = "На паузе: $paused"
            b.panelSub.text = "Нажмите «Продолжить», чтобы докачать"
            b.panelPercent.text = ""
            b.panelProgress.setMode(false)
            b.panelProgress.setProgressCompat(list.filter { it.status == Status.PAUSED }.map { it.progress }.average().toInt(), false)
            b.panelPauseBtn.text = "Продолжить"
            b.panelPauseBtn.setIconResource(R.drawable.ic_play)
            b.panelPauseBtn.setOnClickListener { DownloadRepo.resumeAll(); DownloadService.start(this) }
            return
        }

        val avg = if (running.isEmpty()) 0f else running.map { it.progress }.average().toFloat()
        val speed = running.sumOf { it.speedBps }
        val eta = running.maxOfOrNull { it.eta } ?: 0L
        b.panelTitle.text = buildString {
            append(if (running.size == 1) running[0].title.take(40) else "Загружается: ${running.size}")
            if (queued > 0) append(" · ещё $queued")
        }
        b.panelSub.text = when {
            running.isEmpty() -> if (Engine.state.value is Engine.State.Ready) "Запуск…" else "Жду запуска движка…"
            running.size == 1 -> listOfNotNull(
                running[0].stage.title + if (running[0].parts > 1 && running[0].part > 0) " ${running[0].part}/${running[0].parts}" else "",
                DownloadService.speedText(speed).ifEmpty { null },
                DownloadService.etaText(eta).ifEmpty { null }?.let { "осталось ~$it" },
            ).joinToString(" · ")
            else -> listOfNotNull(
                DownloadService.speedText(speed).ifEmpty { null },
                DownloadService.etaText(eta).ifEmpty { null }?.let { "осталось ~$it" },
            ).joinToString(" · ").ifEmpty { "Подключение…" }
        }
        b.panelPercent.text = if (avg > 0) "%.0f%%".format(avg) else ""
        val busy = avg <= 0f
        b.panelProgress.setMode(busy)
        if (!busy) b.panelProgress.setProgressCompat(avg.toInt(), true)
        b.panelPauseBtn.text = "Пауза"
        b.panelPauseBtn.setIconResource(R.drawable.ic_pause)
        b.panelPauseBtn.setOnClickListener { DownloadRepo.pauseAll() }
    }

    // ---------- Ссылка из буфера ----------

    private var lastOfferedClip: String? = null

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !Prefs.clipboardSuggest) return
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val desc = cm.primaryClipDescription ?: return
        if (!desc.hasMimeType("text/plain") && !desc.hasMimeType("text/uri-list") && !desc.hasMimeType("text/html")) return
        val text = runCatching { cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() }.getOrNull().orEmpty()
        val url = extractUrl(text) ?: return
        if (url == lastOfferedClip || url == b.urlInput.text?.toString()) return
        lastOfferedClip = url
        Snackbar.make(b.root, "Ссылка в буфере: ${url.take(40)}…", Snackbar.LENGTH_LONG)
            .setAction("Скачать") { b.urlInput.setText(url); fetch() }
            .show()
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

package com.ytloader.app.ui

import android.Manifest
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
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
import com.ytloader.app.AppUpdater
import com.ytloader.app.BuildConfig
import com.ytloader.app.Saver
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_OPEN_DOWNLOADS = "open_downloads"
        /** Общая кривая анимаций: мягкий старт и плавный «доезд» */
        private val EASE = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
    }

    private lateinit var b: ActivityMainBinding
    private var info: MediaInfo? = null
    private var options: List<QualityOption> = emptyList()
    private var entriesAdapter: EntriesAdapter? = null
    private lateinit var tasksAdapter: TasksAdapter
    private val vm: MainViewModel by viewModels()
    private lateinit var hero: HeroController

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.logsBtn.setOnClickListener { pressBounce(it); openScreen(LogsActivity::class.java) }
        b.settingsBtn.setOnClickListener { pressBounce(it); openScreen(SettingsActivity::class.java) }

        b.urlInput.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEARCH || id == EditorInfo.IME_ACTION_GO) { fetch(); true } else false
        }
        b.fetchBtn.setOnClickListener { fetch() }
        b.downloadBtn.setOnClickListener { pressBounce(it); enqueue() }
        b.clearBtn.setOnClickListener { showListMenu(it) }
        setupHistoryTools()
        b.filterGroup.setOnCheckedStateChangeListener { _, _ -> renderTasks(DownloadRepo.tasks.value) }
        b.statusPanel.setOnClickListener { }
        b.miniBar.setOnClickListener { openTab(R.id.nav_downloads) }
        b.emptyFindBtn.setOnClickListener { openTab(R.id.nav_home); b.urlInput.requestFocus() }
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
        b.qualityGroup.setOnCheckedStateChangeListener { g, ids ->
            updateQualityHint(); syncQuickGroup()
            ids.firstOrNull()?.let { id -> g.findViewById<View>(id)?.let { pressBounce(it) } }
        }

        b.engineUpdateBtn.setOnClickListener { updateEngine() }
        setupFriendlyUi()
        setupTabs()
        hero = HeroController(
            scroll = b.scroll,
            content = b.homeContent,
            spacer = b.heroSpacer,
            collapsible = listOf(b.heroTitle, b.heroMode, b.heroFooter),
            anchor = b.urlLayout,
            blockEnd = listOf(b.fetchBtn, b.heroFooter),
            bottomReserve = {
                if (b.navCard.visibility == View.VISIBLE) b.navCard.height + (16 * resources.displayMetrics.density).toInt() else 0
            },
        )
        renderRecents()
        b.clipChip.addOnCheckedChangeListener { _, on -> b.clipSection.visibility = if (on) View.VISIBLE else View.GONE }
        b.coverChip.setOnClickListener { saveCover() }
        b.openChip.setOnClickListener {
            info?.let { runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it.url))) } }
        }
        b.searchList.layoutManager = LinearLayoutManager(this)

        b.entriesList.layoutManager = LinearLayoutManager(this)
        tasksAdapter = TasksAdapter(
            onPrimary = { TaskActions.primary(this, it) },
            onSecondary = ::onTaskSecondary,
            onClick = { TaskSheet.newInstance(it.id).show(supportFragmentManager, "task") },
        )
        b.tasksList.layoutManager = LinearLayoutManager(this)
        b.tasksList.itemAnimator = androidx.recyclerview.widget.DefaultItemAnimator().apply {
            supportsChangeAnimations = false   // без мигания при обновлении процентов
            addDuration = 240; removeDuration = 200; moveDuration = 240
        }
        b.tasksList.adapter = tasksAdapter
        // размер списка не зависит от содержимого — RecyclerView не пересчитывает разметку экрана
        b.tasksList.setHasFixedSize(true)
        b.tasksList.setItemViewCacheSize(12)
        b.tasksList.layoutAnimation = android.view.animation.AnimationUtils.loadLayoutAnimation(this, R.anim.list_rise)

        observe()
        resumeInterruptedDownloads()
        offerCrashReport()
        askNotificationPermission()
        handleIntent(intent)
        checkAppUpdate()
    }

    override fun onDestroy() {
        if (::hero.isInitialized) hero.release()
        super.onDestroy()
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
                        // список загрузок пересчитываем, только когда его видно
                        if (currentTab != R.id.nav_home) renderTasks(list)
                        renderPanel(list)
                        announceFinished(list)
                    }
                }
                launch { vm.screen.collect(::render) }
                launch {
                    Engine.state.collect { s ->
                        val app = "v${BuildConfig.VERSION_NAME}"
                        b.headerSubtitle.text = when (s) {
                            is Engine.State.Loading -> "$app · запуск движка…"
                            is Engine.State.Updating -> "$app · обновление yt-dlp…"
                            is Engine.State.Ready -> if (s.version.isNotEmpty()) "$app · yt-dlp ${s.version}" else app

                            is Engine.State.Failed -> "$app · ошибка движка — см. логи"
                        }
                        renderEngineBanner(s)
                        if (s is Engine.State.Ready && vm.screen.value is MainViewModel.Screen.Loading) showStatus(null)
                    }
                }
            }
        }
    }

    /** Прошлый запуск закончился падением — предлагаем отправить отчёт. */
    private fun offerCrashReport() {
        if (!com.ytloader.app.CrashReport.pending()) return
        MaterialAlertDialogBuilder(this)
            .setTitle("Grabbit закрылся с ошибкой")
            .setMessage("Отправьте отчёт разработчику — так ошибку быстрее исправят. В отчёте только описание ошибки, версии и технический лог, без cookies и личных данных.")
            .setPositiveButton("Отправить") { _, _ ->
                lifecycleScope.launch {
                    val text = withContext(Dispatchers.IO) { com.ytloader.app.CrashReport.build() }
                    com.ytloader.app.CrashReport.dismiss()
                    runCatching { startActivity(com.ytloader.app.CrashReport.shareIntent(text)) }
                }
            }
            .setNegativeButton("Не отправлять") { _, _ -> com.ytloader.app.CrashReport.dismiss() }
            .setOnCancelListener { com.ytloader.app.CrashReport.dismiss() }
            .show()
    }

    /** Приложение закрылось во время загрузок — продолжаем их, как только история прочитана. */
    private fun resumeInterruptedDownloads() {
        if (!Prefs.autoResume) return
        lifecycleScope.launch {
            DownloadRepo.loaded.first { it }
            if (DownloadRepo.resumeInterrupted() > 0) DownloadService.start(this@MainActivity)
        }
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    // ---------- Ввод ссылки ----------

    private fun handleIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_DOWNLOADS, false) == true) {
            intent.removeExtra(EXTRA_OPEN_DOWNLOADS)
            openTab(R.id.nav_downloads)
            return
        }
        if (intent?.action != Intent.ACTION_SEND) return
        val shared = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val urls = extractUrls(shared)
        if (urls.isEmpty()) return
        b.urlInput.setText(if (urls.size > 1) urls.joinToString(" ") else urls[0])
        intent.action = null
        fetch(autoEnqueue = Prefs.quickShare)
    }

    private fun extractUrl(text: String): String? = extractUrls(text).firstOrNull()

    /** Все ссылки из текста (по одной на видео, без повторов). */
    private fun extractUrls(text: String): List<String> =
        Regex("https?://\\S+").findAll(text).map { it.value.trimEnd(')', ']', '.', ',', ';') }.distinct().toList()

    private fun pasteFromClipboard() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val text = runCatching {
            cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        }.getOrNull().orEmpty()
        val urls = extractUrls(text)
        if (urls.isEmpty()) {
            snack("В буфере обмена нет ссылки")
        } else {
            b.urlInput.setText(urls.joinToString(" "))
            fetch()
        }
    }

    // ---------- Получение информации ----------

    private fun fetch(autoEnqueue: Boolean = false) {
        val text = b.urlInput.text?.toString()?.trim().orEmpty()
        // несколько ссылок сразу — в очередь одним действием
        extractUrls(text).takeIf { it.size > 1 }?.let { askBatch(it); return }
        val url = extractUrl(text)
        if (url == null) {
            if (text.length >= 2) search(text) else b.urlLayout.error = "Вставьте ссылку или напишите, что найти"
            return
        }
        b.urlLayout.error = null
        hideKeyboard()
        vm.fetch(url, autoEnqueue)
    }

    /** Несколько ссылок: выбрать видео или звук и поставить всё в очередь. */
    private fun askBatch(urls: List<String>) {
        hideKeyboard()
        val presets = Formats.presets()
        val best = presets.first { !it.audioOnly }
        val audio = presets.first { it.audioOnly }
        var choice = if (Prefs.startMode == "audio") 1 else 0
        MaterialAlertDialogBuilder(this)
            // у диалога со списком вариантов не бывает текста — всё нужное в заголовке
            .setTitle("Скачать ${urls.size} ${plural(urls.size, "ссылку", "ссылки", "ссылок")}?")
            .setSingleChoiceItems(arrayOf("Видео в лучшем качестве", "Только звук (${Prefs.audioFormat.uppercase()})"), choice) { _, w -> choice = w }
            .setPositiveButton("Скачать все") { _, _ ->
                val o = if (choice == 1) audio else best
                val tasks = urls.map { u ->
                    DownloadTask(
                        url = u, title = u, thumbnail = null, platform = hostPlatform(u),
                        quality = if (o.audioOnly) "Звук ${Prefs.audioFormat.uppercase()}" else o.label,
                        selector = o.selector, audioOnly = o.audioOnly,
                    )
                }.filter { t -> DownloadRepo.tasks.value.none { it.url == t.url && it.isActive } }
                if (tasks.isEmpty()) { snack("Эти ссылки уже скачиваются"); return@setPositiveButton }
                DownloadRepo.add(tasks)
                urls.forEach { com.ytloader.app.Recents.addLink(it, null) }
                DownloadService.start(this)
                b.urlInput.setText("")
                snackbar("В очередь добавлено: ${tasks.size}", Snackbar.LENGTH_LONG)
                    .setAction("Смотреть") { openTab(R.id.nav_downloads) }
                    .show()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun plural(n: Int, one: String, few: String, many: String): String {
        val m10 = n % 10; val m100 = n % 100
        return when {
            m10 == 1 && m100 != 11 -> one
            m10 in 2..4 && m100 !in 12..14 -> few
            else -> many
        }
    }

    private fun hostPlatform(url: String): String {
        val h = Uri.parse(url).host.orEmpty().lowercase()
        return when {
            "youtu" in h -> "YouTube"
            "twitch" in h -> "Twitch"
            "vk" in h -> "VK"
            "rutube" in h -> "Rutube"
            "tiktok" in h -> "TikTok"
            else -> h.removePrefix("www.").removePrefix("m.").substringBefore('.').replaceFirstChar { it.uppercase() }.ifEmpty { "Видео" }
        }
    }

    private fun search(query: String) {
        b.urlLayout.error = null
        hideKeyboard()
        com.ytloader.app.Recents.addSearch(query)
        vm.search(query)
    }

    /** Экран по состоянию ViewModel. */
    private fun render(s: MainViewModel.Screen) {
        // возвращаемся на стартовый экран — «Недавние» могли пополниться
        if (s is MainViewModel.Screen.Idle && ::hero.isInitialized && !hero.isCentered) renderRecents()
        // пустой экран — блок ввода по центру; есть что показать — блок уезжает наверх
        val wasCentered = hero.isCentered
        hero.setCentered(s is MainViewModel.Screen.Idle || s is MainViewModel.Screen.NothingFound)
        // содержимое появляется чуть позже, когда блок уже поехал вверх
        revealDelay = if (wasCentered && !hero.isCentered) 160L else 0L
        val busy = s is MainViewModel.Screen.Loading || s is MainViewModel.Screen.Searching
        b.fetchBtn.isEnabled = !busy
        if (s !is MainViewModel.Screen.Failed) hideError()
        if (s !is MainViewModel.Screen.Results) b.searchSection.visibility = View.GONE
        if (s !is MainViewModel.Screen.Loaded) b.formatsProgress.visibility = View.GONE
        when (s) {
            is MainViewModel.Screen.Idle -> {
                info = null
                b.infoCard.visibility = View.GONE
                b.fetchProgress.visibility = View.GONE
                showStatus(null)
            }
            is MainViewModel.Screen.Loading -> {
                b.welcomeCard.visibility = View.GONE
                b.clipCard.visibility = View.GONE
                if (s.ytId != null) {
                    showPreview("https://i.ytimg.com/vi/${s.ytId}/hqdefault.jpg", s.title ?: "Загружаю…", s.author, "YouTube")
                } else {
                    info = null
                    b.infoCard.visibility = View.GONE
                }
                b.fetchProgress.visibility = if (s.ytId == null) View.VISIBLE else View.GONE
                showStatus(if (Engine.state.value is Engine.State.Ready) null else "Жду запуска движка…")
            }
            is MainViewModel.Screen.Loaded -> {
                com.ytloader.app.Recents.addLink(s.info.url, s.info.title)
                b.fetchProgress.visibility = View.GONE
                showStatus(null)
                if (info !== s.info) showInfo(s.info)
                if (vm.consumeAutoEnqueue() && s.info.isPlaylist == false) enqueue()
            }
            is MainViewModel.Screen.Searching -> {
                info = null
                b.welcomeCard.visibility = View.GONE
                b.infoCard.visibility = View.GONE
                b.fetchProgress.visibility = View.VISIBLE
                showStatus("Ищу на YouTube: «${s.query}»…")
            }
            is MainViewModel.Screen.Results -> {
                b.fetchProgress.visibility = View.GONE
                showStatus(null)
                b.searchTitle.text = "Результаты: «${s.query}»"
                b.searchSection.reveal()
                b.welcomeCard.visibility = View.GONE
                b.searchList.layoutAnimation = android.view.animation.AnimationUtils.loadLayoutAnimation(this, R.anim.list_rise)
                b.searchList.adapter = SearchAdapter(s.list) { e ->
                    b.urlInput.setText(e.url)
                    fetch()
                    b.scroll.smoothScrollTo(0, 0)
                }
            }
            is MainViewModel.Screen.NothingFound -> {
                b.fetchProgress.visibility = View.GONE
                showStatus("Ничего не найдено — попробуйте другие слова")
            }
            is MainViewModel.Screen.Failed -> {
                b.fetchProgress.visibility = View.GONE
                b.infoCard.visibility = View.GONE
                showError(s.raw)
            }
        }
    }

    /** Превью сразу после вставки ссылки, до ответа yt-dlp. */
    private fun showPreview(thumb: String, title: String, meta: String?, platform: String) {
        info = null
        b.infoCard.reveal()
        b.thumb.load(thumb) { crossfade(true) }
        b.titleText.text = title
        b.metaText.text = meta.orEmpty()
        b.platformBadge.text = platform
        b.durationBadge.visibility = View.GONE
        b.qualityGroup.removeAllViews()
        b.qualityHint.text = "Получаю доступные качества…"
        b.formatsProgress.visibility = View.VISIBLE
        b.entriesSection.visibility = View.GONE
        b.downloadBtn.isEnabled = false
        b.downloadBtn.text = "Подождите…"
    }

    private fun showInfo(i: MediaInfo) {
        info = i
        b.welcomeCard.visibility = View.GONE
        hideError()
        b.infoCard.reveal()
        b.formatsProgress.visibility = View.GONE
        b.clipChip.visibility = if (i.isPlaylist || i.isLive) View.GONE else View.VISIBLE
        b.clipChip.isChecked = false
        b.clipEnd.setText(if (i.duration > 0) formatDuration(i.duration) else "")
        b.clipStart.setText("0:00")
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
            i.isLive -> "LIVE"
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
            val chip = (android.view.LayoutInflater.from(b.qualityGroup.context).inflate(R.layout.chip_pill, b.qualityGroup, false) as Chip).apply {
                id = View.generateViewId()
                text = o.label
                isCheckable = true
                tag = idx
                setEnsureMinTouchTargetSize(false)
            }
            b.qualityGroup.addView(chip)
        }
        // на стартовом экране выбран «Только звук» — сразу предлагаем звук
        val startIdx = if (Prefs.startMode == "audio") options.indexOfFirst { it.audioOnly }.takeIf { it >= 0 } else null
        (b.qualityGroup.getChildAt(startIdx ?: Formats.defaultIndex(options)) as? Chip)?.isChecked = true
        updateQualityHint()
        syncQuickGroup()

        if (i.isPlaylist && i.entries.isNotEmpty()) {
            b.entriesSection.visibility = View.VISIBLE
            entriesAdapter = EntriesAdapter(i.entries) { updateDownloadButton() }
            b.entriesList.adapter = entriesAdapter
            // длинный плейлист: список своей высоты со своей прокруткой, чтобы строки
            // переиспользовались, а не создавались все сотни сразу внутри общей прокрутки
            val many = i.entries.size > 8
            b.entriesList.isNestedScrollingEnabled = many
            b.entriesList.layoutParams = b.entriesList.layoutParams.apply {
                height = if (many) (resources.displayMetrics.heightPixels * 0.55f).toInt()
                else android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            }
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
        var quality = if (o.audioOnly) "Звук ${o.sub.substringBefore(" ·")}" else o.label
        var section: String? = null
        if (!i.isPlaylist && b.clipChip.isChecked) {
            val st = parseTime(b.clipStart.text?.toString().orEmpty())
            val en = parseTime(b.clipEnd.text?.toString().orEmpty())
            b.clipStartLayout.error = if (st == null) "Формат мм:сс" else null
            b.clipEndLayout.error = if (en == null || (st != null && en <= st)) "Позже начала" else null
            if (st == null || en == null || en <= st) return
            section = "*$st-$en"
            quality += " · фрагмент ${formatDuration(st).ifEmpty { "0:00" }}–${formatDuration(en)}"
        }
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
                platform = i.platform, quality = quality, selector = o.selector, audioOnly = o.audioOnly,
                section = section,
                infoJson = i.infoJson,
            )
        )
        if (tasks.isEmpty()) return
        val dup = tasks.size == 1 && DownloadRepo.tasks.value.any {
            it.url == tasks[0].url && it.selector == tasks[0].selector && it.section == tasks[0].section && it.isActive
        }
        if (dup) { snack("Это видео уже скачивается"); return }
        DownloadRepo.add(tasks)
        DownloadService.start(this)
        b.downloadBtn.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        snackbar(if (tasks.size == 1) "Загрузка началась" else "В очередь добавлено: ${tasks.size}", Snackbar.LENGTH_LONG)
            .setAction("Смотреть") { openTab(R.id.nav_downloads) }
            .show()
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
            m.add(0, 8, 0, "Открыть в другом приложении")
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
                8 -> TaskActions.openExternal(this, t)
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

        val q = historyQuery
        val filtered = when (b.filterGroup.checkedChipId) {
            R.id.fActive -> list.filter { it.isActive || it.status == Status.PAUSED }
            R.id.fDone -> list.filter { it.status == Status.DONE }
            R.id.fFailed -> list.filter { it.status == Status.ERROR || it.status == Status.CANCELED }
            else -> list
        }.let { l ->
            if (q.isEmpty()) l
            else l.filter { it.title.contains(q, true) || it.platform.contains(q, true) || it.quality.contains(q, true) }
        }
        // активные всегда сверху, дальше — по выбранной сортировке
        val byActive = compareBy<DownloadTask> { order(it.status) }
        val cmp = when (Prefs.historySort) {
            "old" -> byActive.thenBy { it.createdAt }
            "name" -> byActive.thenBy(String.CASE_INSENSITIVE_ORDER) { it.title }
            "size" -> byActive.thenByDescending { it.fileSize.takeIf { s -> s > 0 } ?: it.total }
            else -> byActive.thenByDescending { it.createdAt }
        }
        tasksAdapter.submitList(filtered.sortedWith(cmp))
        b.emptyBox.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        b.emptyText.text = if (list.isNotEmpty() && q.isNotEmpty()) "По запросу «$q» ничего нет"
        else if (list.isEmpty())
            "Здесь появятся ваши загрузки. В YouTube или Twitch нажмите «Поделиться» → Grabbit"
        else "В этой категории ничего нет"
    }

    // ---------- Поиск и сортировка истории ----------

    private var historyQuery = ""

    private fun setupHistoryTools() {
        b.searchBtn.setOnClickListener {
            val open = b.historySearchLayout.visibility != View.VISIBLE
            if (open) {
                b.historySearchLayout.reveal()
                b.historySearch.requestFocus()
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(b.historySearch, 0)
            } else {
                b.historySearch.setText("")
                b.historySearchLayout.visibility = View.GONE
                hideKeyboard()
            }
        }
        b.historySearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) {
                historyQuery = e?.toString()?.trim().orEmpty()
                renderTasks(DownloadRepo.tasks.value)
            }
        })
        b.historySearch.setOnEditorActionListener { _, _, _ -> hideKeyboard(); true }
        b.sortBtn.setOnClickListener { v ->
            val items = listOf("new" to "Сначала новые", "old" to "Сначала старые", "name" to "По названию", "size" to "По размеру")
            val pm = PopupMenu(this, v)
            items.forEachIndexed { i, (key, title) ->
                pm.menu.add(0, i, i, title).apply { isCheckable = true; isChecked = Prefs.historySort == key }
            }
            pm.menu.setGroupCheckable(0, true, true)
            pm.setOnMenuItemClickListener {
                Prefs.historySort = items[it.itemId].first
                renderTasks(DownloadRepo.tasks.value)
                b.tasksList.scrollToPosition(0)
                true
            }
            pm.show()
        }
    }

    private fun order(s: Status) = when (s) {
        Status.RUNNING -> 0; Status.QUEUED -> 1; Status.PAUSED -> 2; else -> 3
    }

    private fun renderPanel(list: List<DownloadTask>) {
        renderMiniBar(list)
        val activeNow = list.count { it.isActive }
        b.navBadge.text = if (activeNow > 9) "9+" else activeNow.toString()
        b.navBadge.visibility = if (activeNow > 0) View.VISIBLE else View.GONE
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
        // буфер обмена на некоторых прошивках бросает исключения — не падаем из-за него
        val text = runCatching {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val desc = cm.primaryClipDescription ?: return
            if (!desc.hasMimeType("text/plain") && !desc.hasMimeType("text/uri-list") && !desc.hasMimeType("text/html")) return
            cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        }.getOrNull().orEmpty()
        val url = extractUrl(text) ?: return
        if (url == lastOfferedClip || url == b.urlInput.text?.toString()) return
        lastOfferedClip = url
        b.clipCardUrl.text = url
        b.clipCard.reveal()
        // скорее всего, ссылку сейчас откроют — начинаем получать информацию заранее
        vm.prefetch(url)
        b.clipCardOpen.setOnClickListener {
            b.clipCard.visibility = View.GONE
            b.urlInput.setText(url)
            fetch()
        }
    }

    // ---------- Новое в 2.4 ----------

    /** «1:23», «01:02:03» или «83» → секунды. */
    private fun parseTime(t: String): Long? {
        val parts = t.trim().split(':')
        if (parts.isEmpty() || parts.size > 3 || parts.any { it.isEmpty() || it.toLongOrNull() == null }) return null
        return parts.fold(0L) { acc, p -> acc * 60 + p.toLong() }
    }

    private fun saveCover() {
        val i = info ?: return
        val id = InfoFetcher.youtubeId(i.url)
        val urls = buildList {
            if (id != null) { add("https://i.ytimg.com/vi/$id/maxresdefault.jpg"); add("https://i.ytimg.com/vi/$id/sddefault.jpg") }
            i.thumbnail?.let { add(it) }
        }
        snack("Сохраняю обложку…")
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { Saver.saveImage(this@MainActivity, Saver.fetchImage(urls), i.title) } }
            r.onSuccess { snack("Обложка сохранена: $it") }
                .onFailure { AppLog.e("UI", "Обложка", it); snack("Не удалось сохранить обложку") }
        }
    }

    private fun renderEngineBanner(s: Engine.State) {
        val outdated = s is Engine.State.Ready && Engine.isOutdated()
        val failed = s is Engine.State.Failed
        b.engineBanner.visibility = if (outdated || failed) View.VISIBLE else View.GONE
        b.engineUpdateBtn.isEnabled = s !is Engine.State.Updating
        b.engineBannerText.text = when {
            failed -> "Движок не запустился. Откройте логи или переустановите приложение."
            outdated -> "yt-dlp ${Prefs.ytdlpVersion} устарел (${Engine.versionAgeDays()} дн.). YouTube может выдавать ошибку 403 — обновите."
            else -> ""
        }
    }

    private fun updateEngine() {
        b.engineUpdateBtn.isEnabled = false
        b.engineBannerText.text = "Обновляю yt-dlp… (до минуты)"
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { Engine.update(applicationContext) } }
            b.engineUpdateBtn.isEnabled = true
            r.onSuccess { snack(it); renderEngineBanner(Engine.state.value) }
                .onFailure {
                    b.engineBannerText.text = "Не удалось обновить: ${DownloadService.humanError(it.message ?: "")}"
                }
        }
    }

    private fun checkAppUpdate() {
        if (!Prefs.checkAppUpdates) return
        if (System.currentTimeMillis() - Prefs.lastAppUpdateCheck < 6 * 60 * 60 * 1000L) return
        lifecycleScope.launch {
            val rel = withContext(Dispatchers.IO) { runCatching { AppUpdater.check() }.getOrNull() } ?: return@launch
            if (rel.version != Prefs.skippedVersion) UpdateDialog.show(this@MainActivity, rel)
        }
    }

    // ---------- Дружелюбный интерфейс (2.7) ----------

    private fun setupFriendlyUi() {
        // стартовый экран: режим «видео / звук» и недавние
        b.modeVideo.setOnClickListener { setStartMode("video", it) }
        b.modeAudio.setOnClickListener { setStartMode("audio", it) }
        renderStartMode()
        b.recentClear.setOnClickListener {
            com.ytloader.app.Recents.clear()
            renderRecents()
        }

        // поле ввода: пусто — кнопка «Вставить», есть текст — «Очистить»
        b.urlInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) {
                updateEndIcon()
                // ссылку вставили в поле — получаем информацию, пока пользователь тянется к кнопке
                extractUrl(e?.toString().orEmpty())?.let { vm.prefetch(it, delayMs = 400) }
            }
        })
        updateEndIcon()

        b.clipCardClose.setOnClickListener { b.clipCard.visibility = View.GONE }

        // ошибки
        b.errRetry.setOnClickListener { hideError(); fetch() }
        b.errUpdate.setOnClickListener { hideError(); updateEngine() }
        b.errLogs.setOnClickListener { startActivity(Intent(this, LogsActivity::class.java)) }

        // быстрый выбор качества
        listOf(b.quickBest, b.quickEco, b.quickAudio).forEach { v ->
            v.setOnClickListener {
                pressBounce(v)
                val idx = when (v.id) {
                    R.id.quickBest -> options.indexOfFirst { !it.audioOnly }
                    R.id.quickEco -> options.indexOfFirst { !it.audioOnly && it.height in 1..480 }
                        .takeIf { it >= 0 } ?: options.indexOfLast { !it.audioOnly }
                    R.id.quickAudio -> options.indexOfFirst { it.audioOnly }
                    else -> -1
                }
                if (idx >= 0) (b.qualityGroup.getChildAt(idx) as? Chip)?.isChecked = true
                markQuick(v.id)
            }
        }

        if (!Prefs.onboarded) showOnboarding()
    }

    private fun updateEndIcon() {
        val empty = b.urlInput.text.isNullOrEmpty()
        b.urlLayout.setEndIconDrawable(if (empty) R.drawable.ic_paste else R.drawable.ic_close)
        b.urlLayout.endIconContentDescription = if (empty) "Вставить" else "Очистить"
        b.urlLayout.setEndIconOnClickListener {
            if (b.urlInput.text.isNullOrEmpty()) pasteFromClipboard()
            else {
                b.urlInput.setText("")
                b.urlLayout.error = null
                vm.clear()
            }
        }
    }

    /** Подсветить выбранный вариант в капсуле. */
    private fun markQuick(id: Int) {
        b.quickBest.isSelected = id == R.id.quickBest
        b.quickEco.isSelected = id == R.id.quickEco
        b.quickAudio.isSelected = id == R.id.quickAudio
    }

    /** Подсветить быстрый вариант, если выбранный чип ему соответствует. */
    private fun syncQuickGroup() {
        val o = selectedOption() ?: return
        val best = options.firstOrNull { !it.audioOnly }
        val eco = options.firstOrNull { !it.audioOnly && it.height in 1..480 } ?: options.lastOrNull { !it.audioOnly }
        markQuick(when {
            o.audioOnly -> R.id.quickAudio
            o == best -> R.id.quickBest
            o == eco -> R.id.quickEco
            else -> 0
        })
    }

    private fun refreshWelcome() {
        b.welcomeCard.visibility = View.GONE
    }

    // ---------- Стартовый экран ----------

    private fun setStartMode(mode: String, v: View) {
        if (Prefs.startMode == mode) return
        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        Prefs.startMode = mode
        renderStartMode()
    }

    private fun renderStartMode() {
        val audio = Prefs.startMode == "audio"
        b.modeVideo.isSelected = !audio
        b.modeAudio.isSelected = audio
    }

    /** Список «Недавние»: нажали — снова открыли, крестик — убрали. */
    private fun renderRecents() {
        val items = com.ytloader.app.Recents.list()
        val list = b.recentList
        list.removeAllViews()
        val inflater = android.view.LayoutInflater.from(list.context)
        items.forEachIndexed { i, item ->
            val row = inflater.inflate(R.layout.item_recent, list, false)
            row.findViewById<android.widget.ImageView>(R.id.recentIcon)
                .setImageResource(if (item.isLink) R.drawable.ic_link else R.drawable.ic_history)
            val title = row.findViewById<android.widget.TextView>(R.id.recentTitle)
            val sub = row.findViewById<android.widget.TextView>(R.id.recentSub)
            if (item.isLink && item.title != null) {
                title.text = item.title
                sub.text = Uri.parse(item.query).host?.removePrefix("www.")?.removePrefix("m.") ?: item.query
                sub.visibility = View.VISIBLE
            } else {
                title.text = item.query
            }
            row.setOnClickListener {
                b.urlInput.setText(item.query)
                b.urlInput.setSelection(b.urlInput.text?.length ?: 0)
                fetch()
            }
            row.findViewById<View>(R.id.recentRemove).setOnClickListener {
                row.animate().alpha(0f).translationX(24 * resources.displayMetrics.density).setDuration(160).withEndAction {
                    com.ytloader.app.Recents.remove(item.query)
                    renderRecents()
                }.start()
            }
            list.addView(row)
            if (i < items.lastIndex) list.addView(View(list.context).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                    marginStart = (48 * resources.displayMetrics.density).toInt()
                }
                setBackgroundColor(ContextCompat.getColor(context, R.color.glass_stroke))
            })
        }
        if (::hero.isInitialized) hero.setHidden(b.heroFooter, items.isEmpty())
        else b.heroFooter.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun showError(raw: String) {
        val r = raw.lowercase()
        b.errorTitle.text = when {
            "unsupported url" in r -> "Этот сайт не поддерживается"
            "unable to resolve host" in r || "timed out" in r || "network" in r -> "Нет связи с сайтом"
            else -> "Не получилось открыть видео"
        }
        b.errorText.text = DownloadService.humanError(raw).removePrefix("Ошибка: ")
        b.errUpdate.visibility = if ("403" in r || "sign in" in r || "older than" in r || "unsupported url" in r || "unable to extract" in r)
            View.VISIBLE else View.GONE
        b.errorCard.reveal()
        showStatus(null)
        refreshWelcome()
    }

    private fun hideError() {
        b.errorCard.visibility = View.GONE
    }

    private var knownDone: Set<String>? = null

    /** «Скачано: … — Открыть», когда загрузка завершилась, пока приложение открыто. */
    private fun announceFinished(list: List<DownloadTask>) {
        // история ещё читается с диска — её «готовые» не новые
        if (!DownloadRepo.loaded.value) return
        val done = list.filter { it.status == Status.DONE }.map { it.id }.toSet()
        val prev = knownDone
        knownDone = done
        if (prev == null) return
        val fresh = list.filter { it.id in done && it.id !in prev }
        fresh.lastOrNull()?.let { t ->
            snackbar("Скачано: ${t.title.take(40)}", Snackbar.LENGTH_LONG)
                .setAction("Открыть") { TaskActions.open(this, t) }
                .show()
        }
    }

    private fun showOnboarding() {
        MaterialAlertDialogBuilder(this)
            .setIcon(R.drawable.ic_launcher)
            .setTitle("Привет! Это Grabbit")
            .setMessage(
                "Скачивает видео и музыку с YouTube, Twitch, VK, Rutube и сотен других сайтов.\n\n" +
                    "• Скопируйте ссылку и нажмите кнопку вставки — или «Поделиться → Grabbit» прямо из приложения сайта\n" +
                    "• Можно написать название — найдём на YouTube\n" +
                    "• Выберите качество: лучшее, экономно или только звук\n" +
                    "• Файлы появятся в «Загрузки/Grabbit»\n\n" +
                    "Загрузки идут в фоне — приложение можно свернуть."
            )
            .setPositiveButton("Начать") { _, _ -> Prefs.onboarded = true }
            .setOnCancelListener { Prefs.onboarded = true }
            .show()
    }

    // ---------- Мини-панель загрузки ----------

    private var miniThumbUrl: Any? = null

    private fun renderMiniBar(list: List<DownloadTask>) {
        val running = list.filter { it.status == Status.RUNNING }
        val queued = list.count { it.status == Status.QUEUED }
        val onHome = currentTab == R.id.nav_home
        val show = onHome && (running.isNotEmpty() || queued > 0)
        if (show && b.miniBar.visibility != View.VISIBLE) {
            b.miniBar.translationY = 40 * resources.displayMetrics.density
            b.miniBar.alpha = 0f
            b.miniBar.visibility = View.VISIBLE
            b.miniBar.animate().translationY(0f).alpha(1f).setDuration(260)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.8f)).start()
        } else if (!show) b.miniBar.visibility = View.GONE
        if (!show) return
        val t = running.firstOrNull() ?: list.first { it.status == Status.QUEUED }
        val thumb = com.ytloader.app.ThumbCache.model(t)
        if (miniThumbUrl != thumb) {
            miniThumbUrl = thumb
            b.miniThumb.load(thumb) { crossfade(true) }
        }
        b.miniTitle.text = if (running.size > 1) "Загружается: ${running.size}" else t.title
        val extra = (running.size - 1 + queued).takeIf { it > 0 && running.size <= 1 }?.let { " · ещё $it" }.orEmpty()
        b.miniSub.text = com.ytloader.app.Notifications.taskLine(t) + extra
        val avg = if (running.isEmpty()) 0f else running.map { it.progress }.average().toFloat()
        b.miniPercent.text = if (avg > 0) "%.0f%%".format(avg) else ""
        val busy = avg <= 0f
        b.miniProgress.setMode(busy)
        if (!busy) b.miniProgress.setProgressCompat(avg.toInt(), true)
    }

    // ---------- Свайп между экранами ----------

    private val swipeDetector by lazy {
        android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: android.view.MotionEvent?, e2: android.view.MotionEvent, vx: Float, vy: Float): Boolean {
                val start = e1 ?: return false
                val dx = e2.x - start.x
                val dy = e2.y - start.y
                val d = resources.displayMetrics.density
                if (kotlin.math.abs(dx) < 90 * d || kotlin.math.abs(dx) < kotlin.math.abs(dy) * 1.8f) return false
                if (kotlin.math.abs(vx) < 500) return false
                if (startedInHorizontalScroller(start)) return false
                if (dx < 0 && currentTab == R.id.nav_home) { openTab(R.id.nav_downloads); return true }
                if (dx > 0 && currentTab != R.id.nav_home) { openTab(R.id.nav_home); return true }
                return false
            }
        })
    }

    /** Жест начался на ленте фильтров — её листают по горизонтали, экран не переключаем. */
    private fun startedInHorizontalScroller(e: android.view.MotionEvent): Boolean {
        val r = android.graphics.Rect()
        if (b.downloadsPane.visibility == View.VISIBLE && b.filterScroll.getGlobalVisibleRect(r) &&
            r.contains(e.rawX.toInt(), e.rawY.toInt())) return true
        return false
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        swipeDetector.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    // ---------- Вкладки ----------

    private fun setupTabs() {
        // клавиатура открыта — прячем нижнее меню, чтобы оно не наезжало на экран
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            // сначала стандартная обработка (отступ под строку состояния), иначе шапка уезжает под часы
            val result = androidx.core.view.ViewCompat.onApplyWindowInsets(v, insets)
            val ime = insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())
            b.navCard.visibility = if (ime) View.GONE else View.VISIBLE
            if (ime) b.miniBar.visibility = View.GONE else renderMiniBar(DownloadRepo.tasks.value)
            result
        }
        b.navHome.isSelected = true
        b.navHome.setOnClickListener { pressBounce(it); openTab(R.id.nav_home) }
        b.navDownloads.setOnClickListener { pressBounce(it); openTab(R.id.nav_downloads) }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentTab != R.id.nav_home) openTab(R.id.nav_home)
                else { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
            }
        })
    }

    private fun openTab(id: Int) {
        if (currentTab == id) {
            // повторное нажатие — наверх
            if (id == R.id.nav_home) b.scroll.smoothScrollTo(0, 0) else b.tasksList.smoothScrollToPosition(0)
            b.navHome.isSelected = id == R.id.nav_home
            b.navDownloads.isSelected = id != R.id.nav_home
            return
        }
        showTab(id)
    }

    private var currentTab = R.id.nav_home

    private fun showTab(id: Int) {
        val home = id == R.id.nav_home
        currentTab = id
        if (!home) renderTasks(DownloadRepo.tasks.value)
        b.navHome.isSelected = home
        b.navDownloads.isSelected = !home
        val show = if (home) b.scroll else b.downloadsPane
        val hide = if (home) b.downloadsPane else b.scroll
        b.navCard.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        val dx = (if (home) -1 else 1) * 24 * resources.displayMetrics.density
        // быстрое повторное переключение: прерываем прошлые анимации, иначе их
        // завершение могло спрятать только что показанный экран
        show.animate().cancel()
        hide.animate().cancel()
        if (hide.visibility == View.VISIBLE) {
            hide.animate().alpha(0f).translationX(-dx).setStartDelay(0).setDuration(140)
                .setInterpolator(EASE).withLayer().withEndAction {
                    hide.visibility = View.GONE
                    hide.translationX = 0f
                    hide.alpha = 1f
                }.start()
        }
        if (show.visibility != View.VISIBLE) {
            show.alpha = 0f
            show.translationX = dx
            show.visibility = View.VISIBLE
        }
        show.animate().alpha(1f).translationX(0f).setStartDelay(50).setDuration(260)
            .setInterpolator(EASE).withLayer().start()
        if (!home) hideKeyboard()
        renderMiniBar(DownloadRepo.tasks.value)
    }

    private fun openScreen(cls: Class<*>) {
        val opts = androidx.core.app.ActivityOptionsCompat.makeCustomAnimation(this, R.anim.slide_in_right, R.anim.hold)
        startActivity(Intent(this, cls), opts.toBundle())
    }

    /** Лёгкая «пружинка» при нажатии. */
    private fun pressBounce(v: View) {
        v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(80).withEndAction {
            v.animate().scaleX(1f).scaleY(1f).setDuration(220)
                .setInterpolator(android.view.animation.OvershootInterpolator(2.5f)).start()
        }.start()
    }

    /** Плавное появление блока снизу. */
    /** Задержка появления содержимого, пока стартовый блок уезжает наверх. */
    private var revealDelay = 0L

    private fun View.reveal() {
        if (visibility == View.VISIBLE && alpha == 1f) return
        animate().cancel()
        alpha = 0f
        translationY = 24 * resources.displayMetrics.density
        visibility = View.VISIBLE
        // withLayer: карточка рисуется один раз в текстуру, анимация не перерисовывает содержимое
        animate().alpha(1f).translationY(0f).setStartDelay(revealDelay).setDuration(380)
            .setInterpolator(EASE).withLayer().start()
    }

    // ---------- Помощники ----------

    private fun showStatus(text: String?) {
        b.statusText.text = text
        b.statusText.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    /** Плашка в виде серой полупрозрачной «таблетки» по центру, над нижним меню. */
    private fun snackbar(text: String, len: Int): Snackbar {
        val sb = Snackbar.make(b.root, text, len).setAnchorView(b.navCard)
            .setAnimationMode(Snackbar.ANIMATION_MODE_FADE)
            .setTextColor(ContextCompat.getColor(this, R.color.toast_text))
            .setActionTextColor(ContextCompat.getColor(this, R.color.toast_action))
        val v = sb.view
        v.background = ContextCompat.getDrawable(this, R.drawable.bg_toast_pill)
        v.backgroundTintList = null
        v.elevation = 0f
        (v.layoutParams as? androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams)?.let { lp ->
            lp.width = android.view.ViewGroup.LayoutParams.WRAP_CONTENT   // по ширине текста, не на весь экран
            lp.gravity = android.view.Gravity.CENTER_HORIZONTAL or android.view.Gravity.BOTTOM
            v.layoutParams = lp
        }
        v.findViewById<android.widget.TextView>(com.google.android.material.R.id.snackbar_text)?.apply {
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
        }
        return sb
    }

    private fun snack(text: String) = snackbar(text, Snackbar.LENGTH_SHORT).show()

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

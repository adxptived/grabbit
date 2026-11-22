package com.ytloader.app.ui

import com.ytloader.app.str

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

// Главная вкладка: ввод ссылки и поиск, карточка видео, выбор качества,
// стартовый экран («Видео / Только звук», «Недавние»). Состояние — в MainActivity и MainViewModel.

internal fun MainActivity.extractUrl(text: String): String? = extractUrls(text).firstOrNull()

/** Все ссылки из текста (по одной на видео, без повторов). */
internal fun MainActivity.extractUrls(text: String): List<String> = com.ytloader.app.Links.urls(text)

internal fun MainActivity.pasteFromClipboard() {
    val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as ClipboardManager
    val text = runCatching {
        cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
    }.getOrNull().orEmpty()
    val urls = extractUrls(text)
    if (urls.isEmpty()) {
        snack(str(R.string.home_v_bufere_obmena_net))
    } else {
        b.urlInput.setText(urls.joinToString(" "))
        fetch()
    }
}

// ---------- Получение информации ----------

internal fun MainActivity.fetch(autoEnqueue: Boolean = false) {
    val text = b.urlInput.text?.toString()?.trim().orEmpty()
    // несколько ссылок сразу — в очередь одним действием
    extractUrls(text).takeIf { it.size > 1 }?.let { askBatch(it); return }
    val url = extractUrl(text)
    if (url == null) {
        if (text.length >= 2) search(text) else b.urlLayout.error = str(R.string.home_vstavte_ssylku_ili_napishite)
        return
    }
    b.urlLayout.error = null
    hideKeyboard()
    vm.fetch(url, autoEnqueue)
}

/** Несколько ссылок: выбрать видео или звук и поставить всё в очередь. */
internal fun MainActivity.askBatch(urls: List<String>) {
    hideKeyboard()
    val presets = Formats.presets()
    var choice = if (Prefs.startMode == "audio") presets.lastIndex else 0
    val sequential = com.google.android.material.checkbox.MaterialCheckBox(this).apply {
        text = getString(R.string.home_batch_sequential)
    }
    val fallback = com.google.android.material.checkbox.MaterialCheckBox(this).apply {
        text = getString(R.string.home_batch_quality_fallback)
        isEnabled = presets[choice].height > 0
    }
    val settings = android.widget.LinearLayout(this).apply {
        orientation = android.widget.LinearLayout.VERTICAL
        if (urls.size > 1) addView(sequential)
        addView(fallback)
    }
    val labels = presets.map { option ->
        if (option.audioOnly) str(R.string.home_tolko_zvuk, Prefs.audioFormat.uppercase()) else option.label
    }
    MaterialAlertDialogBuilder(this)
        // у диалога со списком вариантов не бывает текста — всё нужное в заголовке
        .setTitle(str(R.string.home_skachat, urls.size, plural(urls.size,
            str(R.string.xc_plural_ssylku), str(R.string.xc_plural_ssylki), str(R.string.xc_plural_ssylok))))
        .setSingleChoiceItems(labels.toTypedArray(), choice) { _, w ->
            choice = w
            fallback.isEnabled = presets[w].height > 0
        }
        .setView(settings)
        .setPositiveButton(str(R.string.home_skachat_vse)) { _, _ ->
            val o = presets[choice]
            val batch = if (sequential.isChecked) java.util.UUID.randomUUID().toString() else null
            val activeUrls = DownloadRepo.tasks.value.filter { it.isActive && it.selector == o.selector && it.section == null }.mapTo(HashSet()) { it.url }
            val tasks = urls.distinct().filterNot(activeUrls::contains).map { u ->
                DownloadTask(
                    url = u, title = u, thumbnail = null, platform = hostPlatform(u),
                    quality = if (o.audioOnly) str(R.string.home_zvuk, Prefs.audioFormat.uppercase()) else o.label,
                    selector = o.selector, audioOnly = o.audioOnly,
                    sequentialBatch = batch,
                    preferredHeight = o.height,
                    allowBestFallback = fallback.isEnabled && fallback.isChecked,
                )
            }
            if (tasks.isEmpty()) { snack(str(R.string.home_eti_ssylki_uzhe_skachivayutsya)); return@setPositiveButton }
            DownloadRepo.add(tasks)
            com.ytloader.app.TitleFiller.fill(tasks)
            urls.forEach { com.ytloader.app.Recents.addLink(it, null) }
            DownloadService.start(this)
            b.urlInput.setText("")
            snackbar(str(R.string.home_v_ochered_dobavleno, tasks.size), Snackbar.LENGTH_LONG)
                .setAction(str(R.string.home_smotret)) { openTab(R.id.nav_downloads) }
                .show()
            askNotificationsOnce()
        }
        .setNegativeButton(str(R.string.dl_otmena), null)
        .show()
}

internal fun MainActivity.plural(n: Int, one: String, few: String, many: String): String {
    val m10 = n % 10; val m100 = n % 100
    return when {
        m10 == 1 && m100 != 11 -> one
        m10 in 2..4 && m100 !in 12..14 -> few
        else -> many
    }
}

internal fun MainActivity.hostPlatform(url: String): String = com.ytloader.app.Links.platform(url)

/** Сайты, для которых карточка с качествами показывается сразу — без пустого экрана и ожидания yt-dlp. */
private val PREVIEW_HOSTS = setOf(
    "twitch.tv", "vk.com", "vk.ru", "vkvideo.ru", "vk.me", "rutube.ru", "tiktok.com", "instagram.com",
    "x.com", "twitter.com", "dzen.ru", "zen.yandex.ru", "ok.ru",
    "reddit.com", "redd.it", "redditmedia.com", "vimeo.com", "bilibili.com", "bilibili.tv", "b23.tv", "dailymotion.com", "dai.ly", "coub.com",
    "streamable.com", "facebook.com", "fb.watch", "soundcloud.com", "kick.com",
)

/** По хосту, а не по названию: display-name локализуется («Дзен» → «Dzen»). */
private fun isPreviewHost(url: String): Boolean {
    val host = com.ytloader.app.Links.host(url)
    return PREVIEW_HOSTS.any { com.ytloader.app.Links.matchesDomain(host, it) }
}

internal fun MainActivity.search(query: String) {
    b.urlLayout.error = null
    hideKeyboard()
    com.ytloader.app.Recents.addSearch(query)
    vm.search(query)
}

/** Экран по состоянию ViewModel. */
internal fun MainActivity.render(s: MainViewModel.Screen) {
    val previousPreview = previewUrl
    if (s !is MainViewModel.Screen.Loading || s.ytId == null) previewUrl = null
    // возвращаемся на стартовый экран — «Недавние» могли пополниться
    if (s is MainViewModel.Screen.Idle && heroReady && !hero.isCentered) renderRecents()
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
            val platform = hostPlatform(s.url)
            when {
                s.ytId != null -> showPreview(
                    s.url, com.ytloader.app.TitleFiller.thumbUrl(s.ytId), s.ytId,
                    s.title ?: str(R.string.home_zagruzhayu), s.author, "YouTube",
                )
                // VK, Rutube, Twitch…: карточка с выбором качества сразу, без пустого экрана
                isPreviewHost(s.url) -> showPreview(
                    s.url, s.thumbnail ?: R.drawable.thumb_video, thumbItem(s.url),
                    s.title ?: str(R.string.home_zagruzhayu), s.author ?: Uri.parse(s.url).host?.removePrefix("www."), platform,
                )
                else -> {
                    info = null
                    b.infoCard.visibility = View.GONE
                }
            }
            b.fetchProgress.visibility = if (b.infoCard.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            showStatus(if (Engine.state.value is Engine.State.Ready) null else str(R.string.dl_zhdu_zapuska_dvizhka))
        }
        is MainViewModel.Screen.Loaded -> {
            com.ytloader.app.Recents.addLink(s.info.url, s.info.title)
            b.fetchProgress.visibility = View.GONE
            showStatus(null)
            if (info !== s.info) {
                val cur = info
                if (cur != null && cur.url == s.info.url && heightsOf(cur) == heightsOf(s.info) &&
                    (cur.file == null) == (s.info.file == null) && cur.images == s.info.images
                ) {
                    // пришёл полный ответ yt-dlp для той же карточки — выбор пользователя не трогаем
                    info = s.info
                    // субтитры знает только полный ответ (быстрый прямой запрос их не даёт)
                    updateSubsTile()
                } else {
                    val keep = selectedOption()?.let { it.audioOnly to it.height }
                    showInfo(s.info)
                    fitInfoCard()
                    // список качеств уточнился — оставляем то же качество, если оно есть
                    if ((cur?.url == s.info.url || previousPreview == s.info.url) && keep != null) {
                        val idx = options.indexOfFirst { it.audioOnly == keep.first && (it.height == keep.second || keep.second == 0) }
                        if (idx >= 0) (b.qualityGroup.getChildAt(idx) as? com.google.android.material.chip.Chip)?.isChecked = true
                    }
                }
            }
            if (vm.consumeAutoEnqueue() && s.info.isPlaylist == false) enqueue()
        }
        is MainViewModel.Screen.Searching -> {
            info = null
            b.welcomeCard.visibility = View.GONE
            b.infoCard.visibility = View.GONE
            b.fetchProgress.visibility = View.VISIBLE
            showStatus(if (s.series) str(R.string.home_ischu_serialy, s.query) else str(R.string.home_ischu_na_youtube, s.query))
        }
        is MainViewModel.Screen.Results -> {
            b.fetchProgress.visibility = View.GONE
            showStatus(null)
            b.searchTitle.text = str(R.string.home_rezultaty, s.query)
            val kind = if (s.series) R.id.searchKindSeries else R.id.searchKindVideos
            if (b.searchKindGroup.checkedChipId != kind) b.searchKindGroup.check(kind)
            b.searchSection.reveal()
            b.welcomeCard.visibility = View.GONE
            b.searchList.layoutAnimation = android.view.animation.AnimationUtils.loadLayoutAnimation(this, R.anim.list_rise)
            b.searchList.adapter = SearchAdapter(s.list, onClick = { e ->
                b.urlInput.setText(e.url)
                fetch()
                b.scroll.smoothScrollTo(0, 0)
            }, onDownload = { e -> quickDownload(e) })
        }
        is MainViewModel.Screen.NothingFound -> {
            b.fetchProgress.visibility = View.GONE
            if (s.series) {
                // среди сериалов пусто — переключатель скрыт вместе со списком, поэтому предлагаем видео здесь
                showStatus(str(R.string.home_serialov_ne_naydeno))
                snackbar(str(R.string.home_serialov_ne_naydeno), Snackbar.LENGTH_LONG)
                    .setAction(str(R.string.home_iskat_video)) { vm.search(s.query, false) }
                    .show()
            } else {
                showStatus(str(R.string.home_nichego_ne_naydeno_poprobuyte))
            }
        }
        is MainViewModel.Screen.Failed -> {
            b.fetchProgress.visibility = View.GONE
            b.infoCard.visibility = View.GONE
            showError(s.raw)
        }
    }
}

/** Превью сразу после вставки ссылки, до ответа yt-dlp. [thumb] — ссылка на картинку или значок-ресурс. */
internal fun MainActivity.showPreview(url: String, thumb: Any?, item: String, title: String, meta: String?, platform: String) {
    val samePreview = previewUrl == url
    previewUrl = url
    info = null
    b.infoCard.reveal()
    // название из oEmbed приходит вторым состоянием «Загрузка» — та же картинка не перезагружается
    b.thumb.showThumb(thumb, item)
    b.titleText.text = title
    b.metaText.text = meta.orEmpty()
    b.platformBadge.text = platform
    b.durationBadge.visibility = View.GONE
    // после карточки файла — снова обычный вид видео
    b.actionsRow.visibility = View.VISIBLE
    // обложка есть только у YouTube (по ID видео); у остальных карточек — после ответа сайта
    b.coverChip.visibility = if (InfoFetcher.youtubeId(url) != null) View.VISIBLE else View.GONE
    // качества выбираются сразу по пресетам: ответ yt-dlp только уточнит список,
    // а задача уже может стоять в очереди. Полный список — по настройке, по умолчанию только три быстрых варианта.
    val showAllQualities = Prefs.presetsWhileLoading
    listOf(b.qualityTitle, b.quickGroup).forEach { it.visibility = View.VISIBLE }
    b.qualityGroup.visibility = if (showAllQualities) View.VISIBLE else View.GONE
    b.subsChip.visibility = View.GONE
    if (!samePreview) {
        b.clipChip.isChecked = false
        b.clipChip.visibility = View.VISIBLE
        b.clipStart.setText("0:00")
        b.clipEnd.setText("")
        options = if (showAllQualities) Formats.presets() else Formats.presets().filter { it.height == 0 || it.height == 480 }
        val audioIdx = options.indexOfFirst { it.audioOnly }.takeIf { it >= 0 }
        bindQualityOptions(
            if (Prefs.startMode == "audio" && audioIdx != null) audioIdx
            else if (showAllQualities) Formats.defaultIndex(options)
            else 0
        )
    }
    b.formatsProgress.visibility = View.VISIBLE
    b.entriesSection.visibility = View.GONE
    // не ждём ответа сети: и скачать, и отложить, и обложку можно сразу
    b.downloadBtn.isEnabled = true
    b.laterBtn.isEnabled = true
    b.downloadBtn.text = str(R.string.home_skachat_3)
    fitInfoCard()
}

/**
 * Карточка видео целиком на экране: прокручиваем так, чтобы кнопка «Скачать» была видна
 * над нижним меню, но верх карточки (превью) не уезжал за край. Без ручной прокрутки.
 */
internal fun MainActivity.fitInfoCard() {
    // после появления карточки и анимации стартового блока — когда известны размеры
    b.scroll.postDelayed({
        if (isFinishing || b.infoCard.visibility != View.VISIBLE) return@postDelayed
        val d = resources.displayMetrics.density
        val r = android.graphics.Rect()
        b.downloadBtn.getDrawingRect(r)
        b.homeContent.offsetDescendantRectToMyCoords(b.downloadBtn, r)
        val cardTop = b.infoCard.top
        val navReserve = if (b.navCard.visibility == View.VISIBLE) b.navCard.height + (24 * d).toInt() else (16 * d).toInt()
        val visibleH = b.scroll.height - navReserve
        val needed = r.bottom - visibleH
        // не дальше верха карточки (с небольшим отступом) — превью и название остаются видны
        val target = needed.coerceAtMost(cardTop - (8 * d).toInt()).coerceAtLeast(0)
        if (target > b.scroll.scrollY) b.scroll.smoothScrollTo(0, target)
    }, revealDelay + 260)
}

internal fun MainActivity.showInfo(i: MediaInfo) {
    info = i
    b.welcomeCard.visibility = View.GONE
    hideError()
    b.infoCard.reveal()
    b.formatsProgress.visibility = View.GONE
    // 5.15: файл или картинки страницы — без качеств, фрагмента и обложки
    val file = i.file
    val plain = file != null || i.images
    b.actionsRow.visibility = if (plain) View.GONE else View.VISIBLE
    b.coverChip.visibility = View.VISIBLE
    listOf(b.qualityTitle, b.quickGroup, b.qualityGroup).forEach { it.visibility = if (plain) View.GONE else View.VISIBLE }
    b.clipChip.visibility = if (i.isPlaylist || i.isLive || plain) View.GONE else View.VISIBLE
    b.clipChip.isChecked = false
    b.clipEnd.setText(if (i.duration > 0) formatDuration(i.duration) else "")
    b.clipStart.setText("0:00")
    updateSubsTile()
    // картинка лучшего качества проявляется поверх превью, без пустой серой рамки
    b.thumb.showThumb(i.thumbnail ?: if (file != null) R.drawable.card_file else null, thumbItem(i.url))
    b.titleText.text = i.title

    b.platformBadge.text = if (file != null && !i.images) file.ext.uppercase().ifEmpty { str(R.string.ft_file) } else i.platform
    b.platformBadge.backgroundTintList = android.content.res.ColorStateList.valueOf(
        ContextCompat.getColor(this, when (i.platform) {
            "Twitch" -> R.color.twitch
            "YouTube" -> R.color.youtube
            else -> R.color.badge_bg
        })
    )
    val dur = when {
        i.isLive -> "LIVE"
        i.images && i.isPlaylist -> "${i.entries.size} " + plural(i.entries.size,
            str(R.string.xc_plural_kartinka), str(R.string.xc_plural_kartinki), str(R.string.xc_plural_kartinok))
        i.isPlaylist -> str(R.string.home_video_2, i.entries.size)
        plain -> ""
        else -> formatDuration(i.duration)
    }
    b.durationBadge.text = dur
    b.durationBadge.visibility = if (dur.isEmpty()) View.GONE else View.VISIBLE

    b.metaText.text = if (file != null) listOfNotNull(
        str(com.ytloader.app.FileProbe.typeLabel(file.name, file.mime)),
        i.uploader,
    ).joinToString(" · ")
    else listOfNotNull(
        i.uploader,
        i.views.takeIf { it > 0 }?.let { formatViews(it) },
        i.uploadDate?.takeIf { it.length == 8 }?.let { "${it.substring(6, 8)}.${it.substring(4, 6)}.${it.substring(0, 4)}" },
    ).joinToString(" · ")

    options = when {
        plain -> emptyList()
        i.isPlaylist -> Formats.presets()
        else -> Formats.forVideo(i)
    }
    // на стартовом экране выбран «Только звук» — сразу предлагаем звук
    val startIdx = if (Prefs.startMode == "audio") options.indexOfFirst { it.audioOnly }.takeIf { it >= 0 } else null
    bindQualityOptions(startIdx ?: Formats.defaultIndex(options))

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
    if (i.isLive) showStatus(str(R.string.home_eto_pryamoy_efir_skachaetsya))
    updateDownloadButton()
}

private fun MainActivity.bindQualityOptions(selectedIndex: Int) {
    b.qualityGroup.removeAllViews()
    val inflater = android.view.LayoutInflater.from(b.qualityGroup.context)
    options.forEachIndexed { index, option ->
        val chip = (inflater.inflate(R.layout.chip_pill, b.qualityGroup, false) as Chip).apply {
            id = View.generateViewId()
            text = option.label
            isCheckable = true
            tag = index
        }
        b.qualityGroup.addView(chip)
    }
    b.qualityGroup.check(b.qualityGroup.getChildAt(selectedIndex)?.id ?: View.NO_ID)
    updateQualityHint()
    syncQuickGroup()
}

internal fun MainActivity.selectedOption(): QualityOption? {
    val chip = b.qualityGroup.findViewById<Chip>(b.qualityGroup.checkedChipId) ?: return null
    return options.getOrNull(chip.tag as Int)
}

/** 5.15: кнопка «Субтитры» — у одного видео, если у него есть субтитры. */
internal fun MainActivity.updateSubsTile() {
    val i = info
    val show = i != null && i.file == null && !i.images && !i.isPlaylist && !i.isLive && i.subtitles.isNotEmpty()
    b.subsChip.visibility = if (show) View.VISIBLE else View.GONE
}

/** 5.15: субтитры отдельно от видео — язык и вид: файл .srt для плеера или текст .txt для чтения. */
internal fun MainActivity.askSubtitles() {
    val i = info ?: return
    val tracks = i.subtitles.takeIf { it.isNotEmpty() } ?: return
    var choice = 0
    MaterialAlertDialogBuilder(this)
        .setTitle(str(R.string.subs_title))
        .setSingleChoiceItems(tracks.map { it.name }.toTypedArray(), 0) { _, w -> choice = w }
        .setPositiveButton(str(R.string.subs_srt)) { _, _ -> addSubsTask(i, tracks[choice], "subs") }
        .setNeutralButton(str(R.string.subs_txt)) { _, _ -> addSubsTask(i, tracks[choice], "text") }
        .setNegativeButton(str(R.string.dl_otmena), null)
        .show()
}

private fun MainActivity.addSubsTask(i: MediaInfo, t: com.ytloader.app.SubTrack, job: String) {
    val lang = t.name.substringBefore(" — ")
    val dup = DownloadRepo.tasks.value.any { it.url == i.url && it.job == job && it.selector == t.selector && it.isActive }
    if (dup) { snack(str(R.string.subs_already)); return }
    DownloadRepo.add(listOf(DownloadTask(
        url = i.url, title = i.title,
        thumbnail = (b.thumb.shownThumb(thumbItem(i.url)) as? String) ?: i.thumbnail,
        platform = i.platform, quality = str(if (job == "text") R.string.subs_q_text else R.string.subs_q_srt, lang),
        selector = t.selector, audioOnly = false, job = job, infoJson = i.infoJson,
    )))
    DownloadService.start(this)
    b.subsChip.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    snackbar(str(R.string.subs_added), Snackbar.LENGTH_LONG)
        .setAction(str(R.string.home_smotret)) { openTab(R.id.nav_downloads) }
        .show()
    askNotificationsOnce()
}

/** 5.15: размер файла и свободное место; у картинок страницы — подсказка про выбор. */
private fun MainActivity.fileHint(i: MediaInfo) {
    val normal = com.google.android.material.color.MaterialColors.getColor(b.qualityHint, android.R.attr.textColorSecondary)
    b.qualityHint.setTextColor(normal)
    val f = i.file
    if (f == null) { b.qualityHint.text = str(R.string.img_hint); return }
    val free = runCatching { android.os.StatFs(cacheDir.absolutePath).availableBytes }.getOrDefault(-1L)
    val size = if (f.size > 0) com.ytloader.app.Formats.bytes(f.size) else str(R.string.file_size_unknown)
    val line = if (free >= 0) "$size · " + str(R.string.home_svobodno, com.ytloader.app.Formats.bytes(free)) else size
    val need = DownloadService.requiredSpace(f.size)
    if (f.size <= 0 || free !in 0 until need) { b.qualityHint.text = line; return }
    val text = android.text.SpannableString("$line\n" + str(R.string.home_malo_mesta_pered, com.ytloader.app.Formats.bytes(need)))
    text.setSpan(
        android.text.style.ForegroundColorSpan(
            com.google.android.material.color.MaterialColors.getColor(b.qualityHint, com.google.android.material.R.attr.colorError)),
        line.length + 1, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    b.qualityHint.text = text
}

/** «MP4 · H.264 · Full HD · ~350 МБ · свободно 12 ГБ» + предупреждение о месте или кодеке 4K. */
internal fun MainActivity.updateQualityHint() {
    val normal = com.google.android.material.color.MaterialColors.getColor(b.qualityHint, android.R.attr.textColorSecondary)
    b.qualityHint.setTextColor(normal)
    if (previewUrl != null) {
        b.qualityHint.text = str(if (Prefs.presetsWhileLoading) R.string.home_kachestvo_mozhno_srazu else R.string.home_poluchayu_dostupnye_kachestva)
        return
    }
    info?.takeIf { it.file != null || it.images }?.let { fileHint(it); return }
    val o = selectedOption()
    val base = o?.sub.orEmpty()
    if (o == null || o.size <= 0) {
        b.qualityHint.text = base
        return
    }
    val free = runCatching { android.os.StatFs(cacheDir.absolutePath).availableBytes }.getOrDefault(-1L)
    val need = DownloadService.requiredSpace(o.size)
    val lowSpace = free in 0 until need
    val warn = when {
        lowSpace -> str(R.string.home_malo_mesta_pered, com.ytloader.app.Formats.bytes(need))
        !o.audioOnly && o.height >= 1440 && o.codec != null && o.codec != "H.264" -> str(R.string.home_4k_kodek, o.codec)
        else -> null
    }
    val line = if (free >= 0) "$base · " + str(R.string.home_svobodno, com.ytloader.app.Formats.bytes(free)) else base
    if (warn == null) { b.qualityHint.text = line; return }
    // красным — только строка о нехватке места, сведения о формате остаются обычными
    val text = android.text.SpannableString("$line\n$warn")
    if (lowSpace) text.setSpan(
        android.text.style.ForegroundColorSpan(
            com.google.android.material.color.MaterialColors.getColor(b.qualityHint, com.google.android.material.R.attr.colorError)),
        line.length + 1, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    b.qualityHint.text = text
}

internal fun MainActivity.updateDownloadButton() {
    val i = info ?: return
    if (i.isPlaylist) {
        val n = i.entries.count { it.checked }
        b.entriesTitle.text = str(if (i.images) R.string.img_selected else R.string.home_epizody_vybrano_iz, n, i.entries.size)
        b.selectAllBtn.text = if (i.entries.all { it.checked }) str(R.string.home_snyat_vse) else str(R.string.home_vybrat_vse)
        b.downloadBtn.text = if (n > 0) str(R.string.home_skachat_2, n) else str(R.string.home_nichego_ne_vybrano)
        b.downloadBtn.isEnabled = n > 0
        b.laterBtn.isEnabled = n > 0
    } else {
        b.downloadBtn.text = when {
            i.file?.isImage == true -> str(R.string.file_download_image)
            i.file != null -> str(R.string.file_download)
            else -> str(R.string.home_skachat_3)
        }
        b.downloadBtn.isEnabled = true
        b.laterBtn.isEnabled = !i.isLive
    }
}

// ---------- Загрузка ----------

/** «Скачать позже»: через полчаса, час, ночью или в выбранное время. */
internal fun MainActivity.askSchedule() {
    // можно и до ответа с форматами: задача встанет в очередь и дождётся данных сама
    if (info == null && previewUrl == null) return
    val now = java.util.Calendar.getInstance()
    fun at(h: Int, m: Int): Long = (now.clone() as java.util.Calendar).apply {
        set(java.util.Calendar.HOUR_OF_DAY, h); set(java.util.Calendar.MINUTE, m); set(java.util.Calendar.SECOND, 0)
        if (timeInMillis <= System.currentTimeMillis() + 60_000) add(java.util.Calendar.DAY_OF_MONTH, 1)
    }.timeInMillis
    val items = listOf(
        str(R.string.sched_cherez_30) to { enqueue(System.currentTimeMillis() + 30 * 60_000L) },
        str(R.string.sched_cherez_chas) to { enqueue(System.currentTimeMillis() + 60 * 60_000L) },
        str(R.string.sched_nochyu) to { enqueue(at(2, 0)) },
        str(R.string.sched_vybrat_vremya) to {
            val picker = com.google.android.material.timepicker.MaterialTimePicker.Builder()
                .setTimeFormat(com.google.android.material.timepicker.TimeFormat.CLOCK_24H)
                .setHour((now.get(java.util.Calendar.HOUR_OF_DAY) + 1) % 24).setMinute(0)
                .setTitleText(str(R.string.sched_kogda_nachat))
                .build()
            picker.addOnPositiveButtonClickListener { enqueue(at(picker.hour, picker.minute)) }
            picker.show(supportFragmentManager, "schedule")
        },
    )
    val d = MaterialAlertDialogBuilder(this)
        .setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }
        .setNegativeButton(str(R.string.dl_otmena), null)
    // Android 12+ (а на 14 — по умолчанию) без «Будильников и напоминаний» загрузка может начаться
    // с опозданием или только уведомлением — объясняем сразу, при выборе времени
    if (android.os.Build.VERSION.SDK_INT >= 31 && !com.ytloader.app.Scheduler.canExact(this)) {
        d.setCustomTitle(dialogTitleWithHint(str(R.string.sched_skachat_pozzhe), str(R.string.sched_exact_hint)))
        d.setNeutralButton(str(R.string.sched_exact_btn)) { _, _ ->
            runCatching {
                startActivity(Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
            }
        }
    } else d.setTitle(str(R.string.sched_skachat_pozzhe))
    d.show()
}

/** Заголовок диалога со списком и поясняющей строкой под ним (у таких диалогов нет текста). */
internal fun MainActivity.dialogTitleWithHint(title: String, hint: String): View {
    val pad = (24 * resources.displayMetrics.density).toInt()
    return android.widget.LinearLayout(this).apply {
        orientation = android.widget.LinearLayout.VERTICAL
        setPadding(pad, pad, pad, pad / 3)
        addView(android.widget.TextView(context).apply {
            text = title
            androidx.core.widget.TextViewCompat.setTextAppearance(this,
                com.google.android.material.R.style.TextAppearance_Material3_HeadlineSmall)
        })
        addView(android.widget.TextView(context).apply {
            text = hint
            setPadding(0, pad / 3, 0, 0)
            androidx.core.widget.TextViewCompat.setTextAppearance(this,
                com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setTextColor(com.google.android.material.color.MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
        })
    }
}

/**
 * 5.15: файл по ссылке или картинки страницы — загрузка файла без yt-dlp.
 * Картинка со страницы качается по своей ссылке, страница — для заголовка Referer.
 */
internal fun MainActivity.fileTasks(i: MediaInfo): List<DownloadTask> {
    val f = i.file
    if (f != null) {
        val pageImage = i.images && f.url != i.url
        return listOf(DownloadTask(
            url = if (pageImage) f.url else i.url, title = i.title, thumbnail = i.thumbnail, platform = i.platform,
            quality = com.ytloader.app.FileProbe.qualityLabel(f.name, f.mime), selector = "", audioOnly = false,
            job = "file", referer = if (pageImage) i.url else null, expectedSize = f.size.coerceAtLeast(0),
        ))
    }
    val picked = i.entries.filter { it.checked }
    // несколько картинок одной страницы — своя папка, как у серий
    val folder = if (Prefs.seriesFolder && picked.size > 1) i.title else null
    return picked.map { e ->
        val name = com.ytloader.app.FileProbe.nameFromUrl(e.url)
        DownloadTask(
            url = e.url, title = if (picked.size > 1 || i.entries.size > 1) "${i.title} (${e.episodeNo})" else i.title,
            thumbnail = e.thumbnail, platform = i.platform,
            quality = if (com.ytloader.app.FileProbe.extOf(name).isEmpty()) str(R.string.ft_image)
            else com.ytloader.app.FileProbe.qualityLabel(name, null),
            selector = "", audioOnly = false, job = "file", referer = i.url, folder = folder,
        )
    }
}

internal fun MainActivity.enqueue(startAt: Long = 0) {
    val i = info
    val pendingUrl = previewUrl
    if (i == null && pendingUrl == null) return
    if (i != null && (i.file != null || i.images)) {
        val files = fileTasks(i)
        if (files.isEmpty()) return
        submitTasks(files, startAt)
        return
    }
    val o = selectedOption() ?: run { snack(str(R.string.home_vyberite_kachestvo)); return }
    var quality = if (o.audioOnly) str(R.string.home_zvuk, o.sub.substringBefore(" ·")) else o.label
    var section: String? = null
    if (i?.isPlaylist != true && b.clipChip.isChecked) {
        val st = parseTime(b.clipStart.text?.toString().orEmpty())
        val en = parseTime(b.clipEnd.text?.toString().orEmpty())
        b.clipStartLayout.error = if (st == null) str(R.string.home_format_mm_ss) else null
        b.clipEndLayout.error = if (en == null || (st != null && en <= st)) str(R.string.home_pozzhe_nachala) else null
        if (st == null || en == null || en <= st) return
        section = "*$st-$en"
        quality += str(R.string.home_fragment, formatDuration(st).ifEmpty { "0:00" }, formatDuration(en))
    }
    if (i == null && pendingUrl != null) {
        vm.consumeAutoEnqueue()
        // заголовок ещё не пришёл — ставим ссылку, TitleFiller подменит её названием
        val shown = b.titleText.text?.toString().orEmpty()
        val pendingTitle = shown.takeIf { it.isNotBlank() && it != str(R.string.home_zagruzhayu) } ?: pendingUrl
        submitTasks(listOf(DownloadTask(
            url = pendingUrl, title = pendingTitle,
            thumbnail = InfoFetcher.youtubeId(pendingUrl)?.let(com.ytloader.app.TitleFiller::thumbUrl),
            platform = hostPlatform(pendingUrl), quality = quality, selector = o.selector, audioOnly = o.audioOnly,
            section = section, preciseCut = section != null && b.clipPrecise.isChecked,
        )), startAt)
        return
    }
    i ?: return
    val tasks = if (i.isPlaylist) {
        val picked = i.entries.filter { it.checked }
        // несколько серий одного сериала/плейлиста — своя папка и номера серий в имени
        val series = Prefs.seriesFolder && picked.size > 1
        val folder = if (series) i.title else null
        picked.map { e ->
            DownloadTask(
                url = e.url, title = e.title, thumbnail = e.thumbnail ?: i.thumbnail,
                platform = i.platform, quality = quality, selector = o.selector, audioOnly = o.audioOnly,
                folder = folder, prefix = if (series) episodePrefix(e, i.entries.size) else null,
            )
        }
    } else listOf(
        DownloadTask(
            // та же картинка, что на карточке: она уже в кэше, и превью в загрузках появляется сразу
            url = i.url, title = i.title, thumbnail = (b.thumb.shownThumb(thumbItem(i.url)) as? String)
                ?: InfoFetcher.youtubeId(i.url)?.let { com.ytloader.app.TitleFiller.thumbUrl(it) } ?: i.thumbnail,
            platform = i.platform, quality = quality, selector = o.selector, audioOnly = o.audioOnly,
            section = section,
            infoJson = i.infoJson,
            // D12: проверка места по известному размеру; у фрагмента размер меньше — не проверяем по полному
            expectedSize = if (section == null) o.size else 0,
            preciseCut = section != null && b.clipPrecise.isChecked,
        )
    )
    if (tasks.isEmpty()) return
    submitTasks(tasks, startAt)
}

/** В очередь (или по расписанию) с подсказкой «Смотреть»; одна и та же загрузка дважды не ставится. */
internal fun MainActivity.submitTasks(tasks: List<DownloadTask>, startAt: Long) {
    if (startAt > 0) {
        val whenText = com.ytloader.app.Scheduler.timeText(startAt)
        DownloadRepo.add(tasks.map { it.copy(startAt = startAt, message = str(R.string.sched_nachnetsya, whenText)) })
        com.ytloader.app.TitleFiller.fill(tasks)
        com.ytloader.app.Scheduler.arm(this)
        b.downloadBtn.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        snackbar(str(R.string.sched_zaplanirovano, tasks.size, whenText), Snackbar.LENGTH_LONG)
            .setAction(str(R.string.home_smotret)) { openTab(R.id.nav_downloads) }
            .show()
        askNotificationsOnce()
        return
    }
    val dup = tasks.size == 1 && DownloadRepo.tasks.value.any {
        it.url == tasks[0].url && it.selector == tasks[0].selector && it.section == tasks[0].section && it.isActive
    }
    if (dup) { snack(str(if (tasks[0].isFileJob) R.string.file_already else R.string.home_eto_video_uzhe_skachivaetsya)); return }
    DownloadRepo.add(tasks)
    com.ytloader.app.TitleFiller.fill(tasks)
    DownloadService.start(this)
    b.downloadBtn.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    snackbar(if (tasks.size == 1) str(R.string.home_zagruzka_nachalas) else str(R.string.home_v_ochered_dobavleno, tasks.size), Snackbar.LENGTH_LONG)
        .setAction(str(R.string.home_smotret)) { openTab(R.id.nav_downloads) }
        .show()
    askNotificationsOnce()
}

/** «Скачать» прямо из результатов поиска: без карточки и без ожидания форматов. */
internal fun MainActivity.quickDownload(e: com.ytloader.app.Entry) {
    com.ytloader.app.Recents.addLink(e.url, e.title)
    queueDefault(e.url, e.title, e.thumbnail, "YouTube")
}

/**
 * Сразу в очередь с качеством по умолчанию — без открытия карточки и сетевого ответа.
 * У YouTube вместо названия сначала ставится ссылка: её подменит TitleFiller.
 */
internal fun MainActivity.queueDefault(
    url: String,
    title: String? = null,
    thumbnail: String? = null,
    platform: String = hostPlatform(url),
) {
    val presets = Formats.presets()
    val o = if (Prefs.startMode == "audio") presets.first { it.audioOnly } else presets[Formats.defaultIndex(presets)]
    val ytId = InfoFetcher.youtubeId(url)
    submitTasks(listOf(DownloadTask(
        url = url,
        title = title?.takeIf { it.isNotBlank() } ?: url.takeIf { ytId != null } ?: platform,
        thumbnail = thumbnail ?: ytId?.let { com.ytloader.app.TitleFiller.thumbUrl(it) },
        platform = platform,
        quality = if (o.audioOnly) str(R.string.home_zvuk, Prefs.audioFormat.uppercase()) else o.label,
        selector = o.selector, audioOnly = o.audioOnly,
    )), 0)
}

/** Чья картинка на карточке: у YouTube — ID видео (ссылки youtu.be и watch дают одну запись). */
internal fun thumbItem(url: String): String = InfoFetcher.youtubeId(url) ?: url

/** «S01E05 - » для сезонов, «05 - » для обычного плейлиста. */
internal fun episodePrefix(e: com.ytloader.app.Entry, total: Int): String? = when {
    e.seasonNo > 0 -> String.format(java.util.Locale.ROOT, "S%02dE%02d - ", e.seasonNo, e.episodeNo)
    e.episodeNo > 0 -> String.format(java.util.Locale.ROOT, "%0${maxOf(2, total.toString().length)}d - ", e.episodeNo)
    else -> null
}

/** «1:23», «01:02:03» или «83» → секунды. */
internal fun MainActivity.parseTime(t: String): Long? {
    val parts = t.trim().split(':')
    if (parts.isEmpty() || parts.size > 3 || parts.any { it.isEmpty() || it.toLongOrNull() == null }) return null
    return parts.fold(0L) { acc, p -> acc * 60 + p.toLong() }
}

internal fun MainActivity.saveCover() {
    val i = info
    // обложку YouTube можно сохранить ещё до ответа с форматами — ID уже известен из ссылки
    val url = i?.url ?: previewUrl ?: return
    val id = InfoFetcher.youtubeId(url)
    val urls = buildList {
        if (id != null) { add("https://i.ytimg.com/vi/$id/maxresdefault.jpg"); add("https://i.ytimg.com/vi/$id/sddefault.jpg") }
        i?.thumbnail?.let { add(it) }
    }
    if (urls.isEmpty()) return
    snack(str(R.string.home_sohranyayu_oblozhku))
    lifecycleScope.launch {
        val title = i?.title?.takeIf { it.isNotBlank() } ?: b.titleText.text?.toString()?.takeIf { it.isNotBlank() }
        val r = withContext(Dispatchers.IO) {
            runCatching { Saver.saveImage(this@saveCover, Saver.fetchImage(urls), title ?: str(R.string.ui_main_oblozhka)) }
        }
        r.onSuccess { snack(str(R.string.home_oblozhka_sohranena, it)) }
            .onFailure { AppLog.e("UI", "Обложка", it); snack(str(R.string.xc_cover_save_failed)) }
    }
}

internal fun MainActivity.updateEndIcon() {
    val empty = b.urlInput.text.isNullOrEmpty()
    b.urlLayout.setEndIconDrawable(if (empty) R.drawable.ic_paste else R.drawable.ic_close)
    b.urlLayout.endIconContentDescription = if (empty) str(R.string.home_vstavit) else str(R.string.home_ochistit)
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
internal fun MainActivity.markQuick(id: Int) {
    b.quickBest.isSelected = id == R.id.quickBest
    b.quickEco.isSelected = id == R.id.quickEco
    b.quickAudio.isSelected = id == R.id.quickAudio
}

/** Подсветить быстрый вариант, если выбранный чип ему соответствует. */
internal fun MainActivity.syncQuickGroup() {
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

internal fun MainActivity.refreshWelcome() {
    b.welcomeCard.visibility = View.GONE
}

// ---------- Стартовый экран ----------

internal fun MainActivity.setStartMode(mode: String, v: View) {
    if (Prefs.startMode == mode) return
    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    Prefs.startMode = mode
    renderStartMode()
}

internal fun MainActivity.renderStartMode() {
    val audio = Prefs.startMode == "audio"
    b.modeVideo.isSelected = !audio
    b.modeAudio.isSelected = audio
}

/** Список «Недавние»: нажали — снова открыли, крестик — убрали. */
internal fun MainActivity.renderRecents() {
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
    if (heroReady) hero.setHidden(b.heroFooter, items.isEmpty())
    else b.heroFooter.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
}

internal fun MainActivity.showError(raw: String) {
    // только строки ошибки: предупреждения yt-dlp (теперь они не скрыты) не должны менять текст
    val r = com.ytloader.app.YtErrors.errorPart(raw).lowercase()
    b.errorTitle.text = when {
        "unsupported url" in r -> str(R.string.home_etot_sayt_ne_podderzhivaetsya)
        "unable to resolve host" in r || "timed out" in r || "network" in r -> str(R.string.home_net_svyazi_s_saytom)
        else -> str(R.string.home_ne_poluchilos_otkryt_video)
    }
    b.errorText.text = DownloadService.humanError(raw).removePrefix(str(R.string.home_oshibka))
    b.errUpdate.visibility = if ("403" in r || "sign in" in r || "older than 90 days" in raw.lowercase() || "unsupported url" in r || "unable to extract" in r)
        View.VISIBLE else View.GONE
    // сайт не поддерживается или видео не нашлось — во встроенном браузере можно взять поток со страницы
    val pageUrl = extractUrl(b.urlInput.text?.toString().orEmpty())
    b.errBrowser.visibility = if (pageUrl != null && ("unsupported url" in r || "unable to extract" in r || "no video" in r))
        View.VISIBLE else View.GONE
    b.errBrowser.setOnClickListener {
        startActivity(Intent(this, BrowserActivity::class.java).putExtra(BrowserActivity.EXTRA_URL, pageUrl))
    }
    b.errorCard.reveal()
    showStatus(null)
    refreshWelcome()
}

internal fun MainActivity.hideError() {
    b.errorCard.visibility = View.GONE
}

internal fun MainActivity.formatViews(v: Long): String = when {
    v >= 1_000_000_000 -> str(R.string.home_1f_mlrd_prosmotrov).format(v / 1e9)
    v >= 1_000_000 -> str(R.string.home_1f_mln_prosmotrov).format(v / 1e6)
    v >= 1_000 -> str(R.string.home_0f_tys_prosmotrov).format(v / 1e3)
    else -> str(R.string.home_prosmotrov, v)
}

/** Набор высот видео — по нему понятно, изменился ли список качеств. */
internal fun heightsOf(i: MediaInfo): Set<Int> = i.formats.map { it.height }.toSet()

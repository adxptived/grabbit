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

// Главная вкладка: ввод ссылки и поиск, карточка видео, выбор качества,
// стартовый экран («Видео / Только звук», «Недавние»). Состояние — в MainActivity и MainViewModel.

internal fun MainActivity.extractUrl(text: String): String? = extractUrls(text).firstOrNull()

/** Все ссылки из текста (по одной на видео, без повторов). */
internal fun MainActivity.extractUrls(text: String): List<String> =
    Regex("https?://\\S+").findAll(text).map { it.value.trimEnd(')', ']', '.', ',', ';') }.distinct().toList()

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
    val best = presets.first { !it.audioOnly }
    val audio = presets.first { it.audioOnly }
    var choice = if (Prefs.startMode == "audio") 1 else 0
    MaterialAlertDialogBuilder(this)
        // у диалога со списком вариантов не бывает текста — всё нужное в заголовке
        .setTitle(str(R.string.home_skachat, urls.size, plural(urls.size, "ссылку", "ссылки", "ссылок")))
        .setSingleChoiceItems(arrayOf(str(R.string.home_video_v_luchshem_kachestve), str(R.string.home_tolko_zvuk, Prefs.audioFormat.uppercase())), choice) { _, w -> choice = w }
        .setPositiveButton(str(R.string.home_skachat_vse)) { _, _ ->
            val o = if (choice == 1) audio else best
            val tasks = urls.map { u ->
                DownloadTask(
                    url = u, title = u, thumbnail = null, platform = hostPlatform(u),
                    quality = if (o.audioOnly) str(R.string.home_zvuk, Prefs.audioFormat.uppercase()) else o.label,
                    selector = o.selector, audioOnly = o.audioOnly,
                )
            }.filter { t -> DownloadRepo.tasks.value.none { it.url == t.url && it.isActive } }
            if (tasks.isEmpty()) { snack(str(R.string.home_eti_ssylki_uzhe_skachivayutsya)); return@setPositiveButton }
            DownloadRepo.add(tasks)
            urls.forEach { com.ytloader.app.Recents.addLink(it, null) }
            DownloadService.start(this)
            b.urlInput.setText("")
            snackbar(str(R.string.home_v_ochered_dobavleno, tasks.size), Snackbar.LENGTH_LONG)
                .setAction(str(R.string.home_smotret)) { openTab(R.id.nav_downloads) }
                .show()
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

internal fun MainActivity.hostPlatform(url: String): String {
    val h = Uri.parse(url).host.orEmpty().lowercase()
    return when {
        "youtu" in h -> "YouTube"
        "twitch" in h -> "Twitch"
        "vk" in h -> "VK"
        "rutube" in h -> "Rutube"
        "tiktok" in h -> "TikTok"
        else -> h.removePrefix("www.").removePrefix("m.").substringBefore('.').replaceFirstChar { it.uppercase() }.ifEmpty { str(R.string.home_video) }
    }
}

internal fun MainActivity.search(query: String) {
    b.urlLayout.error = null
    hideKeyboard()
    com.ytloader.app.Recents.addSearch(query)
    vm.search(query)
}

/** Экран по состоянию ViewModel. */
internal fun MainActivity.render(s: MainViewModel.Screen) {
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
            if (s.ytId != null) {
                showPreview("https://i.ytimg.com/vi/${s.ytId}/hqdefault.jpg", s.title ?: str(R.string.home_zagruzhayu), s.author, "YouTube")
            } else {
                info = null
                b.infoCard.visibility = View.GONE
            }
            b.fetchProgress.visibility = if (s.ytId == null) View.VISIBLE else View.GONE
            showStatus(if (Engine.state.value is Engine.State.Ready) null else str(R.string.dl_zhdu_zapuska_dvizhka))
        }
        is MainViewModel.Screen.Loaded -> {
            com.ytloader.app.Recents.addLink(s.info.url, s.info.title)
            b.fetchProgress.visibility = View.GONE
            showStatus(null)
            if (info !== s.info) {
                val cur = info
                if (cur != null && cur.url == s.info.url && heightsOf(cur) == heightsOf(s.info)) {
                    // пришёл полный ответ yt-dlp для той же карточки — выбор пользователя не трогаем
                    info = s.info
                } else {
                    val keep = selectedOption()?.let { it.audioOnly to it.height }
                    showInfo(s.info)
                    // список качеств уточнился — оставляем то же качество, если оно есть
                    if (cur?.url == s.info.url && keep != null) {
                        val idx = options.indexOfFirst { it.audioOnly == keep.first && it.height == keep.second }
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
            b.searchList.adapter = SearchAdapter(s.list) { e ->
                b.urlInput.setText(e.url)
                fetch()
                b.scroll.smoothScrollTo(0, 0)
            }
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

/** Превью сразу после вставки ссылки, до ответа yt-dlp. */
internal fun MainActivity.showPreview(thumb: String, title: String, meta: String?, platform: String) {
    info = null
    b.infoCard.reveal()
    b.thumb.load(thumb) { crossfade(true) }
    b.titleText.text = title
    b.metaText.text = meta.orEmpty()
    b.platformBadge.text = platform
    b.durationBadge.visibility = View.GONE
    b.qualityGroup.removeAllViews()
    b.qualityHint.text = str(R.string.home_poluchayu_dostupnye_kachestva)
    b.formatsProgress.visibility = View.VISIBLE
    b.entriesSection.visibility = View.GONE
    b.downloadBtn.isEnabled = false
    b.downloadBtn.text = str(R.string.home_podozhdite)
}

internal fun MainActivity.showInfo(i: MediaInfo) {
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
        i.isPlaylist -> str(R.string.home_video_2, i.entries.size)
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
    showAudioLangs(i)

    if (i.isPlaylist && i.entries.isNotEmpty()) {
        b.entriesSection.visibility = View.VISIBLE
        // уже скачанные серии — с пометкой и без галочки: «Скачать» докачает только новые
        val done = com.ytloader.app.Episodes.downloadedUrls(DownloadRepo.tasks.value)
        var marked = 0
        i.entries.forEach { e ->
            e.downloaded = com.ytloader.app.Episodes.normalize(e.url) in done
            if (e.downloaded) { e.checked = false; marked++ }
        }
        if (marked > 0) showStatus(if (marked == i.entries.size) str(R.string.home_vse_uzhe_skachany) else str(R.string.home_uzhe_skachany, marked))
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

/** Чипы «Озвучка», если у видео несколько звуковых дорожек. */
internal fun MainActivity.showAudioLangs(i: MediaInfo) {
    val g = b.audioLangGroup
    g.removeAllViews()
    if (i.isPlaylist || i.audioLangs.size < 2) { b.audioLangSection.visibility = View.GONE; return }
    b.audioLangSection.visibility = View.VISIBLE
    val codes = listOf<String?>(null) + i.audioLangs
    codes.forEach { code ->
        val chip = (android.view.LayoutInflater.from(g.context).inflate(R.layout.chip_pill, g, false) as Chip).apply {
            id = View.generateViewId()
            text = code?.let { Formats.langName(it) } ?: str(R.string.home_ozvuchka_avto)
            isCheckable = true
            tag = code
            setEnsureMinTouchTargetSize(false)
        }
        g.addView(chip)
    }
    // предпочитаемая озвучка из настроек, если она есть у этого видео
    val pref = Prefs.audioLang?.takeIf { it in i.audioLangs }
    (0 until g.childCount).map { g.getChildAt(it) as Chip }.firstOrNull { it.tag == pref }?.isChecked = true
}

/** Выбранная озвучка; для плейлистов и «Как на сайте» — из настроек. */
internal fun MainActivity.selectedAudioLang(i: MediaInfo): String? {
    if (b.audioLangSection.visibility != View.VISIBLE) return Prefs.audioLang
    return b.audioLangGroup.findViewById<Chip>(b.audioLangGroup.checkedChipId)?.tag as? String
}

/** «Выбрать…»: все, только новые, по номерам или сезон целиком. */
internal fun MainActivity.pickEpisodes() {
    val i = info ?: return
    val adapter = entriesAdapter ?: return
    val seasons = i.entries.map { it.seasonNo }.filter { it > 0 }.distinct()
    val items = buildList<Pair<String, () -> Unit>> {
        add(str(R.string.home_vse_serii) to { adapter.setWhere { true } })
        if (i.entries.any { it.downloaded }) add(str(R.string.home_tolko_novye) to { adapter.setWhere { !it.downloaded } })
        if (seasons.size > 1) seasons.forEach { s -> add(str(R.string.home_sezon_n, s) to { adapter.setWhere { it.seasonNo == s } }) }
        add(str(R.string.home_po_nomeram) to { askEpisodeNumbers() })
    }
    MaterialAlertDialogBuilder(this)
        .setTitle(str(R.string.home_vybor_serij))
        .setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }
        .show()
}

internal fun MainActivity.askEpisodeNumbers() {
    val i = info ?: return
    val adapter = entriesAdapter ?: return
    val ctx = this
    val layout = com.google.android.material.textfield.TextInputLayout(ctx).apply {
        hint = str(R.string.home_nomera_hint)
        val pad = (20 * resources.displayMetrics.density).toInt()
        setPadding(pad, pad / 2, pad, 0)
    }
    val input = com.google.android.material.textfield.TextInputEditText(layout.context).apply {
        inputType = android.text.InputType.TYPE_CLASS_TEXT
        isSingleLine = true
    }
    layout.addView(input)
    val dlg = MaterialAlertDialogBuilder(ctx)
        .setTitle(str(R.string.home_po_nomeram).removeSuffix("…"))
        .setView(layout)
        .setPositiveButton(str(R.string.dl_gotovo), null)
        .setNegativeButton(str(R.string.dl_otmena), null)
        .create()
    dlg.setOnShowListener {
        input.requestFocus()
        dlg.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val set = com.ytloader.app.Episodes.parse(input.text?.toString().orEmpty(), i.entries)
            if (set == null || set.isEmpty()) {
                layout.error = str(R.string.home_nomera_oshibka, i.entries.size)
            } else {
                adapter.setIndices(set)
                dlg.dismiss()
            }
        }
    }
    dlg.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    dlg.show()
}

internal fun MainActivity.selectedOption(): QualityOption? {
    val chip = b.qualityGroup.findViewById<Chip>(b.qualityGroup.checkedChipId) ?: return null
    return options.getOrNull(chip.tag as Int)
}

internal fun MainActivity.updateQualityHint() {
    b.qualityHint.text = selectedOption()?.sub.orEmpty()
}

internal fun MainActivity.updateDownloadButton() {
    val i = info ?: return
    if (i.isPlaylist) {
        val n = i.entries.count { it.checked }
        b.entriesTitle.text = str(R.string.home_epizody_vybrano_iz, n, i.entries.size)
        b.selectAllBtn.text = if (i.entries.all { it.checked }) str(R.string.home_snyat_vse) else str(R.string.home_vybrat_vse)
        b.downloadBtn.text = if (n > 0) str(R.string.home_skachat_2, n) else str(R.string.home_nichego_ne_vybrano)
        b.downloadBtn.isEnabled = n > 0
    } else {
        b.downloadBtn.text = str(R.string.home_skachat_3)
        b.downloadBtn.isEnabled = true
    }
}

// ---------- Загрузка ----------

internal fun MainActivity.enqueue() {
    val i = info ?: return
    val o = selectedOption() ?: run { snack(str(R.string.home_vyberite_kachestvo)); return }
    var quality = if (o.audioOnly) str(R.string.home_zvuk, o.sub.substringBefore(" ·")) else o.label
    var section: String? = null
    if (!i.isPlaylist && b.clipChip.isChecked) {
        val st = parseTime(b.clipStart.text?.toString().orEmpty())
        val en = parseTime(b.clipEnd.text?.toString().orEmpty())
        b.clipStartLayout.error = if (st == null) str(R.string.home_format_mm_ss) else null
        b.clipEndLayout.error = if (en == null || (st != null && en <= st)) str(R.string.home_pozzhe_nachala) else null
        if (st == null || en == null || en <= st) return
        section = "*$st-$en"
        quality += str(R.string.home_fragment, formatDuration(st).ifEmpty { "0:00" }, formatDuration(en))
    }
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
                audioLang = selectedAudioLang(i),
            )
        }
    } else listOf(
        DownloadTask(
            url = i.url, title = i.title, thumbnail = i.thumbnail,
            platform = i.platform, quality = quality, selector = o.selector, audioOnly = o.audioOnly,
            section = section,
            infoJson = i.infoJson,
            audioLang = selectedAudioLang(i),
        )
    )
    if (tasks.isEmpty()) return
    val dup = tasks.size == 1 && DownloadRepo.tasks.value.any {
        it.url == tasks[0].url && it.selector == tasks[0].selector && it.section == tasks[0].section && it.isActive
    }
    if (dup) { snack(str(R.string.home_eto_video_uzhe_skachivaetsya)); return }
    DownloadRepo.add(tasks)
    DownloadService.start(this)
    b.downloadBtn.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    snackbar(if (tasks.size == 1) str(R.string.home_zagruzka_nachalas) else str(R.string.home_v_ochered_dobavleno, tasks.size), Snackbar.LENGTH_LONG)
        .setAction(str(R.string.home_smotret)) { openTab(R.id.nav_downloads) }
        .show()
}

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
    val i = info ?: return
    val id = InfoFetcher.youtubeId(i.url)
    val urls = buildList {
        if (id != null) { add("https://i.ytimg.com/vi/$id/maxresdefault.jpg"); add("https://i.ytimg.com/vi/$id/sddefault.jpg") }
        i.thumbnail?.let { add(it) }
    }
    snack(str(R.string.home_sohranyayu_oblozhku))
    lifecycleScope.launch {
        val r = withContext(Dispatchers.IO) { runCatching { Saver.saveImage(this@saveCover, Saver.fetchImage(urls), i.title) } }
        r.onSuccess { snack(str(R.string.home_oblozhka_sohranena, it)) }
            .onFailure { AppLog.e("UI", "Обложка", it); snack("Не удалось сохранить обложку") }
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
    val r = raw.lowercase()
    b.errorTitle.text = when {
        "unsupported url" in r -> str(R.string.home_etot_sayt_ne_podderzhivaetsya)
        "unable to resolve host" in r || "timed out" in r || "network" in r -> str(R.string.home_net_svyazi_s_saytom)
        else -> str(R.string.home_ne_poluchilos_otkryt_video)
    }
    b.errorText.text = DownloadService.humanError(raw).removePrefix(str(R.string.home_oshibka))
    b.errUpdate.visibility = if ("403" in r || "sign in" in r || "older than" in r || "unsupported url" in r || "unable to extract" in r)
        View.VISIBLE else View.GONE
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

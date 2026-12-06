@file:Suppress("TooManyFunctions")

package com.ytloader.app.ui

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.text.Editable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.AnimationUtils
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.R as M
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import com.google.android.material.snackbar.Snackbar
import com.ytloader.app.AppLog
import com.ytloader.app.AppUpdater
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.Engine
import com.ytloader.app.Entry
import com.ytloader.app.FileProbe
import com.ytloader.app.Formats
import com.ytloader.app.InfoFetcher
import com.ytloader.app.Links
import com.ytloader.app.MediaInfo
import com.ytloader.app.Prefs
import com.ytloader.app.QualityOption
import com.ytloader.app.QualityRules
import com.ytloader.app.R
import com.ytloader.app.Recents
import com.ytloader.app.Saver
import com.ytloader.app.ScheduleConditionSpec
import com.ytloader.app.Scheduler
import com.ytloader.app.SubTrack
import com.ytloader.app.TaskOps
import com.ytloader.app.TitleFiller
import com.ytloader.app.YtErrors
import com.ytloader.app.databinding.IncludeClipSectionBinding
import com.ytloader.app.databinding.IncludeErrorCardBinding
import com.ytloader.app.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

internal fun MainActivity.extractUrl(text: String): String? = extractUrls(text).firstOrNull()

internal fun MainActivity.extractUrls(text: String): List<String> = Links.urls(text)

internal fun MainActivity.pasteFromClipboard() {
    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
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

internal fun MainActivity.updateInputCta() {
    val raw = b.urlInput.text?.toString()?.trim().orEmpty()
    val urls = extractUrls(raw)
    b.quickQueueBtn.isEnabled = urls.isNotEmpty()
    val showFetchRow = raw.isNotEmpty() && !matchesLoadedInput(raw, urls)
    b.fetchRow.visibility = if (showFetchRow) View.VISIBLE else View.GONE
    b.quickQueueBtn.visibility = if (showFetchRow && urls.size == 1) View.VISIBLE else View.GONE
    bindFetchBtnLabel(raw, urls)
}

private fun MainActivity.matchesLoadedInput(raw: String, urls: List<String>): Boolean {
    val loadedUrl = currentLoadedUrl()
    val rawUrl = urls.singleOrNull()
    if (loadedUrl != null && rawUrl != null) {
        val sameYt = InfoFetcher.youtubeId(rawUrl)?.let { it == InfoFetcher.youtubeId(loadedUrl) } == true
        if (rawUrl == loadedUrl || rawUrl == vm.lastRequestedUrl || sameYt) return true
    }
    val loadedQuery = currentLoadedQuery()
    return loadedQuery != null && raw.equals(loadedQuery, ignoreCase = true)
}

private fun MainActivity.currentLoadedUrl(): String? {
    if (b.infoCard.visibility == View.VISIBLE) return info?.url ?: previewUrl
    return when (val screen = vm.screen.value) {
        is MainViewModel.Screen.Loading -> screen.url
        is MainViewModel.Screen.Loaded -> screen.info.url
        else -> null
    }
}

private fun MainActivity.currentLoadedQuery(): String? = when (val screen = vm.screen.value) {
    is MainViewModel.Screen.Searching -> screen.query
    is MainViewModel.Screen.Results -> screen.query
    else -> null
}

private fun MainActivity.bindFetchBtnLabel(raw: String, urls: List<String>) {
    when {
        urls.size > 1 -> {
            b.fetchBtn.text = resources.getQuantityString(R.plurals.home_cta_add_links, urls.size, urls.size)
            b.fetchBtn.setIconResource(R.drawable.ic_download)
        }
        urls.size == 1 -> {
            b.fetchBtn.text = str(R.string.home_cta_open_link)
            b.fetchBtn.setIconResource(R.drawable.ic_open)
        }
        raw.length >= 2 -> {
            b.fetchBtn.text = str(R.string.home_cta_search_video)
            b.fetchBtn.setIconResource(R.drawable.ic_search)
        }
        else -> {
            b.fetchBtn.text = str(R.string.ui_main_nayti)
            b.fetchBtn.setIconResource(R.drawable.ic_search)
        }
    }
}

internal fun MainActivity.fetch(autoEnqueue: Boolean = false) {
    val text = b.urlInput.text?.toString()?.trim().orEmpty()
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

internal fun MainActivity.askBatch(urls: List<String>) {
    hideKeyboard()
    if (!supportFragmentManager.isStateSaved && supportFragmentManager.findFragmentByTag("batch_paste") == null) {
        BatchPasteDialogFragment.newInstance(urls).show(supportFragmentManager, "batch_paste")
    }
}

internal fun MainActivity.plural(n: Int, one: String, few: String, many: String): String {
    val m10 = n % 10
    val m100 = n % 100
    return when {
        m10 == 1 && m100 != 11 -> one
        m10 in 2..4 && m100 !in 12..14 -> few
        else -> many
    }
}

internal fun MainActivity.hostPlatform(url: String): String = Links.platform(url)

private val PREVIEW_HOSTS = setOf(
    "twitch.tv", "vk.com", "vk.ru", "vkvideo.ru", "vk.me", "rutube.ru", "tiktok.com", "instagram.com",
    "x.com", "twitter.com", "dzen.ru", "zen.yandex.ru", "ok.ru",
    "reddit.com", "redd.it", "redditmedia.com", "vimeo.com", "bilibili.com", "bilibili.tv", "b23.tv",
    "dailymotion.com", "dai.ly", "coub.com", "streamable.com", "facebook.com", "fb.watch", "soundcloud.com", "kick.com",
)

private fun isPreviewHost(url: String): Boolean {
    val host = Links.host(url)
    return PREVIEW_HOSTS.any { Links.matchesDomain(host, it) }
}

internal fun MainActivity.search(query: String) {
    b.urlLayout.error = null
    hideKeyboard()
    Recents.addSearch(query)
    vm.search(query)
}

internal fun MainActivity.render(s: MainViewModel.Screen) {
    val previousPreview = previewUrl
    if (s !is MainViewModel.Screen.Loading || s.ytId == null) previewUrl = null
    if (s is MainViewModel.Screen.Idle && heroReady && !hero.isCentered) renderRecents()
    val wasCentered = hero.isCentered
    hero.setCentered(s is MainViewModel.Screen.Idle || s is MainViewModel.Screen.NothingFound, animate = !Motion.reduced(this))
    revealDelay = if (wasCentered && !hero.isCentered) Motion.duration(this, 160L) else 0L
    b.fetchBtn.isEnabled = s !is MainViewModel.Screen.Loading && s !is MainViewModel.Screen.Searching
    if (s !is MainViewModel.Screen.Failed) hideError()
    if (s !is MainViewModel.Screen.Results) searchSectionB?.searchSection?.visibility = View.GONE
    if (s !is MainViewModel.Screen.Loaded) b.formatsProgress.visibility = View.GONE
    when (s) {
        is MainViewModel.Screen.Idle -> {
            info = null
            b.infoCard.visibility = View.GONE
            b.fetchProgress.visibility = View.GONE
            showStatus(null)
        }
        is MainViewModel.Screen.Loading -> renderLoadingScreen(s)
        is MainViewModel.Screen.Loaded -> renderLoadedScreen(s, previousPreview)
        is MainViewModel.Screen.Searching -> {
            info = null
            b.infoCard.visibility = View.GONE
            b.fetchProgress.visibility = View.VISIBLE
            showStatus(if (s.series) str(R.string.home_ischu_serialy, s.query) else str(R.string.home_ischu_na_youtube, s.query))
        }
        is MainViewModel.Screen.Results -> renderResultsScreen(s)
        is MainViewModel.Screen.NothingFound -> renderNothingFound(s)
        is MainViewModel.Screen.Failed -> {
            b.fetchProgress.visibility = View.GONE
            b.infoCard.visibility = View.GONE
            showError(s.raw)
        }
    }
    updateInputCta()
    updateAdaptiveLayout()
    renderMiniBar(DownloadRepo.tasks.value)
    renderUpdateBanner()
}

private fun MainActivity.renderLoadingScreen(s: MainViewModel.Screen.Loading) {
    clipCardB?.clipCard?.visibility = View.GONE
    val platform = hostPlatform(s.url)
    when {
        s.ytId != null -> showPreview(
            s.url, TitleFiller.thumbUrl(s.ytId), s.ytId,
            s.title ?: str(R.string.home_zagruzhayu), s.author, "YouTube",
        )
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

private fun MainActivity.renderLoadedScreen(s: MainViewModel.Screen.Loaded, previousPreview: String?) {
    clipCardB?.clipCard?.visibility = View.GONE
    Recents.addLink(s.info.url, s.info.title)
    b.fetchProgress.visibility = View.GONE
    showStatus(null)
    if (info !== s.info) applyLoadedInfo(s.info, previousPreview)
    if (vm.consumeAutoEnqueue() && !s.info.isPlaylist) enqueue()
}

private fun MainActivity.applyLoadedInfo(next: MediaInfo, previousPreview: String?) {
    val cur = info
    val sameMetadata = cur != null && cur.url == next.url && heightsOf(cur) == heightsOf(next) &&
        (cur.file == null) == (next.file == null) && cur.images == next.images
    if (sameMetadata) {
        info = next
        refreshLoadedMetadata(next)
        return
    }
    val keep = selectedOption()?.let { it.audioOnly to it.height }
    showInfo(next)
    fitInfoCard()
    restoreLoadedQuality(next.url, cur?.url, previousPreview, keep)
}

private fun MainActivity.restoreLoadedQuality(
    loadedUrl: String,
    currentUrl: String?,
    previousPreview: String?,
    keep: Pair<Boolean, Int>?,
) {
    if ((currentUrl != loadedUrl && previousPreview != loadedUrl) || keep == null) return
    val idx = options.indexOfFirst { it.audioOnly == keep.first && (it.height == keep.second || keep.second == 0) }
    if (idx >= 0) selectOptionAt(idx, save = true)
}

private fun MainActivity.renderResultsScreen(s: MainViewModel.Screen.Results) {
    b.fetchProgress.visibility = View.GONE
    showStatus(null)
    val ss = searchSection()
    ss.searchTitle.text = str(R.string.home_rezultaty, s.query)
    val kind = if (s.series) R.id.searchKindSeries else R.id.searchKindVideos
    if (ss.searchKindGroup.checkedChipId != kind) ss.searchKindGroup.check(kind)
    ss.searchSection.reveal()
    ss.searchList.layoutAnimation = if (Motion.reduced(this)) null else AnimationUtils.loadLayoutAnimation(this, R.anim.list_rise)
    ss.searchList.adapter = SearchAdapter(
        items = s.list,
        onClick = { e ->
            b.urlInput.setText(e.url)
            fetch()
            b.scroll.smoothScrollTo(0, 0)
        },
        onDownload = { e -> quickDownload(e) },
    )
}

private fun MainActivity.renderNothingFound(s: MainViewModel.Screen.NothingFound) {
    b.fetchProgress.visibility = View.GONE
    if (s.series) {
        showStatus(str(R.string.home_serialov_ne_naydeno))
        snackbar(str(R.string.home_serialov_ne_naydeno), Snackbar.LENGTH_LONG)
            .setAction(str(R.string.home_iskat_video)) { vm.search(s.query, false) }
            .show()
    } else {
        showStatus(str(R.string.home_nichego_ne_naydeno_poprobuyte))
    }
}

internal fun MainActivity.showPreview(url: String, thumb: Any?, item: String, title: String, meta: String?, platform: String) {
    val samePreview = previewUrl == url
    previewUrl = url
    info = null
    b.infoCard.reveal()
    b.downloadBtn.visibility = View.VISIBLE
    b.laterBtn.visibility = View.VISIBLE
    b.subscribePlaylistBtn.visibility = View.GONE
    b.thumb.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
    b.bannerScrim.setBackgroundResource(R.drawable.scrim_bottom)
    b.thumb.showThumb(thumb, item)
    b.titleText.text = title
    b.metaText.text = meta.orEmpty()
    b.platformBadge.text = platform
    b.durationBadge.visibility = View.GONE
    b.liveScheduleBtn.visibility = View.GONE
    b.actionsScroll.visibility = View.VISIBLE
    b.actionsRow.visibility = View.VISIBLE
    b.coverChip.visibility = if (InfoFetcher.youtubeId(url) != null) View.VISIBLE else View.GONE

    val showAllQualities = Prefs.presetsWhileLoading
    b.qualityHeader.visibility = View.VISIBLE
    b.quickGroup.visibility = View.VISIBLE
    b.allFormatsBtn.visibility = if (showAllQualities) View.VISIBLE else View.GONE
    b.qualityGroup.visibility = if (showAllQualities) View.VISIBLE else View.GONE
    b.subsChip.visibility = View.GONE
    b.clipChip.visibility = View.VISIBLE
    if (!samePreview) {
        val trimDraft = vm.savedTrim(url)
        b.clipChip.isChecked = trimDraft?.enabled == true
        options = if (showAllQualities) Formats.presets() else Formats.presets().filter { it.height == 0 || it.height == 480 }
        val saved = vm.savedQuality(url)
        val initialIdx = restoreSavedQualityIndex(saved) ?: defaultOptionIndex(showAllQualities)
        bindQualityOptions(initialIdx)
    }
    bindClipControlsFor(url, null)
    b.formatsProgress.visibility = View.VISIBLE
    b.entriesSection.visibility = View.GONE
    b.downloadBtn.isEnabled = true
    b.laterBtn.isEnabled = true
    b.downloadBtn.text = str(R.string.home_skachat_3)
    fitInfoCard()
}

private fun MainActivity.defaultOptionIndex(showAllQualities: Boolean): Int {
    val audioIdx = options.indexOfFirst { it.audioOnly }.takeIf { it >= 0 }
    return when {
        Prefs.startMode == "audio" && audioIdx != null -> audioIdx
        showAllQualities -> Formats.defaultIndex(options)
        else -> 0
    }
}

internal fun MainActivity.fitInfoCard() {
    b.scroll.postDelayed({
        if (isFinishing || b.infoCard.visibility != View.VISIBLE) return@postDelayed
        val d = resources.displayMetrics.density
        val r = Rect()
        b.downloadBtn.getDrawingRect(r)
        b.homeContent.offsetDescendantRectToMyCoords(b.downloadBtn, r)
        val cardTop = b.infoCard.top
        var navReserve = if (b.navCard.visibility == View.VISIBLE) b.navCard.height + (24 * d).toInt() else (16 * d).toInt()
        if (b.miniBar.visibility == View.VISIBLE) navReserve += b.miniBar.height + (14 * d).toInt()
        val visibleH = b.scroll.height - navReserve
        val needed = r.bottom - visibleH
        val target = needed.coerceAtMost(cardTop - (8 * d).toInt()).coerceAtLeast(0)
        if (target > b.scroll.scrollY) b.scroll.smoothScrollTo(0, target)
    }, revealDelay + Motion.duration(this, 260L))
}

internal fun MainActivity.showInfo(i: MediaInfo) {
    info = i
    hideError()
    b.infoCard.reveal()
    b.thumb.scaleType = if (i.isPlaylist) android.widget.ImageView.ScaleType.FIT_CENTER else android.widget.ImageView.ScaleType.CENTER_CROP
    b.bannerScrim.setBackgroundResource(if (i.isPlaylist) R.drawable.scrim_playlist else R.drawable.scrim_bottom)
    b.formatsProgress.visibility = View.GONE

    val plain = i.file != null || i.images
    options = when {
        plain -> emptyList()
        i.isPlaylist -> Formats.presets()
        else -> Formats.forVideo(i)
    }
    refreshLoadedMetadata(i)

    if (!plain) {
        val saved = vm.savedQuality(i.url)
        val ruleMatch = if (saved == null && i.formats.isNotEmpty()) QualityRules.evaluate(i.url, i.duration, options) else null
        vm.appliedQualityRuleText = ruleMatch?.explanation
        val startIdx = restoreSavedQualityIndex(saved)
            ?: ruleMatch?.optionIndex
            ?: (if (Prefs.startMode == "audio") options.indexOfFirst { it.audioOnly }.takeIf { it >= 0 } else null)
            ?: (if (i.isPlaylist) 0 else Formats.defaultIndex(options))
        bindQualityOptions(startIdx)
    } else {
        vm.appliedQualityRuleText = null
        b.qualityGroup.removeAllViews()
        b.customQualityCard.visibility = View.GONE
        updateQualityHint()
    }
    updateDownloadButton()
}

internal fun MainActivity.refreshLoadedMetadata(i: MediaInfo) {
    val file = i.file
    val plain = file != null || i.images
    val activeLive = isActiveLive(i)
    val nonPlainVis = if (plain) View.GONE else View.VISIBLE
    b.actionsScroll.visibility = nonPlainVis
    b.actionsRow.visibility = nonPlainVis
    b.qualityHeader.visibility = nonPlainVis
    b.allFormatsBtn.visibility = nonPlainVis
    b.quickGroup.visibility = nonPlainVis
    if (plain) b.customQualityCard.visibility = View.GONE
    syncQualityAndTrimVisibility(i, plain, activeLive)
    updateSubsTile()
    updateChaptersTile()
    b.thumb.showThumb(i.thumbnail ?: if (file != null) R.drawable.card_file else null, thumbItem(i.url))
    b.titleText.text = i.title
    bindBadgesAndMeta(i, plain)
    bindLiveControls(i, plain)
    bindPlaylistEntries(i)
    renderQuickPresetLabels()
    if (activeLive) showStatus(str(R.string.home_eto_pryamoy_efir_skachaetsya))
    updateDownloadButton()
}

private fun MainActivity.syncQualityAndTrimVisibility(i: MediaInfo, plain: Boolean, activeLive: Boolean) {
    val hasCover = !i.thumbnail.isNullOrBlank() || InfoFetcher.youtubeId(i.url) != null
    b.coverChip.visibility = if (!plain && hasCover) View.VISIBLE else View.GONE
    b.qualityGroup.visibility = if (!plain && Prefs.presetsWhileLoading) View.VISIBLE else View.GONE
    syncTrimUiForInfo(i, hideClip = i.isPlaylist || activeLive || plain)
}

private fun MainActivity.syncTrimUiForInfo(i: MediaInfo, hideClip: Boolean) {
    b.clipChip.visibility = if (hideClip) View.GONE else View.VISIBLE
    if (hideClip) {
        b.clipChip.isChecked = false
    } else {
        val draft = vm.savedTrim(i.url)
        if (draft != null && b.clipChip.isChecked != draft.enabled) b.clipChip.isChecked = draft.enabled
    }
    bindClipControlsFor(i.url, i)
}

private fun MainActivity.bindBadgesAndMeta(i: MediaInfo, plain: Boolean) {
    val file = i.file
    b.platformBadge.text = if (file != null && !i.images) file.ext.uppercase().ifEmpty { str(R.string.ft_file) } else i.platform
    val badgeColor = when (i.platform) {
        "Twitch" -> R.color.twitch
        "YouTube" -> R.color.youtube
        else -> R.color.badge_bg
    }
    b.platformBadge.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, badgeColor))
    val dur = durationBadgeText(i, plain)
    b.durationBadge.text = dur
    b.durationBadge.visibility = if (dur.isEmpty()) View.GONE else View.VISIBLE
    b.metaText.text = mediaMetaText(i)
}

private fun MainActivity.durationBadgeText(i: MediaInfo, plain: Boolean): String = when {
    isActiveLive(i) -> str(R.string.live_badge_live)
    isUpcoming(i) -> str(
        R.string.live_badge_upcoming,
        if (i.releaseAt > 0) Scheduler.timeText(i.releaseAt) else "—",
    )
    i.images && i.isPlaylist -> "${i.entries.size} " + plural(
        i.entries.size,
        str(R.string.xc_plural_kartinka),
        str(R.string.xc_plural_kartinki),
        str(R.string.xc_plural_kartinok),
    )
    i.isPlaylist -> str(R.string.home_video_2, i.entries.size)
    plain -> ""
    i.liveStatus == "was_live" -> formatDuration(i.duration).ifEmpty { str(R.string.live_badge_vod) }
    else -> formatDuration(i.duration)
}

private fun MainActivity.mediaMetaText(i: MediaInfo): String {
    val file = i.file
    if (file != null) {
        return listOfNotNull(str(FileProbe.typeLabel(file.name, file.mime)), i.uploader).joinToString(" · ")
    }
    return listOfNotNull(
        i.uploader,
        i.views.takeIf { it > 0 }?.let { formatViews(it) },
        i.uploadDate?.takeIf { it.length == 8 }?.let { "${it.substring(6, 8)}.${it.substring(4, 6)}.${it.substring(0, 4)}" },
    ).joinToString(" · ")
}

private fun MainActivity.bindLiveControls(i: MediaInfo, plain: Boolean) {
    val upcoming = !plain && isUpcoming(i)
    b.liveScheduleBtn.visibility = if (upcoming) View.VISIBLE else View.GONE
}

private fun MainActivity.bindPlaylistEntries(i: MediaInfo) {
    if (!i.isPlaylist || i.entries.isEmpty()) {
        b.entriesSection.visibility = View.GONE
        b.subscribePlaylistBtn.visibility = View.GONE
        entriesAdapter = null
        return
    }
    b.entriesSection.visibility = View.VISIBLE
    b.subscribePlaylistBtn.visibility = if (!i.images) View.VISIBLE else View.GONE
    val selected = vm.selectedEntries(i)
    val existing = entriesAdapter
    if (existing != null) {
        existing.update(i.entries, selected)
    } else {
        entriesAdapter = EntriesAdapter(
            items = i.entries,
            selectedUrls = selected,
            onToggle = { entry ->
                val cur = info ?: i
                val next = vm.toggleEntrySelected(cur, entry.url)
                entriesAdapter?.updateSelection(next)
                updateDownloadButton()
            },
            onRetrySeason = { entry ->
                b.playlistTruncatedText.visibility = View.VISIBLE
                b.playlistTruncatedText.text = str(R.string.home_zagruzhayu)
                b.playlistLoadMoreBtn.visibility = View.GONE
                vm.retryFailedSeason(entry) { ok ->
                    if (!ok && !isFinishing) snack(str(R.string.playlist_season_failed))
                }
            },
        )
        b.entriesList.adapter = entriesAdapter
    }
    b.openPickerBtn.visibility = if (i.entries.size > 3) View.VISIBLE else View.GONE
    b.openPickerBtn.text = str(R.string.playlist_open_picker, i.entries.size)
    b.playlistTruncatedText.visibility = if (i.truncated) View.VISIBLE else View.GONE
    b.playlistLoadMoreBtn.visibility = if (i.truncated) View.VISIBLE else View.GONE
    if (i.truncated) {
        b.playlistTruncatedText.text = str(R.string.playlist_truncated_banner, i.entries.size, maxOf(i.total, i.entries.size))
    }
    val many = i.entries.size > 8
    b.entriesList.isNestedScrollingEnabled = many
    b.entriesList.layoutParams = b.entriesList.layoutParams.apply {
        height = if (many) (resources.displayMetrics.heightPixels * 0.55f).toInt() else ViewGroup.LayoutParams.WRAP_CONTENT
    }
}

internal fun MainActivity.toggleAllPlaylistEntries(i: MediaInfo) {
    val selectable = i.entries.filter { !it.failedSeason }
    val selected = vm.selectedEntries(i)
    val next = if (selectable.isNotEmpty() && selectable.all { it.url in selected }) emptySet()
    else selectable.mapTo(LinkedHashSet()) { it.url }
    vm.saveSelectedEntries(i.url, next)
    entriesAdapter?.updateSelection(next)
    updateDownloadButton()
}

private fun MainActivity.isActiveLive(i: MediaInfo?): Boolean = i != null && (i.isLive || i.liveStatus == "is_live")

private fun MainActivity.isUpcoming(i: MediaInfo?): Boolean =
    i != null && !isActiveLive(i) && (i.liveStatus == "is_upcoming" || i.releaseAt > System.currentTimeMillis())

private fun MainActivity.bindQualityOptions(selectedIndex: Int) {
    val safeIndex = selectedIndex.coerceIn(0, (options.size - 1).coerceAtLeast(0))
    selectedOptionIdx = safeIndex
    b.qualityGroup.removeAllViews()
    val inflater = LayoutInflater.from(b.qualityGroup.context)
    options.forEachIndexed { index, option ->
        val chip = (inflater.inflate(R.layout.chip_pill, b.qualityGroup, false) as Chip).apply {
            id = View.generateViewId()
            text = option.label
            isCheckable = true
            tag = index
        }
        b.qualityGroup.addView(chip)
    }
    if (options.isNotEmpty()) {
        b.qualityGroup.check(b.qualityGroup.getChildAt(safeIndex)?.id ?: View.NO_ID)
        (info?.url ?: previewUrl)?.let { vm.saveQuality(it, options[safeIndex]) }
    }
    renderQuickPresetLabels()
    syncQuickGroup()
    updateQualityHint()
}

private fun MainActivity.restoreSavedQualityIndex(saved: MainViewModel.QualityChoice?): Int? {
    saved ?: return null
    return options.indexOfFirst { it.selector == saved.selector }.takeIf { it >= 0 }
        ?: options.indexOfFirst { it.audioOnly == saved.audioOnly && (it.height == saved.height || saved.height == 0) }
            .takeIf { it >= 0 }
}

private fun MainActivity.selectOptionAt(idx: Int, save: Boolean) {
    if (idx !in options.indices) return
    selectedOptionIdx = idx
    (b.qualityGroup.getChildAt(idx) as? Chip)?.isChecked = true
    if (save) (info?.url ?: previewUrl)?.let { vm.saveQuality(it, options[idx]) }
    syncQuickGroup()
    updateQualityHint()
}

internal fun MainActivity.applyFormatFromSheet(url: String, picked: QualityOption) {
    val currentUrl = info?.url ?: previewUrl ?: return
    if (currentUrl != url) return
    val idx = options.indexOfFirst { it.selector == picked.selector }.takeIf { it >= 0 }
        ?: options.indexOfFirst { it.audioOnly == picked.audioOnly && it.height == picked.height }
    if (idx >= 0) selectOptionAt(idx, save = true)
    updateDownloadButton()
}

internal fun MainActivity.onQuickPresetTap(v: View) {
    pressBounce(v)
    val idx = when (v.id) {
        R.id.quickBest -> options.indexOfFirst { !it.audioOnly }
        R.id.quickEco -> ecoOptionIndex()
        R.id.quickAudio -> options.indexOfFirst { it.audioOnly }
        else -> -1
    }
    if (idx >= 0) selectOptionAt(idx, save = true)
    markQuick(v.id)
}

private fun MainActivity.ecoOptionIndex(): Int =
    options.indexOfFirst { !it.audioOnly && it.height in 1..480 }
        .takeIf { it >= 0 } ?: options.indexOfLast { !it.audioOnly }

private fun MainActivity.renderQuickPresetLabels() {
    val best = options.firstOrNull { !it.audioOnly }
    val eco = ecoOptionIndex().takeIf { it >= 0 }?.let { options[it] }
    val audio = options.firstOrNull { it.audioOnly }
    b.quickBest.text = formatPresetLabel(str(R.string.ui_main_luchshee), best)
    b.quickEco.text = formatPresetLabel(str(R.string.ui_main_ekonomno), eco)
    b.quickAudio.text = formatPresetLabel(str(R.string.adapter_zvuk_2), audio)
}

private fun formatPresetLabel(heading: String, o: QualityOption?): CharSequence {
    o ?: return heading
    val detail = when {
        o.audioOnly -> listOfNotNull(Prefs.audioFormat.uppercase(), Formats.sizeText(o.size)).joinToString(" · ")
        o.height > 0 -> listOfNotNull("${o.height}p", Formats.sizeText(o.size)).joinToString(" · ")
        else -> null
    }
    if (detail.isNullOrBlank()) return heading
    val sb = SpannableStringBuilder(heading).append('\n')
    val start = sb.length
    sb.append(detail)
    sb.setSpan(RelativeSizeSpan(0.82f), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    sb.setSpan(StyleSpan(Typeface.NORMAL), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    return sb
}

internal fun MainActivity.selectedOption(): QualityOption? {
    val chip = b.qualityGroup.findViewById<Chip>(b.qualityGroup.checkedChipId)
    val chipIdx = chip?.tag as? Int
    return options.getOrNull(chipIdx ?: selectedOptionIdx)
}

internal fun MainActivity.updateSubsTile() {
    val i = info
    val show = i != null && i.file == null && !i.images && !i.isPlaylist && !isActiveLive(i) && i.subtitles.isNotEmpty()
    b.subsChip.visibility = if (show) View.VISIBLE else View.GONE
}

internal fun MainActivity.updateChaptersTile() {
    val i = info
    val n = i?.chapters?.size ?: 0
    val show = i != null && i.file == null && !i.images && !i.isPlaylist && !isActiveLive(i) && n > 0
    b.chaptersChip.visibility = if (show) View.VISIBLE else View.GONE
    if (show) b.chaptersChip.text = resources.getQuantityString(R.plurals.chapters_chip, n, n)
}

internal fun MainActivity.askSubtitles() {
    val i = info ?: return
    if (i.subtitles.isEmpty() || supportFragmentManager.isStateSaved) return
    if (supportFragmentManager.findFragmentByTag("subs_picker") == null) {
        SubtitlesPickerDialogFragment().show(supportFragmentManager, "subs_picker")
    }
}

internal fun MainActivity.addSubsTasks(i: MediaInfo, tracks: List<SubTrack>, job: String) {
    val thumb = (b.thumb.shownThumb(thumbItem(i.url)) as? String) ?: i.thumbnail
    val existing = DownloadRepo.tasks.value
    val tasks = tracks.map { t ->
        val lang = t.name.substringBefore(" — ")
        DownloadTask(
            url = i.url,
            title = i.title,
            thumbnail = thumb,
            platform = i.platform,
            quality = str(if (job == "text") R.string.subs_q_text else R.string.subs_q_srt, lang),
            selector = t.selector,
            audioOnly = false,
            job = job,
            infoJson = i.infoJson,
        )
    }.filter { cand ->
        existing.none { it.url == cand.url && it.job == job && it.selector == cand.selector && it.isActive }
    }
    if (tasks.isEmpty()) { snack(str(R.string.subs_already)); return }
    DownloadRepo.add(tasks)
    DownloadService.start(this)
    renderMiniBar(DownloadRepo.tasks.value)
    b.subsChip.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    snackbar(str(R.string.subs_added), Snackbar.LENGTH_LONG)
        .setAction(str(R.string.home_smotret)) { openTab(R.id.nav_downloads) }
        .show()
    notifCoordinator.requestIfNeeded()
}

// ---------- Обрезка фрагмента (U-03, U-06, §8.4) ----------

private var clipUiSyncing = false

internal fun MainActivity.onClipChipToggled(on: Boolean) {
    if (on) {
        val section = clipSection()
        section.clipContainer.visibility = View.VISIBLE
        bindClipControlsFor(info?.url ?: previewUrl.orEmpty(), info)
    } else {
        clipSectionB?.clipContainer?.visibility = View.GONE
    }
    val url = info?.url ?: previewUrl ?: return
    val cs = clipSectionB
    vm.saveTrim(
        url = url,
        enabled = on,
        start = cs?.clipStart?.text?.toString() ?: str(R.string.clip_default_start),
        end = cs?.clipEnd?.text?.toString().orEmpty(),
        precise = cs?.clipPrecise?.isChecked == true,
    )
}

internal fun MainActivity.setupClipSectionBindings(cs: IncludeClipSectionBinding) {
    val watcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            val dur = info?.duration ?: 0L
            val res = validateClipUi(cs, dur)
            val sliderVisible = cs.clipSlider.visibility == View.VISIBLE && dur > 1L
            if (!clipUiSyncing && res.isValid && sliderVisible) {
                clipUiSyncing = true
                val low = (res.startSec ?: 0L).toFloat().coerceIn(0f, dur.toFloat())
                val high = (res.endSec ?: dur).toFloat().coerceIn(low, dur.toFloat())
                cs.clipSlider.values = listOf(low, high)
                clipUiSyncing = false
            }
            saveClipDraft(cs)
        }
    }
    cs.clipStart.addTextChangedListener(watcher)
    cs.clipEnd.addTextChangedListener(watcher)
    cs.clipSlider.addOnChangeListener { slider, _, fromUser ->
        if (!fromUser || clipUiSyncing) return@addOnChangeListener
        clipUiSyncing = true
        val vals = slider.values
        cs.clipStart.setText(formatDuration(vals[0].toLong()).ifEmpty { str(R.string.clip_default_start) })
        cs.clipEnd.setText(formatDuration(vals[1].toLong()).ifEmpty { str(R.string.clip_default_start) })
        validateClipUi(cs, info?.duration ?: 0L)
        clipUiSyncing = false
        saveClipDraft(cs)
    }
    cs.clipPrecise.setOnCheckedChangeListener { _, checked ->
        cs.clipModeHint.text = str(if (checked) R.string.trim_mode_precise_hint else R.string.trim_mode_fast_hint)
        saveClipDraft(cs)
    }
}

private fun MainActivity.bindClipControlsFor(url: String, i: MediaInfo?) {
    val active = b.clipChip.isChecked
    val draft = vm.savedTrim(url)
    if (!active && draft?.enabled != true) {
        clipSectionB?.clipContainer?.visibility = View.GONE
        return
    }
    val cs = clipSection()
    cs.clipContainer.visibility = View.VISIBLE
    clipUiSyncing = true
    val dur = i?.duration ?: 0L
    cs.clipStart.setText(draft?.start ?: str(R.string.clip_default_start))
    cs.clipEnd.setText(draft?.end?.takeIf { it.isNotEmpty() } ?: if (dur > 0) formatDuration(dur) else "")
    cs.clipPrecise.isChecked = draft?.precise == true
    cs.clipModeHint.text = str(if (cs.clipPrecise.isChecked) R.string.trim_mode_precise_hint else R.string.trim_mode_fast_hint)
    if (dur > 1L) {
        cs.clipSlider.visibility = View.VISIBLE
        cs.clipSlider.valueFrom = 0f
        cs.clipSlider.valueTo = dur.toFloat()
        cs.clipSlider.stepSize = 1f
        cs.clipSlider.isTickVisible = false
        val check = TimeParser.validateRange(cs.clipStart.text.toString(), cs.clipEnd.text.toString(), dur)
        val low = (check.startSec ?: 0L).toFloat().coerceIn(0f, dur.toFloat())
        val high = (check.endSec ?: dur).toFloat().coerceIn(low, dur.toFloat())
        cs.clipSlider.values = listOf(low, high)
    } else {
        cs.clipSlider.visibility = View.GONE
    }
    clipUiSyncing = false
    validateClipUi(cs, dur)
    bindChapters(cs, i)
}

private fun MainActivity.bindChapters(cs: IncludeClipSectionBinding, i: MediaInfo?) {
    val chapters = i?.chapters.orEmpty()
    if (chapters.isEmpty()) {
        cs.chaptersScroll.visibility = View.GONE
        return
    }
    cs.chaptersScroll.visibility = View.VISIBLE
    cs.chaptersGroup.removeAllViews()
    val inflater = LayoutInflater.from(cs.chaptersGroup.context)
    chapters.forEach { ch ->
        val chip = (inflater.inflate(R.layout.chip_pill, cs.chaptersGroup, false) as Chip).apply {
            id = View.generateViewId()
            text = ch.title
            isCheckable = false
            setOnClickListener {
                cs.clipStart.setText(formatDuration(ch.startSec).ifEmpty { str(R.string.clip_default_start) })
                cs.clipEnd.setText(formatDuration(ch.endSec))
            }
        }
        cs.chaptersGroup.addView(chip)
    }
}

private fun MainActivity.validateClipUi(cs: IncludeClipSectionBinding, durationSec: Long): TimeParser.RangeResult {
    val res = TimeParser.validateRange(cs.clipStart.text?.toString().orEmpty(), cs.clipEnd.text?.toString().orEmpty(), durationSec)
    cs.clipStartLayout.error = res.startError
    cs.clipEndLayout.error = res.endError
    if (res.isValid) {
        val diff = ((res.endSec ?: 0L) - (res.startSec ?: 0L)).coerceAtLeast(1L)
        cs.clipDurationLabel.text = str(R.string.trim_duration_label, formatDuration(diff).ifEmpty { "0:01" })
        cs.clipDurationLabel.visibility = View.VISIBLE
    } else {
        cs.clipDurationLabel.visibility = View.GONE
    }
    return res
}

private fun MainActivity.saveClipDraft(cs: IncludeClipSectionBinding) {
    val url = info?.url ?: previewUrl ?: return
    vm.saveTrim(
        url = url,
        enabled = b.clipChip.isChecked,
        start = cs.clipStart.text?.toString() ?: str(R.string.clip_default_start),
        end = cs.clipEnd.text?.toString().orEmpty(),
        precise = cs.clipPrecise.isChecked,
    )
}

private fun MainActivity.fileHint(i: MediaInfo) {
    val normal = MaterialColors.getColor(b.qualityHint, android.R.attr.textColorSecondary)
    b.qualityHint.setTextColor(normal)
    val f = i.file ?: run { b.qualityHint.text = str(R.string.img_hint); return }
    val free = runCatching { StatFs(cacheDir.absolutePath).availableBytes }.getOrDefault(-1L)
    val size = if (f.size > 0) Formats.bytes(f.size) else str(R.string.file_size_unknown)
    val line = if (free >= 0) "$size · " + str(R.string.home_svobodno, Formats.bytes(free)) else size
    val need = DownloadService.requiredSpace(f.size)
    if (f.size <= 0 || free !in 0 until need) { b.qualityHint.text = line; return }
    val text = SpannableString("$line\n" + str(R.string.home_malo_mesta_pered, Formats.bytes(need)))
    text.setSpan(
        ForegroundColorSpan(MaterialColors.getColor(b.qualityHint, M.attr.colorError)),
        line.length + 1,
        text.length,
        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
    )
    b.qualityHint.text = text
}

internal fun MainActivity.updateQualityHint() {
    val normal = MaterialColors.getColor(b.qualityHint, android.R.attr.textColorSecondary)
    b.qualityHint.setTextColor(normal)
    if (previewUrl != null) {
        b.qualityHint.text = str(if (Prefs.presetsWhileLoading) R.string.home_kachestvo_mozhno_srazu else R.string.home_poluchayu_dostupnye_kachestva)
        return
    }
    info?.takeIf { it.file != null || it.images }?.let { fileHint(it); return }
    val o = selectedOption()
    val customShown = b.customQualityCard.visibility == View.VISIBLE
    val base = if (customShown) "" else o?.sub.orEmpty()
    if (o == null || o.size <= 0) {
        b.qualityHint.text = withRuleHint(base)
        return
    }
    val free = runCatching { StatFs(cacheDir.absolutePath).availableBytes }.getOrDefault(-1L)
    val need = DownloadService.requiredSpace(o.size)
    val lowSpace = free in 0 until need
    val warn = when {
        lowSpace -> str(R.string.home_malo_mesta_pered, Formats.bytes(need))
        !o.audioOnly && o.height >= 1440 && o.codec != null && o.codec != "H.264" -> str(R.string.home_4k_kodek, o.codec)
        else -> null
    }
    val freeText = if (free >= 0) str(R.string.home_svobodno, Formats.bytes(free)) else ""
    val line = when {
        customShown -> freeText
        free >= 0 -> "$base · $freeText"
        else -> base
    }
    if (warn == null) { b.qualityHint.text = withRuleHint(line); return }
    val text = SpannableString(if (line.isNotEmpty()) "$line\n$warn" else warn)
    if (lowSpace) {
        val warnStart = if (line.isNotEmpty()) line.length + 1 else 0
        text.setSpan(
            ForegroundColorSpan(MaterialColors.getColor(b.qualityHint, M.attr.colorError)),
            warnStart,
            text.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
    }
    b.qualityHint.text = text
}

private fun MainActivity.withRuleHint(base: String): String {
    val rule = vm.appliedQualityRuleText?.takeIf { it.isNotBlank() } ?: return base
    val prefix = str(R.string.rules_hint_prefix, rule)
    return if (base.isBlank()) prefix else "$base · $prefix"
}

internal fun MainActivity.updateDownloadButton() {
    val i = info ?: return
    b.downloadBtn.visibility = if (i.isPlaylist) View.GONE else View.VISIBLE
    if (i.isPlaylist) {
        val selected = vm.selectedEntries(i)
        val selectable = i.entries.filter { !it.failedSeason }
        val n = selectable.count { it.url in selected }
        b.entriesTitle.text = str(if (i.images) R.string.img_selected else R.string.home_epizody_vybrano_iz, n, selectable.size)
        val allSelected = selectable.isNotEmpty() && selectable.all { it.url in selected }
        b.selectAllBtn.text = str(if (allSelected) R.string.home_snyat_vse else R.string.home_vybrat_vse)
        b.downloadBtn.text = if (n > 0) str(R.string.home_skachat_2, n) else str(R.string.home_nichego_ne_vybrano)
        b.playlistDownloadBtn.text = str(R.string.home_skachat_2, n)
        b.downloadBtn.isEnabled = n > 0
        updateNavVisibility()
        b.laterBtn.visibility = if (n > 0) View.VISIBLE else View.GONE
        b.laterBtn.isEnabled = n > 0
    } else {
        b.downloadBtn.text = when {
            i.file?.isImage == true -> str(R.string.file_download_image)
            i.file != null -> str(R.string.file_download)
            else -> str(R.string.home_skachat_3)
        }
        b.downloadBtn.isEnabled = true
        b.laterBtn.visibility = View.VISIBLE
        b.laterBtn.isEnabled = !isActiveLive(i)
    }
}

internal fun MainActivity.enqueueLiveWhenReady() {
    val i = info ?: return
    if (i.releaseAt > System.currentTimeMillis() + 60_000L) enqueue(startAt = i.releaseAt)
    else askSchedule()
}

internal fun MainActivity.askSchedule() {
    val i = info
    if (i == null && previewUrl == null) return
    if (isActiveLive(i)) {
        snack(str(R.string.live_schedule_blocked))
        return
    }
    if (!supportFragmentManager.isStateSaved && supportFragmentManager.findFragmentByTag("schedule_picker") == null) {
        SchedulePickerDialogFragment.newInstance().show(supportFragmentManager, "schedule_picker")
    }
}

internal fun MainActivity.dialogTitleWithHint(title: String, hint: String): View {
    val pad = (24 * resources.displayMetrics.density).toInt()
    return LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad, pad, pad / 3)
        addView(TextView(context).apply {
            text = title
            TextViewCompat.setTextAppearance(this, M.style.TextAppearance_Material3_HeadlineSmall)
        })
        addView(TextView(context).apply {
            text = hint
            setPadding(0, pad / 3, 0, 0)
            TextViewCompat.setTextAppearance(this, M.style.TextAppearance_Material3_BodyMedium)
            setTextColor(MaterialColors.getColor(this, M.attr.colorOnSurfaceVariant))
        })
    }
}

internal fun MainActivity.fileTasks(i: MediaInfo): List<DownloadTask> {
    val f = i.file
    if (f != null) {
        val pageImage = i.images && f.url != i.url
        return listOf(
            DownloadTask(
                url = if (pageImage) f.url else i.url,
                title = i.title,
                thumbnail = i.thumbnail,
                platform = i.platform,
                quality = FileProbe.qualityLabel(f.name, f.mime),
                selector = "",
                audioOnly = false,
                job = "file",
                referer = if (pageImage) i.url else null,
                expectedSize = f.size.coerceAtLeast(0),
            ),
        )
    }
    val selected = vm.selectedEntries(i)
    val picked = i.entries.filter { !it.failedSeason && it.url in selected }
    val folder = if (Prefs.seriesFolder && picked.size > 1) i.title else null
    return picked.map { e ->
        val name = FileProbe.nameFromUrl(e.url)
        DownloadTask(
            url = e.url,
            title = if (picked.size > 1 || i.entries.size > 1) "${i.title} (${e.episodeNo})" else i.title,
            thumbnail = e.thumbnail,
            platform = i.platform,
            quality = if (FileProbe.extOf(name).isEmpty()) str(R.string.ft_image) else FileProbe.qualityLabel(name, null),
            selector = "",
            audioOnly = false,
            job = "file",
            referer = i.url,
            folder = folder,
        )
    }
}

internal fun MainActivity.enqueue(startAt: Long = 0) = enqueueWithConditions(startAt, ScheduleConditionSpec())

internal fun MainActivity.enqueueWithConditions(startAt: Long, conditions: ScheduleConditionSpec) {
    val i = info
    val pendingUrl = previewUrl
    if (i == null && pendingUrl == null) return
    if (i != null && (i.file != null || i.images)) {
        val files = fileTasks(i)
        if (files.isNotEmpty()) submitTasks(files, startAt, conditions)
        return
    }
    val o = selectedOption() ?: run { snack(str(R.string.home_vyberite_kachestvo)); return }
    val clip = resolveEnqueueClip(i) ?: return
    val baseQuality = if (o.audioOnly) str(R.string.home_zvuk, o.sub.substringBefore(" ·")) else o.label
    val quality = clip.suffix?.let { baseQuality + it } ?: baseQuality
    val tasks = buildEnqueueTasks(i, pendingUrl, o, quality, clip.section, clip.precise)
    if (tasks.isNotEmpty()) submitTasks(tasks, startAt, conditions)
}

private data class EnqueueClipSpec(val section: String?, val suffix: String?, val precise: Boolean)

private fun MainActivity.resolveEnqueueClip(i: MediaInfo?): EnqueueClipSpec? {
    val precise = b.clipChip.isChecked && clipSectionB?.clipPrecise?.isChecked == true
    if (i?.isPlaylist == true || !b.clipChip.isChecked) return EnqueueClipSpec(null, null, false)
    val cs = clipSection()
    val check = validateClipUi(cs, i?.duration ?: 0L)
    if (!check.isValid) {
        if (check.startError != null) cs.clipStart.requestFocus() else cs.clipEnd.requestFocus()
        return null
    }
    val st = check.startSec!!
    val en = check.endSec!!
    val suffix = str(R.string.home_fragment, formatDuration(st).ifEmpty { "0:00" }, formatDuration(en))
    return EnqueueClipSpec("*$st-$en", suffix, precise)
}

private fun MainActivity.buildEnqueueTasks(
    i: MediaInfo?,
    pendingUrl: String?,
    o: QualityOption,
    quality: String,
    section: String?,
    precise: Boolean,
): List<DownloadTask> {
    if (i == null && pendingUrl != null) {
        return buildPendingUrlTask(pendingUrl, o, quality, section, precise)
    }
    i ?: return emptyList()
    if (i.isPlaylist) {
        return buildPlaylistTasks(i, o, quality)
    }
    return listOf(
        DownloadTask(
            url = i.url,
            title = i.title,
            thumbnail = (b.thumb.shownThumb(thumbItem(i.url)) as? String)
                ?: InfoFetcher.youtubeId(i.url)?.let { TitleFiller.thumbUrl(it) } ?: i.thumbnail,
            platform = i.platform,
            quality = quality,
            selector = o.selector,
            audioOnly = o.audioOnly,
            section = section,
            infoJson = i.infoJson,
            expectedSize = if (section == null) o.size else 0,
            preciseCut = section != null && precise,
        ),
    )
}

private fun attachConditions(
    tasks: List<DownloadTask>,
    startAt: Long,
    conditions: ScheduleConditionSpec,
    whenText: String,
): List<DownloadTask> {
    val hasCond = conditions.requireWifi || conditions.requireCharging || conditions.hasWindow
    return tasks.map { t ->
        val withCond = if (!hasCond) t else t.copy(
            requireWifi = t.requireWifi || conditions.requireWifi,
            requireCharging = t.requireCharging || conditions.requireCharging,
            windowStartHour = if (conditions.hasWindow) conditions.windowStartHour else t.windowStartHour,
            windowEndHour = if (conditions.hasWindow) conditions.windowEndHour else t.windowEndHour,
        )
        if (startAt > 0) withCond.copy(startAt = startAt, message = str(R.string.sched_nachnetsya, whenText))
        else withCond
    }
}

internal fun MainActivity.submitTasks(
    tasks: List<DownloadTask>,
    startAt: Long,
    conditions: ScheduleConditionSpec = ScheduleConditionSpec(),
) {
    if (!b.downloadBtn.isEnabled) return
    b.downloadBtn.isEnabled = false
    try {
        val whenText = Scheduler.timeText(startAt)
        val candidates = attachConditions(tasks, startAt, conditions, whenText)
        val result = DownloadRepo.add(candidates)
        val added = result.added
        if (added.isEmpty()) {
            snack(str(R.string.audit_already_queued, result.skipped.size))
            return
        }
        TitleFiller.fill(added)
        val delayed = startAt > System.currentTimeMillis()
        if (delayed || conditions.hasWindow) Scheduler.arm(this)
        if (delayed) {
            if (!com.ytloader.app.Notifications.scheduledNotificationsEnabled(this)) {
                com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                    .setMessage(R.string.audit_schedule_warning)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        } else {
            DownloadService.start(this)
        }
        renderMiniBar(DownloadRepo.tasks.value)
        b.downloadBtn.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        snackbar(
            (if (delayed) str(R.string.sched_zaplanirovano, added.size, whenText)
            else str(R.string.home_v_ochered_dobavleno, added.size)) + duplicateNotice(result.skipped.size),
            Snackbar.LENGTH_LONG,
        )
            .setAction(str(R.string.home_smotret)) { openTab(R.id.nav_downloads) }
            .show()
        notifCoordinator.requestIfNeeded(explicitSchedule = delayed)
        pulseAddedCta()
    } finally {
        b.downloadBtn.post { b.downloadBtn.isEnabled = true }
    }
}

private fun MainActivity.pulseAddedCta() {
    val holdMs = Motion.duration(this, 1000L)
    if (holdMs <= 0L) return
    b.downloadBtn.text = str(R.string.home_added_btn)
    b.downloadBtn.postDelayed({
        if (!isFinishing && !isDestroyed) updateDownloadButton()
    }, holdMs)
}

internal fun MainActivity.quickDownload(e: Entry) {
    Recents.addLink(e.url, e.title)
    queueDefault(e.url, e.title, e.thumbnail, "YouTube")
}

internal fun MainActivity.queueDefault(
    url: String,
    title: String? = null,
    thumbnail: String? = null,
    platform: String = hostPlatform(url),
) {
    val presets = Formats.presets()
    val o = if (Prefs.startMode == "audio") presets.first { it.audioOnly } else presets[Formats.defaultIndex(presets)]
    val ytId = InfoFetcher.youtubeId(url)
    submitTasks(
        listOf(
            DownloadTask(
                url = url,
                title = title?.takeIf { it.isNotBlank() } ?: url.takeIf { ytId != null } ?: platform,
                thumbnail = thumbnail ?: ytId?.let { TitleFiller.thumbUrl(it) },
                platform = platform,
                quality = if (o.audioOnly) str(R.string.home_zvuk, Prefs.audioFormat.uppercase()) else o.label,
                selector = o.selector,
                audioOnly = o.audioOnly,
            ),
        ),
        0,
    )
}

internal fun thumbItem(url: String): String = InfoFetcher.youtubeId(url) ?: url

internal fun episodePrefix(e: Entry, total: Int): String? = when {
    e.seasonNo > 0 -> String.format(Locale.ROOT, "S%02dE%02d - ", e.seasonNo, e.episodeNo)
    e.episodeNo > 0 -> String.format(Locale.ROOT, "%0${maxOf(2, total.toString().length)}d - ", e.episodeNo)
    else -> null
}

internal fun MainActivity.parseTime(t: String): Long? = (TimeParser.parseStrict(t) as? TimeParser.Result.Ok)?.seconds

internal fun MainActivity.saveCover() {
    val i = info
    val url = i?.url ?: previewUrl ?: run { snack(str(R.string.home_cover_unavailable)); return }
    val id = InfoFetcher.youtubeId(url)
    val urls = buildList {
        if (id != null) {
            add("https://i.ytimg.com/vi/$id/maxresdefault.jpg")
            add("https://i.ytimg.com/vi/$id/sddefault.jpg")
        }
        i?.thumbnail?.takeIf { it.isNotBlank() }?.let { add(it) }
    }
    if (urls.isEmpty()) { snack(str(R.string.home_cover_unavailable)); return }
    snack(str(R.string.home_sohranyayu_oblozhku))
    lifecycleScope.launch {
        val title = i?.title?.takeIf { it.isNotBlank() } ?: b.titleText.text?.toString()?.takeIf { it.isNotBlank() }
        val r = withContext(Dispatchers.IO) {
            runCatching { Saver.saveImage(this@saveCover, Saver.fetchImage(urls), title ?: str(R.string.ui_main_oblozhka)) }
        }
        if (isFinishing || isDestroyed) return@launch
        r.onSuccess { snack(str(R.string.home_oblozhka_sohranena, it)) }
            .onFailure { AppLog.e("UI", "Обложка", it); snack(str(R.string.xc_cover_save_failed)) }
    }
}

internal fun MainActivity.updateEndIcon() {
    val empty = b.urlInput.text.isNullOrEmpty()
    b.urlLayout.setEndIconDrawable(if (empty) R.drawable.ic_paste else R.drawable.ic_close)
    b.urlLayout.endIconContentDescription = if (empty) str(R.string.home_vstavit) else str(R.string.home_ochistit)
    b.urlLayout.setEndIconOnClickListener {
        if (b.urlInput.text.isNullOrEmpty()) {
            pasteFromClipboard()
        } else {
            b.urlInput.setText("")
            b.urlLayout.error = null
            vm.clear()
        }
    }
}

internal fun MainActivity.markQuick(id: Int) {
    b.quickBest.isSelected = id == R.id.quickBest
    b.quickEco.isSelected = id == R.id.quickEco
    b.quickAudio.isSelected = id == R.id.quickAudio
}

internal fun MainActivity.syncQuickGroup() {
    val o = selectedOption() ?: run {
        b.customQualityCard.visibility = View.GONE
        return
    }
    val best = options.firstOrNull { !it.audioOnly }
    val ecoIdx = ecoOptionIndex()
    val eco = if (ecoIdx >= 0) options[ecoIdx] else null
    val matchedPresetId = when {
        o.audioOnly -> R.id.quickAudio
        o == best -> R.id.quickBest
        o == eco -> R.id.quickEco
        else -> 0
    }
    markQuick(matchedPresetId)
    val showCustom = matchedPresetId == 0 &&
        b.qualityGroup.visibility != View.VISIBLE &&
        info?.file == null &&
        info?.images != true
    renderCustomQualityCard(o, showCustom)
}

private fun MainActivity.renderCustomQualityCard(o: QualityOption, show: Boolean) {
    if (!show) {
        b.customQualityCard.visibility = View.GONE
        return
    }
    b.customQualityCard.visibility = View.VISIBLE
    b.customQualityTitle.text = listOfNotNull(o.label, qualityTierTag(o.height)).joinToString(" · ")
    val meta = listOfNotNull(Prefs.container.uppercase(), o.codec).joinToString(" · ")
    b.customQualityMeta.text = meta
    b.customQualityMeta.visibility = if (meta.isBlank()) View.GONE else View.VISIBLE
    val sizeText = Formats.sizeText(o.size).orEmpty()
    b.customQualitySize.text = sizeText
    b.customQualitySize.visibility = if (sizeText.isBlank()) View.GONE else View.VISIBLE
    androidx.core.view.ViewCompat.setStateDescription(b.customQualityCard, str(R.string.formats_selected_badge))
}

private fun qualityTierTag(height: Int): String? = when {
    height >= 2160 -> "4K"
    height >= 1440 -> "2K"
    height >= 1080 -> "Full HD"
    height >= 720 -> "HD"
    else -> null
}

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

internal fun MainActivity.renderRecents() {
    val all = Recents.list()
    val items = if (showAllRecents) all else all.take(3)
    b.recentShowAllBtn.visibility = if (all.size > 3) View.VISIBLE else View.GONE
    b.recentShowAllBtn.text = str(if (showAllRecents) R.string.ui_main_skryt else R.string.home_recent_show_all)

    val list = b.recentList
    list.removeAllViews()
    val inflater = LayoutInflater.from(list.context)
    items.forEachIndexed { idx, item ->
        bindRecentRow(list, inflater, item, addDivider = idx < items.lastIndex)
    }
    if (heroReady) hero.setHidden(b.heroFooter, all.isEmpty())
    else b.heroFooter.visibility = if (all.isEmpty()) View.GONE else View.VISIBLE
}

private fun MainActivity.bindRecentRow(
    list: LinearLayout,
    inflater: LayoutInflater,
    item: Recents.Item,
    addDivider: Boolean,
) {
    val row = inflater.inflate(R.layout.item_recent, list, false)
    row.findViewById<ImageView>(R.id.recentIcon)
        .setImageResource(if (item.isLink) R.drawable.ic_link else R.drawable.ic_history)
    val title = row.findViewById<TextView>(R.id.recentTitle)
    val sub = row.findViewById<TextView>(R.id.recentSub)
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
    row.findViewById<View>(R.id.recentRemove).setOnClickListener { removeRecentItem(row, item.query) }
    list.addView(row)
    if (addDivider) list.addView(createRecentDivider(list))
}

private fun MainActivity.removeRecentItem(row: View, query: String) {
    val dur = Motion.duration(this, 160L)
    if (dur == 0L) {
        Recents.remove(query)
        renderRecents()
        return
    }
    row.animate().alpha(0f).translationX(24 * resources.displayMetrics.density).setDuration(dur).withEndAction {
        Recents.remove(query)
        renderRecents()
    }.start()
}

private fun createRecentDivider(list: LinearLayout): View = View(list.context).apply {
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
        marginStart = (48 * resources.displayMetrics.density).toInt()
    }
    setBackgroundColor(ContextCompat.getColor(context, R.color.glass_stroke))
}

internal fun MainActivity.showError(raw: String) {
    val r = YtErrors.errorPart(raw).lowercase()
    val eb = errorCard()
    eb.errorTitle.text = when {
        "unsupported url" in r -> str(R.string.home_etot_sayt_ne_podderzhivaetsya)
        "unable to resolve host" in r || "timed out" in r || "network" in r -> str(R.string.home_net_svyazi_s_saytom)
        else -> str(R.string.home_ne_poluchilos_otkryt_video)
    }
    eb.errorText.text = DownloadService.humanError(raw).removePrefix(str(R.string.home_oshibka))

    val fixes = YtErrors.fixes(
        raw = raw,
        ipv4On = Prefs.forceIpv4,
        hasCookies = Prefs.cookiesFile().let { it.exists() && it.length() > 0 },
    )
    bindPrimaryErrorFix(eb, fixes.firstOrNull { it != YtErrors.Fix.REPORT })

    val pageUrl = extractUrl(b.urlInput.text?.toString().orEmpty())
    val showBrowser = pageUrl != null && YtErrors.isNoVideo(raw)
    eb.errBrowser.visibility = if (showBrowser) View.VISIBLE else View.GONE
    eb.errBrowser.setOnClickListener {
        startActivity(Intent(this, BrowserActivity::class.java).putExtra(BrowserActivity.EXTRA_URL, pageUrl))
    }
    eb.errorCard.reveal()
    showStatus(null)
    updateAdaptiveLayout()
}

private fun MainActivity.bindPrimaryErrorFix(eb: IncludeErrorCardBinding, fix: YtErrors.Fix?) {
    val labelRes = errorFixLabelRes(fix)
    if (labelRes == null || fix == null) {
        eb.errPrimaryFix.visibility = View.GONE
        return
    }
    eb.errPrimaryFix.visibility = View.VISIBLE
    eb.errPrimaryFix.text = str(labelRes)
    eb.errPrimaryFix.setOnClickListener { performErrorFix(fix) }
}

private fun errorFixLabelRes(fix: YtErrors.Fix?): Int? = when (fix) {
    YtErrors.Fix.LOGIN -> R.string.fix_login
    YtErrors.Fix.UPDATE_ENGINE -> R.string.fix_update_engine
    YtErrors.Fix.IPV4 -> R.string.fix_ipv4
    YtErrors.Fix.CLEAR_CACHE -> R.string.fix_clear_cache
    YtErrors.Fix.STANDARD_DOWNLOADER -> R.string.fix_standard
    else -> null
}

private fun MainActivity.performErrorFix(fix: YtErrors.Fix) {
    when (fix) {
        YtErrors.Fix.LOGIN -> startActivity(Intent(this, LoginActivity::class.java))
        YtErrors.Fix.UPDATE_ENGINE -> {
            hideError()
            updateEngine()
        }
        YtErrors.Fix.IPV4 -> {
            Prefs.forceIpv4 = true
            snack(str(R.string.fix_ipv4_done))
            hideError()
            fetch()
        }
        YtErrors.Fix.CLEAR_CACHE -> TaskOps.clearCache(applicationContext)
        YtErrors.Fix.STANDARD_DOWNLOADER -> {
            Prefs.downloader = "native"
            snack(str(R.string.fix_standard_done))
            hideError()
            fetch()
        }
        else -> Unit
    }
}

internal fun MainActivity.hideError() {
    errorCardB?.errorCard?.visibility = View.GONE
    updateAdaptiveLayout()
}

private fun MainActivity.buildPendingUrlTask(
    pendingUrl: String,
    o: QualityOption,
    quality: String,
    section: String?,
    precise: Boolean,
): List<DownloadTask> {
    vm.consumeAutoEnqueue()
    val shown = b.titleText.text?.toString().orEmpty()
    val pendingTitle = shown.takeIf { it.isNotBlank() && it != str(R.string.home_zagruzhayu) } ?: pendingUrl
    return listOf(
        DownloadTask(
            url = pendingUrl,
            title = pendingTitle,
            thumbnail = InfoFetcher.youtubeId(pendingUrl)?.let(TitleFiller::thumbUrl),
            platform = hostPlatform(pendingUrl),
            quality = quality,
            selector = o.selector,
            audioOnly = o.audioOnly,
            section = section,
            preciseCut = section != null && precise,
        ),
    )
}

private fun MainActivity.buildPlaylistTasks(i: MediaInfo, o: QualityOption, quality: String): List<DownloadTask> {
    val selected = vm.selectedEntries(i)
    val picked = i.entries.filter { !it.failedSeason && it.url in selected }
    val series = Prefs.seriesFolder && picked.size > 1
    val folder = if (series) i.title else null
    return picked.map { e ->
        DownloadTask(
            url = e.url,
            title = e.title,
            thumbnail = e.thumbnail ?: i.thumbnail,
            platform = i.platform,
            quality = quality,
            selector = o.selector,
            audioOnly = o.audioOnly,
            folder = folder,
            prefix = if (series) episodePrefix(e, i.entries.size) else null,
        )
    }
}

internal fun MainActivity.setupHomeInputs() {
    b.urlInput.setOnEditorActionListener { _, id, _ ->
        if (id == EditorInfo.IME_ACTION_SEARCH || id == EditorInfo.IME_ACTION_GO) {
            fetch()
            true
        } else {
            false
        }
    }
    b.fetchBtn.setOnClickListener { fetch() }
    b.localFileBtn.setOnClickListener { pressBounce(it); launchLocalPicker() }
    b.quickQueueBtn.setOnClickListener {
        val urls = extractUrls(b.urlInput.text?.toString().orEmpty())
        if (urls.isEmpty()) b.urlLayout.error = getString(R.string.home_vstavte_ssylku_ili_napishite)
        else askBatch(urls)
    }
    b.playlistDownloadBtn.setOnClickListener { pressBounce(it); enqueue() }
    b.downloadBtn.setOnClickListener { pressBounce(it); enqueue() }
    b.downloadBtn.setOnLongClickListener { askSchedule(); true }
    b.laterBtn.setOnClickListener { pressBounce(it); askSchedule() }
    b.liveScheduleBtn.setOnClickListener { pressBounce(it); enqueueLiveWhenReady() }
    b.allFormatsBtn.setOnClickListener { openFormatsSheet() }
    b.customQualityCard.setOnClickListener { pressBounce(it); openFormatsSheet() }
    b.openPickerBtn.setOnClickListener {
        if (!supportFragmentManager.isStateSaved && supportFragmentManager.findFragmentByTag("playlist_picker") == null) {
            PlaylistPickerDialogFragment().show(supportFragmentManager, "playlist_picker")
        }
    }
    b.subscribePlaylistBtn.setOnClickListener { info?.let { subscribeToCurrentPlaylist(it) } }
    b.playlistLoadMoreBtn.setOnClickListener { btn ->
        btn.isEnabled = false
        vm.loadMorePlaylist { ok, _ ->
            if (!isFinishing && !isDestroyed) btn.isEnabled = true
            if (!ok && !isFinishing) snack(str(R.string.home_ne_poluchilos_otkryt_video))
        }
    }
    b.selectAllBtn.setOnClickListener { info?.let { toggleAllPlaylistEntries(it) } }
    b.recentShowAllBtn.setOnClickListener {
        showAllRecents = !showAllRecents
        renderRecents()
    }
    setupHomeChipRow()
    setupQualityGroupListener()
    fitTextRow(listOf(b.quickBest, b.quickEco, b.quickAudio), maxSp = 14f)
    fitTextRow(listOf(b.modeVideoLabel, b.modeAudioLabel), maxSp = 13f)
}

private fun MainActivity.setupHomeChipRow() {
    b.coverChip.setOnClickListener { saveCover() }
    b.subsChip.setOnClickListener { pressBounce(it); askSubtitles() }
    b.chaptersChip.setOnClickListener { pressBounce(it); openChaptersSheet() }
    b.clipChip.addOnCheckedChangeListener { _, on -> onClipChipToggled(on) }
    b.openChip.setOnClickListener {
        (info?.url ?: previewUrl)?.let { runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it))) } }
    }
}

private fun MainActivity.openFormatsSheet() {
    val url = info?.url ?: previewUrl ?: return
    if (!supportFragmentManager.isStateSaved && supportFragmentManager.findFragmentByTag("formats_sheet") == null) {
        FormatsBottomSheet.newInstance(url).show(supportFragmentManager, "formats_sheet")
    }
}

private fun MainActivity.setupQualityGroupListener() {
    b.qualityGroup.setOnCheckedStateChangeListener { g, ids ->
        ids.firstOrNull()?.let { id ->
            val chip = g.findViewById<Chip>(id)
            if (chip?.isPressed == true) vm.appliedQualityRuleText = null
            (chip?.tag as? Int)?.let { idx ->
                selectedOptionIdx = idx
                (info?.url ?: previewUrl)?.let { u -> options.getOrNull(idx)?.let { vm.saveQuality(u, it) } }
            }
            chip?.let(::pressBounce)
        }
        syncQuickGroup()
        updateQualityHint()
    }
}

internal fun MainActivity.hasHomeResultVisible(): Boolean =
    b.infoCard.visibility == View.VISIBLE ||
        searchSectionB?.searchSection?.visibility == View.VISIBLE ||
        errorCardB?.errorCard?.visibility == View.VISIBLE

internal fun MainActivity.updateHomeBottomPadding() {
    val nested = isPlaylistScreen()
    val dp = resources.displayMetrics.density
    val bottomDp = when {
        nested -> 16
        b.miniBar.visibility == View.VISIBLE -> 196
        else -> 112
    }
    val bottomPad = (bottomDp * dp).toInt()
    val content = b.homeContent
    if (content.paddingBottom != bottomPad) {
        content.setPaddingRelative(content.paddingStart, content.paddingTop, content.paddingEnd, bottomPad)
    }
}

internal fun MainActivity.updateAdaptiveLayout() {
    val w = WindowBounds.widthDp(this)
    val h = WindowBounds.heightDp(this)
    useRail = w >= 600
    val nested = isPlaylistScreen()
    b.homeInputCol.visibility = if (nested) View.GONE else View.VISIBLE
    updateHomeBottomPadding()
    val wideTwoPane = !nested && w >= 840 && hasHomeResultVisible()
    val compactLandscape = h < 500 && w > h

    if (b.navRail.selectedItemId != currentTab) b.navRail.selectedItemId = currentTab
    val railMargin = if (useRail && !nested) (84 * resources.displayMetrics.density).toInt() + railStartInsetPx else 0
    updatePaneRailMargin(b.scroll, railMargin)
    updatePaneRailMargin(b.downloadsPane, railMargin)
    updateNavVisibility()
    updateAdaptiveColumns(wideTwoPane)
    updateCompactHeights(compactLandscape)
    applyFloatingBarInsets()
    syncDownloadsMasterDetail()
}

private fun MainActivity.updateAdaptiveColumns(wideTwoPane: Boolean) {
    updateTwoPaneColumns(wideTwoPane)
}

private fun updatePaneRailMargin(pane: View, railMargin: Int) {
    (pane.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
        if (lp.marginStart != railMargin) {
            lp.marginStart = railMargin
            pane.layoutParams = lp
        }
    }
}

private fun MainActivity.updateTwoPaneColumns(wideTwoPane: Boolean) {
    b.homeColumns.orientation = if (wideTwoPane) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
    val gap = if (wideTwoPane) (16 * resources.displayMetrics.density).toInt() else 0
    (b.homeInputCol.layoutParams as? LinearLayout.LayoutParams)?.apply {
        width = if (wideTwoPane) 0 else ViewGroup.LayoutParams.MATCH_PARENT
        weight = if (wideTwoPane) 1f else 0f
        marginEnd = gap
    }?.also { b.homeInputCol.layoutParams = it }
    (b.homeResultCol.layoutParams as? LinearLayout.LayoutParams)?.apply {
        width = if (wideTwoPane) 0 else ViewGroup.LayoutParams.MATCH_PARENT
        weight = if (wideTwoPane) 1.2f else 0f
    }?.also { b.homeResultCol.layoutParams = it }
}

private fun MainActivity.updateCompactHeights(compactLandscape: Boolean) {
    val d = resources.displayMetrics.density
    val targetThumbH = ((if (compactLandscape) 128 else 164) * d).toInt()
    b.thumbContainer.layoutParams?.let { lp ->
        if (lp.height != targetThumbH) {
            lp.height = targetThumbH
            b.thumbContainer.layoutParams = lp
        }
    }
    val heroBottomPad = ((if (compactLandscape) 6 else 14) * d).toInt()
    if (b.heroTitle.paddingBottom != heroBottomPad) b.heroTitle.setPadding(0, 0, 0, heroBottomPad)
    updateHeroControlsLayout(resources.configuration.fontScale > 1.3f, d)
}

private fun MainActivity.updateHeroControlsLayout(stacked: Boolean, density: Float) {
    val targetOrientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
    if (b.heroControlsRow.orientation != targetOrientation) b.heroControlsRow.orientation = targetOrientation
    val modeWidth = if (stacked) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
    applyLinearParams(b.heroMode, width = modeWidth)
    val segWidth = if (stacked) 0 else ViewGroup.LayoutParams.WRAP_CONTENT
    val segWeight = if (stacked) 1f else 0f
    applyLinearParams(b.modeVideo, width = segWidth, weight = segWeight)
    applyLinearParams(b.modeAudio, width = segWidth, weight = segWeight)
    applyLinearParams(
        b.localFileBtn,
        width = if (stacked) ViewGroup.LayoutParams.MATCH_PARENT else 0,
        weight = if (stacked) 0f else 1f,
        marginStart = if (stacked) 0 else (6 * density).toInt(),
        topMargin = if (stacked) (4 * density).toInt() else 0,
    )
}

private fun applyLinearParams(
    view: View,
    width: Int,
    weight: Float = 0f,
    marginStart: Int = 0,
    topMargin: Int = 0,
) {
    val lp = view.layoutParams as? LinearLayout.LayoutParams ?: return
    val changed = lp.width != width || lp.weight != weight ||
        lp.marginStart != marginStart || lp.topMargin != topMargin
    if (!changed) return
    lp.width = width
    lp.weight = weight
    lp.marginStart = marginStart
    lp.topMargin = topMargin
    view.layoutParams = lp
}

internal fun MainActivity.setupFriendlyUi() {
    b.modeVideo.setOnClickListener { setStartMode("video", it) }
    b.modeAudio.setOnClickListener { setStartMode("audio", it) }
    renderStartMode()
    b.recentClear.setOnClickListener {
        Recents.clear()
        renderRecents()
    }
    b.urlInput.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
        override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
        override fun afterTextChanged(e: Editable?) {
            val raw = e?.toString().orEmpty()
            if (raw.isBlank()) vm.cancelPrefetch()
            updateEndIcon()
            updateInputCta()
            extractUrl(raw)?.let { vm.prefetch(it, delayMs = 400) }
        }
    })
    updateEndIcon()
    updateInputCta()
    listOf(b.quickBest, b.quickEco, b.quickAudio).forEach { v ->
        v.setOnClickListener { onQuickPresetTap(v) }
    }
}

private fun clipChanged(desc: ClipDescription): Boolean {
    if (Build.VERSION.SDK_INT < 26) return true
    val stamp = desc.timestamp
    if (stamp != 0L && stamp == MainActivity.lastClipStamp) return false
    MainActivity.lastClipStamp = stamp
    return true
}

private fun mayBeLink(desc: ClipDescription): Boolean {
    if (Build.VERSION.SDK_INT < 31) return true
    if (desc.classificationStatus != ClipDescription.CLASSIFICATION_COMPLETE) return true
    return desc.getConfidenceScore(android.view.textclassifier.TextClassifier.TYPE_URL) >= 0.5f
}

private fun isEligibleClip(desc: ClipDescription): Boolean {
    val supportedMime = desc.hasMimeType("text/plain") ||
        desc.hasMimeType("text/uri-list") ||
        desc.hasMimeType("text/html")
    return supportedMime && clipChanged(desc) && mayBeLink(desc)
}

internal fun MainActivity.readClipboardSuggestion(): String? = runCatching {
    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val desc = cm.primaryClipDescription
    if (desc == null || !isEligibleClip(desc)) null
    else cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
}.getOrNull()?.let { extractUrl(it) }

internal fun MainActivity.showClipboardSuggestion(url: String) {
    val known = setOfNotNull(lastOfferedClip, b.urlInput.text?.toString(), info?.url, previewUrl)
    if (url in known) return
    lastOfferedClip = url
    val cc = clipCard()
    cc.clipCardUrl.text = url
    cc.clipCard.revealFromAbove()
    cc.clipCard.setOnClickListener { cc.clipCardOpen.performClick() }
    cc.clipCardOpen.setOnClickListener {
        cc.clipCard.visibility = View.GONE
        b.urlInput.setText(url)
        fetch()
    }
}

internal fun MainActivity.renderUpdateBanner() {
    val rel = AppUpdater.availableRelease.value
    b.settingsUpdateDot.visibility = if (rel != null) View.VISIBLE else View.GONE
    if (rel == null || b.infoCard.visibility == View.VISIBLE || isPlaylistScreen()) {
        updateBannerB?.updateBanner?.visibility = View.GONE
        return
    }
    val ub = updateBanner()
    ub.updateBanner.visibility = View.VISIBLE
    ub.updateBannerTitle.text = str(R.string.update_banner_title, rel.version)
    ub.updateBannerClose.setOnClickListener { AppUpdater.dismiss(rel.version) }
    bindUpdateBannerState(ub, rel, AppUpdater.downloadState.value)
}

private fun MainActivity.bindUpdateBannerState(
    ub: com.ytloader.app.databinding.IncludeUpdateBannerBinding,
    rel: AppUpdater.Release,
    dl: AppUpdater.DownloadState,
) {
    when (dl) {
        is AppUpdater.DownloadState.Downloading -> {
            ub.updateBannerSubtitle.text = if (dl.percent >= 0) str(R.string.update_banner_downloading, dl.percent)
            else str(R.string.update_banner_downloading_indet)
            ub.updateBannerAction.text = str(R.string.update_obnovit)
            ub.updateBannerAction.isEnabled = false
            ub.updateBanner.setOnClickListener(null)
            ub.updateBannerAction.setOnClickListener(null)
        }
        is AppUpdater.DownloadState.Ready -> {
            ub.updateBannerSubtitle.text = str(R.string.update_banner_ready)
            ub.updateBannerAction.text = str(R.string.update_ready_install)
            ub.updateBannerAction.isEnabled = true
            val install = View.OnClickListener {
                if (!AppUpdater.installReady(this)) UpdateDialog.show(this, rel)
            }
            ub.updateBanner.setOnClickListener(install)
            ub.updateBannerAction.setOnClickListener(install)
        }
        is AppUpdater.DownloadState.Failed -> {
            ub.updateBannerSubtitle.text = str(R.string.update_banner_failed)
            ub.updateBannerAction.text = str(R.string.update_open_github)
            ub.updateBannerAction.isEnabled = true
            val openRelease = View.OnClickListener { AppUpdater.openPage(this, dl.release) }
            ub.updateBanner.setOnClickListener { UpdateDialog.show(this, rel) }
            ub.updateBannerAction.setOnClickListener(openRelease)
        }
        AppUpdater.DownloadState.Idle -> {
            ub.updateBannerSubtitle.text = str(R.string.update_banner_subtitle)
            ub.updateBannerAction.text = str(R.string.update_obnovit)
            ub.updateBannerAction.isEnabled = true
            val openDialog = View.OnClickListener { UpdateDialog.show(this, rel) }
            ub.updateBanner.setOnClickListener(openDialog)
            ub.updateBannerAction.setOnClickListener(openDialog)
        }
    }
}

internal fun MainActivity.renderEngineBanner(s: Engine.State) {
    val outdated = s is Engine.State.Ready && Engine.isOutdated()
    val failed = s is Engine.State.Failed
    if (!outdated && !failed) {
        engineBannerB?.engineBanner?.visibility = View.GONE
        return
    }
    val eb = engineBanner()
    eb.engineBanner.visibility = View.VISIBLE
    eb.engineUpdateBtn.isEnabled = s !is Engine.State.Updating
    eb.engineBannerText.text = when {
        failed -> str(R.string.main_dvizhok_ne_zapustilsya_otkroyte)
        outdated -> str(R.string.main_yt_dlp_ustarel_dn, Prefs.ytdlpVersion, Engine.versionAgeDays())
        else -> ""
    }
}

internal fun MainActivity.updateEngine() {
    val eb = engineBanner()
    eb.engineUpdateBtn.isEnabled = false
    eb.engineBannerText.text = str(R.string.main_obnovlyayu_yt_dlp_do)
    lifecycleScope.launch {
        val r = withContext(Dispatchers.IO) { runCatching { Engine.update(applicationContext) } }
        if (isFinishing || isDestroyed) return@launch
        eb.engineUpdateBtn.isEnabled = true
        r.onSuccess { snack(it); renderEngineBanner(Engine.state.value) }
            .onFailure {
                eb.engineBannerText.text = str(R.string.main_ne_udalos_obnovit, DownloadService.humanError(it.message ?: ""))
            }
    }
}

internal fun MainActivity.formatViews(v: Long): String = when {
    v >= 1_000_000_000 -> str(R.string.home_1f_mlrd_prosmotrov).format(v / 1e9)
    v >= 1_000_000 -> str(R.string.home_1f_mln_prosmotrov).format(v / 1e6)
    v >= 1_000 -> str(R.string.home_0f_tys_prosmotrov).format(v / 1e3)
    else -> str(R.string.home_prosmotrov, v)
}

internal fun heightsOf(i: MediaInfo): Set<Int> = i.formats.map { it.height }.toSet()

private fun duplicateNotice(count: Int): String =
    if (count > 0) " · " + str(R.string.audit_already_queued, count) else ""

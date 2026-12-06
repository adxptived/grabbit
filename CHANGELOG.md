# Changelog

User-visible changes, newest first. Versions match the app's `versionName`; releases are published from `main` and take their notes from this file. Older sections are kept as released.

## 6.1 — Active downloads hero card, per-channel subscriptions, All formats & stability

- **Crash & stability fixes**: fixed `IncludeErrorCardBinding` crash (`errBrowser` missing) caused by a duplicate `errorCard` ID when switching between wide master-detail and portrait layouts, scoped all `ViewStub` lookups, and hardened edge-to-edge and lifecycle handling across activities and bottom sheets.
- **Redesigned active downloads card**: replaced the washed-out active row with a Purple Glass hero download card, cleaner step progress bar, decluttered queue tabs and filter chips, and fixed landscape `NavigationRailView` cutout padding and full labels.
- **Revamped All formats & Home indicator**: grouped video and audio format sections with tier/codec/FPS/size/compatibility details, clear selection indicator, and an active custom format card on Home when a non-preset format is chosen.
- **Per-channel subscriptions overhaul**: explicit baseline tracking so adding a channel never mass-downloads old videos, Shorts filtering (`<= 65s` / `/shorts/`), per-channel settings (quality, max per check, check interval, Shorts toggle, subfolder, manual vs auto mode), interactive upload picker, highlighted `New (N)` card actions after checking, real channel titles and avatars, and background checks that never swallow unseen manual uploads.
- **UI overlap polish**: anchored Snackbars dynamically above the playlist CTA, mini download bar, or bottom nav bar, and respected bottom gesture insets on landscape Undo snackbars.
- **Updated README screenshots**: replaced outdated synthetic screenshots with real-device captures.

## 6.0 — Redesigned home & details, Library gallery, subscriptions, and Android 16

- **Streamlined home & video card**: decluttered idle home screen, unified Video/Audio + Local file strip, compact zero-scroll video card with horizontal action pills, and smooth clipboard banner transitions.
- **Slide-up Task Details bottom sheet**: redesigned task details as a content-wrapping bottom sheet with compact preview header, status pill, collapsible progress card, informative 2-column stats across every status, interactive URL/path copy bar, and one-tap quick actions (Trim, To MP3, Compress, Chapters, Retry, Different quality).
- **In-app update notifications**: shows a live update banner on Home, an indicator badge on Settings, and a Downloads Snackbar when a new release is out on GitHub, with a zero-rate-limit GitHub fallback, SHA-256 + APK signature verification, and install-ready notifications.
- **Separate Queue & Library + Attention Center**: dedicated **Queue** and **Library** tabs with a floating Attention Center triage banner, bulk multi-select actions, **Batch link precheck**, queue reordering / *Play next*, per-task speed limits, missing-file detection with **Relink file**, and download statistics.
- **Download profiles & quality rules**: one-tap presets (*YouTube 1080p MP4*, *Telegram / Messengers*, *Podcasts MP3*, *Archive Best* + custom) and per-domain / network quality, codec, and size rules.
- **Channel & playlist subscriptions**: follow channels and playlists with scheduled background checks and automatic SQLite deduplication so items are never downloaded twice.
- **Chapters, trim preview, transcripts & compression**: inspect and pick individual video chapters, split completed videos losslessly by chapter via FFmpeg, preview clip trims visually with keyframe thumbnails and playback, search subtitle transcripts to trim quoted moments, and compress videos to ~25 MB, ~50 MB, or ~100 MB targets.
- **Accounts, per-site proxy, yt-dlp channels & backups**: per-domain account profiles, global or site-specific HTTP/HTTPS/SOCKS5 proxy rules, `stable` / `nightly` `yt-dlp` update channel with verified binary rollback, and settings backup/restore (excluding secrets).
- **Purple Glass 2.0, tablet layout & Android 16**: refreshed light/dark glass themes, full edge-to-edge insets, Reduce Motion, 200% font fitting, adaptive `NavigationRailView` and two-pane tablet layouts, lockscreen-private notifications, Room SQLite queue migration from JSON, and `targetSdk 36` support with predictive back and startup profiles.

## 5.19 — Downloads gallery and more reliable progress

- Browse completed downloads in a gallery with larger covers, file formats, sizes, and a visible menu on each card. Choose a grid or list, and filter completed downloads by video, audio, or other files.
- Search download history by filename, site, quality, or format. Clear search and filters from the empty results screen in one tap. Active and failed downloads keep their detailed list.
- Opening and sharing saved files uses their actual file type. Grabbit keeps the history entry when file deletion fails or is declined and restores the pending confirmation across screen rotation.
- Separate video and audio streams contribute to the same byte counter. Saving shows its own copy progress, and stale speed and time estimates disappear when a direct download stalls.
- Direct downloads validate against the current response. If the server cannot identify the file version, Grabbit starts from the beginning to avoid mixing bytes from different versions.
- Refined the top bar, browser controls, and settings icons. Updated several buttons to provide larger touch targets and clearer feedback.

## 5.18 — Speed profiles, proxy, more sources
- **Speed profile** in Settings → Engine: **Eco**, **Normal** and **Turbo**. Turbo enables multi-connection YouTube downloads, 8 MB aria2c pieces, 4 MB buffers, 16 MB chunks, drops the subtitle throttle and lowers the storage reserve; Eco trims buffers and raises retries for unstable networks.
- **Proxy support** (HTTP, HTTPS, SOCKS5) in Settings → Network: downloads, file probing, covers and quick YouTube requests go through the proxy; a broken proxy address stops the request instead of silently connecting directly, and one route is used for the whole attempt.
- **Nine more sites get named cards and instant quality presets**: Reddit, Vimeo, Bilibili, Dailymotion, Coub, Streamable, Facebook, SoundCloud and Kick. Browser start page gains tiles for SoundCloud, Coub, Kick and Streamable, embedded players are recognized for all of them, and Vimeo links get an instant title, author and cover via oEmbed.
- **Faster downloads all round**: the video card wait before a download starts is cut from 45 s to 8 s; direct-link probing is cached and shared between the card and the downloader; format sizes are parsed once per info.json; retry backoff is capped at 15 s per attempt; ffmpeg output and file copies use larger buffers.
- **Localization fixed**: the Dzen instant card works on English devices again, YouTube quick requests use the device language and region, and scheduled-download dates follow the system locale.
- The main screen's top bar is now a floating glass pill, matching the bottom navigation: the app icon and version on the left, browser/logs/settings inside the same capsule.
- The header subtitle shows only the app version; the yt-dlp version stays in Settings and Logs.

## 5.17 — Instant cards, download without waiting
- **Queue while the card is loading**: "Best", "Data saver", and "Audio" are available immediately; "Download" puts the task in the queue and "Download later" schedules it. When the real format list arrives, the chosen preset stays selected and the button never says "Wait…" again.
- **Full quality list early (optional)**: Settings → App → Convenience → "All qualities before the site responds", off by default. When on, 2160p–360p are selectable while the card loads.
- **Instant card for VK, Rutube, Twitch, TikTok, Instagram, X, OK and Dzen**: platform, quality presets and "Download" appear at once; title, cover and real qualities replace the placeholders when the site answers.
- **One-tap download from search and the clipboard**: a download icon on every search result (playlists excluded) and on the clipboard suggestion queues the link with your default quality.
- **Queue position**: waiting tasks show "In queue · 2nd of 5" instead of a generic "Waiting for its turn".
- The cover can be saved and the link opened before the card finishes loading.
- Batch titles are fetched four at a time through oEmbed, so long lists stop looking like a wall of links.
- Direct file downloads use up to 16 connections, matching the "Connections per file" setting.

## 5.16 — Batch downloads and early quality selection
- Add one link or a batch straight to the download queue. Run a batch in order, one link at a time, or download concurrently within your configured limit.
- Choose a quality before Grabbit finishes checking the link. If that resolution is unavailable, you can pick from the available resolutions or opt into downloading the highest available quality. Other downloads can continue while you decide.
- Future scheduled downloads keep their requested start time when the queue is restored. Queue history is saved atomically, with retries for temporary write failures.
- Direct downloads validate byte ranges before resuming. Local conversions wait for a complete source copy, and parallel saves reserve distinct filenames on older Android versions.
- Diagnostic logs hide URL credentials, query parameters, and sensitive headers. App updates now use the Grabbit repository address.

## 5.15 — Not just video: files, images, subtitles, files from your phone
- **Any files by link**: an archive, document, APK, book, image — paste a link, and the card shows the file type, size, and free space in a fraction of a second. Grabbit downloads the file itself, without yt-dlp: pause and resume after a disconnect (even after an app restart), large files in multiple connections, just like video
- **Images from pages without video**: a post, an article, a Pinterest pin, a photo on X — instead of a "link not supported" error you get a card with the image in full size. Several images — a pickable list, like episodes
- **Subtitles without video**: a "Subtitles" tile on the video card — pick a language, then an .srt file for a player or plain .txt text for reading. YouTube auto-subtitles no longer repeat lines, the text has paragraphs, and "[Music]" marks are gone
- **Files from your phone**: "File from phone…" in the ⋮ downloads menu or "Share → Grabbit" from the gallery, file manager, or messengers — audio to MP3 or M4A, video compression to 720p (for messengers) or 480p, trim a fragment. No internet needed, the result lands in "Downloads"
- **"Compress video…"** for finished downloads (row ⋮ menu): H.264 down to 720p or 480p, vertical videos too; if the file didn't get smaller, it says so
- **Built-in browser**: archives, documents, and APKs from sites are downloaded by Grabbit with cookies and the page URL — progress is visible, pause and resume work. Long-press an image for "Save image"
- File links in the link list and from "Share" skip yt-dlp — the download starts immediately
- Clear file errors: the link expired (403/404), the site limited downloads (429), a login page opened instead of the file, not enough space — with a hint on what to do
- For a file with an unknown size, the list and notification show how much has been downloaded; files, subtitles, and audio without artwork get their own icons instead of an empty preview
- Stages for files, subtitles, and processing are short, without "Video" and "Muxing": "Start → Download → Done"
- MP3, M4A, and "Trim fragment" in the finished-download menu — only for video and audio; if the source file was deleted or moved, processing says so right away
- A network drop for files and subtitles works like for video: the download waits for the network and continues where it left off

## 5.14 — Previews no longer flicker, quality list is faster
- **Previews no longer blink or disappear**: in downloads, the mini panel, and details, the image isn't reloaded when its copy is saved to the phone or the task is updated. On the video card, a higher-quality image smoothly fades in over the preview, with no empty gray frame. If a preview failed due to the network, it finishes loading on its own
- **Previews appear in downloads instantly**: the task reuses the same image already shown on the card, and the offline copy is saved from the cache instead of being downloaded a second time during the video download
- **YouTube qualities in seconds**: yt-dlp first analyzes the link without the player's JS challenges (about a second instead of 8–30 s). If YouTube doesn't answer that way (asks to sign in, prove you're not a bot, or the list is incomplete) — the regular analysis, as before
- If the direct quality request fails, a second method is tried immediately; a link from the clipboard is analyzed in advance — by the time you tap "Find", the card is ready
- "Download", tapped right after the qualities appear, waits for the card's analysis instead of starting a second identical one
- The yt-dlp update check no longer delays link analysis and downloads: a short request with a timeout, without blocking the engine when the version is already current
- "Logs" now show how long quality extraction took and why the fast path didn't work

## 5.13 — Same UI, tidier
- **Same style**: dark purple background, glass cards, bottom "pill" menu, header with three buttons. Changes are only in the details
- **Downloads panel** — a glass card with a soft lilac glow, lilac percentages. The list title is just "Downloads": the number of active items is visible on the menu badge and in the "Active" filter
- The **"All / Active / Done / Errors" filters** and search hints scroll edge to edge instead of being clipped at the margins
- **Calmer list**: "Start → Done" stages only for started downloads; queued ones are compact. On the "Downloads" tab the list gently fades under the bottom menu
- **Full labels**: "Fragment" is no longer cut off to "Fragmen…". With large font, "Cover / Fragment / Browser", "Best / Data saver / Audio", and "Video / Audio only" fit fully and stay the same size
- **Download details**: an error has no "0%" or empty bar, a queued one has "0%" and no empty stages; "75.0 MB of 180.0 MB" fits in the tile, "Stream: Video · 42%" is capitalized properly
- The mini panel on the home screen no longer shows the percentage twice
- Settings no longer have a scrollbar on the right of the card
- In the playlist, the "Cover" and "Browser" buttons no longer stick together; shorter title — "Episodes · 9 of 12"
- Light theme: tiles, quality chips, and the toggle inside the card and details are lilac, not gray
- Under the quality picker only the out-of-space line is highlighted in red
- The bottom menu is labeled for TalkBack (with the number of active downloads) and shows long-press hints

## 5.12 — Original UI
- **The UI is back to the original 5.7 look**: dark purple background, glass cards, bottom "pill" menu, header with browser, logs, and settings buttons. The 5.10/5.11 styling is gone: colored background blobs, edges and glares, blur under sheets, the pinned "Download" panel, date headers in downloads
- All fixes from 5.7.1–5.9 are in place: clear errors with buttons, honest progress, notifications, links from the built-in browser, YouTube login, MP3 covers, and more
- The "in …" duration of a finished download is no longer negative after a clock change

## 5.11 — "Liquid glass" is back
- **Colored background, like in 3.5**: lilac glow on top and soft blobs — lilac, blue, pink. Color shows through the translucent cards, menus, and settings again
- **Real glass edges**: cards, tiles, the bottom menu, the pinned "Download" panel, and sheets have a light rim, bright at the top and fading downward, plus a soft glare under the content
- **Gloss on selection**: the selected segment ("Video", "Best"…), the active menu tab, and the main "Find" and "Download" buttons have a glare, like a glass lens
- **Quality chips are glass**, not dark plates: the card background shows through them
- The bottom menu and sheets are dark glass with a lilac tint instead of black
- In the download list, stages are visible only for started downloads — queued ones have no empty gray bars
- Light theme: white glass on pastel blobs

## 5.10 — Tidier UI, same glass style
- **The style didn't change**: dark "liquid glass", colors, fonts, and element shapes are as in 5.9. Changes only where text was clipped or something was inconvenient
- **Blur under sheets and dialogs** on Android 12+: download details, menus, and dialogs sit on a blurred background, like real glass
- **Pinned "Download"**: in a long playlist or with large font, when the button goes off-screen, a glass panel "Selected 9 of 12 · 1080p · 4 h 30 min" with a "Download (9)" button appears above the menu. The button in the card is visible again — the panel goes away
- **Date groups in downloads**: "Now", "Today", "Yesterday", "November 3" — when sorted by date
- **Large font without clipping**: "Cover / Fragment / Browser" and "Best / Data saver / Audio" no longer turn into "Cov", "Fra", "Data…" — labels shrink proportionally and evenly across the whole row. The pinned panel wraps into two rows with large font
- **Download details**: big percentages only while downloading or done; an error has no empty progress bar; long tile values ("75.0 MB of 180.0 MB") fit in full
- **Storage warning**: only the warning line is red, not the whole hint under the qualities
- Bottom menu: long-press hints, TalkBack announces the tab and the number of active downloads
- Shorter playlist title: "Episodes · 9 of 12"
- The "in …" duration of finished downloads is never negative after a clock change

## 5.9 — Clear errors, honest progress, links from the browser
- **Buttons on the error card** depending on its type: "Update engine", "Sign in to YouTube", "Download in another quality", "Without subtitles", "Standard downloader", "Enable IPv4", "Clear cache", "Send report"
- **"Canceled · Undo"**: canceling and "Remove" in download details can be undone, like after a swipe
- **Honest progress**: video and audio shares are weighted by real format sizes, percentages no longer jump when switching to audio, and the remaining time is for the whole task. The "Saving to Downloads" stage shows copy percentages
- **Notification**: with a single download, "Pause" and "Cancel" apply to it, not the whole queue; waiting for Wi-Fi is visible in the notification — with a "Use mobile data" button
- **Links from the built-in browser** download with the page's cookies and User-Agent, and signed links go first in the queue; on 403 the download retries via the page URL. `intent://` links open the app or a fallback page URL, and `grabbit://` is accepted only from the start screen
- **YouTube login** no longer expires from browsing YouTube in the built-in browser: after cookies.txt is saved, the WebView session is forgotten. Settings show when you're signed in
- **MP3 and M4A keep the cover art** if it's present in the source file
- **Cache cleaning** no longer deletes history previews and the yt-dlp cache (faster YouTube analysis with it), but does delete old downloaded updates
- **Files**: the card shows the real file name if the system renamed it to "(1)"; no double extensions in the chosen folder, and folder lookup no longer enumerates every file
- **Video card**: "≈ size · N GB free", low-storage and 4K codec warnings before the download starts
- **Tasks from "Share" and the link list** immediately get the YouTube title and cover, not a raw URL
- 2 downloads in parallel by default; for YouTube the total connection count is capped to avoid 429s. The default file name is just the title, without the ID
- Download details update only when their own task changes, tiles aren't recreated; list rows don't flicker on progress
- Accessibility: download stages are read by TalkBack ("Stage 2 of 5: Video · 45%"), quality chips have the standard 48 dp touch target, search chips scroll with large font
- "Background work" in settings: shows whether Android is limiting downloads via battery saver, and where to tap
- The yt-dlp update doesn't block previews and new downloads between retries

## 5.8 — YouTube, network, and tidy permissions
- **More reliable YouTube**: YouTube's JS challenges are solved by the built-in QuickJS — when present, videos download with the native downloader without extra retries. YouTube clients are tried in sets of 2–3 per attempt: an error shows in seconds, not 1–2 minutes
- **"Format unavailable" is no longer an error**: if the chosen quality isn't there, the nearest available one downloads, and the card honestly says "Done · 720p — the chosen quality wasn't available"
- **"Check YouTube"** in engine settings: yt-dlp version, JS runtime, cookies state, client, and test video availability — in one tap
- **VPN and Wi-Fi**: VPN over unmetered Wi-Fi counts as Wi-Fi, not mobile data. Precise wait reasons: "mobile data over VPN", "Wi-Fi is metered". The waiting download's details have a "Download now over mobile data" button
- **Waiting for the network doesn't drain the battery**: the wake lock is held only during the download. On Android 11 and below, waiting for the network is handed to the system — no background service with a notification hanging for hours
- **Storage check before downloading**: if the file won't fit, you immediately see how much is needed and how much is free
- **Compatible files**: audio is AAC in MP4 (some players and TVs can't play Opus in MP4), AV1 only if the phone decodes it in hardware. The codec is visible right in the quality chip, and after the download — what was actually downloaded
- **Fragment trimming** is fast, keyframe-based by default; precise (re-encoding) via a checkbox
- After repeated timeouts the download switches to IPv4 by itself
- **Clipboard**: no constant system "pasted from clipboard" notifications — the content is read only when it changed and looks like a link. Copied links are no longer sent to the network in advance
- **Fewer dialogs at launch**: at most one dialog at a time (crash report → intro → new version). The notification permission is requested at the first download, with an explanation why
- **App updates**: when ready, an "Install" notification arrives (Android won't open the installer from the background by itself), the "Install unknown apps" permission and the file's signature are checked in advance. The GitHub token is stored encrypted with the Android Keystore
- **Deleting files after reinstall**: Android 11+ shows the system confirmation instead of "file not found", and on Android 9 and below deleted videos no longer remain as "ghosts" in the gallery
- Scheduled downloads: the "Alarms & reminders" permission is explained right when you pick a time

## 5.7.1 — Reliable downloads and safe signing
- **Pause and cancel stop the whole download**: aria2c and ffmpeg terminate together with yt-dlp. Previously they kept downloading in the background, and after "Resume" two downloaders wrote to the same files. The temp folder of a canceled download is removed only after all processes stop
- **A short network drop no longer restarts downloads**: an elevator, the metro, switching between Wi-Fi and mobile data — downloads wait 8 seconds and continue on their own (4 seconds for "Wi-Fi only"). Wi-Fi with a captive portal (cafés, metro) is a separate wait reason, not an error
- **Added tasks no longer hang "In queue"**: fixed a race when stopping the background service (especially when adding a playlist or several links)
- **A subtitle error doesn't kill the download**: if subtitles fail (often "too many requests"), the video downloads without them, marked "Done · no subtitles". For YouTube, subtitle requests are throttled
- **Accurate error texts**: geo-blocks, YouTube's temporary limits, a stream that hasn't started yet, age restriction, YouTube's JS challenge, outdated yt-dlp. No more "Video not found (404)" when ffmpeg is missing and similar false alarms
- yt-dlp warnings now go to the log and reports — the real cause of a failure is visible
- Pause or cancel during download start is no longer lost; history is saved on every status change, and queued tasks no longer disappear with large playlists
- Retry after a network error doesn't block the downloader: pause and cancel during the wait work immediately
- The widget updates during the download (its progress used to "freeze")
- Sites like netflix.com and dropbox.com are no longer detected as "X", and vkusvill.ru as "VK"
- The log is capped by real file size (Cyrillic used to double it past the limit)
- **Security**: the signing key was removed from the repository; releases are built only with the key from GitHub secrets

## 5.7 — Widget, browser, clear deletion
- **Deletion with a confirmation sheet**: preview, title, and video size, a red "Delete from phone · 1.2 GB" button, plus "Remove from list only" (the file stays in the gallery) and "Cancel". Same for swipe, the menu, and details
- **New widget**: what's downloading right now — cover, title, speed, time left, and a progress bar, with a round ⏸/▶ button. When nothing is downloading — the last downloaded video; ▶ opens it. At the bottom — an accent "Paste link" button plus browser and downloads icons
- **Browser: fullscreen video** — the "fullscreen" button in site players now works, rotating to landscape
- **Browser: long-press a link or video** — "Download (choose quality)", "Open", "Copy link": grab a video from your feed without opening it
- **Browser: clear error page** — "No internet connection" or "Page didn't load" with a hint and a "Retry" button instead of system text
- A one-time hint that a finished video can be swiped left to delete

## 5.6 — Deleting downloads
- **"Delete video" button** 🗑 on every finished download — next to ▶. Asks before deleting, shows the title and size
- **Swipe left**: a finished video — delete from the phone (red backdrop, with confirmation); an error or cancellation — remove from the list (with "Undo")
- **"Delete all downloaded files"** in the ⋮ menu above the list — shows upfront how much space will be freed
- "Delete video" in download details too
- Finished downloads are more compact: no stage bar — more fits on screen

## 5.5.4 — Easier home screen
- **No scrolling down to "Download"**: as soon as a video opens, the screen adjusts itself — preview, quality, and the "Download" button fit fully above the bottom menu. The preview is slightly shorter
- **Bottom menu without a black bar**: the download list is no longer clipped above the menu — it goes under it all the way to the bottom of the screen

## 5.5.3 — Crash protection and reports
- **One component failing no longer closes the app**: network, notifications, updates, widget, and scheduler start separately — if any of them breaks, Grabbit still opens, and the error goes into a report
- **A report can always be sent**: Settings → "Send report to the developer" or Logs → ⋮ → the same — even if the app never crashed
- The report is sent as a **.txt file** (messengers don't truncate long text) with the last 5 crashes and 5 failures, versions, and the log tail — no personal data or cookies
- If Grabbit crashed in the background (during a download), a notification arrives — tapping it opens the report
- For development: every build checks APK permissions against the baseline and critical Android Lint issues (call without a permission, API newer than the phone's Android, etc.) — releases with such errors are not published

## 5.5.2 — Launch fixed
- 🐞 Since 5.1 the app closed immediately on open: after removing the built-in player, the permission to check network state was lost. The permission is back, and the check itself can no longer crash the app

## 5.5.1 — Crash report
- If Grabbit closes with an error (including right at launch), a screen opens with the error text and "Send report" / "Copy text" buttons — enough to quickly find and fix the cause

## 5.5 — Easier and prettier
- **A new browser in the app's style**: a "pill" address bar with a lock, "Back" and "Forward" buttons, a floating bar that hides on scroll and never covers the page
- The **"N videos"** button appears with a buzz as soon as videos are found on the page — no more guessing whether there's anything there
- What's found opens **in a sheet**: clear types (video stream, audio, embedded player), and for a player — quality selection right away
- Site-apps (YouTube, VK) in the browser: the address and video search update as you navigate within the site
- Browser messages — at the bottom of the screen with a "Watch" button; the menu has "Copy link"
- **Scheduled downloads are visible at a glance**: "🕑 Starts at 02:00" and a "Later" badge instead of "Waiting in queue", ▶ becomes "Start now", details show the time left
- The queue shows the wait reason: "Waiting for Wi-Fi", "No network"
- The intro now hints at new features and has an "Open browser" button

## 5.4 — More sites in the browser, "Download now"
- **The browser finds more video**: besides page streams — videos in players (`<video>`, `<audio>`), og:video links, and embedded players of YouTube, VK, Rutube, Dzen, OK, Vimeo, Twitch, Dailymotion, and others. An embedded video opens with quality selection
- **Browser start page**: popular video sites in one tap, your bookmarks, and recent pages
- **Bookmarks** (menu → "Bookmark") and **"Desktop version"** — some sites only show video on the full version
- **"Share → Download now"**: the link joins the queue at the default quality; the app doesn't even open
- **"Downloaded" notification with a "Share" button**, and "Retry" on error

## 5.3 — Built-in browser, schedule, widget, TV series
- **Built-in browser** (🌐 icon at the top): open any site and tap "Download page" — or "Videos on page": Grabbit sees the streams the page loads (HLS, DASH, MP4, audio) and downloads them with the right headers
- **Sign in to any site**: in the browser — menu → "Save login for this site"; private and 18+ videos on VK, Instagram, TikTok, and others download while signed in
- If a site isn't supported, the error gets an "Open in Grabbit browser" button
- **Download later**: a clock button next to "Download" (or long-press) — in 30 minutes, in an hour, tonight at 02:00, or at a chosen time. The alarm starts the queue by itself, downloads survive a phone reboot
- **Home-screen widget**: what's downloading now, plus "Paste link", "Browser", "Downloads" buttons
- **Quick Settings tile** "Download a link": opens Grabbit and immediately picks up the clipboard link
- **Convert and trim** finished files (⋮ download menu): to MP3, to M4A, "Trim fragment" without re-encoding — the result appears as a separate download
- **Series search**: a "Videos / Series & playlists" toggle in search results — finds playlists and seasons on YouTube, with episode counts
- **Series with seasons download whole**: a series page (seasons on VK and Rutube, a YouTube channel's playlists) expands into a list of all episodes numbered "S1 · 5". Before, each season queued as a single video and only one episode was saved
- **A dedicated folder per series**: episodes go into a folder named after the series, files named "S01E05 - Title" (disable in settings: "Series — separate folder")
- Private and deleted episodes no longer enter the list or cause queue errors

## 5.1 — Simpler settings, faster quality list
- **YouTube qualities appear almost instantly**: the list comes from one direct request to YouTube (about half a second), while yt-dlp fills in the rest in the background — your selected quality isn't reset
- **Settings: 3 tabs instead of 7** — "Download", "App", "Advanced", with titled sections inside
- Settings tabs: the highlight slides smoothly under the selected tab, content slides in from the right side, items appear one after another; tabs are swipeable
- The built-in player was removed — files open in your usual app

## 5.0 — YouTube login, player, custom folder
- **Sign in to YouTube right in the app** (Settings → Account): 18+ videos, "members only", and the "Sign in to confirm" error — no manual cookies.txt
- **Built-in player**: fullscreen video, music plays in the background and is controlled from the shade and headphones. "Open in another app" — in the download menu
- **Downloads don't die from network loss**: connection dropped — the download waits and resumes from where it stopped
- **"Wi-Fi only"**: over mobile data, downloads wait for Wi-Fi
- **"Resume interrupted"**: if the app closed during a download, it continues on the next launch
- **Where to save**: "Downloads" or any folder, including on an SD card
- **File name**: "Title", "Author — Title", "Date — Title", and more
- **Search and sorting** in "Downloads": by title, site, quality; newest, oldest, by name, by size
- **Several links at once**: paste a list — all of them join the queue (video or audio only)
- **App updates** work for both public and private repositories (GitHub token in "About"), with checksum verification
- **Crash report**: if the app closed with an error, you can send a report on the next launch
- The open video or search is restored if the system evicted the app from memory
- Under the hood: the home screen is split into parts, UI strings moved to resources, and the signing key can be stored in GitHub secrets

## 4.10 — Smoothness and stability
- **Playlists without lag**: the long episode list now lives in its own scrollable window — rows are recycled instead of creating hundreds at once
- **Smooth progress**: the stage bar in downloads no longer jumps — it glides to the new percentage; its rendering no longer stresses memory every frame, and hidden rows aren't redrawn
- **Softer animations**: one curve for screen switches and card appearances; cards are drawn once into a texture during animation — no twitching
- 🐞 Quickly double-switching "Home ↔ Downloads" could leave a blank screen
- 🐞 Deleting files and unfinished parts no longer freezes the UI — it runs in the background
- An error in a background task no longer closes the app: it's written to the logs
- Starting downloads when the system disallows background work no longer crashes
- Clipboard reading no longer crashes on firmware with quirks

## 4.9 — Optimization
- **Faster launch**: download history and old-file cleanup are read in the background; baseline profiles added — screens open and scroll more smoothly from the first run
- **Less load during downloads**:
  - yt-dlp reports progress at most twice a second — less CPU work and output parsing
  - history is written to disk only on important changes (status, 5% steps), not every 2 seconds
  - the notification updates only when something in it changed
  - the screen doesn't recompute the download list while the "Downloads" tab is hidden
  - no-op changes no longer wake the UI
- Less battery drain during long downloads

## 4.8 — Fast search without freezes, offline previews
- 🐞 YouTube search froze the app: the request ran on the main thread, the system killed it, and a slow fallback search kicked in right in the UI. Now search runs in the background and answers in 1–2 seconds
- 🐞 In the "Video / Audio only" toggle, icons sat at the edge — now the icon and label are centered together
- **Download previews are saved to the phone**: the "Downloads" list shows covers without internet, and they don't vanish when the image URL expires
- Images are cached on disk up to 150 MB and aren't re-downloaded on every open
- **Settings → Engine → "Clear cache"**: shows how much space is used and deletes previews, images, video data, and unfinished parts of failed downloads. Paused and active downloads are untouched

## 4.7 — Home screen
- **Centered home screen**: "What are we downloading?", a field, a "Video / Audio only" toggle, and a "Find" button
- **Recents**: recent queries and opened videos right under the button — tap, and it opens again; an × removes a row, "Clear" empties the list
- **"Audio only"** on the home screen pre-selects audio on the video card
- When searching or opening a link, the home elements smoothly collapse, the field glides up, and the video card or results appear next. Clear the field — everything smoothly returns to center
- The block stays centered while the keyboard opens, the screen rotates, and "Link found" appears — no jerks
- **"Pill" buttons** in the glass style: "Open", "Refresh", "Pause", "Cancel all", "Select all", "Retry", "Logs", "Copy error"

## 4.6 — Toast "pills" and app icon
- Toasts ("Download started", "Downloaded", and others) are now a gray translucent capsule with a thin light outline, centered above the bottom menu. They appear smoothly
- The app icon is adaptive: it fills the whole launcher shape instead of a small square on a white plate; there's a monochrome variant for Android 13+ themed icons

## 4.5 — Faster and more reliable
- **YouTube search is several times faster**: one direct request to YouTube instead of launching yt-dlp (yt-dlp remains the fallback). A repeated search is instant from cache
- **The video card opens faster**:
  - yt-dlp caches the YouTube player decryption between requests
  - a clipboard or pasted link starts loading before you even tap the button
  - the yt-dlp update check no longer delays startup
- Large channels and playlists open immediately (first 500 entries)
- The standard downloader bypasses throttled speed on its own
- A new "IPv4 only" setting — for carriers and VPNs with slow IPv6
- Screen rotation no longer interrupts video info loading
- 🐞 After a failed mux, a file without audio could end up in "Downloads" — now the exact path of the finished file is taken from yt-dlp
- 🐞 Pausing at save time could lose the finished file
- 🐞 Unfinished parts no longer pile up in phone storage: old ones are cleaned automatically
- Extra yt-dlp arguments are parsed like on the command line (quotes, values with "-")
- The app update verifies the checksum of the downloaded APK
- Cookies and logs are excluded from Android backups
- Logs are written in the background and don't slow the UI
- Android 15 support: when the system caps background work, downloads pause instead of breaking off
- Build: Android SDK 35, Kotlin 2.0, R8 (smaller APK), tests in CI; a release is published only for a new version

## 4.4 — Settings tabs fixed
- 🐞 Tab colors were swapped: the selected tab was dark with dark text, the rest lilac. Now the selected one is lilac with dark text, the rest are glass with light text
- 🐞 Tab labels were clipped and shifted — now properly centered and full
- The selected tab scrolls itself to the center

## 4.3 — Swipes, settings tabs, animations
- **Swipe left and right** switches the "Download" and "Downloads" screens (on the filter strip, swiping switches filters)
- Swipe-to-delete downloads was removed so it doesn't interfere with screen switching — deletion remains in the long-press menu
- **Bottom menu — icons only**, exactly centered; the circle with the number of active downloads remains
- **Settings are split into tabs**: "Download", "Speed", "File", "Look", "Account", "Engine", "About". Tabs are scrollable "pills", content sits in a glass card
- Smooth settings tab switching
- Quality buttons and "Download" gently "spring" when tapped
- Downloads appear in the list one after another

## 4.2 — Compact header
- The header is shorter: smaller icon, title, and the "Logs" and "Settings" buttons, tighter spacing — more room for content

## 4.1 — App-style dialogs and menus
- All pickers and confirmations (default quality, format, theme, deletion, etc.) — dark glass with a thin outline and large radii, lilac toggles and buttons
- Buttons in settings dialogs are in the app's language: "Cancel" and "Done" instead of "Cancel"
- Pop-up menus (⋮ and long-press on a download) — in the same style
- 🐞 "Best / Data saver / Audio": the selected option's text disappeared — now dark text on lilac for the selected, light for the rest

## 4.0 — Capsule menu and clean home screen
- **The bottom menu is a floating capsule in the center**: icon above the label, the selected item highlighted with a light "pill" and lilac color
- The number of active downloads — a circle right on the "Downloads" icon
- The "What are we downloading?" banner is gone — a cleaner home screen
- The caption under the input field is gone
- "Logs" and "Settings" buttons in the header: icons exactly centered in their squares
- Download cards: more inner padding — text no longer sticks to the corners and edges

## 3.9 — UI audit
- Download cards — dark glass, no white (like the rest of the app)
- A finished download has a clear row: "Done · 9.9 MB" with "in 27 s" on the right; the redundant folder name is gone
- A finished download's preview shows the file format (MP4, M4A…), not the size again
- Old entries with the scissors symbol display as "· fragment"
- The "Open" button on the "Link found" card — clearly visible lilac

## 3.8 — New video card and bottom menu
- **The video card is redesigned**: dark glass instead of white, full-width preview, title and author large over the dimmed preview, platform badge and duration on top
- "Cover", "Fragment", "Browser" — compact glass buttons
- "Best / Data saver / Audio" — a capsule toggle, the selected option lilac, no square corners
- Quality — glass "pills", the selected one lilac; the "Download" button is lilac
- **The bottom menu is rebuilt**: a compact dark panel, the icon strictly centered above the label, the active item lilac, inactive ones a visible gray plate with light text
- The download list and search results use the same dark glass, no white cards
- Site buttons on the "What are we downloading?" banner are light with dark text, easy to read

## 3.7 — New bottom menu and animations
- **The bottom menu** is redesigned: a dark glass panel with two large rounded buttons "Download" and "Downloads" (icon above the label). The active one is filled lilac
- The number of active downloads is right on the button: "Downloads · 2"
- **Smooth tab switching**: the screen slides aside and dissolves, the new one slides in to meet it
- Menu and header buttons gently "spring" when tapped
- The video card, search results, errors, and the clipboard hint appear smoothly from below
- Search results slide in one after another
- Downloads in the list are animatedly added, removed, and reordered (no flicker when percentages update)
- The mini download panel slides up from the bottom
- "Settings" and "Logs" open with a slide from the right and close the same way

## 3.6 — Glass + light cards
- New background: a lilac glow on top smoothly fading into near-black — no colored blobs
- Main content sits on white cards with dark text: the video card, download list, search results
- In white cards, the selected "pill" and picker buttons are black; the "Download" button is black, as in the reference
- Glass (translucent gray) is only for secondary elements: header buttons, the input field, the bottom menu, number tiles
- "What are we downloading?" — a lilac gradient banner
- On the "Downloads" tab, the overall percentage is a large number right on the background, without an extra frame

## 3.5 — "Liquid glass"
- New background: soft colored blobs (lilac, blue, pink), color shows through the UI
- Cards, the bottom menu, the mini download panel, the input field, buttons, and "pills" — translucent "glass" with a thin light outline
- The "What are we downloading?" and download-status cards are glass with a color tint and a glare on top
- Tiles in download details and the details sheet are in the same glass style
- Transparent status and navigation bars — the background goes edge to edge
- The light theme got its own glass: white translucent cards on a pastel background

## 3.4 — Unified buttons on the video card
- "Cover", "Fragment", and "Browser" — three identical tiles with an icon and label, one color and size, fitting in a single row without scrolling
- "Fragment" lights up lilac when enabled
- 🐞 The "Best", "Data saver", and "Audio" buttons didn't show their selection — now the selected one is filled lilac

## 3.3 — Header fix
- 🐞 The header with the title and "Logs"/"Settings" buttons slid under the status bar (clock, icons) — fixed. The bottom menu still hides while the keyboard is open

## 3.2 — UI polish
- **Splash screen at launch**: the rabbit on a dark background instead of a white flash
- **Cleaner download list**: finished and failed downloads have one action button; "Open", "Share", "Delete" — via long-press and in details
- **Settings**: lilac section headers
- **Logs**: "pill" filters, text in a rounded card
- The download details sheet with large rounded corners
- Smooth tab switching and a light vibration response

## 3.1 — Mini download panel and "pills"
- **Mini download panel** above the bottom menu: preview, title, percentage, speed, and a thin progress bar. Tapping it opens "Downloads"
- The **status card** moved to the "Downloads" tab: a big percentage, gradient, "Pause" and "Cancel all" buttons
- **Quality picker and filters as "pills"**: the selected one is filled lilac
- **Empty download list**: an icon, a hint, and a "Find a video" button
- Site buttons on the home screen — in one soft style
- While the keyboard is open, the mini panel hides too

## 3.0 — New design refinements
- 🐞 The "Grabbit" title is no longer clipped: a new header — icon, title, version, and square "Logs" and "Settings" buttons on the right
- 🐞 The "how to download" hint is split into steps again instead of being glued into one line
- 🐞 In the bottom menu, the highlight no longer overlaps the section label
- The app icon in the signature lilac color
- Site buttons on the home screen in a soft style without black fill
- A "Find" button with a search icon, a shorter hint under the input field
- Headers in "Settings" and "Logs" are no longer clipped

## 2.9 — New design
- 🐞 **Fixed**: tapping the input field stretched the bottom menu over the whole screen, covering the content. Now, while the keyboard is open, the menu hides
- 🎨 **New design**: dark background, lilac accent, large bold headers, soft 24–28 dp radii, frameless cards
- The bottom menu — a floating "pill" with the selected section highlighted
- Home screen: a "What are we downloading?" card with a gradient
- Download details: numbers as tiles (downloaded, speed, remaining, elapsed, etc.)
- Rounded video previews, input field, and buttons in the new style; the light theme is updated too
- Emojis removed from the UI

## 2.8 — Tabs and step-by-step progress
- 🧭 **Bottom tabs "Download" and "Downloads"**: search and video picking separate from the download list, nothing to scroll through. The "Downloads" tab has an active counter
- 📶 **Step-by-step progress** for every download: segments "Start → Video → Audio → Processing → Done". Finished stages are highlighted, the current one fills by percentage, red on error, gray when paused
- The same step-by-step progress in the download details sheet
- 🔕 **The "Downloaded" notification doesn't arrive while you're in the app** — an in-app hint instead. Notifications already received are dismissed when you open the app
- Tapping a download notification opens the "Downloads" tab
- "Download started — Watch" leads to the download list; "Back" from the "Downloads" tab returns home
- Toasts no longer cover the bottom menu

## 2.7 — Friendly UI
- 👋 **First-launch intro**: short how-to
- 🏠 **A clear home screen**: "What are we downloading?", three steps, quick buttons for YouTube, Twitch, VK Video, Rutube, TikTok, Dailymotion
- 📋 **A "Link found" card**: if there's a link in the clipboard — one "Open" button
- 🏆 **Simple quality choice**: "Best", "Data saver" (up to 480p), and "Audio only" in one tap; precise choice below
- ❗ **Errors with hints**: a clear title and "Retry", "Update engine", "Logs" buttons
- ✅ A "Downloaded — Open" notification right in the app when a download finishes
- ✖ In the link field: a "Paste" button, and once there's text — "Clear"
- Smooth block appearance animations

## 2.6 — New name: Grabbit
- The app is now called **Grabbit** — a universal video and audio downloader for YouTube, Twitch, VK, Rutube, and 1000+ other sites
- A new icon: a rabbit with a download arrow
- APK files: `Grabbit-2.6-arm64-v8a.apk`
- The default download folder is "Downloads/Grabbit" (unless you changed the folder manually). Already downloaded files stay in "Downloads/YTLoader"
- The update installs over YT Loader: download history and settings are preserved

## 2.5 — YouTube block bypass and fast download start
- 🐞 **HTTP 403 on YouTube with a fresh yt-dlp**: YouTube blocks some clients (SABR). Now on refusal the app itself tries other YouTube clients (TV, Android VR, Safari, mobile web, etc.) and remembers the one that worked — subsequent downloads go through it immediately
- ⚡ **Fast download start**: data collected while opening the video is passed to the download — yt-dlp doesn't parse the page a second time (saves a few seconds per video)
- ⚡ YouTube downloads via aria2c again (up to 8 connections); on refusal — automatically the standard downloader
- 🐞 The "yt-dlp is outdated" banner no longer sticks around after a successful update and doesn't appear if you already have the latest version (threshold — 90 days, like yt-dlp itself)
- 🐞 **"Fragment only" downloaded the whole video** — fixed: the fragment is now cut with ffmpeg exactly at the specified time, with "Fragment: 0:45 of 1:30" progress
- 📦 The app version is in the APK name: `YTLoader-2.5-arm64-v8a.apk`
- A new logs icon on the home screen (a sheet with lines and an exclamation mark)
- The logs show which downloader and YouTube client were used

## 2.4 — Search, instant preview, fragments, and updates
- 🔎 **YouTube search right in the app**: type words instead of a link — a list of videos with previews, durations, and view counts appears
- ⚡ **Instant preview**: a YouTube video's cover and title appear right after pasting the link, while formats are still loading
- ⚡ Opening the same link again is instant (a 15-minute cache), fewer redundant requests to YouTube
- ✂ **Download only a fragment** of a video: specify "from" and "to" times
- 🖼 **Save the cover** in maximum quality to "Pictures/YTLoader"
- 🆕 **In-app app updates**: when a new version is out, a dialog with the changelog appears, the APK downloads, and installation opens
- 🐞 Fixed the **HTTP 403 on YouTube** error: the bundled yt-dlp was outdated. Now an outdated engine updates itself at startup, and on a 403 the app updates yt-dlp and retries the download
- The yt-dlp update makes up to 3 attempts (helps with connection drops and VPNs)
- A home-screen warning when yt-dlp is outdated, with an "Update" button
- The app version is shown next to the yt-dlp version in the header
- Swiping a finished download removes it from the list (with "Undo")
- Quick download from "Share" without choosing a quality (enable in settings)
- An "Open in browser" button, protection against adding the same video twice, vibration feedback

## 2.3 — Download and update fixes
- 🐞 Fixed the "aria2c exited with code 22" error on YouTube: YouTube rejects multi-connection requests, so it now uses the standard downloader with 10 MB chunks
- A new "Auto" downloader mode (default): YouTube — standard, other sites — aria2c
- If aria2c fails, the download automatically retries with the standard downloader
- 🔑 Permanent signing key: from this version on, updates install over the old version without uninstalling. Version 2.3 must be installed once after uninstalling the old one
- A clear message for the multi-connection download error

## 2.2 — Faster downloads
- ⚡ **Multi-connection downloads via aria2c**: up to 16 connections per file. Videos from YouTube and other sites download several times faster
- ⚡ Twitch VODs and other stream videos (HLS/DASH) — 8 segments in parallel instead of 4 (raisable to 32)
- ⚡ Bypassing YouTube's single-connection speed limit (10 MB chunk downloads in standard mode)
- ⚡ Fast saving of the finished file to "Downloads" (FileChannel copy)
- A larger network buffer, retries on connection drops
- Download details show the number of connections
- New settings: "Downloader" (fast / standard) and "Connections per file"

## 2.1 — Detailed download status
- 📊 **Status panel** at the top of the screen: overall progress, speed, time remaining, "Pause" and "Cancel all" buttons
- 📊 **Details screen** (tap a download): stages with checkmarks (connecting → video → audio → muxing → saving), downloaded out of total, speed, remaining and elapsed time, fragments, queue position, error text with copy
- On the download card: a stage badge on the preview ("Video 1/2", "Audio 2/2", "Muxing"), "downloaded / total" size, speed, and time
- ⏸ **Pause and resume** — continue from where it stopped
- Several downloads at once (1–3, in settings)
- 💾 **Download history** survives restarts; interrupted downloads can be resumed
- List filters: All / Active / Done / Errors
- List menu: pause all, resume all, retry failed, clear finished
- Download menu: open, share, download again, delete the file from the phone
- A notification with a summary of all downloads and "Pause" / "Cancel all" buttons
- An offer to download the clipboard link when opening the app
- Free-space check before downloading, clear texts for new errors (429, stream offline)

## 2.0 — New UI, Twitch, settings, and logs
- 🎨 New Material 3 UI: light and dark themes, wallpaper colors on Android 12+
- 🖼 **Video previews**: cover, duration, author, views, date, platform badge
- 🟣 **Twitch**: VODs, clips, a channel's VOD list
- 📺 **Playlists and series**: an episode list with previews, checkbox selection
- Quality picker with buttons showing frame rate and approximate file size
- A background download queue with progress and completion notifications
- ⚙️ **Settings**: default quality, H.264, MP4/MKV, audio format (M4A/MP3/OPUS), folder, speed limit, subtitles, cover and metadata in the file, SponsorBlock, cookies, auto-update of yt-dlp, extra arguments
- 📝 **Logs**: file logging, error filter, copy and share, app crash recording
- Clear messages for common errors

## 1.0 — First version
- Downloading YouTube videos by link
- Quality selection from available formats (144p–4K) and "audio only" (M4A/MP3)
- Muxing video and audio into MP4
- A "Share" button from YouTube
- Download progress and cancel
- Saving to "Downloads/YTLoader"
- Updating the yt-dlp engine

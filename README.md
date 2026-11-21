# Grabbit

**A free video and audio downloader for Android.** Paste a link, choose a quality, tap Download. Grabbit works with YouTube, Twitch, VK, Rutube and 1000+ other sites, keeps a background queue, and saves files straight to your phone.

No ads. No tracking. No Grabbit account. Everything runs on the device.

[![Build](https://github.com/adxptived/grabbit/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/adxptived/grabbit/actions/workflows/build.yml)
[![Latest release](https://img.shields.io/github/v/release/adxptived/grabbit)](https://github.com/adxptived/grabbit/releases/latest)
[![License: GPL-3.0](https://img.shields.io/github/license/adxptived/grabbit)](LICENSE)
[![Android 7.0+](https://img.shields.io/badge/Android-7.0%2B-3DDC84)](https://developer.android.com/about/versions/nougat)

<p align="center">
  <img src="docs/screenshots/home.png" width="220" alt="Home screen">
  <img src="docs/screenshots/video-card.png" width="220" alt="Video card with quality selection">
  <img src="docs/screenshots/downloads.png" width="220" alt="Download queue">
</p>

## Install

1. Open the [latest release](https://github.com/adxptived/grabbit/releases/latest).
2. Download **`Grabbit-<version>-arm64-v8a.apk`** — it fits almost every phone made in the last few years.
3. Open the file and allow installing apps from this source when Android asks.
4. Launch Grabbit. That's it — no Play Store, no root, no account.

| Your phone | File |
| --- | --- |
| Most modern phones | `Grabbit-<version>-arm64-v8a.apk` |
| Older 32-bit phones | `Grabbit-<version>-armeabi-v7a.apk` |
| Not sure | `Grabbit-<version>-universal.apk` (larger, works everywhere) |

Requires Android 7.0 (API 24) or newer. Updates install over the previous version and keep your downloads, queue and settings.

> The app interface is currently in Russian; English localization is planned. The screenshots show the Russian UI.

## Quick start

1. Copy a video link (from YouTube, Twitch, VK, Rutube, a browser — any supported site).
2. Open Grabbit and paste it. The card appears immediately, with the title, cover and qualities.
3. Pick **Best**, **Data saver**, **Audio**, or an exact resolution.
4. Tap **Download**. The file is saved to `Downloads/Grabbit`.

You can close the app: the queue keeps working in the background. Finished files are in your Downloads folder, and the in-app **Downloads** tab shows progress, speed and history.

There are several shortcuts:

- **Share → Grabbit** from any app to open the link in Grabbit.
- **Share → Download now** to queue a link without opening the app.
- Copy a link and open Grabbit: it offers the link on the home screen.
- Use the **built-in browser** for sites that block external players; downloads start from the page.
- **Search YouTube** right inside the app if you don't have a link.

## Features

**Video and audio**
- Qualities that really exist on the site: 144p to 4K, 60 fps, with estimated size
- Audio only: M4A, MP3 or OPUS
- Trim a fragment, save the cover, convert finished files to MP3/M4A
- Twitch VODs and clips, full VOD lists
- Series and anime: all seasons and episodes, `S01E05` names, a separate folder

**Not just video**
- Direct files (archives, documents, APKs, books) with pause and resume after a disconnect
- Images from pages without video (articles, Pinterest, X)
- Subtitles as an `.srt` for a player or as plain text for reading
- Files from your phone: turn audio into MP3/M4A, compress video to 720p/480p

**Downloads**
- Background queue: pause, resume, cancel, several downloads at once
- Scheduled downloads for a quiet time
- Progress in the notification, home-screen widget and Quick Settings tile
- History, in-app logs, in-app updates for Grabbit and yt-dlp

## Screenshots

| Playlist and episodes | Active download | Settings |
| --- | --- | --- |
| ![Playlist](docs/screenshots/playlist.png) | ![Home with active download](docs/screenshots/home-active.png) | ![Settings](docs/screenshots/settings.png) |

| Files by link | Images from pages | Light theme |
| --- | --- | --- |
| ![File download](docs/screenshots/files.png) | ![Image download](docs/screenshots/images.png) | ![Light theme](docs/screenshots/light.png) |

## FAQ

**Is Grabbit free?**
Yes. It is open source under GPL-3.0. There are no ads, paid tiers or accounts.

**Why is it not on Google Play?**
YouTube downloader apps generally violate Play Store policies. Releases are published here, on GitHub, as signed APKs.

**Where are my files saved?**
By default in `Downloads/Grabbit` on internal storage. You can choose another folder in Settings, including an SD card. The built-in player is not included — files open in whatever app you use for video.

**Does it work without Google services?**
Yes. Grabbit does not need Google Play services or a Google account. Signing in to a site is optional and only used to download content you already have access to.

**Which sites are supported?**
Anything yt-dlp supports: YouTube, Twitch, VK, Rutube, TikTok, Instagram, X, OK, Dzen, Vimeo, SoundCloud and many more. The list changes with yt-dlp updates, which Grabbit can install from inside the app.

**Can I download 4K or 60 fps?**
Only if the site provides such a format. The quality list shows exactly what is available, along with the codec and estimated file size.

**Can I download private or age-restricted videos?**
Sign in to the site through the built-in browser or the YouTube login screen. Cookies stay on your phone and are excluded from Android backups. Download only content you have the right to access.

**Why does it ask for notification permission?**
To show download progress and a "finished" notification while the app is in the background. You can deny it; downloads still work, but without progress in the notification shade.

**How do updates work?**
Grabbit checks GitHub Releases and can download and install a new APK itself. The yt-dlp engine updates separately, also from inside the app. Updates install over the existing app and keep your data.

**Is downloading legal?**
It depends on the content and where you live. Grabbit is a tool; downloading copyrighted material without permission may be illegal. DRM-protected content is not supported.

## Privacy

Grabbit has no analytics, advertising or tracking. Network requests go only to:

- the sites you open or paste a link from (through yt-dlp and the built-in browser);
- GitHub, for app updates and the yt-dlp release check;
- the source you use when updating yt-dlp.

Cookies and the optional GitHub token stay in the app's private storage and are excluded from Android backups; the token is additionally encrypted with the Android Keystore. Logs and crash reports are only sent when you choose to share them.

## For developers

Grabbit is a native Android app: Kotlin, Android Views with ViewBinding, no Compose. The download engine is [yt-dlp](https://github.com/yt-dlp/yt-dlp) through [youtubedl-android](https://github.com/yausername/youtubedl-android), with aria2c for multi-connection downloads and FFmpeg for conversion.

### Build

Requirements: JDK 17+, Android SDK 35. The Gradle wrapper is included.

```bash
# unit tests and a debug APK (installs next to the release build)
./gradlew :app:testDebugUnitTest :app:assembleDebug

# release build — requires a signing key, see below
./gradlew :app:assembleRelease
```

Unit tests run on the JVM with Robolectric. Screenshot tests are skipped by default; set `GRABBIT_SHOTS=<dir>` to render them:

```bash
GRABBIT_SHOTS=build/screenshots ./gradlew :app:testDebugUnitTest --tests '*ScreenshotsTest*'
```

Instrumented tests in `app/src/androidTest` need a device or emulator.

### Signing

The signing key is never stored in the repository. CI reads it from secrets:

- `KEYSTORE_BASE64` — the keystore, base64-encoded
- `KEYSTORE_PASSWORD` — the keystore password
- `KEY_ALIAS`, `KEY_PASSWORD` — optional; default to `ytloader` and the keystore password

Locally, set `KEYSTORE_FILE` and `KEYSTORE_PASSWORD` (plus optional `KEY_ALIAS` / `KEY_PASSWORD`). Without a key, a release build deliberately fails with `NO_RELEASE_KEY`; CI verifies that guard. Debug builds are signed with the standard Android debug key and install alongside the release build (`com.ytloader.app.debug`).

### Release process

Every push and pull request is built and tested in GitHub Actions. A release is published from `main` automatically when `versionName` is bumped in [`app/build.gradle.kts`](app/build.gradle.kts). Release notes come from [CHANGELOG.md](CHANGELOG.md); tags are created by CI. Do not publish releases by hand.

### Project structure

```
app/src/main/java/com/ytloader/app/    app logic, download service, extractors
app/src/main/java/com/ytloader/app/ui/ screens and views
app/src/main/res/                      layouts, strings, themes
app/src/test/                          JVM tests (Robolectric)
app/src/androidTest/                   instrumented tests
.github/workflows/                     build, test, release
.github/scripts/                       lint and APK permission checks
```

The download pipeline: the app starts yt-dlp (or its own HTTP downloader for direct files), tracks stages, writes to the app cache, then publishes the result to `Downloads/` through MediaStore or SAF. Queue state is restored after a restart.

## Contributing

Bug reports and pull requests are welcome. Read [CONTRIBUTING.md](CONTRIBUTING.md) first. For security issues, use [SECURITY.md](SECURITY.md) instead of a public issue.

## Credits

Grabbit stands on the work of others: [yt-dlp](https://github.com/yt-dlp/yt-dlp), [youtubedl-android](https://github.com/yausername/youtubedl-android), [FFmpeg](https://ffmpeg.org/), [aria2](https://aria2.github.io/), [QuickJS](https://bellard.org/quickjs/), [Coil](https://coil-kt.github.io/coil/), [Material Components for Android](https://github.com/material-components/material-components-android) and the AndroidX libraries.

## License and disclaimer

Grabbit is licensed under the [GNU General Public License v3.0](LICENSE). Bundled components keep their own licenses.

DRM-protected content is not supported. Download only what you have the right to download and respect the terms of the sites you use. The project is not affiliated with YouTube, Google, Twitch or any other platform.

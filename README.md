# Grabbit 🐰 — video downloader for Android

[![Build](https://github.com/adxptived/grabbit/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/adxptived/grabbit/actions/workflows/build.yml)
[![Latest release](https://img.shields.io/github/v/release/adxptived/grabbit)](https://github.com/adxptived/grabbit/releases/latest)
[![License: GPL-3.0](https://img.shields.io/github/license/adxptived/grabbit)](LICENSE)
[![Android 7.0+](https://img.shields.io/badge/Android-7.0%2B-3DDC84)](https://developer.android.com/about/versions/nougat)

Grabbit downloads video and audio from YouTube, Twitch, VK, Rutube and 1000+ other sites. It is a native Android app (Kotlin, no WebView wrappers) built on [yt-dlp](https://github.com/yt-dlp/yt-dlp), with aria2c for multi-connection downloads and FFmpeg for conversion. Everything runs on the phone: no server, no Grabbit account, no analytics.

> The app interface is currently in Russian. English localization is on the roadmap.

## Features

**Video and audio**
- Search YouTube inside the app; paste a link and get a preview instantly
- Qualities taken from the formats that actually exist: 144p–4K, 60 fps, with file size
- Audio only: M4A, MP3 or OPUS
- Trim a fragment, save the cover, convert and trim finished files
- Twitch VODs and clips, full VOD lists
- Series and anime: all seasons and episodes, `S01E05` names, a dedicated folder

**Not just video**
- Direct files (archives, documents, APKs, books) with pause and resume after a disconnect
- Images from pages without video (articles, Pinterest, X)
- Subtitles as an `.srt` for a player or as plain text for reading
- Files from the phone: "Share → Grabbit" to MP3/M4A, compress video to 720p/480p

**Convenience**
- "Share → Download now" queues a link without opening the app
- Built-in browser with sign-in, bookmarks and page downloads
- Background queue: pause, resume, several downloads at once, per-stage statuses
- Scheduled downloads, a home-screen widget, a Quick Settings tile
- History, in-app logs, in-app updates for Grabbit and yt-dlp

## Download

Ready-to-install APKs are on the [Releases](https://github.com/adxptived/grabbit/releases) page:

| File | For |
| --- | --- |
| `Grabbit-<version>-arm64-v8a.apk` | almost all modern phones |
| `Grabbit-<version>-armeabi-v7a.apk` | older 32-bit phones |
| `Grabbit-<version>-universal.apk` | works everywhere, but larger |

Updates install over the previous version and keep your data. Releases are signed with the project key; verify the SHA-256 shown on the release page if you want.

## Requirements

- Android 7.0 (API 24) or newer
- About 100 MB of free space for the app and the download engine
- No Google Play services required

## Building

Requirements: JDK 17+, Android SDK 35. The Gradle wrapper is included.

```bash
# unit tests and a debug APK (debug installs next to the release build)
./gradlew :app:testDebugUnitTest :app:assembleDebug

# release build — requires a signing key, see below
./gradlew :app:assembleRelease
```

Unit tests run on the JVM with Robolectric. Screenshot tests are skipped by default; set `GRABBIT_SHOTS=1` to render them. Instrumented tests in `app/src/androidTest` need a device or emulator.

Every push and pull request is built and tested in GitHub Actions. A release is published from `main` automatically when `versionName` is bumped in [`app/build.gradle.kts`](app/build.gradle.kts); the notes come from [CHANGELOG.md](CHANGELOG.md).

## Signing

The signing key is never stored in the repository. CI reads it from secrets:

- `KEYSTORE_BASE64` — the keystore, base64-encoded
- `KEYSTORE_PASSWORD` — the keystore password
- `KEY_ALIAS`, `KEY_PASSWORD` — optional; default to `ytloader` and the keystore password

Locally, set `KEYSTORE_FILE` and `KEYSTORE_PASSWORD` (plus optional `KEY_ALIAS` / `KEY_PASSWORD`). Without a key, a release build deliberately fails with `NO_RELEASE_KEY`; CI verifies that guard. Debug builds are signed with the standard Android debug key and install alongside the release build (`com.ytloader.app.debug`).

## Project structure

```
app/src/main/java/com/ytloader/app/   app logic, download service, extractors
app/src/main/java/com/ytloader/app/ui/ screens and views
app/src/main/res/                     layouts, strings, themes
app/src/test/                         JVM tests (Robolectric)
app/src/androidTest/                  instrumented tests
.github/workflows/                    build, test, release
.github/scripts/                      lint and APK permission checks
```

Download pipeline: the app starts yt-dlp (or its own HTTP downloader for direct files), tracks stages, writes to the app cache, then publishes the result to `Downloads/` through MediaStore or SAF. Queue state is restored after a restart.

## Contributing

Bug reports and pull requests are welcome. Read [CONTRIBUTING.md](CONTRIBUTING.md) first. For security issues, use [SECURITY.md](SECURITY.md) instead of a public issue.

## Privacy

Grabbit has no analytics, advertising or tracking. Network requests go only to:

- the sites you open or paste a link from (through yt-dlp and the built-in browser)
- GitHub, for app updates and for the yt-dlp release check
- the site you use when you update yt-dlp

Cookies and the optional GitHub token stay in the app's private storage and are excluded from Android backups; the token is additionally encrypted with the Android Keystore. Logs and crash reports are only sent when you choose to share them.

## Credits

Grabbit stands on the work of others: [yt-dlp](https://github.com/yt-dlp/yt-dlp), [youtubedl-android](https://github.com/yausername/youtubedl-android), [FFmpeg](https://ffmpeg.org/), [aria2](https://aria2.github.io/), [QuickJS](https://bellard.org/quickjs/), [Coil](https://coil-kt.github.io/coil/), [Material Components for Android](https://github.com/material-components/material-components-android) and the AndroidX libraries.

## License and disclaimer

Grabbit is licensed under the [GNU General Public License v3.0](LICENSE). The bundled components keep their own licenses.

DRM-protected content is not supported. Download only what you have the right to download and respect the terms of the sites you use. The project is not affiliated with YouTube, Google, Twitch or any other platform.

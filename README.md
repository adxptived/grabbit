# Grabbit 🐰 — video downloader for Android

Downloads video and audio from YouTube, Twitch, VK, Rutube and 1000+ more sites. Inside — [yt-dlp](https://github.com/yt-dlp/yt-dlp) (updated from within the app), aria2c for multi-connection downloads, and ffmpeg for conversion.

## Features

**Video & audio**
- Search YouTube right in the app, instant preview of a pasted link
- Qualities from the formats that actually exist: 144p … 4K, 60 fps, with file size; "audio only" M4A / MP3 / OPUS
- Trim a fragment "from … to …", save the thumbnail, convert to MP3/M4A and trim finished files
- Twitch: VODs, clips, a channel's full VOD list
- TV series and anime: all seasons and episodes, "S01E05" names, a dedicated folder

**Not just video**
- Files by direct link (archives, documents, APKs, books) — with pause and resume after a disconnect
- Images from pages without video (posts, articles, Pinterest, X)
- Subtitles on their own: an .srt file for a player, or plain text for reading
- Files from your phone: "Share → Grabbit" — convert to MP3/M4A, compress video to 720p/480p

**Convenience**
- "Share → Download now" without even opening the app
- Built-in browser: download from any page, sign in to sites, bookmarks
- Background queue: pause, resume, several downloads at once, per-stage statuses
- Fast downloads: aria2c with multiple connections, parallel fragments, YouTube block bypass
- Scheduled downloads, a progress widget, a Quick Settings tile
- History, logs, in-app updates for the app and yt-dlp

## Download

Ready-made APKs are on the [Releases](../../releases) page:

| File | For |
| --- | --- |
| `Grabbit-<version>-arm64-v8a.apk` | almost all modern phones |
| `Grabbit-<version>-armeabi-v7a.apk` | older 32-bit phones |
| `Grabbit-<version>-universal.apk` | works on everything, but larger |

Updates install over the old version; your data is kept.

## Building

Every push is built and tested in GitHub Actions. A release is published from `main` automatically when `versionName` is bumped in [`app/build.gradle.kts`](app/build.gradle.kts) — the notes are taken from [CHANGELOG.md](CHANGELOG.md).

Locally:

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug   # tests and a debug APK
./gradlew :app:assembleRelease                        # release — requires a signing key (see below)
```

## Signing

The signing key is not stored in the repository — releases are signed with a key from CI secrets:

- `KEYSTORE_BASE64` — the keystore, base64-encoded
- `KEYSTORE_PASSWORD` — the keystore password
- `KEY_ALIAS`, `KEY_PASSWORD` — optional, defaults to `ytloader` and the keystore password

Without the secrets, a release build deliberately fails with a `NO_RELEASE_KEY` error — CI verifies this guard works. Debug builds are signed with the standard Android SDK debug key and install next to the release one (`com.ytloader.app.debug`).

## Limitations

DRM-protected sites are not supported. Only download content you have the rights to.

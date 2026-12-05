<div align="center">

<img src="app/src/main/res/drawable-nodpi/ic_launcher_custom.png" width="84" alt="Grabbit">

<h1>Grabbit</h1>

<p><strong>Download videos, music, and files on Android.</strong></p>

<p>
  <a href="https://github.com/adxptived/grabbit/releases/latest"><img src="https://img.shields.io/badge/Version-v6.0-7C5DFA?style=for-the-badge&logo=github&logoColor=white" alt="Version v6.0"></a>
  <a href="https://developer.android.com/about/versions/nougat"><img src="https://img.shields.io/badge/Android-7.0%2B-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Android 7.0+"></a>
  <img src="https://img.shields.io/badge/Sites-1000%2B-FF0000?style=for-the-badge&logo=youtube&logoColor=white" alt="1000+ Sites">
  <img src="https://img.shields.io/badge/Audio-MP3_%C2%B7_M4A_%C2%B7_OPUS-E91E63?style=for-the-badge&logo=youtubemusic&logoColor=white" alt="MP3, M4A, OPUS">
</p>

<p>
  <a href="https://github.com/yt-dlp/yt-dlp"><img src="https://img.shields.io/badge/Engine-yt--dlp-E63946?style=for-the-badge&logo=python&logoColor=white" alt="Powered by yt-dlp"></a>
  <a href="https://ffmpeg.org/"><img src="https://img.shields.io/badge/Media-FFmpeg-007808?style=for-the-badge&logo=ffmpeg&logoColor=white" alt="FFmpeg"></a>
  <img src="https://img.shields.io/badge/UI-EN_%7C_RU-6366F1?style=for-the-badge&logo=googletranslate&logoColor=white" alt="English and Russian UI">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-2563EB?style=for-the-badge&logo=gnu&logoColor=white" alt="License: GPL-3.0"></a>
</p>

<p>
  <a href="https://github.com/adxptived/grabbit/releases/latest"><img src="https://img.shields.io/badge/Download_Latest_APK-7C5DFA?style=for-the-badge&logo=android&logoColor=white" alt="Download Latest APK"></a>
  <a href="https://github.com/adxptived/grabbit/releases"><img src="https://img.shields.io/github/downloads/adxptived/grabbit/total?style=for-the-badge&logo=github&logoColor=white&label=Downloads&color=22C55E" alt="Total downloads"></a>
</p>

<table>
  <tr>
    <td align="center"><img src="docs/screenshots/home.png" width="185" alt="Home"><br><sub>Home</sub></td>
    <td align="center"><img src="docs/screenshots/video-card.png" width="185" alt="Video card"><br><sub>Video card</sub></td>
    <td align="center"><img src="docs/screenshots/task-sheet.png" width="185" alt="Download details"><br><sub>Download details</sub></td>
    <td align="center"><img src="docs/screenshots/downloads.png" width="185" alt="Downloads"><br><sub>Downloads</sub></td>
  </tr>
</table>

</div>

## Install

1. Open the [**latest release**](https://github.com/adxptived/grabbit/releases/latest).
2. Download **`Grabbit-<version>-arm64-v8a.apk`** (fits almost all modern phones; use `armeabi-v7a` for older 32-bit phones, or `universal` if unsure).
3. Open the APK and tap **Install**.

Requires Android 7.0 or newer. The interface is available in English and Russian (follows your phone language). New versions install right over your existing app and keep all your downloads and settings.

## How to use

- **Paste a link or search YouTube** right in Grabbit, pick a quality, and tap **Download**.
- **Share from any app** — tap **Share → Grabbit** to view options first, or **Share → Download now** to start right away.
- **Files save to `Downloads/Grabbit`** and continue downloading in the background even if you close the app.

## What you can do

- **Videos up to 4K 60fps** — Works with YouTube, Twitch, VK, TikTok, Instagram, X, Reddit, Vimeo, SoundCloud, Kick, Dzen, and 1,000+ other sites.
- **Music & podcasts** — Save audio as MP3, M4A, or OPUS with cover art.
- **Playlists & subscriptions** — Pick episodes from playlists or series, or follow channels so new uploads are easy to grab.
- **Trim, chapters & subtitles** — Cut a clip before or after downloading, split by chapters, skip sponsor segments, or download subtitles (`.srt` or plain text).
- **Files & photos** — Download archives, PDFs, APKs, and full-size images from web pages with pause and resume.
- **Offline tools for phone files** — Convert videos on your phone to MP3, trim clips, or shrink large videos to ~25 / 50 / 100 MB for Telegram and Discord.
- **Built-in browser** — Sign in to sites or grab videos and files directly from web pages.
- **Smart download queue** — Pause, resume, schedule downloads (for Wi-Fi or while charging), and browse saved files in your Library.
- **Dark & light themes** — Clean glass look that adapts to your phone's colors and works nicely on tablets.

## More screenshots

<table>
  <tr>
    <td align="center"><img src="docs/screenshots/playlist.png" width="185" alt="Playlists"><br><sub>Playlists</sub></td>
    <td align="center"><img src="docs/screenshots/files.png" width="185" alt="Direct files"><br><sub>Direct files</sub></td>
    <td align="center"><img src="docs/screenshots/settings.png" width="185" alt="Settings"><br><sub>Settings</sub></td>
    <td align="center"><img src="docs/screenshots/light.png" width="185" alt="Light theme"><br><sub>Light theme</sub></td>
  </tr>
</table>

## FAQ

<details>
<summary>Why isn't it on Google Play?</summary>

Google Play doesn't allow YouTube downloaders, so APKs are published directly on [GitHub Releases](https://github.com/adxptived/grabbit/releases).

</details>

<details>
<summary>Where are files saved?</summary>

In `Downloads/Grabbit` by default. You can pick any other folder or an SD card in Settings.

</details>

<details>
<summary>How do updates work?</summary>

Grabbit notifies you inside the app when a new version is out on GitHub Releases and can download and install it for you. You can also update the download engine (`yt-dlp`) in Settings.

</details>

<details>
<summary>Can I download private or age-restricted videos?</summary>

Yes — sign in through the built-in browser or YouTube login in Settings. Only download content you have permission to access.

</details>

<details>
<summary>Building from source</summary>

Requires **JDK 17+** and **Android SDK 36**.

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Release builds require `KEYSTORE_FILE` and `KEYSTORE_PASSWORD` locally (`KEYSTORE_BASE64` and `KEYSTORE_PASSWORD` in CI, plus optional `KEY_ALIAS` / `KEY_PASSWORD`); without them the build stops with `NO_RELEASE_KEY`. See [CONTRIBUTING.md](CONTRIBUTING.md) for guidelines and test details.

</details>

---

<p align="center">
  <a href="CHANGELOG.md">Changelog</a> ·
  <a href="CONTRIBUTING.md">Contributing</a> ·
  <a href="SECURITY.md">Security</a> ·
  <a href="LICENSE">GPL-3.0 License</a>
</p>

<p align="center"><sub>Powered by <a href="https://github.com/yt-dlp/yt-dlp">yt-dlp</a>, <a href="https://ffmpeg.org/">FFmpeg</a>, and <a href="https://aria2.github.io/">aria2</a>. DRM-protected content is not supported.</sub></p>

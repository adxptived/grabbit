# Release test matrix

Manual and semi-automatic checks that every release from 5.20 on must pass (audit §12). Automated coverage is listed next to each scenario; everything else is checked by hand on the devices below and recorded in the release PR.

## Devices and configurations

| Axis | Values |
|---|---|
| Android API | 24, 28, 29, 33, 34, 35, 36 |
| OEM power management | one Xiaomi / HyperOS, one Samsung / One UI |
| Theme | dark, light, wallpaper colors |
| Font scale | 100 %, 200 % |
| Accessibility | TalkBack on |
| Locale | ru, en, pseudo-locale `ar-XB` (RTL) |
| Form factor | phone portrait, phone landscape, 10" tablet |
| Memory pages | emulator with 16 KB pages (Android 15+) |
| Navigation | 3-button, gestures |

> **16 KB pages:** CI runs `check_elf_alignment.py --strict` on every 64-bit split. Five ffmpeg/webp libraries inside `youtubedl-android` 0.18.1 are still 4 KB aligned and are allowlisted by name; on a 16 KB emulator the engine/merge is expected to fail until the dependency is updated. Record that as a known upstream limitation, not a Grabbit regression.

## Mandatory scenarios

| # | Scenario | Expected | Automated by |
|---|---|---|---|
| 1 | Tap Pause ↔ Resume rapidly during download and during merging | Exactly one attempt runs; no orphan yt-dlp/ffmpeg; final state matches the last tap | `QueueStateMachineTest` (attempt ids, transitions) |
| 2 | Cancel while saving | Task ends CANCELED, no file in the destination, no pending MediaStore row | `QueueStateMachineTest` |
| 3 | `adb shell am kill com.ytloader.app` during download, merging, saving | Task is recovered after restart; no duplicate file | — |
| 4 | Reboot the phone with an overdue scheduled download | User is notified / task starts after boot | `SchedulerTest` |
| 5 | Remove the SD card during download | "No access to folder" with retry / other folder / internal storage | — |
| 6 | Toggle "Wi-Fi only" during download; allow mobile data for one task | Running download stops on the toggle; the allowed task keeps running | `NetworkPolicyTest` |
| 7 | Receive a 0-byte file; hang FFmpeg | Error "empty file"; FFmpeg watchdog stops the task | `QueueStateMachineTest`, `FfmpegArgsTest` |
| 8 | Open a playlist of 1000+ videos and a series with an unavailable season | List marked incomplete with "Load more"; failed season shown with Retry | `PlaylistParsingTest`, `AuditRegressionTest` (`playlistMetadata`) |
| 9 | URL with emoji, `HTTPS://`, `youtube-nocookie`, link ending with `)` | All parsed correctly | `LinkParserTest`, `AuditRegressionTest` (`youtubeIdRequiresRealHost`, `linksFromText`, `emojiUrlEncodedByCodePoint`) |
| 10 | Enable a broken proxy | Clear error, no silent direct connection | `NetworkPolicyTest` |
| 11 | Tap "Download N" twice | One set of tasks | `QueueStateMachineTest` (dedup) |
| 12 | Log in to YouTube after logging in to another site | Both sessions kept | `CookieScopeTest` |
| 13 | Share 100 links from another app | At most 30 links per action, rate-limited; honest "Queued / Failed" status | `AuditRegressionTest` (`shareLimitsUrls`), `QueueStateMachineTest` (dedup) |

## Metrics

| Metric | Target | How |
|---|---|---|
| Cold start (Macrobenchmark, mid-range device) | −30 % vs 5.19 | `:macrobenchmark` `StartupBenchmark` |
| Jank on Downloads (3 active + 300 history) | < 5 % slow frames | `:macrobenchmark` `DownloadsScrollBenchmark` |
| Peak memory on 4K preview | no OOM, < 64 MB per decode | manual, Android Studio profiler |
| arm64 APK size | not larger than 5.19 | CI APK size report |
| Crashes in local beta crash reports | −80 % after phase 1 | beta feedback |
| Stuck tasks (RUNNING without progress > 10 min) | 0 in the scenarios above | manual + logs |

## Release checklist

- [ ] CI green: unit tests, detekt, lint (baseline), screenshots, release build, permissions.
- [ ] Scenarios 1–13 checked on at least API 24, 29, 34 and 36 plus one OEM device.
- [ ] Dark/light, 200 % font, TalkBack and `ar-XB` spot-checked on Home, Video card, Downloads, Settings.
- [ ] CHANGELOG entry written.

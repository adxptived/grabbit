# Contributing to Grabbit

Thanks for taking the time to help. This document describes the practical rules for this repository.

## Before you start

- For a bug, open an issue with the app version, Android version, device, steps and logs.
- For a large feature or a refactor, open an issue first so the approach can be discussed.
- For a security problem, do **not** open a public issue — follow [SECURITY.md](SECURITY.md).

## Development

Requirements: JDK 17+, Android SDK 36. Use the Gradle wrapper.

```bash
./gradlew :app:testDebugUnitTest    # JVM tests (Robolectric)
./gradlew :app:assembleDebug        # debug APK
./gradlew :app:detekt               # static analysis (new findings fail CI)
./gradlew :app:lintRelease          # Android Lint (new warnings fail CI)
```

Dependency versions live in `gradle/libs.versions.toml`; Renovate opens update PRs (`renovate.json`), Dependabot updates GitHub Actions.

### Baselines

Existing findings are recorded in `app/lint-baseline.xml` and `app/detekt-baseline.xml`. New findings from enabled checks fail CI. Renovate tracks Gradle dependency and plugin updates. If a finding needs a deliberate exception, regenerate the baseline in the same PR and explain why:

```bash
./gradlew :app:updateLintBaseline
./gradlew :app:detektBaseline
```

For a release build you need a signing key; see the Signing section of [README.md](README.md). Never commit a keystore or its passwords.

## Code

- Kotlin, Android Views with ViewBinding (no Compose in this codebase).
- Match the existing structure and naming. Keep the download pipeline (`DownloadService`, `DownloadRepo`, `Engine`, `RemoteFiles`) isolated from UI code.
- User-visible strings live in `app/src/main/res/values/` (Russian) and `app/src/main/res/values-en/` (English).
- Repository files (README, CHANGELOG, workflow comments, commit subjects) are English.
- Do not add analytics, tracking, ads or network calls to third-party services.
- No DRM circumvention and no features whose main purpose is bypassing paywalls.

## Tests

- Behavior changes need a test. Most tests are JVM tests under `app/src/test/`; UI startup and flows use Robolectric.
- Run the full suite before opening a pull request:

```bash
./gradlew :app:testDebugUnitTest
```

- Tests are grouped by feature, not by release: `QueueStateMachineTest`, `LinkParserTest`, `DirectDownloadTest`, `CookieScopeTest`, `UpdaterVerifyTest`, `SubtitlesTest`, `FormatSelectionTest`… Put a new test next to the feature it covers.
- Instrumented tests are in `app/src/androidTest/` and need a device or emulator.
- Manual release checks are listed in [docs/test-matrix.md](docs/test-matrix.md).

### Screenshots

`ScreenshotsTest` renders the main screens with Robolectric. CI generates them on every build and compares them with the golden images in `app/src/test/screenshots/` (`.github/scripts/compare_screenshots.py`); diffs are uploaded as the `screenshots` artifact. After an intended UI change, regenerate and commit the golden images:

```bash
GRABBIT_SHOTS=app/src/test/screenshots ./gradlew :app:testDebugUnitTest --tests '*ScreenshotsTest*'
```

## Secrets and private data

Never commit:

- keystores (`*.jks`, `*.keystore`, `*.p12`), passwords or tokens;
- `local.properties`, `.env` files or machine-specific paths;
- APKs, build output, logs or crash dumps;
- cookies or captured traffic.

CI checks that no signing keys are tracked. If you find a leaked secret, report it privately using [SECURITY.md](SECURITY.md).

## Pull requests

- Keep the change focused; separate refactors from behavior changes.
- Explain what changed and why, and list what you tested.
- Add a CHANGELOG entry when users will notice the change.
- CI must pass: unit tests, detekt, screenshots, release build, lint and APK permission checks.

## Releases

Releases are cut from `main`. Bump `versionCode` and `versionName` in [`app/build.gradle.kts`](app/build.gradle.kts), add a section to [CHANGELOG.md](CHANGELOG.md), and push. GitHub Actions builds signed APKs and publishes the release. Do not create releases manually.

# English-first GitHub surface + category Settings Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make the GitHub surface and all README screenshots English, localize the app to English, and rebuild Settings as a category home screen with icons.

**Architecture:** Add a full `values-en` resource set plus extraction of hardcoded UI literals into resources; restructure `preferences.xml` into eight top-level category screens; replace the three-tab Settings UI with a home fragment that navigates to category fragments; regenerate the nine README screenshots from the Robolectric test under an English locale.

**Tech Stack:** Kotlin, Android Views + ViewBinding, Material Components 3, AndroidX Preference, Robolectric screenshot tests, Gradle 8.11.1 / AGP 8.7.3.

**Spec:** `docs/superpowers/specs/2026-11-22-github-and-settings-design.md`

## Global Constraints

- `minSdk 24`, `compileSdk 35`, `targetSdk 35`; `versionName 5.17`, `versionCode 62` — do not bump.
- No Compose. Native Views + ViewBinding only.
- All existing preference keys in `app/src/main/res/xml/preferences.xml` must keep their exact names.
- `res/values/strings*.xml` stays Russian; English goes only into `res/values-en/`.
- Keep format specifiers (`%1$s`, `%d`, `%.1f`), `\n` escapes and markup byte-identical when translating.
- Log messages, debug exceptions and comments stay Russian; only UI-visible text is extracted.
- Keep the floating top bar (`headerCard`) unchanged.

## Review Focus

- An English device locale must not produce any Russian text in the nine README screenshots — pinned by regenerating all nine with `Locale.ENGLISH` and inspecting them.
- A Russian device locale must keep working exactly as before — pinned by running the full unit-test suite without forcing a locale.
- Every preference key must keep working after the XML restructure — pinned by `StartupTest.settingsStarts()` plus a new test that reads one preference from each new category.
- Changing settings must survive an activity restart — pinned by a new test that opens a category, changes a preference, and reopens it.
- The nine README images must show the intended screen after regeneration — pinned by the explicit filename mapping in Task 7.

---

### Task 1: README cleanup

**Files:**
- Modify: `README.md`

- [ ] **Step 1: Remove OK and Rutube from the three site lists**

In line 3 remove `Rutube`, in line 37 remove `Rutube`, in line 98 remove `Rutube` and `OK`. Keep `Dzen`.

- [ ] **Step 2: Replace the Russian-UI note**

Replace line 33 with a note that the UI is available in Russian and English and the screenshots show the English UI.

- [ ] **Step 3: Verify**

Run: `git diff README.md`
Expected: only those four lines changed; no `OK,` or `Rutube` in the site lists.

- [ ] **Step 4: Commit**

`git add README.md && git commit -m "docs: clean README site list and English UI note"`

---

### Task 2: Full English resource set

**Files:**
- Create: `app/src/main/res/values-en/strings.xml`
- Create: `app/src/main/res/values-en/strings_ui.xml`
- Create: `app/src/main/res/values-en/strings_layout.xml`
- Create: `app/src/main/res/values-en/arrays.xml`

**Interfaces:**
- Produces: English resource values for every `name` defined in the four default files.

- [ ] **Step 1: Translate `values/strings.xml` into `values-en/strings.xml`**

Copy all three entries; translate `welcome_steps` and `welcome_tips` to natural English, preserving `\n` sequences and emoji.

- [ ] **Step 2: Translate `values/strings_ui.xml` into `values-en/strings_ui.xml`**

Translate all 460 entries. Preserve every `name`, every format token and every `\n`. Brand names and technical tokens (yt-dlp, MP4, Wi-Fi, GitHub, cookies, SponsorBlock, YouTube, Twitch, VK, Dzen, Pinterest, X, M4A, OPUS, APK, ZIP, PDF, SRT, CJK, H.264) stay unchanged. Use concise UI English ("Download", "Queue", "Cancel", "Settings").

- [ ] **Step 3: Translate `values/strings_layout.xml` into `values-en/strings_layout.xml`**

Translate all 96 entries with the same rules.

- [ ] **Step 4: Translate `values/arrays.xml` into `values-en/arrays.xml`**

Translate only the user-facing arrays (`quality_names`, `container_names`, `rate_names`, `theme_names`, `parallel_names`, `downloader_names`, `conn_names`, `name_template_names`). Copy `*_values` arrays unchanged, except `name_template_values`: swap the two Russian fallbacks `Неизвестный автор` → `Unknown author` and `без даты` → `no date`, leaving every `%(…)s` token untouched.

- [ ] **Step 5: Verify resource parity**

Run a script that compares the set of `name` attributes in each default file against its `values-en` counterpart.
Expected: identical sets, no missing or extra names.

- [ ] **Step 6: Commit**

`git add app/src/main/res/values-en && git commit -m "i18n: add full English resource set"`

---

### Task 3: Extract hardcoded UI literals

**Files:**
- Modify: the Kotlin files listed by the hardcoded-string audit (see step 1)
- Modify: `app/src/main/res/values/strings_ui.xml` (add new Russian defaults)
- Modify: `app/src/main/res/values-en/strings_ui.xml` (add English translations)

**Interfaces:**
- Consumes: `str(@StringRes id: Int, vararg args: Any?)` from `app/src/main/java/com/ytloader/app/Strings.kt`.
- Produces: no new public APIs; only string resource names.

- [ ] **Step 1: Record the audit list as the task checklist**

Run: read the hardcoded-string audit result and save its file:line list into this plan under `## Hardcoded literal inventory`.
Expected: every UI-visible literal in `app/src/main/java` is listed; log/exception/comment text is absent.

- [ ] **Step 2: Add matching resources for each literal**

For each audited literal, add a Russian default to `values/strings_ui.xml` and its English translation to `values-en/strings_ui.xml`. Reuse an existing resource with the same meaning instead of adding a duplicate (`ui_main_luchshee`, `ui_main_tolko_zvuk`, `ui_main_kachestvo`, `adapter_zvuk_2`, etc.).

- [ ] **Step 3: Replace literals with `str(R.string…)`**

In each audited Kotlin file, replace the literal with `str(R.string.<name>)` (or `getString` inside an Activity/Fragment, or `context.getString` where a Context is available). For plural-dependent text in `LocalScreen`, add one resource per plural form and select in code. For date/time text in `Scheduler`, replace `Locale("ru")` with the current locale and move labels to resources.

- [ ] **Step 4: Compile and test**

Run: `./gradlew :app:testDebugUnitTest --console=plain`
Expected: PASS — no test that asserts on the old literals breaks; update such tests only where the literal was genuinely user-facing.

- [ ] **Step 5: Commit**

`git add app/src/main/java app/src/main/res/values/strings_ui.xml app/src/main/res/values-en/strings_ui.xml && git commit -m "i18n: move hardcoded UI text into resources"`

---

### Task 4: Restructure preferences into categories

**Files:**
- Modify: `app/src/main/res/xml/preferences.xml`

**Interfaces:**
- Produces: top-level `PreferenceScreen` keys `cat_download`, `cat_storage`, `cat_appearance`, `cat_network`, `cat_account`, `cat_engine`, `cat_maintenance`, `cat_about`, each containing the existing preferences named in the spec's category table.

- [ ] **Step 1: Replace the three top-level screens with eight category screens**

Keep every inner `PreferenceCategory` and every preference with its `app:key`, `defaultValue`, `dependency`, entries and summaries exactly as today. Only change which top-level `PreferenceScreen` each category lives in, according to the spec table.

- [ ] **Step 2: Add `app:icon` to every preference**

Use existing drawables where they fit (`ic_download`, `ic_folder`, `ic_image`, `ic_music`, `ic_settings`, `ic_globe`, `ic_lock`, `ic_logs`, `ic_schedule`, `ic_notify`, `ic_history`, `ic_delete`, `ic_link`, `ic_search`, `ic_share`, `ic_sort`, `ic_subtitles`, `ic_cut`, `ic_open`, `ic_paste`, `ic_check`, `ic_close`, `ic_copy`, `ic_more`, `ic_play`, `ic_pause`, `ic_retry`, `ic_video_library`, `ic_home`). Add new 24dp vector drawables under `app/src/main/res/drawable/` for the remaining concepts (quality, codec, container, metadata, thumbnail, sponsor block, Wi-Fi, battery, clipboard, presets, series, theme, palette, speed, connections, retries, IPv4, engine, cache, report, token, GitHub, about, notifications), all using `?attr/colorControlNormal` tint and `@android:color/white` fill like `ic_download.xml`.

- [ ] **Step 3: Verify key parity**

Run a script that extracts all `app:key` values from `preferences.xml` before and after this task (use `git show HEAD:app/src/main/res/xml/preferences.xml` for the old version).
Expected: identical sets.

- [ ] **Step 4: Commit**

`git add app/src/main/res/xml/preferences.xml app/src/main/res/drawable && git commit -m "settings: split preferences into category screens with icons"`

---

### Task 5: Settings home screen and navigation

**Files:**
- Modify: `app/src/main/res/layout/activity_settings.xml`
- Create: `app/src/main/res/layout/fragment_settings_home.xml`
- Create: `app/src/main/res/layout/item_settings_category.xml`
- Create: `app/src/main/java/com/ytloader/app/ui/SettingsHomeFragment.kt`
- Modify: `app/src/main/java/com/ytloader/app/ui/SettingsActivity.kt`
- Modify: `app/src/main/res/values/strings_ui.xml` and `app/src/main/res/values-en/strings_ui.xml` (new category titles/subtitles)

**Interfaces:**
- Consumes: category keys from Task 4.
- Produces: `SettingsActivity.showHome()` and `SettingsActivity.showCategory(key: String)`; `SettingsHomeFragment` with no constructor arguments.

- [ ] **Step 1: Define category metadata**

Add a data class `SettingsCategory(val key: String, val titleRes: Int, val subtitleRes: Int, val iconRes: Int)` in `SettingsHomeFragment.kt` and an internal list with the eight categories from Task 4. Add new title/subtitle resources to both string files.

- [ ] **Step 2: Build the home layout**

`fragment_settings_home.xml`: a vertical `ScrollView` containing a `LinearLayout` with `padding="14dp"`. `item_settings_category.xml`: a `MaterialCardView` (style `@style/App.Card`, corner radius 22dp) containing a horizontal `LinearLayout` with a 40dp rounded icon badge, a vertical `LinearLayout` with title/subtitle `TextView`s, and an `ic_arrow_forward` chevron.

- [ ] **Step 3: Implement `SettingsHomeFragment`**

Inflate one `item_settings_category.xml` per category into the list, set icon/title/subtitle, and call `(activity as SettingsActivity).showCategory(key)` on click. Expose no public state.

- [ ] **Step 4: Simplify `activity_settings.xml`**

Keep the `MaterialToolbar`; remove the `tabBar` `FrameLayout` and its children; keep the single `MaterialCardView` with `container` `FrameLayout`.

- [ ] **Step 5: Rewrite `SettingsActivity` navigation**

Remove the `TABS` list, tab-row creation, indicator, `selectTab` and swipe-to-switch logic. Keep `finish()` transition and `b.toolbar.setNavigationOnClickListener`. Implement `showHome()` (replace container with `SettingsHomeFragment`, toolbar title = settings title), `showCategory(key)` (replace container with `SettingsFragment` using `ARG_PREFERENCE_ROOT`, toolbar title = category title, add to back stack), and `onBackPressedDispatcher` handling: pop to home, else finish. `onCreate` calls `showHome()` when `savedInstanceState == null`. Add `SettingsFragment` callback `onCategoryTitle(title: String)` so the Activity sets the toolbar title.

- [ ] **Step 6: Verify startup test**

Run: `./gradlew :app:testDebugUnitTest --tests '*StartupTest.settingsStarts' --console=plain`
Expected: PASS.

- [ ] **Step 7: Commit**

`git add app/src/main/res/layout app/src/main/java/com/ytloader/app/ui app/src/main/res/values app/src/main/res/values-en && git commit -m "settings: category home with icons"`

---

### Task 6: English screenshot test data and locale

**Files:**
- Modify: `app/src/test/java/com/ytloader/app/ScreenshotsTest.kt`

- [ ] **Step 1: Force English locale**

In `prep()`, call `java.util.Locale.setDefault(java.util.Locale.ENGLISH)` before building any activity, so `str()` resolves `values-en` resources.

- [ ] **Step 2: Translate hard-coded test data**

Translate every Russian literal in `ScreenshotsTest.kt` to English: playlist title/episode names, file/image titles, subtitle track names, task titles/messages/errors, platform labels and local-file names. Keep URLs, IDs, format tokens and file extensions unchanged.

- [ ] **Step 3: Add a settings-home screenshot**

Keep the existing `settings()` test rendering `SettingsActivity`; it now captures the new category home.

- [ ] **Step 4: Verify the test compiles and runs**

Run: `GRABBIT_SHOTS=build/screenshots ./gradlew :app:testDebugUnitTest --tests '*ScreenshotsTest*' --console=plain`
Expected: PASS and 26 PNGs written to `build/screenshots`.

- [ ] **Step 5: Commit**

`git add app/src/test/java/com/ytloader/app/ScreenshotsTest.kt && git commit -m "test: generate English screenshots"`

---

### Task 7: Replace committed screenshots and final verification

**Files:**
- Modify: `docs/screenshots/*.png` (nine files)

- [ ] **Step 1: Copy the nine mapped outputs**

Copy the generated PNGs over the committed files using the verified mapping: `01-home`→`home.png`, `02-video`→`video-card.png`, `03-playlist`→`playlist.png`, `04-downloads`→`downloads.png`, `13-home-active`→`home-active.png`, `08-settings`→`settings.png`, `16-file`→`files.png`, `17-image`→`images.png`, `10-video-light`→`light.png`.

- [ ] **Step 2: Inspect the images**

Open all nine images and confirm: English text, top bar present, Settings shows the new category home, no clipping.

- [ ] **Step 3: Full verification**

Run: `./gradlew :app:testDebugUnitTest :app:assembleDebug --console=plain`
Expected: PASS.

- [ ] **Step 4: Commit**

`git add docs/screenshots && git commit -m "docs: regenerate English screenshots"`

---

## Hardcoded literal inventory

_(Filled from the read-only audit before Task 3 begins.)_

package com.ytloader.app

import android.content.Context
import android.content.pm.ServiceInfo
import android.database.sqlite.SQLiteDatabase
import android.view.View
import androidx.room.Room
import com.ytloader.app.data.QueueDatabase
import com.ytloader.app.data.SubscriptionEntity
import com.ytloader.app.ui.MainActivity
import com.ytloader.app.ui.SubscriptionFeedSheet
import com.ytloader.app.ui.openTab
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase6AndTarget36Test {

    @Test
    fun resolveForegroundTypeTracksApi35MediaAndDataSync() {
        val remote = baseTask("r")
        val local = baseTask("l").copy(job = "compress_size", targetSizeMb = 25)
        assertEquals(0, DownloadService.resolveForegroundType(listOf(remote), sdkInt = 28))
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            DownloadService.resolveForegroundType(listOf(remote, local), sdkInt = 34),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
            DownloadService.resolveForegroundType(listOf(local), sdkInt = 35),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            DownloadService.resolveForegroundType(listOf(remote), sdkInt = 36),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
            DownloadService.resolveForegroundType(listOf(remote, local), sdkInt = 36),
        )
    }

    @Test
    fun roomMigration1To2PreservesV1TasksAndEnablesSubscriptionsAndArchive() {
        val dir = Files.createTempDirectory("grabbit-v1-mig").toFile()
        val dbFile = File(dir, "queue_v1.db")
        try {
            createLegacyV1QueueDb(dbFile)
            val ctx = RuntimeEnvironment.getApplication()
            val room = Room.databaseBuilder(ctx, QueueDatabase::class.java, dbFile.absolutePath)
                .addMigrations(QueueDatabase.MIGRATION_1_2, QueueDatabase.MIGRATION_2_3, QueueDatabase.MIGRATION_3_4)
                .allowMainThreadQueries()
                .build()
            try {
                val migrated = room.queue().tasks().map { it.toTask() }
                assertEquals(1, migrated.size)
                assertEquals("Legacy Item", migrated.first().title)
                assertEquals(0, migrated.first().speedLimitKbps)
                assertEquals(-1, migrated.first().windowStartHour)
                assertFalse(migrated.first().fileMissing)

                room.subscriptions().upsert(
                    SubscriptionEntity("s1", "https://youtube.com/@sub", "MySub", "youtube", true, true, 6, 0L, 0, null),
                )
                val loaded = room.subscriptions().find("s1")!!
                assertEquals("default", loaded.qualityPreset)
                assertEquals(2, loaded.maxPerCheck)
                assertTrue(loaded.skipShorts)
                assertTrue(loaded.useSubfolder)
                assertEquals(0L, loaded.baselineAt)
                assertEquals("", loaded.seenKeys)
            } finally {
                room.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun createLegacyV1QueueDb(dbFile: File) {
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { s ->
            s.execSQL(
                """
                CREATE TABLE tasks (
                    id TEXT NOT NULL PRIMARY KEY, url TEXT NOT NULL, title TEXT NOT NULL,
                    thumbnail TEXT, platform TEXT NOT NULL, quality TEXT NOT NULL, selector TEXT NOT NULL,
                    audioOnly INTEGER NOT NULL, section TEXT, infoJson TEXT, folder TEXT, prefix TEXT,
                    referer TEXT, startAt INTEGER NOT NULL, job TEXT, status TEXT NOT NULL, attempt INTEGER NOT NULL,
                    pendingDest TEXT, destinationError INTEGER NOT NULL, deferredDestinations TEXT NOT NULL,
                    savingSource TEXT, interruptedResume INTEGER NOT NULL, stage TEXT NOT NULL,
                    progress REAL NOT NULL, partProgress REAL NOT NULL, part INTEGER NOT NULL, parts INTEGER NOT NULL,
                    downloaded INTEGER NOT NULL, total INTEGER NOT NULL, speed TEXT NOT NULL, speedBps INTEGER NOT NULL,
                    eta INTEGER NOT NULL, fragment TEXT NOT NULL, connections INTEGER NOT NULL, message TEXT NOT NULL,
                    createdAt INTEGER NOT NULL, startedAt INTEGER NOT NULL, finishedAt INTEGER NOT NULL,
                    fileSize INTEGER NOT NULL, resultUri TEXT, mime TEXT, savedPath TEXT, error TEXT,
                    noSubs INTEGER NOT NULL, allowMetered INTEGER NOT NULL, expectedSize INTEGER NOT NULL,
                    actual TEXT, preciseCut INTEGER NOT NULL, userAgent TEXT, wait TEXT NOT NULL,
                    sequentialBatch TEXT, preferredHeight INTEGER NOT NULL, allowBestFallback INTEGER NOT NULL,
                    availableHeights TEXT NOT NULL
                )
                """.trimIndent(),
            )
            s.execSQL(
                """
                INSERT INTO tasks VALUES (
                    't1', 'https://youtu.be/test', 'Legacy Item', NULL, 'YouTube', '1080p', 'bv*+ba/b',
                    0, NULL, NULL, NULL, NULL, NULL, 0, NULL, 'DONE', 1, NULL, 0, '[]', NULL, 0,
                    'FINISHED', 100.0, 100.0, 1, 1, 1024, 1024, '', 0, 0, '', 0, 'OK',
                    1000, 1001, 2000, 1024, 'content://test/1', 'video/mp4', '/tmp/a.mp4', NULL,
                    0, 0, 1024, '1080p', 0, NULL, 'QUEUE', NULL, 1080, 0, '[]'
                )
                """.trimIndent(),
            )
            s.execSQL(
                """
                CREATE TABLE attempts (
                    taskId TEXT NOT NULL, attempt INTEGER NOT NULL, startedAt INTEGER NOT NULL,
                    endedAt INTEGER NOT NULL, status TEXT NOT NULL, error TEXT,
                    PRIMARY KEY(taskId, attempt),
                    FOREIGN KEY(taskId) REFERENCES tasks(id) ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            s.execSQL("CREATE INDEX IF NOT EXISTS index_attempts_taskId ON attempts (taskId)")
            s.version = 1
        }
    }

    @Test
    fun scheduleConditionsOvernightWindowWifiAndCharging() {
        val tz = TimeZone.getTimeZone("UTC")
        assertTrue(ScheduleConditions.isInWindow(23, 7, 23))
        assertTrue(ScheduleConditions.isInWindow(23, 7, 3))
        assertFalse(ScheduleConditions.isInWindow(23, 7, 14))
        assertFalse(ScheduleConditions.isInWindow(23, 7, 7))

        val task = baseTask("c1").copy(
            requireWifi = true,
            requireCharging = true,
            windowStartHour = 23,
            windowEndHour = 7,
        )
        // 01:00 UTC -> inside window
        assertTrue(ScheduleConditions.canRunNow(task, 3_600_000L, isWifi = true, isCharging = true, tz = tz))
        assertFalse(ScheduleConditions.canRunNow(task, 3_600_000L, isWifi = false, isCharging = true, tz = tz))
        assertFalse(ScheduleConditions.canRunNow(task, 3_600_000L, isWifi = true, isCharging = false, tz = tz))
        // 12:00 UTC -> outside window, next open = 23:00 UTC
        val noonMs = 12L * 3_600_000L
        assertFalse(ScheduleConditions.canRunNow(task, noonMs, isWifi = true, isCharging = true, tz = tz))
        assertEquals(23L * 3_600_000L, ScheduleConditions.nextWindowOpenMs(task, noonMs, tz))
    }

    @Test
    fun attentionCenterGroupsErrorsWaitsAndMissing() {
        val tasks = listOf(
            baseTask("a", Status.ERROR).copy(error = "HTTP Error 403 Forbidden"),
            baseTask("b", Status.ERROR).copy(error = "No space left: ENOSPC"),
            baseTask("c", Status.ERROR).copy(destinationError = true),
            baseTask("d").copy(wait = Wait.WAIT_WIFI),
            baseTask("e").copy(wait = Wait.WAIT_CHARGING),
            baseTask("f", Status.DONE).copy(fileMissing = true),
            baseTask("g", Status.ERROR).copy(message = "Unknown failure"),
        )
        val summary = AttentionCenter.summarize(tasks, waitsForWifi = { it.wait == Wait.WAIT_WIFI })
        assertEquals(7, summary.totalCount)
        assertEquals(1, summary.byCategory[AttentionCenter.Category.AUTH_EXPIRED]?.size)
        assertEquals(1, summary.byCategory[AttentionCenter.Category.NO_SPACE]?.size)
        assertEquals(1, summary.byCategory[AttentionCenter.Category.DEST_ERROR]?.size)
        assertEquals(1, summary.byCategory[AttentionCenter.Category.WAIT_WIFI]?.size)
        assertEquals(1, summary.byCategory[AttentionCenter.Category.WAIT_CONDITION]?.size)
        assertEquals(1, summary.byCategory[AttentionCenter.Category.MISSING_FILE]?.size)
        assertEquals(1, summary.byCategory[AttentionCenter.Category.OTHER_ERROR]?.size)
    }

    @Test
    fun downloadProfilesApplyCaptureAndDelete() {
        val ctx = RuntimeEnvironment.getApplication()
        val sp = ctx.getSharedPreferences("test_profiles", Context.MODE_PRIVATE).apply { edit().clear().apply() }
        val podcast = DownloadProfiles.builtIns().first { it.id == "podcast_mp3" }
        DownloadProfiles.apply(podcast, sp)
        assertEquals("mp3", sp.getString("audio_format", ""))
        assertEquals("audio", sp.getString("default_quality", ""))
        assertEquals("audio", sp.getString("start_mode", ""))
        assertEquals("podcast_mp3", DownloadProfiles.active(sp)?.id)

        val captured = DownloadProfiles.captureCurrent("custom1", "My Profile", sp)
        DownloadProfiles.saveCustom(captured, sp)
        assertTrue(DownloadProfiles.parseCustom(sp.getString("custom_profiles_json", "[]")!!).any { it.id == "custom1" })
        DownloadProfiles.deleteCustom("custom1", sp)
        assertTrue(DownloadProfiles.parseCustom(sp.getString("custom_profiles_json", "[]")!!).none { it.id == "custom1" })
    }

    @Test
    fun batchPrecheckClassifiesDuplicatesQueuedAndArchived() {
        val existing = listOf(baseTask("q1", Status.QUEUED, "https://example.com/queued.mp4"))
        val archived = setOf("yt:dQw4w9WgXcQ")
        val report = BatchPrecheck.analyze(
            rawLines = listOf(
                "https://example.com/fresh.mp4",
                "https://example.com/fresh.mp4",
                "https://example.com/queued.mp4",
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                "not a valid url",
            ),
            existingTasks = existing,
            archivedKeys = archived,
        )
        assertEquals(1, report.readyCount)
        assertEquals(1, report.duplicateBatchCount)
        assertEquals(1, report.queuedCount)
        assertEquals(1, report.archivedCount)
        assertEquals(1, report.invalidCount)
        assertEquals(listOf("https://example.com/fresh.mp4"), report.filteredUrls(skipQueued = true, skipArchived = true))
    }

    @Test
    fun queueEditorMoveToNextSpeedLimitAndEffectiveRate() {
        val dir = Files.createTempDirectory("grabbit-queue-editor").toFile()
        val ctx = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(ctx, QueueDatabase::class.java).allowMainThreadQueries().build()
        val snap = DownloadRepo.installTestEnvironment(db, dir)
        try {
            DownloadRepo.add(
                listOf(
                    baseTask("q1", url = "https://a/1").copy(createdAt = 1L),
                    baseTask("q2", url = "https://a/2").copy(createdAt = 2L),
                    baseTask("q3", url = "https://a/3").copy(createdAt = 3L),
                ),
            )
            assertTrue(DownloadRepo.moveToNext("q3"))
            assertEquals(listOf("q3", "q1", "q2"), DownloadRepo.tasks.value.map { it.id })

            DownloadRepo.setSpeedLimit("q3", 768)
            assertEquals(768, DownloadRepo.get("q3")?.speedLimitKbps)
            assertEquals("768K", effectiveRateLimit(768, "2M"))
            assertEquals("2M", effectiveRateLimit(0, "2M"))
        } finally {
            DownloadRepo.restoreTestEnvironment(snap)
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun subscriptionLinksValidateAndChannelRootsUseUploads() {
        assertTrue(SubscriptionsRepo.validUrl("https://youtube.com/@grabbit"))
        assertFalse(SubscriptionsRepo.validUrl("https://"))
        assertFalse(SubscriptionsRepo.validUrl("file:///sdcard/video.mp4"))
        assertEquals("https://www.youtube.com/@grabbit/videos", SubscriptionsRepo.feedUrl("https://m.youtube.com/@grabbit/"))
        val playlist = "https://www.youtube.com/playlist?list=PL123"
        assertEquals(playlist, SubscriptionsRepo.feedUrl(playlist))
    }

    @Test
    fun localMediaAcceptsGenericProviderMimeButRejectsDocuments() {
        assertTrue(LocalFiles.isMedia("Music.FLAC", "application/octet-stream"))
        assertTrue(LocalFiles.isMedia("clip", "video/mp4"))
        assertFalse(LocalFiles.isMedia("notes.pdf", "application/pdf"))
    }

    @Test
    fun subscriptionsDueWindowAndArchiveDeduplication() {
        val sDue = SubscriptionEntity("1", "https://u/1", "Due", "yt", true, enabled = true, intervalHours = 6, lastCheckedAt = 1_000L, 0, null)
        val sRecent = SubscriptionEntity("2", "https://u/2", "Rec", "yt", true, enabled = true, intervalHours = 6, lastCheckedAt = 25_000_000L, 0, null)
        val sOff = SubscriptionEntity("3", "https://u/3", "Off", "yt", true, enabled = false, intervalHours = 6, lastCheckedAt = 0L, 0, null)
        val sManual = SubscriptionEntity("4", "https://u/4", "Man", "yt", autoDownload = false, enabled = true, intervalHours = 6, lastCheckedAt = 0L, 0, null)
        val due = SubscriptionsRepo.dueSubscriptions(listOf(sDue, sRecent, sOff, sManual), nowMs = 30_000_000L)
        assertEquals(listOf("1"), due.map { it.id })

        val entries = listOf(
            Entry("https://youtu.be/abc12345678", "Old", null, 60),
            Entry("https://youtu.be/xyz98765432", "New", null, 60),
        )
        val fresh = SubscriptionsRepo.filterUnarchived(entries, setOf("yt:abc12345678"))
        assertEquals(listOf("New"), fresh.map { it.title })
    }

    @Test
    fun subscriptionBaselineAndShortFilteringPreventMassDownloads() {
        val noBaseline = SubscriptionEntity("b1", "https://u/c", "Ch", "YouTube", false, true, 6, 0L, 0, null)
        val oldVids = (1..20).map { Entry("https://youtu.be/vid$it", "Video $it", null, 300L) }
        val firstPass = SubscriptionsRepo.detectNewEntries(noBaseline, oldVids, emptySet())
        assertTrue(firstPass.needsBaseline)
        assertTrue(firstPass.newEntries.isEmpty())

        val seenKeys = SubscriptionsRepo.encodeSeenKeys(oldVids.map { BatchPrecheck.archiveKey(it.url) })
        val synced = noBaseline.copy(baselineAt = 1000L, seenKeys = seenKeys, feedCursor = BatchPrecheck.archiveKey(oldVids.first().url))
        val newVid = Entry("https://youtu.be/brandnew1", "Brand New Upload", null, 600L)
        val shortVid = Entry("https://youtube.com/shorts/short999", "Quick Short", null, 45L)
        val rawFeed = listOf(newVid, shortVid) + oldVids
        val filtered = SubscriptionsRepo.filterCandidates(rawFeed, skipShorts = true)
        assertFalse(filtered.any { it.url.contains("/shorts/") })

        val nextPass = SubscriptionsRepo.detectNewEntries(synced, filtered, emptySet())
        assertFalse(nextPass.needsBaseline)
        assertEquals(listOf("Brand New Upload"), nextPass.newEntries.map { it.title })

        // Deleting a known top video must not trigger mass redownload of older videos.
        val deletedTop = oldVids.drop(1)
        val afterDelete = SubscriptionsRepo.detectNewEntries(synced, deletedTop, emptySet())
        assertTrue(afterDelete.newEntries.isEmpty())

        assertTrue(SubscriptionsRepo.resolveQualityOption("audio").audioOnly)
        assertEquals(1080, SubscriptionsRepo.resolveQualityOption("1080").height)
    }

    @Test
    fun chaptersHelperBuildsDownloadAndSplitTasks() {
        val chapters = listOf(Chapter("Intro", 0L, 45L), Chapter("Main", 45L, 180L))
        val info = MediaInfo(
            url = "https://youtu.be/c1", title = "Talk", uploader = "Host", thumbnail = null,
            duration = 180L, views = 100L, uploadDate = null, platform = "YouTube",
            isLive = false, isPlaylist = false, entries = emptyList(), formats = emptyList(),
            audioSize = 0L, chapters = chapters,
        )
        val opt = QualityOption("720p", "MP4", "22", audioOnly = false, height = 720, size = 1000L)
        val dlTasks = ChaptersHelper.buildDownloadTasks(info, opt, chapters, preciseCut = true)
        assertEquals(listOf("*0-45", "*45-180"), dlTasks.map { it.section })
        assertTrue(dlTasks.all { it.preciseCut })

        val splitTasks = ChaptersHelper.buildSplitTasks(baseTask("src").copy(resultUri = "content://video/1"), chapters)
        assertEquals(2, splitTasks.size)
        assertTrue(splitTasks.all { it.job == "split_chapter" })
    }

    @Test
    fun accountProfilesMatchesSubdomainsProxyAndExpiry() {
        val dir = Files.createTempDirectory("grabbit-acc-profiles").toFile()
        try {
            val store = File(dir, "account-profiles.json")
            val now = 1_700_000_000_000L
            val active = SiteAccountProfile("1", "youtube.com", "YT Main", proxyUrl = "socks5://127.0.0.1:1080", expiresAtMs = now + 2 * 24 * 3600_000L)
            val expired = SiteAccountProfile("2", "vimeo.com", "Old Vimeo", cookieFileName = "vimeo.txt", expiresAtMs = now - 1000L)
            AccountProfiles.saveAll(store, listOf(active, expired))

            val loaded = AccountProfiles.list(store)
            assertEquals("1", AccountProfiles.matchForUrl(loaded, "https://m.youtube.com/watch?v=x")?.id)
            assertTrue(AccountProfiles.isExpiringSoon(active, now))
            assertTrue(AccountProfiles.isExpired(expired, now))
            assertNotNull(NetProxy.parse(active.proxyUrl))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun qualityRulesMatchesHostAndDurationWithExplanation() {
        val opts = listOf(
            QualityOption("1080p", "MP4", "137", audioOnly = false, height = 1080, size = 100L, codec = "H.264"),
            QualityOption("720p", "MP4", "136", audioOnly = false, height = 720, size = 60L, codec = "H.264"),
            QualityOption("Audio", "M4A", "140", audioOnly = true, height = 0, size = 10L),
        )
        val rules = listOf(
            QualityRule("r1", domainPattern = "youtube.com", maxDurationSec = 600L, preferredHeight = 720, preferH264 = true),
        )
        val match = QualityRules.evaluate("https://www.youtube.com/watch?v=1", durationSec = 300L, options = opts, rules = rules)
        assertNotNull(match)
        assertEquals(1, match!!.optionIndex)
        assertTrue(match.explanation.contains("youtube.com"))
        assertTrue(match.explanation.contains("720p"))
        assertNull(QualityRules.evaluate("https://www.youtube.com/watch?v=1", durationSec = 1200L, options = opts, rules = rules))
    }

    @Test
    fun targetSizeCompressionComputesBitrateHeightAndArgs() {
        val kbps25 = FFmpegTool.targetBitrateKbps(targetMb = 25, durationSec = 120L)
        assertTrue(kbps25 in 1400..1650)
        assertEquals(720, FFmpegTool.recommendedHeightForTarget(kbps25))

        val args = FFmpegTool.compressSizeArgs(File("/in.mp4"), File("/out.mp4"), height = 720, targetBitrateKbps = kbps25)
        assertTrue("-b:v" in args && "${kbps25}k" in args)
        assertTrue("libx264" in args)
    }

    @Test
    fun engineBackupSnapshotRestoreAndDetectCorruption() {
        val dir = Files.createTempDirectory("grabbit-engine-bak").toFile()
        try {
            val active = File(dir, "yt-dlp").apply { writeText("binary-v1") }
            val bak = File(dir, "yt-dlp.bak")
            var savedVer = ""
            var savedSha = ""
            assertTrue(
                EngineBackup.snapshotBinary(active, bak, "2025.10.22") { v, s ->
                    savedVer = v; savedSha = s
                },
            )
            assertTrue(EngineBackup.isBackupValid(bak, savedVer, savedSha))
            active.writeText("broken-v2")
            val restoredVer = EngineBackup.restoreBinary(bak, active, savedVer, savedSha)
            assertEquals("2025.10.22", restoredVer)
            assertEquals("binary-v1", active.readText())

            bak.appendText("corrupt")
            assertFalse(EngineBackup.isBackupValid(bak, savedVer, savedSha))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun settingsBackupExcludesSecretsAndPreviewsDiff() {
        val ctx = RuntimeEnvironment.getApplication()
        val sp = ctx.getSharedPreferences("test_backup", Context.MODE_PRIVATE).apply { edit().clear().apply() }
        sp.edit()
            .putString("folder", "Grabbit")
            .putBoolean("wifi_only", true)
            .putString("proxy_url", "http://secret-proxy:8888")
            .putBoolean("proxy_enabled", true)
            .putString("github_token", "ghp_secret123")
            .apply()

        val exported = SettingsBackup.exportJson(sp)
        assertFalse(exported.contains("secret-proxy"))
        assertFalse(exported.contains("ghp_secret123"))
        assertTrue(exported.contains("wifi_only"))

        val incoming = JSONObject(exported).apply {
            getJSONObject("settings").put("folder", "CustomDir").put("wifi_only", false)
        }.toString()
        val diffs = SettingsBackup.parseAndDiff(incoming, sp)
        assertEquals(setOf("folder", "wifi_only"), diffs.map { it.key }.toSet())

        assertEquals(2, SettingsBackup.applyImport(incoming, sp))
        assertEquals("CustomDir", sp.getString("folder", ""))
        assertEquals("http://secret-proxy:8888", sp.getString("proxy_url", ""))
    }

    @Test
    fun fileIntegrityDetectsPresentAndMissingFiles() {
        val dir = Files.createTempDirectory("grabbit-integrity").toFile()
        try {
            val real = File(dir, "video.mp4").apply { writeBytes(ByteArray(32)) }
            val tOk = baseTask("ok", Status.DONE).copy(resultUri = real.toURI().toString())
            val tGone = baseTask("gone", Status.DONE).copy(resultUri = File(dir, "missing.mp4").toURI().toString())
            val ctx = RuntimeEnvironment.getApplication()
            val (missing, _) = FileIntegrity.findMissingTaskIds(listOf(tOk, tGone)) {
                FileIntegrity.isTaskFilePresent(ctx, it)
            }
            assertEquals(listOf("gone"), missing)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun subtitlesSearchAndClipRangeForCue() {
        val vtt = """
            WEBVTT

            00:00:10.000 --> 00:00:14.000
            Welcome to the tutorial

            00:01:05.000 --> 00:01:09.000
            Key benchmark insight here
        """.trimIndent()
        val cues = Subtitles.parseCues(vtt)
        assertEquals(2, cues.size)
        val hits = Subtitles.search(cues, "benchmark")
        assertEquals(1, hits.size)
        val range = Subtitles.clipRangeForCue(hits.first(), padSec = 3L, totalDurationSec = 70L)
        assertEquals(62L to 70L, range)
    }

    @Test
    fun statsCalculatorComputesTotalsCompressionSavingsAndErrors() {
        val summary = StatsCalculator.compute(
            listOf(
                baseTask("1", Status.DONE).copy(
                    platform = "YouTube",
                    fileSize = 5_000_000L,
                    startedAt = 10_000L,
                    finishedAt = 15_000L,
                ),
                baseTask("2", Status.DONE).copy(
                    platform = "YouTube",
                    job = "compress_size",
                    fileSize = 20_000_000L,
                    originalSizeBytes = 60_000_000L,
                ),
                baseTask("3", Status.ERROR).copy(message = "HTTP 403"),
            ),
        )
        assertEquals(2, summary.completedCount)
        assertEquals(25_000_000L, summary.totalBytes)
        assertEquals(1_000_000L, summary.avgSpeedBps)
        assertEquals(40_000_000L, summary.compressionSavedBytes)
        assertEquals(1, summary.errorCount)
        assertEquals(33, summary.errorRatePct)
    }

    @Test
    @Config(qualifiers = "w1000dp-h700dp-land-night-xhdpi")
    fun tabletDownloadsPaneShowsMasterDetail() {
        val dir = Files.createTempDirectory("grabbit-tablet-md").toFile()
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), QueueDatabase::class.java)
            .allowMainThreadQueries().build()
        val snap = DownloadRepo.installTestEnvironment(db, dir)
        try {
            DownloadRepo.add(listOf(baseTask("tab-1", Status.DONE).copy(title = "Tablet Task 1", fileSize = 12_345L)))
            Robolectric.buildActivity(MainActivity::class.java).setup().use { c ->
                val a = c.get()
                a.openTab(com.ytloader.app.R.id.nav_downloads)
                assertEquals(View.VISIBLE, a.b.downloadsDetailPane.visibility)
            }
        } finally {
            DownloadRepo.restoreTestEnvironment(snap)
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun pendingInspectionLifecycleAndFeedSheetBundleCap() {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), QueueDatabase::class.java)
            .allowMainThreadQueries().build()
        val subDao = db.subscriptions()
        try {
            val sub = SubscriptionEntity(
                id = "sub-pending",
                url = "https://www.youtube.com/@demo/videos",
                title = "Demo",
                extractor = "YouTube",
                autoDownload = false,
                enabled = true,
                intervalHours = 6,
                lastCheckedAt = 0L,
                lastAddedCount = 0,
                lastError = null,
            )
            subDao.upsert(sub)
            val entries120 = (1..120).map { Entry("https://youtu.be/v$it", "Video $it", null, 300L) }
            val inspection = SubscriptionsRepo.CheckInspection(
                sub = sub,
                platform = "YouTube",
                isFirstSync = false,
                newEntries = entries120,
                recentEntries = entries120.take(6),
                totalSeen = 10,
            )
            SubscriptionsRepo.setPendingInspection(inspection)
            assertEquals(120, SubscriptionsRepo.pendingInspection(sub.id)?.newEntries?.size)

            val sheet = SubscriptionFeedSheet.newInstance(inspection, firstSync = false)
            val bundled = JSONArray(sheet.requireArguments().getString("entries_json").orEmpty())
            assertTrue(bundled.length() <= 50)
            assertEquals(50, bundled.length())

            SubscriptionsRepo.markEntriesSeen(sub, entries120.take(3), nowMs = 50_000L, addedCount = 0, dao = subDao)
            assertNull(SubscriptionsRepo.pendingInspection(sub.id))

            SubscriptionsRepo.setPendingInspection(inspection)
            assertNotNull(SubscriptionsRepo.pendingInspection(sub.id))
            SubscriptionsRepo.clearPendingInspection(sub.id)
            assertNull(SubscriptionsRepo.pendingInspection(sub.id))
        } finally {
            SubscriptionsRepo.clearPendingInspection("sub-pending")
            db.close()
        }
    }

    private fun baseTask(
        id: String,
        status: Status = Status.QUEUED,
        url: String = "https://example.com/$id",
    ) = DownloadTask(
        id = id,
        url = url,
        title = "Sample $id",
        thumbnail = null,
        platform = "YouTube",
        quality = "1080p",
        selector = "22",
        audioOnly = false,
        status = status,
        createdAt = 1000L,
    )
}

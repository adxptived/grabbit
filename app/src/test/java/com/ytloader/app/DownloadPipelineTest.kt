package com.ytloader.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.ytloader.app.data.QueueDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DownloadPipelineTest {

    private lateinit var tempRoot: File
    private lateinit var destDir: File
    private lateinit var db: QueueDatabase
    private lateinit var snapshot: DownloadRepo.TestEnvSnapshot
    private lateinit var clock: FakeClock
    private lateinit var network: FakeNetworkPolicy
    private lateinit var budget: FakeStorageBudget
    private lateinit var notifications: FakeNotificationSink
    private lateinit var store: FakeDestinationStore
    private lateinit var config: FakeDownloadConfig
    private lateinit var engine: FakeEngineRunner
    private lateinit var attemptLocks: ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>
    private val killedAttempts = Collections.synchronizedList(mutableListOf<Int>())

    @Before
    fun setUp() = runBlocking {
        DownloadRepo.loaded.first { it }
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        tempRoot = Files.createTempDirectory("pipeline-test-").toFile()
        destDir = File(tempRoot, "dest").apply { mkdirs() }
        db = Room.inMemoryDatabaseBuilder(ctx, QueueDatabase::class.java).allowMainThreadQueries().build()
        clock = FakeClock()
        network = FakeNetworkPolicy()
        budget = FakeStorageBudget()
        notifications = FakeNotificationSink()
        store = FakeDestinationStore(destDir)
        config = FakeDownloadConfig()
        engine = FakeEngineRunner()
        attemptLocks = ConcurrentHashMap()
        killedAttempts.clear()
        snapshot = DownloadRepo.installTestEnvironment(
            database = db,
            cacheDir = File(tempRoot, "cache"),
            clock = clock,
            networkPolicy = network,
            processKiller = { _, attempt, _ -> killedAttempts += attempt },
            killRecheckDelayMs = 20L,
        )
    }

    @After
    fun tearDown() {
        DownloadRepo.restoreTestEnvironment(snapshot)
        db.close()
        tempRoot.deleteRecursively()
    }

    private fun newExecutor(retryDelayScaleMs: Long = 1_000L): AttemptExecutor {
        val env = AttemptEnv(
            repo = AndroidTaskRepository,
            config = config,
            clock = clock,
            network = network,
            budget = budget,
            engine = engine,
            store = store,
            notifications = notifications,
            retryDelayScaleMs = retryDelayScaleMs,
        )
        return AttemptExecutor(env, attemptLocks = attemptLocks)
    }

    private fun sampleTask(
        id: String = "task-1",
        url: String = "https://example.com/watch?v=abcdefghijk",
        platform: String = "Web",
        selector: String = "bv*+ba/b",
        quality: String = "1080p",
    ) = DownloadTask(
        id = id,
        url = url,
        title = "Sample Video",
        thumbnail = null,
        platform = platform,
        quality = quality,
        selector = selector,
        audioOnly = false,
    )

    @Test
    fun rapidPauseResumeInterleavingSerializesAttemptsAndProtectsNewAttempt() = runBlocking {
        val task = sampleTask(id = "race-1")
        DownloadRepo.add(listOf(task))
        val executor = newExecutor()

        val attempt1Entered = CountDownLatch(1)
        val attempt1Release = CountDownLatch(1)
        val attempt2Entered = CountDownLatch(1)
        val activeEngineCalls = AtomicInteger(0)
        val maxConcurrentCalls = AtomicInteger(0)

        engine.onExecuteYtDlp = { _, processId, _ ->
            val nowActive = activeEngineCalls.incrementAndGet()
            maxConcurrentCalls.updateAndGet { maxOf(it, nowActive) }
            try {
                if (DownloadRepo.get(task.id)?.attempt == 1) {
                    attempt1Entered.countDown()
                    assertTrue(attempt1Release.await(5, TimeUnit.SECONDS))
                    error("late error from interrupted attempt 1")
                } else {
                    attempt2Entered.countDown()
                    File(DownloadRepo.tempDir(processId!!), "video.mp4").writeBytes(ByteArray(256) { 7 })
                    EngineResult()
                }
            } finally {
                activeEngineCalls.decrementAndGet()
            }
        }

        val claimed1 = DownloadRepo.claimNext()!!
        assertEquals(1, claimed1.attempt)
        val job1 = launch(Dispatchers.IO) { executor.execute(claimed1) }
        assertTrue(attempt1Entered.await(5, TimeUnit.SECONDS))

        DownloadRepo.pause(task.id)
        DownloadRepo.resume(task.id)
        val claimed2 = DownloadRepo.claimNext()!!
        assertEquals(2, claimed2.attempt)
        val job2 = launch(Dispatchers.IO) { executor.execute(claimed2) }

        // Ждём дольше killRecheckDelayMs, чтобы убедиться: отложенный kill попытки 1 не трогает попытку 2,
        // а попытка 2 не заходит в движок, пока попытка 1 держит замок.
        kotlinx.coroutines.delay(50)
        assertEquals(1L, attempt2Entered.count)

        attempt1Release.countDown()
        assertTrue(attempt2Entered.await(5, TimeUnit.SECONDS))
        job1.join()
        job2.join()

        val finalTask = DownloadRepo.get(task.id)!!
        assertEquals(Status.DONE, finalTask.status)
        assertEquals(2, finalTask.attempt)
        assertEquals(1, maxConcurrentCalls.get())
        assertTrue(killedAttempts.isNotEmpty())
        assertTrue(killedAttempts.all { it == 1 })
        assertEquals(1, notifications.doneEvents.size)
        assertTrue(notifications.doneEvents.single().ok)
        assertEquals(0, budget.activeReservationCount())
    }

    @Test
    fun cancelDuringSavingDeletesPartialDestinationAndNeverMarksDone() = runBlocking {
        val task = sampleTask(id = "cancel-save")
        DownloadRepo.add(listOf(task))
        val executor = newExecutor()

        val enteredSaving = CountDownLatch(1)
        val releaseSaving = CountDownLatch(1)
        var capturedDest: File? = null

        engine.onExecuteYtDlp = { _, processId, _ ->
            File(DownloadRepo.tempDir(processId!!), "video.mp4").writeBytes(ByteArray(1024) { 3 })
            EngineResult()
        }
        store.onBeforeCopy = { dest ->
            capturedDest = dest
            enteredSaving.countDown()
            assertTrue(releaseSaving.await(5, TimeUnit.SECONDS))
        }

        val claimed = DownloadRepo.claimNext()!!
        val job = launch(Dispatchers.IO) { executor.execute(claimed) }
        assertTrue(enteredSaving.await(5, TimeUnit.SECONDS))

        val midSave = DownloadRepo.get(task.id)!!
        assertEquals(Stage.SAVING, midSave.stage)
        assertEquals(capturedDest!!.absolutePath, midSave.pendingDest)

        DownloadRepo.cancel(task.id)
        releaseSaving.countDown()
        job.join()

        val finalTask = DownloadRepo.get(task.id)!!
        assertEquals(Status.CANCELED, finalTask.status)
        assertFalse(capturedDest!!.exists())
        assertFalse(DownloadRepo.tempDir(task.id).exists())
        assertTrue(notifications.doneEvents.none { it.ok })
        assertEquals(0, budget.activeReservationCount())
    }

    @Test
    fun pauseDuringSavingIsIgnoredAndCompletesCleanly() = runBlocking {
        val task = sampleTask(id = "pause-save")
        DownloadRepo.add(listOf(task))
        val executor = newExecutor()

        val enteredSaving = CountDownLatch(1)
        val releaseSaving = CountDownLatch(1)
        var capturedDest: File? = null

        engine.onExecuteYtDlp = { _, processId, _ ->
            File(DownloadRepo.tempDir(processId!!), "video.mp4").writeBytes(ByteArray(512) { 5 })
            EngineResult()
        }
        store.onBeforeCopy = { dest ->
            capturedDest = dest
            enteredSaving.countDown()
            assertTrue(releaseSaving.await(5, TimeUnit.SECONDS))
        }

        val claimed = DownloadRepo.claimNext()!!
        val job = launch(Dispatchers.IO) { executor.execute(claimed) }
        assertTrue(enteredSaving.await(5, TimeUnit.SECONDS))

        DownloadRepo.pause(task.id)
        assertEquals(Status.RUNNING, DownloadRepo.get(task.id)!!.status)
        releaseSaving.countDown()
        job.join()

        val finalTask = DownloadRepo.get(task.id)!!
        assertEquals(Status.DONE, finalTask.status)
        assertTrue(capturedDest!!.exists())
        assertEquals(1, notifications.doneEvents.size)
        assertTrue(notifications.doneEvents.single().ok)
        assertEquals(0, budget.activeReservationCount())
    }

    @Test
    fun pauseDuringNetworkRetryBackoffWakesImmediately() = runBlocking {
        val task = sampleTask(id = "retry-backoff")
        DownloadRepo.add(listOf(task))
        val executor = newExecutor(retryDelayScaleMs = 2_000L)

        engine.onExecuteYtDlp = { _, _, _ ->
            error("ERROR: Unable to download webpage: Connection timed out")
        }

        val claimed = DownloadRepo.claimNext()!!
        val startNs = System.nanoTime()
        val job = launch(Dispatchers.IO) { executor.execute(claimed) }

        withTimeout(2_000) {
            DownloadRepo.tasks.first { list ->
                val cur = list.find { it.id == task.id }
                cur?.status == Status.RUNNING && cur.stage == Stage.WAITING
            }
        }
        DownloadRepo.pause(task.id)
        withTimeout(1_500) { job.join() }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)

        assertTrue("ожидали мгновенного пробуждения, заняло $elapsedMs мс", elapsedMs < 1_500L)
        assertEquals(1, engine.ytDlpCallCount.get())
        assertEquals(Status.PAUSED, DownloadRepo.get(task.id)!!.status)
        assertEquals(0, budget.activeReservationCount())
    }

    private fun mediaInfoWithHeights(url: String, vararg heights: Int) = MediaInfo(
        url = url,
        title = "Sample Video",
        uploader = null,
        thumbnail = null,
        duration = 120,
        views = 0,
        uploadDate = null,
        platform = "Web",
        isLive = false,
        isPlaylist = false,
        entries = emptyList(),
        formats = heights.mapIndexed { idx, h -> VideoFormat(h, 30, "avc1", "none", "mp4", (heights.size - idx) * 1000L) },
        audioSize = 500,
    )

    @Test
    fun formatUnavailableDowngradesToNearestLowerHeightOrPauses() = runBlocking {
        val downgradeTask = sampleTask(id = "fmt-down", selector = "bv[height<=1080]+ba", quality = "1080p")
        DownloadRepo.add(listOf(downgradeTask))
        val executor = newExecutor()

        engine.onFetchMediaInfo = { url -> mediaInfoWithHeights(url, 2160, 720, 480) }
        engine.onExecuteYtDlp = { req, processId, _ ->
            val cmd = req.buildCommand()
            val sel = cmd[cmd.indexOf("-f") + 1]
            if ("height<=1080" in sel) error("ERROR: Requested format is not available")
            assertTrue(sel, "height=720" in sel)
            File(DownloadRepo.tempDir(processId!!), "video.mp4").writeBytes(ByteArray(300) { 1 })
            EngineResult()
        }

        executor.execute(DownloadRepo.claimNext()!!)
        val downgraded = DownloadRepo.get(downgradeTask.id)!!
        assertEquals(Status.DONE, downgraded.status)
        assertEquals("720p", downgraded.quality)

        // Вариант B: доступны только более высокие разрешения (1080, 2160), а allowBestFallback = false -> PAUSED с выбором
        val pauseTask = sampleTask(id = "fmt-pause", selector = "bv[height<=480]+ba", quality = "480p")
            .copy(allowBestFallback = false)
        DownloadRepo.add(listOf(pauseTask))
        engine.ytDlpCallCount.set(0)
        engine.onFetchMediaInfo = { url -> mediaInfoWithHeights(url, 2160, 1080) }
        engine.onExecuteYtDlp = { _, _, _ -> error("ERROR: Requested format is not available") }

        executor.execute(DownloadRepo.claimNext()!!)
        val paused = DownloadRepo.get(pauseTask.id)!!
        assertEquals(Status.PAUSED, paused.status)
        assertEquals(listOf(2160, 1080), paused.availableHeights)
        assertEquals(1, engine.ytDlpCallCount.get())
    }

    @Test
    fun aria2cFailureFallsBackToNativeAndYoutube403RotatesClient() = runBlocking {
        engine.aria2Ready = true
        engine.jsRuntime = null
        config.downloader = "auto"
        config.lastUpdate = clock.nowMs()
        config.ytClient = ""
        val clients = Engine.ytClientOrder("")

        val task = sampleTask(
            id = "yt-fallback",
            url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            platform = "YouTube",
        )
        DownloadRepo.add(listOf(task))
        val executor = newExecutor()

        var step = 0
        engine.onExecuteYtDlp = { req, processId, _ ->
            val cmd = req.buildCommand()
            step++
            when (step) {
                1 -> {
                    assertTrue(cmd.contains("libaria2c.so"))
                    error("ERROR: aria2c exited with code 1")
                }
                2 -> {
                    assertFalse(cmd.contains("libaria2c.so"))
                    error("ERROR: HTTP Error 403: Forbidden")
                }
                else -> {
                    val argsIdx = cmd.indexOf("--extractor-args")
                    assertTrue(cmd[argsIdx + 1].contains("player_client=${clients[1]}"))
                    File(DownloadRepo.tempDir(processId!!), "video.mp4").writeBytes(ByteArray(200) { 2 })
                    EngineResult()
                }
            }
        }

        executor.execute(DownloadRepo.claimNext()!!)
        assertEquals(3, step)
        assertEquals(Status.DONE, DownloadRepo.get(task.id)!!.status)
        assertEquals(clients[1], config.ytClient)
    }

    @Test
    fun queueRunnerWaitsForWifiAndWakesImmediatelyWhenPolicyChanges() = runBlocking {
        val mobile = NetworkGate.Net(connected = true, unmetered = false, validated = true)
        network.setNet(mobile)
        network.setWifiOnly(true)

        val task = sampleTask(id = "wifi-wait").copy(allowMetered = false)
        DownloadRepo.add(listOf(task))
        val executor = newExecutor()

        engine.onExecuteYtDlp = { _, processId, _ ->
            File(DownloadRepo.tempDir(processId!!), "video.mp4").writeBytes(ByteArray(128) { 4 })
            EngineResult()
        }

        var parked = false
        val runner = QueueRunner(
            stopped = { false },
            claim = { filter -> DownloadRepo.claimNext(filter) },
            start = { claimed -> executor.execute(claimed) },
            park = { parked = true },
            network = network,
            repo = AndroidTaskRepository,
            sdkInt = 34,
            recheckMs = 60_000L,
        )

        val runnerJob = launch(Dispatchers.IO) { runner.run() }
        withTimeout(2_000) {
            DownloadRepo.tasks.first { list -> list.find { it.id == task.id }?.wait == Wait.WAIT_WIFI }
        }

        val startNs = System.nanoTime()
        network.setWifiOnly(false)
        withTimeout(2_000) { runnerJob.join() }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)

        assertTrue("QueueRunner должен проснуться мгновенно, заняло $elapsedMs мс", elapsedMs < 2_000L)
        assertFalse(parked)
        assertEquals(Status.DONE, DownloadRepo.get(task.id)!!.status)
    }

    @Test
    fun storageBudgetExhaustionBlocksSecondParallelTaskAndReleasesAfterCompletion() = runBlocking {
        budget.freeByVolume["cache"] = 600L * 1024 * 1024
        val size100Mb = 100L * 1024 * 1024
        val t1 = sampleTask(id = "budget-1").copy(expectedSize = size100Mb)
        val t2 = sampleTask(id = "budget-2", url = "https://example.com/2").copy(expectedSize = size100Mb)
        DownloadRepo.add(listOf(t1, t2))
        val executor = newExecutor()

        val t1Running = CountDownLatch(1)
        val t1Release = CountDownLatch(1)
        engine.onExecuteYtDlp = { _, processId, _ ->
            if (processId == t1.id) {
                t1Running.countDown()
                assertTrue(t1Release.await(5, TimeUnit.SECONDS))
            }
            File(DownloadRepo.tempDir(processId!!), "video.mp4").writeBytes(ByteArray(64) { 9 })
            EngineResult()
        }

        val job1 = launch(Dispatchers.IO) { executor.execute(DownloadRepo.claimNext()!!) }
        assertTrue(t1Running.await(5, TimeUnit.SECONDS))

        // Второй задаче не хватает бюджета кэша (410 МБ > 190 МБ), она сразу падает с ошибкой места, не запуская yt-dlp.
        executor.execute(DownloadRepo.claimNext()!!)
        assertEquals(Status.ERROR, DownloadRepo.get(t2.id)!!.status)
        assertEquals(str(R.string.audit_space_required), DownloadRepo.get(t2.id)!!.message)

        t1Release.countDown()
        job1.join()
        assertEquals(Status.DONE, DownloadRepo.get(t1.id)!!.status)
        assertEquals(0, budget.activeReservationCount())

        // После освобождения бюджета повторный запуск второй задачи проходит успешно.
        DownloadRepo.resume(t2.id)
        executor.execute(DownloadRepo.claimNext()!!)
        assertEquals(Status.DONE, DownloadRepo.get(t2.id)!!.status)
        assertEquals(0, budget.activeReservationCount())
    }
}

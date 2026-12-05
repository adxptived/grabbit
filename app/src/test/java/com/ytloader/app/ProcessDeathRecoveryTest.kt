package com.ytloader.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.ytloader.app.data.QueueDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProcessDeathRecoveryTest {

    private lateinit var ctx: Context
    private lateinit var tempRoot: File
    private lateinit var destDir: File
    private lateinit var dbFile: File
    private lateinit var db: QueueDatabase
    private lateinit var snapshot: DownloadRepo.TestEnvSnapshot
    private lateinit var clock: FakeClock
    private lateinit var network: FakeNetworkPolicy
    private lateinit var budget: FakeStorageBudget
    private lateinit var notifications: FakeNotificationSink
    private lateinit var store: FakeDestinationStore
    private lateinit var config: FakeDownloadConfig
    private lateinit var engine: FakeEngineRunner

    @Before
    fun setUp() = runBlocking {
        DownloadRepo.loaded.first { it }
        ctx = ApplicationProvider.getApplicationContext()
        tempRoot = Files.createTempDirectory("recovery-test-").toFile()
        destDir = File(tempRoot, "dest").apply { mkdirs() }
        dbFile = File(tempRoot, "queue.db")
        db = openDb()
        clock = FakeClock()
        network = FakeNetworkPolicy()
        budget = FakeStorageBudget()
        notifications = FakeNotificationSink()
        store = FakeDestinationStore(destDir)
        config = FakeDownloadConfig()
        engine = FakeEngineRunner()
        snapshot = DownloadRepo.installTestEnvironment(
            database = db,
            cacheDir = File(tempRoot, "cache"),
            clock = clock,
            networkPolicy = network,
        )
    }

    @After
    fun tearDown() {
        DownloadRepo.restoreTestEnvironment(snapshot)
        if (db.isOpen) db.close()
        tempRoot.deleteRecursively()
    }

    private fun openDb(): QueueDatabase =
        Room.databaseBuilder(ctx, QueueDatabase::class.java, dbFile.absolutePath)
            .allowMainThreadQueries()
            .build()

    private fun newExecutor(): AttemptExecutor {
        val env = AttemptEnv(
            repo = AndroidTaskRepository,
            config = config,
            clock = clock,
            network = network,
            budget = budget,
            engine = engine,
            store = store,
            notifications = notifications,
        )
        return AttemptExecutor(env, attemptLocks = ConcurrentHashMap())
    }

    private fun restartProcess(deleteDestination: (String) -> Boolean = store::deleteDestination): List<DownloadTask> {
        db.close()
        db = openDb()
        return DownloadRepo.simulateProcessRestart(db, deleteDestination)
    }

    private fun sampleTask(id: String, startAt: Long = 0L) = DownloadTask(
        id = id,
        url = "https://example.com/v/$id",
        title = "Task $id",
        thumbnail = null,
        platform = "Web",
        quality = "720p",
        selector = "bv*+ba/b",
        audioOnly = false,
        startAt = startAt,
    )

    @Test
    fun processDeathDuringVideoDownloadRecoversAndResumesWithIncrementedAttempt() = runBlocking {
        val task = sampleTask("death-video")
        DownloadRepo.add(listOf(task))
        val attempt1 = DownloadRepo.claimNext()!!
        assertEquals(1, attempt1.attempt)
        assertTrue(DownloadRepo.flush())

        val recovered = restartProcess().single()
        assertEquals(Status.PAUSED, recovered.status)
        assertTrue(recovered.interruptedResume)
        assertEquals(1, recovered.attempt)
        assertEquals(1, db.queue().attempts(task.id).size)

        assertEquals(1, DownloadRepo.resumeInterrupted())
        val attempt2 = DownloadRepo.claimNext()!!
        assertEquals(2, attempt2.attempt)

        engine.onExecuteYtDlp = { _, processId, _ ->
            File(DownloadRepo.tempDir(processId!!), "video.mp4").writeBytes(ByteArray(512) { 1 })
            EngineResult()
        }
        newExecutor().execute(attempt2)

        assertEquals(Status.DONE, DownloadRepo.get(task.id)!!.status)
        val attempts = db.queue().attempts(task.id)
        assertEquals(2, attempts.size)
        assertEquals("DONE", attempts.last().status)
    }

    @Test
    fun processDeathDuringSavingCleansOrphanPendingDestAndResumesWithoutRedownloading() = runBlocking {
        val task = sampleTask("death-saving")
        DownloadRepo.add(listOf(task))
        val claimed1 = DownloadRepo.claimNext()!!

        val dir = DownloadRepo.tempDir(task.id).apply { mkdirs() }
        val readyFile = File(dir, "ready.mp4").apply { writeBytes(ByteArray(2048) { 4 }) }
        val orphanDest = File(destDir, "orphan-partial.mp4").apply { writeBytes(ByteArray(128) { 2 }) }
        assertTrue(DownloadRepo.transition(task.id, claimed1.attempt) {
            it.copy(
                stage = Stage.SAVING,
                savingSource = readyFile.absolutePath,
                pendingDest = orphanDest.absolutePath,
            )
        })
        assertTrue(DownloadRepo.flush())

        val recovered = restartProcess().single()
        assertFalse("незавершённый файл должен быть удалён при восстановлении", orphanDest.exists())
        assertTrue("готовый исходник во временной папке должен сохраниться", readyFile.exists())
        assertNull(recovered.pendingDest)
        assertEquals(readyFile.absolutePath, recovered.savingSource)
        assertEquals(Status.PAUSED, recovered.status)
        assertTrue(recovered.interruptedResume)

        assertEquals(1, DownloadRepo.resumeInterrupted())
        val claimed2 = DownloadRepo.claimNext()!!
        newExecutor().execute(claimed2)

        assertEquals(0, engine.ytDlpCallCount.get())
        val done = DownloadRepo.get(task.id)!!
        assertEquals(Status.DONE, done.status)
        assertNotNull(done.savedPath)
        assertTrue(File(done.savedPath!!).exists())
        assertFalse(dir.exists())
        assertEquals(1, notifications.doneEvents.size)
        assertTrue(notifications.doneEvents.single().ok)
    }

    @Test
    fun processDeathWithInaccessiblePendingDestRetainsUriAndRetriesOnNextAttempt() = runBlocking {
        val task = sampleTask("death-inaccessible")
        DownloadRepo.add(listOf(task))
        val claimed1 = DownloadRepo.claimNext()!!
        val orphan = File(destDir, "locked.mp4").apply { writeBytes(ByteArray(64)) }
        assertTrue(DownloadRepo.transition(task.id, claimed1.attempt) {
            it.copy(stage = Stage.SAVING, pendingDest = orphan.absolutePath)
        })
        assertTrue(DownloadRepo.flush())

        val recovered = restartProcess(deleteDestination = { false }).single()
        assertEquals(orphan.absolutePath, recovered.pendingDest)
        assertTrue(orphan.exists())

        assertEquals(1, DownloadRepo.resumeInterrupted())
        val claimed2 = DownloadRepo.claimNext()!!
        engine.onExecuteYtDlp = { _, processId, _ ->
            File(DownloadRepo.tempDir(processId!!), "fresh.mp4").writeBytes(ByteArray(256) { 6 })
            EngineResult()
        }
        newExecutor().execute(claimed2)

        assertFalse("повторная попытка должна убрать прежний остаток перед загрузкой", orphan.exists())
        assertEquals(Status.DONE, DownloadRepo.get(task.id)!!.status)
    }

    @Test
    fun processDeathWithOverdueScheduleAndFakeClockFiresWhenDue() {
        val baseNow = clock.nowMs()
        val scheduled = sampleTask("death-sched", startAt = baseNow + 60_000L)
        DownloadRepo.add(listOf(scheduled))
        assertTrue(DownloadRepo.flush())

        assertEquals(1, restartProcess().size)

        clock.advance(10_000L)
        val startedEarly = mutableListOf<String>()
        Scheduler.fire(
            ctx,
            scheduledOnly = true,
            clock = clock,
            notifications = notifications,
            starter = { startedEarly += "started" },
        )
        assertTrue(startedEarly.isEmpty())
        assertNull(DownloadRepo.claimNext())

        clock.advance(55_000L)
        val startedDue = mutableListOf<String>()
        Scheduler.fire(
            ctx,
            scheduledOnly = true,
            clock = clock,
            notifications = notifications,
            starter = { startedDue += "started" },
        )
        assertEquals(listOf("started"), startedDue)
        assertEquals(scheduled.id, DownloadRepo.claimNext()?.id)
    }

    @Test
    fun processDeathNeverResurrectsCanceledTask() {
        val task = sampleTask("death-canceled").copy(status = Status.CANCELED, interruptedResume = true)
        DownloadRepo.add(listOf(task))
        assertTrue(DownloadRepo.flush())

        val recovered = restartProcess().single()
        assertEquals(Status.CANCELED, recovered.status)
        assertFalse(recovered.interruptedResume)
        assertEquals(0, DownloadRepo.resumeInterrupted())
    }
}

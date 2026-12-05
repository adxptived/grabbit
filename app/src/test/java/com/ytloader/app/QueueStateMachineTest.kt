package com.ytloader.app

import com.ytloader.app.YtErrors.Fix
import com.ytloader.app.ui.CookiesExport
import com.ytloader.app.ui.ThumbPlan
import com.ytloader.app.ui.ThumbPlan.Act
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class QueueStateMachineTest {

    @Test fun normalizedDedupSkipsSameKeyButNotQualityOrExplicitRepeat() {
        val first = taskS59("dedup-first").copy(url = "HTTPS://EXAMPLE.COM:443/movie#player")
        val same = first.copy(id = "dedup-same", url = "https://example.com/movie")
        val quality = same.copy(id = "dedup-quality", quality = "480p", selector = "bv[height<=480]+ba")
        assertEquals(listOf(same), DownloadRepo.deduplicate(listOf(first), listOf(same)).skipped)
        assertEquals(listOf(quality), DownloadRepo.deduplicate(listOf(first), listOf(quality)).added)
        assertEquals(listOf(same), DownloadRepo.deduplicate(listOf(first), listOf(same), allowDuplicate = true).added)
        assertEquals(1, DownloadRepo.deduplicate(emptyList(), listOf(first, same)).added.size)
        assertEquals(1, DownloadRepo.deduplicate(listOf(first.copy(status = Status.PAUSED)), listOf(same)).skipped.size)
        assertEquals(1, DownloadRepo.deduplicate(listOf(first.copy(status = Status.DONE)), listOf(same)).added.size)
        assertNotEquals(DownloadRepo.duplicateKey(same), DownloadRepo.duplicateKey(same.copy(section = "*10-20")))
        assertNotEquals(DownloadRepo.duplicateKey(same), DownloadRepo.duplicateKey(same.copy(audioOnly = true)))
        assertNotEquals(DownloadRepo.duplicateKey(same), DownloadRepo.duplicateKey(same.copy(job = "text")))
    }

    @Test fun concurrentRepositoryAddsAreAtomic() {
        val first = taskS59("dedup-concurrent-a")
        val second = first.copy(id = "dedup-concurrent-b")
        val pool = Executors.newFixedThreadPool(2)
        val start = java.util.concurrent.CountDownLatch(1)
        try {
            val results = listOf(first, second).map { t ->
                pool.submit<DownloadRepo.AddResult> { start.await(); DownloadRepo.add(listOf(t)) }
            }
            start.countDown()
            assertEquals(1, results.sumOf { it.get().added.size })
            assertEquals(1, results.sumOf { it.get().skipped.size })
            assertEquals(1, DownloadRepo.add(listOf(second.copy(id = "dedup-concurrent-c")), allowDuplicate = true).added.size)
        } finally {
            pool.shutdownNow()
            listOf(first.id, second.id, "dedup-concurrent-c").forEach(DownloadRepo::remove)
        }
    }

    @Test fun cookiesAreRetainedUntilCompletionCancellationOrRemoval() {
        Status.entries.forEach { status ->
            assertEquals(status != Status.DONE && status != Status.CANCELED, DownloadRepo.retainCookie(status))
        }
        assertFalse(DownloadRepo.retainCookie(null))
    }

    @Test fun cookieSaveCreatesCacheDirectoryAndReplacesAtomically() {
        val id = "phase1b-cookie-dir/cookie"
        val file = DownloadRepo.cookieFile(id)
        try {
            assertTrue(DownloadRepo.saveCookie(id, " session=first "))
            assertEquals("session=first", DownloadRepo.cookieHeader(id))
            assertTrue(DownloadRepo.saveCookie(id, "session=second"))
            assertEquals("session=second", DownloadRepo.cookieHeader(id))
            val temp = File(file.parentFile, "${file.name}.tmp")
            assertFalse(temp.exists())
            temp.mkdirs() // имитируем отказ атомарной записи
            assertFalse(DownloadRepo.saveCookie(id, "session=lost"))
            assertEquals("session=second", DownloadRepo.cookieHeader(id))
        } finally { file.parentFile!!.deleteRecursively() }
    }

    @Test fun resultValidationRejectsMissingDirectoryAndZeroBytes() {
        val dir = Files.createTempDirectory("result-validation").toFile()
        try {
            val result = File(dir, "result.mp4")
            assertFalse(DownloadService.validResult(result))
            assertFalse(DownloadService.validResult(dir))
            result.writeBytes(byteArrayOf())
            assertFalse(DownloadService.validResult(result))
            result.writeBytes(byteArrayOf(1))
            assertTrue(DownloadService.validResult(result))
        } finally { dir.deleteRecursively() }
    }

    @Test fun parallelAttemptsShareSpaceBudgetAndReleaseReservations() {
        val a = "budget-a"
        val b = "budget-b"
        val request = SpaceBudget.Request("cache", 60, 100)
        try {
            assertTrue(SpaceBudget.reserve(a, listOf(request)))
            assertFalse(SpaceBudget.reserve(b, listOf(request)))
            assertTrue(SpaceBudget.reserve(a, listOf(request.copy(bytes = 40))))
            assertTrue(SpaceBudget.reserve(b, listOf(request)))
            SpaceBudget.release(a)
            assertTrue(SpaceBudget.reserve(b, listOf(request.copy(bytes = 100))))
        } finally { SpaceBudget.release(a); SpaceBudget.release(b) }
    }

    @Test fun wrappedNoSpaceFailureDoesNotLookLikeARetryableNetworkError() {
        assertTrue(SpaceBudget.isNoSpace(IOException("copy failed", IOException("ENOSPC (No space left on device)"))))
        assertFalse(SpaceBudget.isNoSpace(IOException("Connection reset")))
    }

    @Test fun destinationSpaceIsCheckedSeparatelyAndSameVolumeRequestsAreSummed() {
        val a = "budget-volumes"
        try {
            assertFalse(SpaceBudget.reserve(a, listOf(
                SpaceBudget.Request("cache", 20, 100), SpaceBudget.Request("sd", 50, 40),
            )))
            assertFalse(SpaceBudget.reserve(a, listOf(
                SpaceBudget.Request("same", 60, 100), SpaceBudget.Request("same", 50, 100),
            )))
            assertTrue(SpaceBudget.reserve(a, emptyList())) // неизвестные тома пропускаем
        } finally { SpaceBudget.release(a) }
    }


    @Test fun staleAttemptsCannotOverwritePauseCancelOrReclaim() {
        val task = taskS59("attempt-guard")
        DownloadRepo.restore(task)
        try {
            val first = DownloadRepo.claimNext { it.id == task.id }!!
            assertEquals(1, first.attempt)
            assertTrue(DownloadRepo.transition(task.id, first.attempt) { it.copy(progress = 25f) })
            DownloadRepo.pause(task.id)
            assertFalse(DownloadRepo.transition(task.id, first.attempt) { it.copy(status = Status.ERROR) })
            DownloadRepo.resume(task.id)
            val second = DownloadRepo.claimNext { it.id == task.id }!!
            assertEquals(2, second.attempt)
            assertFalse(DownloadRepo.transition(task.id, first.attempt) { it.copy(status = Status.DONE) })
            assertEquals(second.attempt, DownloadRepo.fromJson(DownloadRepo.toJson(second))!!.attempt)
            DownloadRepo.cancel(task.id)
            assertFalse(DownloadRepo.transition(task.id, second.attempt) { it.copy(status = Status.DONE) })
            assertEquals(Status.CANCELED, DownloadRepo.get(task.id)!!.status)
        } finally {
            DownloadRepo.remove(task.id)
        }
    }

    @Test fun claimableCountExcludesBusyBatchesAndFutureTasks() {
        val batch = "claimable-batch"
        val running = taskS59("claimable-running", Status.RUNNING).copy(sequentialBatch = batch)
        val queued = taskS59("claimable-blocked").copy(sequentialBatch = batch)
        val future = taskS59("claimable-future").copy(startAt = System.currentTimeMillis() + 60_000)
        val free = taskS59("claimable-free")
        val tasks = listOf(running, queued, future, free)
        val ids = tasks.map { it.id }.toSet()
        tasks.forEach(DownloadRepo::restore)
        try {
            assertEquals(1, DownloadRepo.claimableNowCount { it.id in ids })
            assertEquals(free.id, DownloadRepo.claimNext { it.id in ids }!!.id)
            assertEquals(0, DownloadRepo.claimableNowCount { it.id in ids })
            DownloadRepo.update(running.id) { it.copy(status = Status.DONE) }
            assertEquals(1, DownloadRepo.claimableNowCount { it.id in ids })
            assertEquals(queued.id, DownloadRepo.claimNext { it.id in ids }!!.id)
        } finally {
            ids.forEach(DownloadRepo::remove)
        }
    }

    @Test fun legacyJsonDefaultsNewStateFields() {
        val task = DownloadRepo.fromJson(JSONObject("""{"url":"https://example.com/old","status":"QUEUED"}"""))!!
        assertEquals(0, task.attempt)
        assertNull(task.pendingDest)
        assertNull(task.savingSource)
        assertFalse(task.interruptedResume)
    }

    @Test fun savingRecoveryClearsDestinationAndMarksForResume() {
        val saving = taskS59("saving-recovery", Status.RUNNING).copy(
            stage = Stage.SAVING, attempt = 7, pendingDest = "content://media/external/downloads/42",
            savingSource = "/cache/ready.mp4",
        )
        val restored = DownloadRepo.fromJson(DownloadRepo.toJson(saving))!!
        assertEquals(saving.pendingDest, restored.pendingDest)
        val recovered = DownloadRepo.recover(restored)
        assertEquals(Status.PAUSED, recovered.status)
        assertNull(recovered.pendingDest)
        assertTrue(recovered.interruptedResume)
        assertEquals(7, recovered.attempt)
        assertEquals(saving.savingSource, recovered.savingSource)
        assertTrue(DownloadRepo.fromJson(DownloadRepo.toJson(recovered))!!.interruptedResume)
    }

    @Test fun interruptIncludesSavingAndRetainsReadySource() {
        val task = taskS59("interrupt-saving", Status.RUNNING).copy(
            stage = Stage.SAVING, attempt = 3, savingSource = "/cache/ready.mp4", pendingDest = "/downloads/partial.mp4",
        )
        DownloadRepo.restore(task)
        try {
            DownloadRepo.interrupt(task.id, task.attempt)
            val paused = DownloadRepo.get(task.id)!!
            assertEquals(Status.PAUSED, paused.status)
            assertTrue(paused.interruptedResume)
            assertEquals(task.savingSource, paused.savingSource)
            assertFalse(DownloadRepo.transition(task.id, task.attempt) { it.copy(status = Status.DONE) })
            DownloadRepo.resumeInterrupted()
            assertEquals(Status.QUEUED, DownloadRepo.get(task.id)!!.status)
            assertFalse(DownloadRepo.get(task.id)!!.interruptedResume)
        } finally {
            DownloadRepo.remove(task.id)
        }
    }

    @Test fun canceledInterruptionIsNotResurrectedOnRecovery() {
        val canceled = taskS59("canceled-recovery", Status.CANCELED).copy(interruptedResume = true)
        val recovered = DownloadRepo.recover(canceled)
        assertEquals(Status.CANCELED, recovered.status)
        assertFalse(recovered.interruptedResume)
    }

    @Test
    @Config(sdk = [28])
    fun cancelSavingDeletesPartiallyCopiedLegacyDestination() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        Prefs.init(ctx)
        val oldTree = Prefs.treeUri
        Prefs.treeUri = ""
        val source = File.createTempFile("cancel-saving-", ".mp4", ctx.cacheDir)
        var destination: String? = null
        var cancelled = false
        try {
            java.io.RandomAccessFile(source, "rw").use { it.setLength(17L shl 20) }
            try {
                Saver.save(ctx, source, onProgress = { cancelled = true }, isCancelled = { cancelled },
                    onDestination = { dest ->
                        destination = dest
                        assertTrue(File(dest).exists())
                        assertEquals(0L, File(dest).length())
                    })
                fail("Копирование должно быть отменено")
            } catch (_: kotlinx.coroutines.CancellationException) {
                assertTrue(cancelled)
                assertNotNull(destination)
                assertFalse(File(destination!!).exists())
                assertTrue(source.exists())
                assertTrue(Saver.deleteDestination(ctx, destination!!))
            }
        } finally {
            source.delete()
            destination?.let { File(it).delete() }
            Prefs.treeUri = oldTree
        }
    }

    @Test fun jobKinds() {
        assertTrue(taskS515("file").isFileJob)
        assertFalse(taskS515("file").isLocalJob)
        assertTrue(taskS515("subs").isSubsJob && taskS515("text").isSubsJob)
        assertFalse(taskS515("subs").isLocalJob)
        listOf("mp3", "m4a", "trim", "compress").forEach { assertTrue(it, taskS515(it).isLocalJob) }
        assertFalse(taskS515(null).isLocalJob)
        assertEquals(str(R.string.xa_stage_file), taskS515("file").stageTitle)
        assertEquals(str(R.string.xa_stage_subs), taskS515("subs").stageTitle)
        assertEquals(str(R.string.adapter_obrabotka), taskS515("compress", Stage.POSTPROCESS).stageTitle)
        assertEquals(Stage.VIDEO.title, taskS515(null).stageTitle)
    }

    @Test fun filesNeedNetworkLocalJobsDoNot() {
        val none = NetworkGate.Net(connected = false, unmetered = false)
        val mobile = NetworkGate.Net(connected = true, unmetered = false)
        assertFalse("файлу нужна сеть", NetworkGate.allowedFor(taskS515("file"), none, wifiOnly = false))
        assertFalse("и Wi-Fi, если так настроено", NetworkGate.allowedFor(taskS515("file"), mobile, wifiOnly = true))
        assertTrue(NetworkGate.allowedFor(taskS515("file").copy(allowMetered = true), mobile, wifiOnly = true))
        assertFalse(NetworkGate.allowedFor(taskS515("subs"), none, wifiOnly = false))
        assertTrue("сжатие — без сети", NetworkGate.allowedFor(taskS515("compress"), none, wifiOnly = true))
    }

    @Test fun fileTaskPersists() {
        val t = taskS515("file").copy(referer = "https://a.ru/page", userAgent = "UA/1", expectedSize = 4096)
        val back = DownloadRepo.fromJson(DownloadRepo.toJson(t))!!
        assertEquals("file", back.job)
        assertEquals("", back.selector)
        assertEquals("https://a.ru/page", back.referer)
        assertEquals("UA/1", back.userAgent)
        assertEquals(4096L, back.expectedSize)
        assertTrue(back.isFileJob)
    }

    @Test fun taskFieldsPersist() {
        val t = taskS58(allowMetered = true).copy(expectedSize = 123_456_789, actual = "720p · H.264 · AAC", preciseCut = true)
        val back = DownloadRepo.fromJson(DownloadRepo.toJson(t))!!
        assertTrue(back.allowMetered)
        assertEquals(123_456_789, back.expectedSize)
        assertEquals("720p · H.264 · AAC", back.actual)
        assertTrue(back.preciseCut)
    }

    @Test fun cacheEntryIds() {
        assertEquals("abc", DownloadRepo.idOfCacheEntry("abc.path"))
        assertEquals("abc", DownloadRepo.idOfCacheEntry("abc.fmt"))
        assertEquals("abc", DownloadRepo.idOfCacheEntry("abc"))
    }

    // ---------- D12: место ----------
    @Test fun requiredSpaceRules() {
        val mb = 1024L * 1024
        assertEquals(200 * mb, DownloadService.requiredSpace(0))
        assertEquals((1000 * mb * 2.1).toLong() + 200 * mb, DownloadService.requiredSpace(1000 * mb))
        // докачка: уже скачанное не считаем повторно, но запас 200 МБ остаётся
        assertEquals(200 * mb, DownloadService.requiredSpace(100 * mb, alreadyHave = 10_000 * mb))
        val prefix = str(R.string.xb_no_space, "", "").substringBefore(':')
        assertTrue(DownloadService.noSpaceText(3000 * mb, 100 * mb).startsWith(prefix))
    }

    // ---------- D13: что скачалось на самом деле ----------
    @Test fun actualAndDoneMessage() {
        assertEquals("1080p · H.264 · AAC", DownloadService.actualText("1080|avc1.640028|mp4a.40.2", audioOnly = false))
        assertEquals("Opus", DownloadService.actualText("NA|none|opus", audioOnly = true))
        assertEquals("720p · VP9 · Opus", DownloadService.actualText("720|vp09.00.31.08|opus", false))
        assertNull(DownloadService.actualText("", false))
        val fallback = taskS58().copy(quality = "1080p" + str(R.string.xb_quality_fallback))
        assertEquals(str(R.string.adapter_gotovo) + str(R.string.xb_no_quality_suffix, "720p"),
            DownloadService.doneMessage(fallback, "720p · H.264 · AAC"))
        assertEquals(str(R.string.adapter_gotovo) + str(R.string.xb_no_subs_suffix),
            DownloadService.doneMessage(taskS58().copy(noSubs = true), "720p"))
        assertEquals(str(R.string.adapter_gotovo), DownloadService.doneMessage(taskS58(), null))
    }

    @Test fun waitAndUserAgentSurviveSave() {
        val t = taskS59("json-" + System.nanoTime()).copy(wait = Wait.WAIT_WIFI, userAgent = "Mozilla/5.0 Test")
        val back = DownloadRepo.fromJson(DownloadRepo.toJson(t))!!
        assertEquals(Wait.WAIT_WIFI, back.wait)
        assertEquals("Mozilla/5.0 Test", back.userAgent)
        // старые записи без поля — обычная очередь
        val old = DownloadRepo.toJson(t).apply { remove("wait"); remove("userAgent") }
        assertEquals(Wait.QUEUE, DownloadRepo.fromJson(old)!!.wait)
        assertNull(DownloadRepo.fromJson(old)!!.userAgent)
    }

    @Test fun requeueStoresWaitAndResumeClearsIt() {
        val a = taskS59("w-" + System.nanoTime())
        DownloadRepo.add(listOf(a))
        try {
            DownloadRepo.claimNext { it.id == a.id }
            DownloadRepo.requeue(a.id, "Жду Wi-Fi", Wait.WAIT_WIFI)
            assertEquals(Wait.WAIT_WIFI, DownloadRepo.get(a.id)?.wait)
            DownloadRepo.allowMobile(a.id)
            assertEquals(Wait.QUEUE, DownloadRepo.get(a.id)?.wait)
            assertTrue(DownloadRepo.get(a.id)!!.allowMetered)
        } finally {
            DownloadRepo.remove(a.id)
        }
    }

    // ---------- D14: ссылки из встроенного браузера ----------
    @Test fun claimNextPrefersBrowserLinks() {
        val plain = taskS59("p-" + System.nanoTime())
        val fromPage = taskS59("b-" + System.nanoTime(), referer = "https://site.example/page")
        DownloadRepo.add(listOf(plain, fromPage))
        try {
            val ids = setOf(plain.id, fromPage.id)
            assertEquals(fromPage.id, DownloadRepo.claimNext { it.id in ids }?.id)
            assertEquals(plain.id, DownloadRepo.claimNext { it.id in ids }?.id)
        } finally {
            DownloadRepo.remove(plain.id); DownloadRepo.remove(fromPage.id)
        }
    }

    @Test fun sequentialBatchTakesOnlyOneSlot() {
        val batch = "batch-" + System.nanoTime()
        val first = taskS59("$batch-1").copy(sequentialBatch = batch)
        val second = taskS59("$batch-2").copy(sequentialBatch = batch)
        val independent = taskS59("$batch-other")
        val ids = setOf(first.id, second.id, independent.id)
        DownloadRepo.add(listOf(first, second, independent))
        try {
            assertEquals(batch, DownloadRepo.fromJson(DownloadRepo.toJson(first))?.sequentialBatch)
            assertEquals(first.id, DownloadRepo.claimNext { it.id in ids }?.id)
            assertEquals(independent.id, DownloadRepo.claimNext { it.id in ids }?.id)
            assertNull(DownloadRepo.claimNext { it.id in ids })
            DownloadRepo.update(first.id) { it.copy(status = Status.DONE) }
            assertEquals(second.id, DownloadRepo.claimNext { it.id in ids }?.id)
        } finally {
            ids.forEach(DownloadRepo::remove)
        }
    }

    @Test fun cookieFilesBelongToTask() {
        assertEquals("abc", DownloadRepo.idOfCacheEntry("abc.cookie"))
        assertEquals("abc", DownloadRepo.idOfCacheEntry("abc.fmt"))
        assertEquals("abc", DownloadRepo.idOfCacheEntry("abc"))
    }

    // ---------- Прогресс по реальным размерам ----------
    @Test fun overallProgressUsesRealSizes() {
        val sizes = longArrayOf(300, 100)   // видео 75%, звук 25%
        assertEquals(37.5f, DownloadService.overallProgress(2, 1, 50f, sizes), 0.01f)
        assertEquals(75f, DownloadService.overallProgress(2, 2, 0f, sizes), 0.01f)
        assertEquals(87.5f, DownloadService.overallProgress(2, 2, 50f, sizes), 0.01f)
        assertEquals(100f, DownloadService.overallProgress(2, 2, 100f, sizes), 0.01f)
        // размеры неизвестны — прежние 90/10
        assertEquals(45f, DownloadService.overallProgress(2, 1, 50f, LongArray(2)), 0.01f)
        assertEquals(95f, DownloadService.overallProgress(2, 2, 50f, longArrayOf(300, 0)), 0.01f)
        // одна часть — как есть
        assertEquals(42f, DownloadService.overallProgress(1, 1, 42f, LongArray(2)), 0.01f)
    }

    @Test fun savingShowsCopyProgressAndMixedStagesHaveNoCombinedPercentage() {
        val download = taskS59("download", Status.RUNNING).copy(stage = Stage.VIDEO, progress = 63f)
        val saving = taskS59("saving", Status.RUNNING).copy(stage = Stage.SAVING, progress = 99f, partProgress = 24f)
        assertEquals(24f, DownloadService.summaryProgress(listOf(saving)))
        assertEquals(63f, DownloadService.summaryProgress(listOf(download)))
        assertNull(DownloadService.summaryProgress(listOf(download, saving)))
    }

    @Test fun trimKeepsQueueAndDropsOldestFinished() {
        val queued = (0 until 10).map { taskStability("q$it", Status.QUEUED, created = it.toLong()) }
        val paused = listOf(taskStability("p", Status.PAUSED, created = 1))
        val done = (0 until 300).map { taskStability("d$it", Status.DONE, created = 100L + it, finished = 1000L + it) }
        val list = queued + paused + done
        val trimmed = DownloadRepo.trimForSave(list, max = 300)
        assertEquals(300, trimmed.size)
        assertTrue(trimmed.containsAll(queued))
        assertTrue(trimmed.contains(paused.single()))
        // убраны 11 самых старых готовых — по времени завершения
        assertFalse(trimmed.any { it.id in (0 until 11).map { i -> "d$i" } })
        assertTrue(trimmed.any { it.id == "d11" })
        // порядок сохраняется
        assertEquals(list.filter { it in trimmed }, trimmed)
        // меньше лимита — без изменений
        assertEquals(queued, DownloadRepo.trimForSave(queued, max = 300))
    }

    @Test fun trimNeverDropsActiveEvenOverLimit() {
        val active = (0 until 5).map { taskStability("a$it", Status.QUEUED, created = it.toLong()) }
        assertEquals(active, DownloadRepo.trimForSave(active, max = 2))
    }

    // ---------- Очередь: переходы состояний ----------
    @Test fun queueStateMachine() {
        val a = taskStability("sm-a-" + System.nanoTime(), Status.QUEUED, created = 1)
        val b = taskStability("sm-b-" + System.nanoTime(), Status.QUEUED, created = 2).copy(startAt = System.currentTimeMillis() + 3_600_000)
        val c = taskStability("sm-c-" + System.nanoTime(), Status.QUEUED, created = 3).copy(job = "mp3")
        DownloadRepo.add(listOf(a, b, c))
        try {
            // фильтр: без сети берутся только локальные задачи
            assertEquals(c.id, DownloadRepo.claimNext { it.job != null }?.id)
            assertEquals(Status.RUNNING, DownloadRepo.get(c.id)?.status)
            DownloadRepo.update(c.id) { it.copy(status = Status.DONE) }

            val claimed = DownloadRepo.claimNext()
            assertEquals(a.id, claimed?.id)
            assertEquals(Status.RUNNING, DownloadRepo.get(a.id)?.status)
            // запланированная на потом не берётся
            assertNull(DownloadRepo.claimNext())
            assertEquals(Status.QUEUED, DownloadRepo.get(b.id)?.status)

            // нет сети: идущая — обратно в очередь, с причиной
            DownloadRepo.requeue(a.id, "Нет сети")
            assertEquals(Status.QUEUED, DownloadRepo.get(a.id)?.status)
            assertEquals("Нет сети", DownloadRepo.get(a.id)?.message)

            // пауза и продолжение
            DownloadRepo.pause(a.id)
            assertEquals(Status.PAUSED, DownloadRepo.get(a.id)?.status)
            DownloadRepo.requeue(a.id, "x")   // не идёт — не трогаем
            assertEquals(Status.PAUSED, DownloadRepo.get(a.id)?.status)
            DownloadRepo.resume(a.id)
            assertEquals(Status.QUEUED, DownloadRepo.get(a.id)?.status)

            // сохранение файла: пауза не теряет готовый результат
            assertNotNull(DownloadRepo.claimNext())
            DownloadRepo.update(a.id) { it.copy(stage = Stage.SAVING) }
            DownloadRepo.pause(a.id)
            assertEquals(Status.RUNNING, DownloadRepo.get(a.id)?.status)
            DownloadRepo.update(a.id) { it.copy(status = Status.DONE, stage = Stage.FINISHED) }
            DownloadRepo.cancel(a.id)
            assertEquals(Status.DONE, DownloadRepo.get(a.id)?.status)

            // «начать сейчас» — запланированная становится обычной
            DownloadRepo.startNow(b.id)
            assertEquals(b.id, DownloadRepo.claimNext()?.id)
            DownloadRepo.cancel(b.id)
            assertEquals(Status.CANCELED, DownloadRepo.get(b.id)?.status)
        } finally {
            listOf(a, b, c).forEach { DownloadRepo.remove(it.id) }
        }
        assertNull(DownloadRepo.get(a.id))
    }

    // ---------- D1: процессы задачи по /proc ----------
    @Test fun findTaskProcessesInFakeProc() {
        val proc = Files.createTempDirectory("proc").toFile()
        try {
            val taskDir = File(proc, "dl/1b2c3d4e-aaaa")
            val dir = taskDir.absolutePath
            fun p(pid: String, vararg args: String) =
                File(proc, pid).apply { mkdirs(); File(this, "cmdline").writeBytes(args.joinToString("\u0000").toByteArray()) }
            p("101", "python3", "-o", "$dir/%(title)s.%(ext)s")
            p("102", "libaria2c.so", "-c", "--dir", "$dir/", "--out", "v.f137.mp4.part")
            p("103", "libffmpeg.so", "-i", "/other/dir/x.mp4")
            p("104", "python3", "-o", "$dir-other/x")      // другой id с тем же началом
            p("200", "self", dir)                           // своё приложение не трогаем
            File(proc, "self").mkdirs()
            File(proc, "abc").mkdirs()
            val found = TaskProcesses.find(TaskProcesses.marker(taskDir), proc, selfPid = 200).sorted()
            assertEquals(listOf(101, 102), found)
            assertEquals(listOf(101, 102, 104), TaskProcesses.find(dir, proc, selfPid = 200).sorted())
            // слишком короткий шаблон не ищется вовсе
            assertTrue(TaskProcesses.find("/", proc, selfPid = 200).isEmpty())
        } finally {
            proc.deleteRecursively()
        }
    }

    // ---------- helpers ----------

    // ---------- Загрузка файла: локальный сервер ----------
    /**
     * Сервер файлов на сокете (com.sun.net.httpserver в тестах Android не виден): HEAD, Range, ETag;
     * режимы — обрыв, «не отдаю частями», без HEAD, медленная отдача. Каждый ответ закрывает соединение.
     */
    private class Server(val data: ByteArray) {
        val ranged: MutableList<String> = Collections.synchronizedList(ArrayList<String>())
        val gets = AtomicInteger()
        val heads = AtomicInteger()
        @Volatile var ranges = true
        @Volatile var fakeRanges = false
        @Volatile var wrongRangeStart = false
        @Volatile var noHead = false
        @Volatile var delayMs = 0L
        val cutOnce = AtomicBoolean(false)
        @Volatile var cutAt = 0
        private val sock = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool()

        init {
            Thread {
                while (!sock.isClosed) {
                    val c = try { sock.accept() } catch (e: IOException) { break }
                    pool.execute { runCatching { c.use { serve(it) } } }
                }
            }.apply { isDaemon = true; start() }
        }

        fun url(path: String = "/files/test.bin") = "http://127.0.0.1:${sock.localPort}$path"
        fun stop() { runCatching { sock.close() }; pool.shutdownNow() }

        private fun line(inp: InputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val b = inp.read()
                if (b < 0) return if (sb.isEmpty()) null else sb.toString()
                if (b == '\n'.code) return sb.toString().trimEnd('\r')
                sb.append(b.toChar())
            }
        }

        private fun serve(c: Socket) {
            c.soTimeout = 15_000
            val inp = BufferedInputStream(c.getInputStream())
            val req = line(inp) ?: return
            val headers = HashMap<String, String>()
            while (true) {
                val l = line(inp) ?: return
                if (l.isEmpty()) break
                val i = l.indexOf(':')
                if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
            }
            val method = req.substringBefore(' ')
            val path = req.substringAfter(' ').substringBefore(' ').substringBefore('?')
            val head = method == "HEAD"
            if (head) heads.incrementAndGet()
            val out = BufferedOutputStream(c.getOutputStream())
            fun reply(code: Int, h: Map<String, String>, body: ByteArray = ByteArray(0), from: Int = 0, len: Int = body.size, cut: Int = -1) {
                out.write("HTTP/1.1 $code X\r\n".toByteArray())
                (h + ("Content-Length" to len.toString()) + ("Connection" to "close")).forEach { (k, v) -> out.write("$k: $v\r\n".toByteArray()) }
                out.write("\r\n".toByteArray())
                out.flush()
                if (head) return
                val stopAt = if (cut >= 0) from + minOf(cut, len) else from + len
                var pos = from
                while (pos < stopAt) {
                    val n = minOf(32 * 1024, stopAt - pos)
                    out.write(body, pos, n)
                    out.flush()
                    pos += n
                    if (delayMs > 0) Thread.sleep(delayMs)
                }
            }
            when {
                path.startsWith("/missing") -> return reply(404, emptyMap())
                path.startsWith("/redirect") -> return reply(302, mapOf("Location" to "/files/report.pdf"))
                path.startsWith("/page") -> return reply(200, mapOf("Content-Type" to "text/html; charset=utf-8"),
                    "<html><head><title>T</title></head></html>".toByteArray())
            }
            if (head && noHead) return reply(405, emptyMap())
            val h = LinkedHashMap<String, String>()
            h["Content-Type"] = "application/octet-stream"
            h["ETag"] = "\"v1\""
            if (ranges || fakeRanges) h["Accept-Ranges"] = "bytes"
            val range = headers["range"]
            var start = 0
            var end = data.size - 1
            var code = 200
            if (ranges && range != null) {
                val m = Regex("bytes=(\\d+)-(\\d*)").find(range)!!
                start = m.groupValues[1].toInt()
                end = m.groupValues[2].toIntOrNull()?.coerceAtMost(data.size - 1) ?: (data.size - 1)
                if (start >= data.size) return reply(416, mapOf("Content-Range" to "bytes */${data.size}"))
                code = 206
                val reported = if (wrongRangeStart) start + 1 else start
                h["Content-Range"] = "bytes $reported-$end/${data.size}"
                if (!head) ranged += range
            }
            if (!head) gets.incrementAndGet()
            val cut = if (!head && cutAt > 0 && cutOnce.compareAndSet(false, true)) cutAt else -1
            reply(code, h, data, start, end - start + 1, cut)
        }
    }

    private val servers = ArrayList<Server>()

    private val dirs = ArrayList<File>()

    @After fun tearDown() {
        servers.forEach { it.stop() }
        dirs.forEach { it.deleteRecursively() }
    }

    private fun taskS515(job: String?, stage: Stage = Stage.VIDEO) = DownloadTask(
        url = "https://a.ru/f.zip", title = "f", thumbnail = null, platform = "Сайт",
        quality = "Архив · ZIP", selector = "", audioOnly = false, job = job, stage = stage,
    )

    private fun v(h: Int, codec: String, size: Long, ext: String = "mp4") = VideoFormat(h, 30, codec, "none", ext, size)

    // ---------- D5: VPN и Wi-Fi ----------
    private fun taskS58(allowMetered: Boolean = false, job: String? = null) = DownloadTask(
        url = "https://youtu.be/x", title = "x", thumbnail = null, platform = "YouTube",
        quality = "720p", selector = "b", audioOnly = false, allowMetered = allowMetered, job = job,
    )

    private fun taskS59(id: String, status: Status = Status.QUEUED, referer: String? = null) = DownloadTask(
        id = id, url = "https://example.com/$id", title = id, thumbnail = null, platform = "Видео",
        quality = "720p", selector = "b", audioOnly = false, status = status, referer = referer,
    )

    // ---------- D11: что сохраняется на диск ----------
    private fun taskStability(id: String, status: Status, created: Long, finished: Long = 0) = DownloadTask(
        id = id, url = "https://e.com/$id", title = id, thumbnail = null, platform = "E", quality = "720p",
        selector = "b", audioOnly = false, status = status, createdAt = created, finishedAt = finished,
    )
}

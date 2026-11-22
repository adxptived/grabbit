package com.ytloader.app

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Проверки исправлений аудита 5.7: ошибки, платформы, очередь, процессы, логи, сеть. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StabilityTest {

    private fun human(s: String) = DownloadService.humanError(s)

    // ---------- D10: тексты ошибок ----------

    @Test fun humanErrorsPhrases() {
        assertTrue(human("ERROR: [youtube] x: Sign in to confirm your age. This video may be inappropriate for some users.")
            .startsWith(str(R.string.xa_err_age)))
        assertTrue(human("ERROR: [youtube] x: Sign in to confirm you’re not a bot. Use --cookies-from-browser")
            .contains(str(R.string.xa_err_bot)))
        assertEquals(str(R.string.xa_err_unavailable),
            human("ERROR: [youtube] x: Video unavailable. This video has been removed by the uploader"))
        assertTrue(human("ERROR: [youtube] x: The uploader has not made this video available in your country")
            .startsWith(str(R.string.xa_err_geo)))
        assertTrue(human("ERROR: [youtube] x: This content isn't available, try again later. The current session has been rate-limited by YouTube")
            .contains(str(R.string.xa_err_rate_limited_network)))
        assertTrue(human("ERROR: [youtube] x: This live event will begin in 3 hours.").startsWith(str(R.string.xa_err_upcoming)))
        assertEquals(str(R.string.xa_err_offline), human("ERROR: [twitch:stream] abc: The channel is not currently live"))
        assertEquals(str(R.string.xa_err_drm), human("ERROR: [x] 1: This video is DRM protected"))
        assertEquals(str(R.string.xa_err_404), human("ERROR: [generic] Unable to download webpage: HTTP Error 404: Not Found"))
        assertEquals(str(R.string.xa_err_members), human("ERROR: [youtube] x: Join this channel to get access to members-only content"))
        assertTrue(human("ERROR: [youtube] x: Unable to download API page: <urlopen error [Errno 7] No address associated with hostname>")
            .startsWith(str(R.string.xa_err_network)))
        assertTrue(human("ERROR: Unable to download video subtitles for 'en': HTTP Error 429: Too Many Requests")
            .contains(str(R.string.xa_err_subs_429)))
    }

    /** Ложные срабатывания старого поиска подстрок. */
    @Test fun humanErrorsFalseCases() {
        // «not found» — не 404
        assertNotEquals(str(R.string.xa_err_404), human("ERROR: ffmpeg not found. Please install or provide the path"))
        assertTrue(human("ERROR: ffmpeg not found. Please install").contains("ffmpeg"))
        assertNotEquals(str(R.string.xa_err_404), human("ERROR: cookies file not found: /x/cookies.txt"))
        // «age» внутри page/usage/message + «restricted» — не возрастное ограничение
        assertFalse(human("ERROR: [vimeo] 1: This page is restricted by the owner, see usage message").startsWith(str(R.string.xa_err_age)))
        assertFalse(human("ERROR: [vimeo] 1: This page restricted to logged in users").startsWith(str(R.string.xa_err_age)))
        assertTrue(human("ERROR: [youtube] x: This video is age-restricted").startsWith(str(R.string.xa_err_age)))
        // «drm» внутри слова — не DRM
        assertNotEquals(str(R.string.xa_err_drm), human("ERROR: [generic] hydrmatic: Unable to extract title"))
        // предупреждения не влияют на итог: решает строка ERROR
        assertEquals(str(R.string.xa_err_private), human("WARNING: [youtube] HTTP Error 403: retrying\nWARNING: timed out\nERROR: [youtube] x: Private video"))
        assertEquals(str(R.string.home_oshibka) + "something odd", human("WARNING: Sign in to confirm\nnoise\nERROR: something odd"))
        // сетевая ошибка — только если она в строке ERROR, а не в предупреждении о повторе
        assertFalse(YtErrors.isNetworkError("WARNING: The read operation timed out\nERROR: [youtube] x: Private video"))
        assertTrue(YtErrors.isNetworkError("ERROR: unable to download video data: <urlopen error [Errno 101] Network is unreachable>"))
    }

    @Test fun outdatedAndJsRuntime() {
        assertTrue(human("WARNING: Your yt-dlp version (2024.01.01) is older than 90 days!\nERROR: unable to download video data: HTTP Error 403: Forbidden")
            .contains(str(R.string.xa_err_yt_dlp_outdated)))
        assertTrue(human("ERROR: unable to download video data: HTTP Error 403: Forbidden").contains("403"))
        assertTrue(human("WARNING: [youtube] x: No supported JavaScript runtime could be found.\nERROR: [youtube] x: Requested format is not available")
            .contains(str(R.string.xa_err_js_challenge)))
        assertEquals(str(R.string.xa_err_bad_quality),
            human("ERROR: [youtube] x: Requested format is not available. Use --list-formats"))
    }

    @Test fun warningsAreDeduplicated() {
        val w = YtErrors.warnings((1..30).joinToString("\n") { "WARNING: [youtube] msg ${it % 12}" } + "\nERROR: x")
        assertEquals(10, w.size)
        assertEquals("[youtube] msg 1", w.first())
        assertEquals(1, YtErrors.warnings("WARNING: a\nWARNING: a\n[download] 5%").size)
    }

    // ---------- Links.platform по границе домена ----------

    @Test fun platformsByDomainBoundary() {
        assertEquals("Netflix", Links.platform("https://www.netflix.com/watch/1"))
        assertEquals("Dropbox", Links.platform("https://www.dropbox.com/s/1/v.mp4"))
        assertEquals("Vkusvill", Links.platform("https://vkusvill.ru/video"))
        assertEquals("Book", Links.platform("https://book.ru/v"))
        assertEquals("Notyoutube", Links.platform("https://notyoutube.com/v"))
        assertEquals("YouTube", Links.platform("https://music.youtube.com/watch?v=1"))
        assertEquals("YouTube", Links.platform("https://youtu.be/abc"))
        assertEquals("VK", Links.platform("https://m.vk.com/video-1_2"))
        assertEquals("X", Links.platform("https://mobile.twitter.com/a/status/1"))
        assertEquals("Twitch", Links.platform("https://www.twitch.tv/x"))
        assertEquals(str(R.string.xa_platform_dzen), Links.platform("https://zen.yandex.ru/video/1"))
        assertEquals("OK", Links.platform("https://ok.ru/video/1"))
    }

    // ---------- D11: что сохраняется на диск ----------

    private fun task(id: String, status: Status, created: Long, finished: Long = 0) = DownloadTask(
        id = id, url = "https://e.com/$id", title = id, thumbnail = null, platform = "E", quality = "720p",
        selector = "b", audioOnly = false, status = status, createdAt = created, finishedAt = finished,
    )

    @Test fun trimKeepsQueueAndDropsOldestFinished() {
        val queued = (0 until 10).map { task("q$it", Status.QUEUED, created = it.toLong()) }
        val paused = listOf(task("p", Status.PAUSED, created = 1))
        val done = (0 until 300).map { task("d$it", Status.DONE, created = 100L + it, finished = 1000L + it) }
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
        val active = (0 until 5).map { task("a$it", Status.QUEUED, created = it.toLong()) }
        assertEquals(active, DownloadRepo.trimForSave(active, max = 2))
    }

    // ---------- Очередь: переходы состояний ----------

    @Test fun queueStateMachine() {
        val a = task("sm-a-" + System.nanoTime(), Status.QUEUED, created = 1)
        val b = task("sm-b-" + System.nanoTime(), Status.QUEUED, created = 2).copy(startAt = System.currentTimeMillis() + 3_600_000)
        val c = task("sm-c-" + System.nanoTime(), Status.QUEUED, created = 3).copy(job = "mp3")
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

    // ---------- логи: лимит в байтах ----------

    @Test fun logRedactsCredentials() {
        val text = "GET https://me:secret@example.org/video?signature=token#private\nCookie: session=abc\nHTTP 403"
        assertEquals("GET https://example.org/video\n[заголовок скрыт]\nHTTP 403", AppLog.redact(text))
    }

    @Test fun logSizeInUtf8Bytes() {
        assertEquals(3L, AppLog.utf8Size("abc"))
        assertEquals(12L, AppLog.utf8Size("привет"))
        assertEquals(4L, AppLog.utf8Size("😀"))
        assertEquals("a—я😀\n".toByteArray(Charsets.UTF_8).size.toLong(), AppLog.utf8Size("a—я😀\n"))
    }

    // ---------- D4: короткие обрывы сети ----------

    @Test fun networkGraceDelays() {
        val wifi = NetworkGate.Net(connected = true, unmetered = true)
        val mobile = NetworkGate.Net(connected = true, unmetered = false)
        val none = NetworkGate.Net(connected = false, unmetered = false)
        val portal = NetworkGate.Net(connected = true, unmetered = true, validated = false, captive = true)
        assertEquals(0L, NetworkGate.stopDelay(wifi, wifiOnly = true))
        assertEquals(0L, NetworkGate.stopDelay(mobile, wifiOnly = false))
        assertEquals(NetworkGate.WIFI_ONLY_GRACE, NetworkGate.stopDelay(mobile, wifiOnly = true))
        assertEquals(NetworkGate.LOST_GRACE, NetworkGate.stopDelay(none, wifiOnly = false))
        assertFalse(NetworkGate.allowed(portal, wifiOnly = false))
        assertTrue(NetworkGate.waitReason(portal, wifiOnly = false)!!.contains(str(R.string.xa_wait_captive)))
        assertNull(NetworkGate.waitReason(mobile, wifiOnly = false))
        assertTrue(NetworkGate.waitReason(mobile, wifiOnly = true)!!.startsWith(str(R.string.xa_wait_wifi_off)))
    }
}

package com.ytloader.app

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import com.yausername.youtubedl_android.YoutubeDLRequest
import com.ytloader.app.ui.ThumbPlan
import com.ytloader.app.ui.ThumbPlan.Act
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Проверки 5.14: превью без мигания, быстрый анализ YouTube без JS, проверка обновлений без блокировки. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage514Test {

    // ---------- Превью: когда перезагружать картинку ----------

    @Test fun thumbSameModelIsNotReloaded() {
        val url = "https://i.ytimg.com/vi/x/hqdefault.jpg"
        assertEquals(Act.SKIP, ThumbPlan.decide(true, url, url, loading = false, model = url))
        assertEquals(Act.SKIP, ThumbPlan.decide(true, url, null, loading = true, model = url))
        // у записи пропала ссылка — то, что видно, остаётся
        assertEquals(Act.SKIP, ThumbPlan.decide(true, url, url, loading = false, model = null))
    }

    @Test fun thumbSavedCopyDoesNotBlink() {
        val url = "https://i.ytimg.com/vi/x/hqdefault.jpg"
        val file = File("/data/thumbs/t1.jpg")
        // картинка уже на экране, появился сохранённый файл — без перезагрузки
        assertEquals(Act.ADOPT, ThumbPlan.decide(true, url, url, loading = false, model = file))
        // картинка из сети ещё не пришла — файл с телефона откроется быстрее
        assertEquals(Act.FRESH, ThumbPlan.decide(true, url, null, loading = true, model = file))
    }

    @Test fun thumbBetterPictureFadesInOverOld() {
        val hq = "https://i.ytimg.com/vi/x/hqdefault.jpg"
        val hd = "https://i.ytimg.com/vi/x/hq720.jpg"
        assertEquals(Act.OVER, ThumbPlan.decide(true, hq, hq, loading = false, model = hd))
        // первая ещё грузится — вторая ждёт её, а не обрывает
        assertEquals(Act.QUEUE, ThumbPlan.decide(true, hq, null, loading = true, model = hd))
        // первая не загрузилась — показывать нечего, обычная загрузка
        assertEquals(Act.FRESH, ThumbPlan.decide(true, hq, null, loading = false, model = hd))
        // другая запись (строка списка досталась другой задаче) — всегда заново
        assertEquals(Act.FRESH, ThumbPlan.decide(false, hq, hq, loading = false, model = hq))
    }

    @Test fun thumbFailedPictureIsRetriedLater() {
        val hq = "https://i.ytimg.com/vi/x/hqdefault.jpg"
        val hd = "https://i.ytimg.com/vi/x/hq720.jpg"
        // не загрузилась (сеть пропала), показать нечего — пора повторить
        assertEquals(Act.FRESH, ThumbPlan.decide(true, hq, null, loading = false, model = hq, retry = true))
        // лучшая картинка не загрузилась, прежняя на экране — повтор поверх прежней
        assertEquals(Act.OVER, ThumbPlan.decide(true, hd, hq, loading = false, model = hd, retry = true))
        // рано (retry = false) или уже грузится — не дёргаем
        assertEquals(Act.SKIP, ThumbPlan.decide(true, hq, null, loading = false, model = hq))
        assertEquals(Act.SKIP, ThumbPlan.decide(true, hq, null, loading = true, model = hq, retry = true))
        // ссылки нет — повторять нечего
        assertEquals(Act.SKIP, ThumbPlan.decide(true, null, null, loading = false, model = null, retry = true))
    }

    // ---------- Быстрый анализ YouTube: JS выключен, несмотря на параметр библиотеки ----------

    @Test fun disableJsWinsOverLibraryRuntime() {
        val req = YoutubeDLRequest("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        req.addOption("-J")
        Engine.disableJs(req)
        req.addOption("--extractor-args", Engine.FAST_YT_ARGS)
        // так youtubedl-android 0.18 добавляет QuickJS при каждом запуске
        req.addOption("--js-runtimes", "quickjs:/data/app/lib/arm64/libqjs.so")
        val cmd = req.buildCommand()
        val no = cmd.indexOf("--no-js-runtimes")
        assertTrue(no > 0)
        // все «--js-runtimes» идут раньше сброса — итог: без JS
        assertTrue(cmd.lastIndexOf("--js-runtimes") < no)
        assertEquals(listOf("--js-runtimes", "deno", "--js-runtimes", "quickjs:/data/app/lib/arm64/libqjs.so", "--no-js-runtimes"),
            cmd.subList(cmd.indexOf("--js-runtimes"), no + 1))
        assertTrue("player_client=default" in Engine.FAST_YT_ARGS)
    }

    @Test fun fastYoutubeAllowedOnlyWhenSafe() {
        val now = 10L * 24 * 60 * 60 * 1000
        assertTrue(Engine.fastYoutubeAllowed("2026.10.26", "", 0L, now))
        // версия ещё не известна (не было обновления) — библиотека и так требует свежий yt-dlp
        assertTrue(Engine.fastYoutubeAllowed("", "", 0L, now))
        // старый yt-dlp не знает --no-js-runtimes
        assertFalse(Engine.fastYoutubeAllowed("2025.10.22", "", 0L, now))
        // свои клиенты или JS в доп. аргументах — не вмешиваемся
        assertFalse(Engine.fastYoutubeAllowed("2026.10.26", "--extractor-args youtube:player_client=tv", 0L, now))
        assertFalse(Engine.fastYoutubeAllowed("2026.10.26", "--js-runtimes node", 0L, now))
        // недавно была проверка «вы не бот» — пауза, потом снова пробуем
        assertFalse(Engine.fastYoutubeAllowed("2026.10.26", "", now - 30 * 60 * 1000L, now))
        assertTrue(Engine.fastYoutubeAllowed("2026.10.26", "", now - 3 * 60 * 60 * 1000L, now))
    }

    private fun info(vararg heights: Int, playlist: Boolean = false) = MediaInfo(
        url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ", title = "t", uploader = null, thumbnail = null,
        duration = 10, views = 0, uploadDate = null, platform = "YouTube", isLive = false, isPlaylist = playlist,
        entries = emptyList(), formats = heights.map { VideoFormat(it, 30, "avc1", "none", "mp4", 1) }, audioSize = 0,
    )

    @Test fun fastAnswerIsCheckedAgainstQuickQualities() {
        assertNull(InfoFetcher.fastProblem(info(360, 720, 1080), "", null))
        assertNull(InfoFetcher.fastProblem(info(360, 1080, 2160), "", info(1080, 2160)))
        assertEquals("нет видеоформатов", InfoFetcher.fastProblem(info(), "", null))
        assertTrue(InfoFetcher.fastProblem(info(360), "", info(360, 1080))!!.contains("1080p"))
        assertTrue(InfoFetcher.fastProblem(info(360, 1080), "WARNING: [youtube] x: visionos client https formats require a GVS PO Token", null) != null)
        assertTrue(InfoFetcher.fastProblem(info(360), "WARNING: Only images are available for download", null) != null)
        // плейлист без форматов — нормально
        assertNull(InfoFetcher.fastProblem(info(playlist = true), "", null))
    }

    @Test fun botCheckDetected() {
        assertTrue(YtErrors.isBotCheck("ERROR: [youtube] x: Sign in to confirm you’re not a bot. This helps protect our community."))
        assertFalse(YtErrors.isBotCheck("ERROR: [youtube] x: Sign in to confirm your age. This video may be inappropriate"))
    }

    // ---------- Одно видео — одна запись кэша, как бы ни выглядела ссылка ----------

    @Test fun infoKeyJoinsLinkForms() {
        val k = "yt:dQw4w9WgXcQ"
        assertEquals(k, InfoFetcher.key("https://youtu.be/dQw4w9WgXcQ?si=abc", noPlaylist = false))
        assertEquals(k, InfoFetcher.key("https://www.youtube.com/watch?v=dQw4w9WgXcQ", noPlaylist = false))
        assertEquals(k, InfoFetcher.key("https://www.youtube.com/shorts/dQw4w9WgXcQ", noPlaylist = false))
        // ссылка с плейлистом — отдельная запись, если плейлисты не отключены
        val list = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PL123"
        assertEquals(list, InfoFetcher.key(list, noPlaylist = false))
        assertEquals(k, InfoFetcher.key(list, noPlaylist = true))
        assertEquals("https://vk.com/video1_2", InfoFetcher.key("https://vk.com/video1_2", noPlaylist = false))
    }

    // ---------- Проверка обновлений yt-dlp ----------

    @Test fun latestTagParsed() {
        assertEquals("2026.10.26", Engine.parseTag("""{"tag_name":"2026.10.26","name":"yt-dlp 2026.10.26"}"""))
        assertNull(Engine.parseTag("""{"message":"API rate limit exceeded"}"""))
        assertNull(Engine.parseTag("<html>"))
    }
}

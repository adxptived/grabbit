package com.ytloader.app

import com.yausername.youtubedl_android.YoutubeDLRequest
import com.ytloader.app.ui.ThumbPlan
import com.ytloader.app.ui.ThumbPlan.Act
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThumbnailsTest {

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

    // ---------- helpers ----------


}

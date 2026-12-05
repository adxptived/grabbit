package com.ytloader.app

import com.ytloader.app.ui.downloadKind
import com.ytloader.app.ui.MainActivity
import com.ytloader.app.ui.TaskActions
import com.ytloader.app.ui.TasksAdapter
import com.ytloader.app.ui.renderTasks
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.annotation.Config

/** Определение типа готовой загрузки для фильтра «Видео / Звук / Файлы» и сетки. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DownloadsViewTest {

    private fun task(
        savedPath: String? = null,
        mime: String? = null,
        audioOnly: Boolean = false,
        job: String? = null,
        quality: String = "",
    ) = DownloadTask(
        url = "https://example.com/x",
        title = "t",
        thumbnail = null,
        platform = "YouTube",
        quality = quality,
        selector = "",
        audioOnly = audioOnly,
        job = job,
        mime = mime,
        savedPath = savedPath,
        message = "",
    )

    @Test fun kinds() {
        // видео — по расширению и по MIME
        assertEquals(1, downloadKind(task(savedPath = "Download/Grabbit/a.mp4")))
        assertEquals(1, downloadKind(task(savedPath = "Download/Grabbit/a.mkv")))
        assertEquals(1, downloadKind(task(mime = "video/mp4")))
        // звук
        assertEquals(2, downloadKind(task(savedPath = "Download/Grabbit/a.mp3")))
        assertEquals(2, downloadKind(task(mime = "audio/mp4")))
        assertEquals(2, downloadKind(task(audioOnly = true)))
        // файлы
        assertEquals(3, downloadKind(task(job = "file", savedPath = "Download/Grabbit/a.zip")))
        assertEquals(3, downloadKind(task(savedPath = "Download/Grabbit/a.pdf")))
        // старые записи истории без MIME и пути: качество подсказывает тип
        assertEquals(1, downloadKind(task(quality = "1080p · H.264 · AAC")))
        assertEquals(3, downloadKind(task(quality = "Архив · ZIP")))
    }

    @Test fun explicitMimeWinsOverConflictingExtension() {
        assertEquals(2, downloadKind(task(savedPath = "sound.mp4", mime = "Audio/MP4; codecs=mp4a")))
        assertEquals(3, downloadKind(task(savedPath = "download.mp4", mime = "application/pdf")))
        assertEquals(1, downloadKind(task(savedPath = "Movie.WEBM", mime = "application/octet-stream")))
        assertEquals("video/x-matroska", TaskActions.resultMime(task(savedPath = "movie.mkv")))
        assertEquals("application/pdf", TaskActions.resultMime(task(mime = "application/pdf")))
        assertEquals("audio/mp4", TaskActions.resultMime(task(savedPath = "audio.mp4", mime = "Audio/MP4; codecs=mp4a")))
    }

    @Test fun galleryKeepsActiveAndFailedFiltersUsable() {
        Prefs.downloadsGrid = true
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val active = task().copy(status = Status.PAUSED)
            val failed = task().copy(status = Status.ERROR)
            val list = listOf(active, failed)
            activity.b.filterGroup.check(R.id.fActive)
            activity.renderTasks(list)
            val rows = activity.b.tasksList.adapter as TasksAdapter
            assertEquals(listOf(active), rows.currentList)
            assertEquals(View.GONE, activity.b.viewBtn.visibility)
            activity.b.filterGroup.check(R.id.fFailed)
            activity.renderTasks(list)
            assertEquals(View.GONE, activity.b.emptyBox.visibility)
        }
    }

    @Test fun mediaOnlyLibraryStillOffersTypeFilters() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val video = task(mime = "video/mp4").copy(status = Status.DONE, resultUri = "content://test/1", title = "Movie")
            val audio = task(mime = "audio/mp4").copy(status = Status.DONE, resultUri = "content://test/2", title = "Song")
            try {
                DownloadRepo.add(listOf(video, audio))
                activity.b.historySearch.setText("Movie")
                assertEquals(View.VISIBLE, activity.b.kindGroup.visibility)
                assertEquals(View.GONE, activity.b.kFile.visibility)
                assertEquals(View.GONE, activity.b.emptyBox.visibility)
                activity.b.kAudio.performClick()
                assertEquals(View.VISIBLE, activity.b.emptyBox.visibility)
                activity.b.emptyFindBtn.performClick()
                assertEquals(R.id.kAny, activity.b.kindGroup.checkedChipId)
                assertEquals("", activity.b.historySearch.text.toString())
                assertEquals(View.GONE, activity.b.emptyBox.visibility)
            } finally {
                DownloadRepo.remove(video.id)
                DownloadRepo.remove(audio.id)
            }
        }
    }

    @Test fun cancelingDeleteAfterRotationKeepsHistory() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val file = task(mime = "video/mp4").copy(status = Status.DONE, resultUri = "content://test/1")
            try {
                DownloadRepo.add(listOf(file))
                controller.get().vm.pendingDeleteConsent = android.os.Bundle().apply {
                    putStringArrayList("ids", arrayListOf(file.id))
                }
                controller.recreate()
                val activity = controller.get()
                assertEquals(listOf(file.id), activity.vm.pendingDeleteConsent?.getStringArrayList("ids"))
                TaskActions.finishDeleteConsent(activity, approved = false)
                assertEquals(null, activity.vm.pendingDeleteConsent)
                assertEquals(file, DownloadRepo.get(file.id))
            } finally {
                DownloadRepo.remove(file.id)
            }
        }
    }
}

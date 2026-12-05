package com.ytloader.app

import android.Manifest
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SaverSafTest {
    @Test fun existingChildKeepsItsDocumentIdInsteadOfTreeRoot() {
        val tree = Uri.parse("content://example/tree/primary%3ARoot")
        val entry = SaverSaf.Entry("primary:Root/Season", "Season", DocumentsContract.Document.MIME_TYPE_DIR)
        repeat(2) {
            val found = SaverSaf.folder(listOf(entry), "Season")!!
            val child = SaverSaf.childUri(tree, found.id)
            assertEquals("primary:Root/Season", DocumentsContract.getDocumentId(child))
            assertEquals("primary:Root", DocumentsContract.getTreeDocumentId(child))
        }
    }

    @Test fun folderMissingIsDifferentFromNameOccupiedByFile() {
        assertNull(SaverSaf.folder(emptyList(), "Season"))
        val file = SaverSaf.Entry("id", "Season", "video/mp4")
        assertThrows(DestinationFailure::class.java) { SaverSaf.folder(listOf(file), "season") }
    }

    @Test fun failedDirectoryCreationIsAnErrorNotRootFallback() {
        assertThrows(DestinationFailure::class.java) { SaverSaf.requireCreated(null) }
    }

    @Test fun pathsSplitIntoSafeComponentsWithoutTraversal() {
        assertEquals(listOf("Series", "Season 1", "Episode_"), SaverNames.folders("/Series\\Season 1//.././Episode?/"))
        assertTrue(SaverNames.folders(null).isEmpty())
        assertTrue(SaverNames.folders(".././").isEmpty())
    }

    @Test fun uniqueNamesPreserveExtensionsAndDoNotOverwrite() {
        assertEquals("clip (2).mp4", SaverNames.unique("clip.mp4", setOf("clip.mp4", "CLIP (1).MP4")))
        assertEquals("README (1)", SaverNames.unique("README", setOf("README")))
        assertEquals(".hidden (1)", SaverNames.unique(".hidden", setOf(".hidden")))
    }

    @Test fun cjkAndEmojiNamesFitByteBudgetIncludingCollisionSuffix() {
        for (base in listOf("漢".repeat(100), "😀".repeat(100), "Я".repeat(150))) {
            for (index in listOf(0, 1, 2, 1000)) {
                val result = SaverNames.candidate("$base.mp4", index)
                assertTrue(result.toByteArray(Charsets.UTF_8).size <= 255)
                assertTrue(result.endsWith(".mp4"))
                assertEquals(result, String(result.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
            }
        }
        assertEquals("😀", SaverNames.truncate("😀😀", 7))
        assertEquals("", SaverNames.truncate("😀", 3))
        assertEquals("😀.mp4", FileProbe.sanitize("😀😀.mp4", 11))
    }

    @Test fun mimeResolutionUsesActualTypesAndStableLocale() {
        val old = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
            assertEquals("video/mp4", Saver.mimeForExtension("MP4"))
            assertEquals("video/x-matroska", Saver.mimeForExtension("MKV"))
            assertEquals("audio/ogg", Saver.mimeForExtension("OPUS"))
            assertEquals("audio/mp4", Saver.mimeForExtension("m4a"))
            assertEquals("application/x-subrip", Saver.mimeForExtension("srt"))
            assertEquals("text/vtt", Saver.mimeForExtension("vtt"))
            assertEquals("application/octet-stream", Saver.mimeForExtension("unknownext"))
        } finally { java.util.Locale.setDefault(old) }
    }

    @Test fun destinationClassificationDoesNotConfuseSpaceOrCancellation() {
        assertTrue(SaverSaf.isDestinationError(IOException(DestinationFailure(SecurityException()))))
        assertFalse(SaverSaf.isDestinationError(IOException("ENOSPC")))
        assertFalse(SaverSaf.isDestinationError(CancellationException()))
    }

    @Test fun fileReservationPreservesBytesAndAccountsForDirectories() {
        val dir = Files.createTempDirectory("saver-names").toFile()
        try {
            val first = SaverNames.reserve(dir, "cover.jpg").apply { writeText("old") }
            File(dir, "cover (1).jpg").mkdir()
            val second = SaverNames.reserve(dir, "cover.jpg").apply { writeText("new") }
            assertEquals("cover (2).jpg", second.name)
            assertEquals("old", first.readText())
            assertEquals("new", second.readText())
            val long = SaverNames.reserve(dir, "😀".repeat(100) + ".jpg")
            assertTrue(long.exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun invalidTreeFailsExplicitlyInsteadOfFallingBackToDownloads() {
        val ctx = RuntimeEnvironment.getApplication()
        Prefs.init(ctx)
        val old = Prefs.treeUri
        val source = File.createTempFile("saf-test", ".mp4", ctx.cacheDir).apply { writeText("video") }
        var destination: String? = null
        try {
            Prefs.treeUri = "content://missing-provider/tree/primary%3AMissing"
            assertThrows(DestinationFailure::class.java) { Saver.save(ctx, source, onDestination = { destination = it }) }
            assertNull(destination)
            assertEquals("video", source.readText())
        } finally { Prefs.treeUri = old; source.delete() }
    }

    @Test fun destinationFlagAndDeferredCleanupSurviveHistoryRoundTrip() {
        val task = DownloadTask(url = "test", title = "test", thumbnail = null, platform = "test", quality = "", selector = "", audioOnly = false,
            destinationError = true, deferredDestinations = listOf("content://unavailable/document/old"))
        val restored = DownloadRepo.fromJson(DownloadRepo.toJson(task))!!
        assertTrue(restored.destinationError)
        assertEquals(task.deferredDestinations, restored.deferredDestinations)
        val json = DownloadRepo.toJson(task).apply { remove("destinationError"); remove("deferredDestinations") }
        assertFalse(DownloadRepo.fromJson(json)!!.destinationError)
    }

    @Test @Config(sdk = [28]) fun legacyCoverSavingReservesNamesWithoutChangingOldBytes() {
        val ctx = RuntimeEnvironment.getApplication()
        Prefs.init(ctx)
        val name = "cover-test-${System.nanoTime()}"
        val first = File(Saver.saveImage(ctx, byteArrayOf(1, 2), name))
        var second: File? = null
        try {
            second = File(Saver.saveImage(ctx, byteArrayOf(3, 4), name))
            assertNotEquals(first, second)
            assertArrayEquals(byteArrayOf(1, 2), first.readBytes())
            assertArrayEquals(byteArrayOf(3, 4), second.readBytes())
        } finally { first.delete(); second?.delete() }
    }

    @Test @Config(sdk = [28]) fun legacySaveCopiesIntoReusedNestedFolderWithoutOverwriting() {
        // AndroidX FileProvider проверяет канонический путь с разделителем '/'.
        assumeTrue("FileProvider requires a POSIX filesystem in Robolectric", File.separatorChar == '/')
        // На устройстве public Downloads лежит внутри external storage; у Robolectric по умолчанию иначе.
        org.robolectric.shadows.ShadowEnvironment.setExternalStoragePublicDirectory(
            android.os.Environment.getExternalStorageDirectory().toPath())
        val ctx = RuntimeEnvironment.getApplication()
        Prefs.init(ctx)
        val old = Prefs.treeUri
        val source = File.createTempFile("saver-copy", ".mp4", ctx.cacheDir).apply { writeText("first") }
        val sub = "saver-${System.nanoTime()}/Season"
        var first: File? = null
        var second: File? = null
        try {
            Prefs.treeUri = ""
            first = File(Saver.save(ctx, source, sub).path)
            source.writeText("second")
            second = File(Saver.save(ctx, source, sub).path)
            assertEquals(first.parentFile, second.parentFile)
            assertEquals("Season", first.parentFile!!.name)
            assertNotEquals(first, second)
            assertEquals("first", first.readText())
            assertEquals("second", second.readText())
        } finally {
            Prefs.treeUri = old
            source.delete()
            first?.delete(); second?.delete()
            first?.parentFile?.parentFile?.deleteRecursively()
        }
    }

    @Test fun explicitDestinationChangeRetainsSourceAndInaccessibleCleanupJournal() {
        val task = DownloadTask(url = "test", title = "test", thumbnail = null, platform = "test", quality = "", selector = "", audioOnly = false,
            status = Status.ERROR, destinationError = true, pendingDest = "content://removed/document/partial",
            savingSource = "/cache/ready.mp4")
        DownloadRepo.restore(task)
        try {
            DownloadRepo.changeDestination(task.id)
            val changed = DownloadRepo.get(task.id)!!
            assertNull(changed.pendingDest)
            assertEquals(listOf(task.pendingDest), changed.deferredDestinations)
            assertEquals(task.savingSource, changed.savingSource)
            DownloadRepo.changeDestination(task.id)
            assertEquals(changed, DownloadRepo.get(task.id))
        } finally { DownloadRepo.remove(task.id) }
    }

    @Test @Config(sdk = [28]) fun legacyWritePermissionIsRequiredOnlyWithoutSafTree() {
        val ctx = RuntimeEnvironment.getApplication()
        Prefs.init(ctx)
        val old = Prefs.treeUri
        try {
            Prefs.treeUri = ""
            shadowOf(ctx).denyPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            assertTrue(Saver.needsStoragePermission(ctx))
            Prefs.treeUri = "content://chosen/tree/folder"
            assertFalse(Saver.needsStoragePermission(ctx))
            Prefs.treeUri = ""
            shadowOf(ctx).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            assertFalse(Saver.needsStoragePermission(ctx))
        } finally { Prefs.treeUri = old }
    }
}

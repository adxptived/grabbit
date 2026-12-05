package com.ytloader.app

import androidx.test.core.app.ApplicationProvider
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.ytloader.app.ui.ThumbPlan
import com.ytloader.app.ui.ThumbPlan.Act
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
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
class UpdaterVerifyTest {

    // ---------- Проверка обновлений yt-dlp ----------
    @Test fun latestTagParsed() {
        assertEquals("2026.10.26", Engine.parseTag("""{"tag_name":"2026.10.26","name":"yt-dlp 2026.10.26"}"""))
        assertNull(Engine.parseTag("""{"message":"API rate limit exceeded"}"""))
        assertNull(Engine.parseTag("<html>"))
    }

    // ---------- U4: подпись обновления ----------
    @Test fun signerVerdicts() {
        val old = setOf("aa")
        assertEquals(AppUpdater.SignerCheck.MATCH, AppUpdater.signerVerdict(old, setOf("aa")))
        // новый ключ с историей ротации (старый → новый) — годится
        assertEquals(AppUpdater.SignerCheck.MATCH, AppUpdater.signerVerdict(old, setOf("aa", "bb")))
        assertEquals(AppUpdater.SignerCheck.MISMATCH, AppUpdater.signerVerdict(old, setOf("bb")))
        assertEquals(AppUpdater.SignerCheck.UNKNOWN, AppUpdater.signerVerdict(old, emptySet()))
        assertEquals(AppUpdater.SignerCheck.UNKNOWN, AppUpdater.signerVerdict(emptySet(), setOf("aa")))
    }

    @Test fun versionCompare() {
        assertTrue(AppUpdater.isNewer("4.5", "4.4"))
        assertTrue(AppUpdater.isNewer("4.10", "4.9"))
        assertTrue(AppUpdater.isNewer("5", "4.9.9"))
        assertFalse(AppUpdater.isNewer("4.4", "4.4"))
        assertFalse(AppUpdater.isNewer("4.4", "4.4.0"))
        assertFalse(AppUpdater.isNewer("4.3", "4.4"))
    }

    @Test fun digest() {
        val h = "a".repeat(64)
        assertEquals(h, AppUpdater.sha256FromDigest("sha256:$h"))
        assertEquals(h, AppUpdater.sha256FromDigest("SHA256:${h.uppercase()}"))
        assertNull(AppUpdater.sha256FromDigest("sha1:abc"))
        assertNull(AppUpdater.sha256FromDigest("sha256:xyz"))
        assertNull(AppUpdater.sha256FromDigest(null))
        assertNull(AppUpdater.sha256FromDigest(""))
    }

    @Test fun cleanNotesStripsBothDownloadFooters() {
        val en = "New UI\n\n### Which file to download\n- arm64"
        val ru = "Новое меню\n\n### Какой файл скачать\n- arm64"
        assertEquals("New UI", AppUpdater.cleanNotes(en))
        assertEquals("Новое меню", AppUpdater.cleanNotes(ru))
    }

    @Test fun pickAssetRespectsAbiPriorityAndFallbacks() {
        val arr = JSONArray()
            .put(JSONObject().put("name", "Grabbit-6.1-armeabi-v7a.apk"))
            .put(JSONObject().put("name", "Grabbit-6.1-arm64-v8a.apk"))
            .put(JSONObject().put("name", "Grabbit-6.1-universal.apk"))
            .put(JSONObject().put("name", "notes.txt"))
        assertEquals("Grabbit-6.1-arm64-v8a.apk", AppUpdater.pickAsset(arr, listOf("arm64-v8a", "armeabi-v7a"))?.getString("name"))
        assertEquals("Grabbit-6.1-armeabi-v7a.apk", AppUpdater.pickAsset(arr, listOf("x86_64", "armeabi-v7a"))?.getString("name"))
        assertEquals("Grabbit-6.1-universal.apk", AppUpdater.pickAsset(arr, listOf("riscv64"))?.getString("name"))
        val onlyGeneric = JSONArray().put(JSONObject().put("name", "Grabbit-6.1.apk"))
        assertEquals("Grabbit-6.1.apk", AppUpdater.pickAsset(onlyGeneric, listOf("arm64-v8a"))?.getString("name"))
    }

    @Test fun redirectFallbackParsesTagAndBuildsApkUrl() {
        assertEquals("v6.1", AppUpdater.parseRedirectTag("https://github.com/adxptived/grabbit/releases/tag/v6.1?foo=bar"))
        assertNull(AppUpdater.parseRedirectTag("https://github.com/adxptived/grabbit/releases"))
        assertEquals(
            "https://github.com/adxptived/grabbit/releases/download/v6.1/Grabbit-6.1-arm64-v8a.apk",
            AppUpdater.buildDirectApkUrl("v6.1", "6.1", listOf("arm64-v8a", "armeabi-v7a")),
        )
        assertEquals(
            "https://github.com/adxptived/grabbit/releases/download/v6.1/Grabbit-6.1-universal.apk",
            AppUpdater.buildDirectApkUrl("v6.1", "6.1", emptyList()),
        )
    }

    @Test fun debugSuffixAndDismissWorkCleanly() {
        Prefs.init(ApplicationProvider.getApplicationContext())
        val base = AppUpdater.currentVersion("6.0-debug")
        assertEquals("6.0", base)
        assertFalse(AppUpdater.isNewer("6.0", base))
        assertTrue(AppUpdater.isNewer("6.1", base))

        val rel = AppUpdater.Release("6.1", "Fix", "https://example.com/a.apk", "https://github.com/adxptived/grabbit/releases/tag/v6.1")
        try {
            AppUpdater.revealRelease(rel)
            assertEquals("6.1", AppUpdater.availableRelease.value?.version)
            AppUpdater.dismiss("6.1")
            assertNull(AppUpdater.availableRelease.value)
            assertEquals("6.1", Prefs.skippedVersion)
        } finally {
            AppUpdater.setAvailableForTest(null)
            Prefs.skippedVersion = ""
            Prefs.cachedUpdateJson = ""
        }
    }

    // ---------- helpers ----------


}

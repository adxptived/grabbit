package com.ytloader.app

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
class ManifestTest {

    /** Разрешения, без которых приложение падает при запуске (5.1–5.5.1: пропал ACCESS_NETWORK_STATE). */
    @Test fun manifestPermissions() {
        val f = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map { java.io.File(it) }.first { it.exists() }
        val m = f.readText()
        listOf(
            "INTERNET",
            "ACCESS_NETWORK_STATE",
            "FOREGROUND_SERVICE",
            "FOREGROUND_SERVICE_DATA_SYNC",
            "FOREGROUND_SERVICE_MEDIA_PROCESSING",
            "POST_NOTIFICATIONS",
        ).forEach { assertTrue("нет разрешения $it", m.contains("android.permission.$it\"")) }
        assertTrue("нужен enableOnBackInvokedCallback", m.contains("android:enableOnBackInvokedCallback=\"true\""))
        assertTrue("нужен mediaProcessing FGS", m.contains("android:foregroundServiceType=\"dataSync|mediaProcessing\""))
    }

    // ---------- helpers ----------


}

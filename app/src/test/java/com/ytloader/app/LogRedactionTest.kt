package com.ytloader.app

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LogRedactionTest {

    // ---------- логи: лимит в байтах ----------
    @Test fun logRedactsCredentials() {
        val text = "GET https://me:secret@example.org/video?signature=token#private\nCookie: session=abc\nHTTP 403"
        // S-09: без «подробного лога» остаются только хост и media-id
        assertEquals("GET https://example.org\n[заголовок скрыт]\nHTTP 403", AppLog.redact(text))
        assertEquals(
            "GET https://example.org/video\n[заголовок скрыт]\nHTTP 403",
            AppLog.redact(text, detailed = true),
        )
        // ...и media-id сохраняется, чтобы задачу можно было отличить в логе
        assertEquals(
            "GET https://www.youtube.com/dQw4w9WgXcQ",
            AppLog.redact("GET https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PL1"),
        )
    }

    @Test fun logSizeInUtf8Bytes() {
        assertEquals(3L, AppLog.utf8Size("abc"))
        assertEquals(12L, AppLog.utf8Size("привет"))
        assertEquals(4L, AppLog.utf8Size("😀"))
        assertEquals("a—я😀\n".toByteArray(Charsets.UTF_8).size.toLong(), AppLog.utf8Size("a—я😀\n"))
    }

    // ---------- helpers ----------


}

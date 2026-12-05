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
class BrowserStoreTest {

    @Test fun browserHistory() {
        val a = BrowserStore.Page("https://a.ru/", "A")
        val b = BrowserStore.Page("https://b.ru", "B")
        val list = BrowserStore.pushHistory(listOf(b, a), BrowserStore.Page("https://a.ru", "A2"), 30)
        assertEquals(listOf("A2", "B"), list.map { it.title })
        assertEquals(1, BrowserStore.pushHistory(list, b, 1).size)
        val enc = BrowserStore.encode(list)
        assertEquals(list, BrowserStore.parse(enc))
        assertEquals(emptyList<BrowserStore.Page>(), BrowserStore.parse("garbage"))
    }

    // ---------- helpers ----------


}

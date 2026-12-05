package com.ytloader.app

import androidx.preference.PreferenceManager
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ytloader.app.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Главные сценарии на настоящем Android (эмулятор в CI): без сети и без загрузок. */
@RunWith(AndroidJUnit4::class)
class MainFlowTest {

    @Before
    fun prepare() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        // без приветствия, подсказок буфера и проверки обновлений — тест не зависит от сети
        PreferenceManager.getDefaultSharedPreferences(ctx).edit()
            .putBoolean("onboarded", true)
            .putBoolean("clipboard_suggest", false)
            .putBoolean("check_app_updates", false)
            .putString("start_mode", "video")
            .putString("recent", "")
            .commit()
        java.io.File(ctx.filesDir, "last_crash.txt").delete()
    }

    @Test
    fun startScreenIsShown() {
        ActivityScenario.launch(MainActivity::class.java).use {
            onView(withId(R.id.heroTitle)).check(matches(isDisplayed()))
            onView(withId(R.id.urlInput)).check(matches(isDisplayed()))
            onView(withId(R.id.heroMode)).check(matches(isDisplayed()))
            onView(withId(R.id.localFileBtn)).check(matches(isDisplayed()))
            onView(withId(R.id.urlInput)).perform(replaceText("cats"), closeSoftKeyboard())
            onView(withId(R.id.fetchBtn)).check(matches(isDisplayed()))
        }
    }

    @Test
    fun audioModeIsRemembered() {
        ActivityScenario.launch(MainActivity::class.java).use {
            onView(withId(R.id.modeAudio)).perform(click())
            assertEquals("audio", Prefs.startMode)
            onView(withId(R.id.modeVideo)).perform(click())
            assertEquals("video", Prefs.startMode)
        }
    }

    @Test
    fun downloadsTabOpens() {
        ActivityScenario.launch(MainActivity::class.java).use {
            onView(withId(R.id.navDownloads)).perform(click())
            onView(withId(R.id.downloadsPane)).check(matches(isDisplayed()))
            onView(withId(R.id.navHome)).perform(click())
            onView(withId(R.id.urlInput)).check(matches(isDisplayed()))
        }
    }

    @Test
    fun settingsAndSubscriptionsOpenDirectly() {
        ActivityScenario.launch(MainActivity::class.java).use {
            onView(withId(R.id.settingsBtn)).perform(click())
            onView(withId(R.id.toolbar)).check(matches(isDisplayed()))
            pressBack()
            onView(withId(R.id.subscriptionsBtn)).perform(click())
            onView(withId(R.id.subUrlInput)).check(matches(isDisplayed()))
        }
    }

    @Test
    fun recentsKeepNewestFirst() {
        Recents.clear()
        Recents.addSearch("первый")
        Recents.addLink("https://example.com/v", "Видео")
        Recents.addSearch("ПЕРВЫЙ")
        val list = Recents.list()
        assertEquals(listOf("ПЕРВЫЙ", "https://example.com/v"), list.map { it.query })
        assertTrue(list[1].isLink)
        Recents.clear()
    }
}

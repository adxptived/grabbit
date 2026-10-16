package com.ytloader.app

import android.content.Intent
import com.ytloader.app.ui.BrowserActivity
import com.ytloader.app.ui.MainActivity
import com.ytloader.app.ui.SettingsActivity
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Запуск экранов в Robolectric: ловит падения при старте приложения
 * (разметка, тема, onCreate) — без телефона и эмулятора.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StartupTest {

    @Test fun mainScreenStarts() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { c ->
            // главный экран создан и показан — ни разметка, ни onCreate не упали
            check(!c.get().isFinishing)
        }
    }

    @Test fun mainScreenWithSharedLink() {
        val i = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "https://youtu.be/dQw4w9WgXcQ").setType("text/plain")
        Robolectric.buildActivity(MainActivity::class.java, i).setup().close()
    }

    @Test fun settingsStarts() {
        Robolectric.buildActivity(SettingsActivity::class.java).setup().close()
    }

    /** Отчёты: история падений, «уже показано», сбои не вытесняют падения, файл для отправки. */
    @Test fun crashReports() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        CrashReport.init(ctx)
        CrashReport.list().forEach { it.delete() }
        check(!CrashReport.pending())
        CrashReport.record(Thread.currentThread(), IllegalStateException("boom"))
        check(CrashReport.pending())
        CrashReport.dismiss()
        check(!CrashReport.pending())
        Thread.sleep(2)
        repeat(8) { CrashReport.recordNonFatal("тест $it", RuntimeException("x$it")); Thread.sleep(2) }
        // 5 сбоев + 1 падение: сбои не вытеснили падение
        check(CrashReport.count() == 6) { "count=${CrashReport.count()}" }
        val f = CrashReport.buildFile()
        val text = f.readText()
        check("boom" in text && "Grabbit" in text) { text.take(300) }
    }

    @Test fun crashScreenStarts() {
        Robolectric.buildActivity(com.ytloader.app.ui.CrashActivity::class.java).setup().close()
    }

    @Test fun browserStarts() {
        Robolectric.buildActivity(BrowserActivity::class.java).setup().close()
    }
}

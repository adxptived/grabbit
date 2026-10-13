package com.ytloader.app

import android.app.Application
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import com.google.android.material.color.DynamicColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        AppLog.init(this)
        Engine.initFiles(this)
        applyTheme(Prefs.theme)
        if (Prefs.dynamicColors) DynamicColors.applyToActivitiesIfAvailable(this)
        Notifications.createChannels(this)
        DownloadRepo.init(this, scope)
        InfoFetcher.init(this)

        // отслеживаем, открыто ли приложение — тогда системные уведомления «Скачано» не нужны
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: android.app.Activity) {
                if (started++ == 0) Notifications.clearDone(this@App)
            }
            override fun onActivityStopped(a: android.app.Activity) { started = (started - 1).coerceAtLeast(0) }
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {}
            override fun onActivityResumed(a: android.app.Activity) {}
            override fun onActivityPaused(a: android.app.Activity) {}
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
            override fun onActivityDestroyed(a: android.app.Activity) {}
        })

        Thread.setDefaultUncaughtExceptionHandler(CrashLogger(Thread.getDefaultUncaughtExceptionHandler()))

        AppLog.i(
            "App",
            "Запуск ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · " +
                "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · " +
                "${Build.MANUFACTURER} ${Build.MODEL} · ABI ${Build.SUPPORTED_ABIS.joinToString()}"
        )
        Engine.start(this, scope)
    }

    companion object {
        @Volatile private var started = 0

        /** Пользователь сейчас в приложении. */
        val isForeground get() = started > 0

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun applyTheme(value: String) {
            AppCompatDelegate.setDefaultNightMode(
                when (value) {
                    "light" -> AppCompatDelegate.MODE_NIGHT_NO
                    "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
            )
        }
    }

    /** Пишет падения приложения в лог, чтобы их можно было отправить. */
    private class CrashLogger(private val next: Thread.UncaughtExceptionHandler?) :
        Thread.UncaughtExceptionHandler {
        override fun uncaughtException(t: Thread, e: Throwable) {
            AppLog.e("CRASH", "Падение в потоке ${t.name}", e)
            AppLog.flush()
            next?.uncaughtException(t, e)
        }
    }
}

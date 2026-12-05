package com.ytloader.app

import android.app.Application
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import com.google.android.material.color.DynamicColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class App : Application(), coil.ImageLoaderFactory {

    /**
     * Картинки: кэш на диске до 150 МБ и без учёта заголовков сервера —
     * превью не перекачиваются при каждом открытии списка.
     */
    override fun newImageLoader(): coil.ImageLoader = coil.ImageLoader.Builder(this)
        .okHttpClient { okhttp3.OkHttpClient.Builder().proxySelector(NetProxy.imageProxySelector).build() }
        .respectCacheHeaders(false)
        .crossfade(true)
        .diskCache {
            coil.disk.DiskCache.Builder()
                .directory(cacheDir.resolve("image_cache"))
                .maxSizeBytes(150L * 1024 * 1024)
                .build()
        }
        .memoryCache { coil.memory.MemoryCache.Builder(this).maxSizePercent(0.2).build() }
        .build()


    override fun onCreate() {
        super.onCreate()
        instance = this
        // P-15: StrictMode — самым первым шагом, чтобы видеть и дисковые операции самого запуска
        // (Prefs, AppLog, CrashReport), а не только то, что происходит после них.
        enableStrictMode()
        Prefs.init(this)
        AppLog.init(this)
        CrashReport.init(this)
        // экран ошибки живёт в своём процессе: движок, очередь и прочее ему не нужны
        if (processName().endsWith(":crash")) return
        // ловим падения как можно раньше — и при запуске тоже показываем экран с ошибкой
        Thread.setDefaultUncaughtExceptionHandler(CrashLogger(this, Thread.getDefaultUncaughtExceptionHandler()))
        // Каждый шаг запуска изолирован: сбой одного компонента (сеть, уведомления, обновления…)
        // попадает в отчёт, но не мешает открыть приложение. Так падение вроде 5.1–5.5.1
        // (нет разрешения на состояние сети) больше не закрывает Grabbit целиком.
        safe("Обновления") { AppUpdater.init(this) }
        safe("Файлы движка") { Engine.initFiles(this) }
        safe("Тема") {
            applyTheme(Prefs.theme)
            if (Prefs.dynamicColors) DynamicColors.applyToActivitiesIfAvailable(this)
        }
        safe("Уведомления") { Notifications.createChannels(this) }
        safe("Сеть") { NetworkGate.init(this) }
        safe("Обложки") { ThumbCache.init(this, scope) }
        // очередь загрузок — основа приложения: при сбое здесь падение честное, с экраном ошибки
        DownloadRepo.init(this, scope)
        safe("Кэш сведений") { InfoFetcher.init(this) }

        // отслеживаем, открыто ли приложение — тогда системные уведомления «Скачано» не нужны
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: android.app.Activity) {
                if (started++ == 0) Notifications.clearDone(this@App)
            }
            override fun onActivityStopped(a: android.app.Activity) { started = (started - 1).coerceAtLeast(0) }
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) { uiShown = true }
            override fun onActivityResumed(a: android.app.Activity) {}
            override fun onActivityPaused(a: android.app.Activity) {}
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
            override fun onActivityDestroyed(a: android.app.Activity) {}
        })

        AppLog.i(
            "App",
            "Запуск ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · " +
                "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · " +
                "${Build.MANUFACTURER} ${Build.MODEL} · ABI ${Build.SUPPORTED_ABIS.joinToString()}"
        )
        safe("Движок") { Engine.start(this, scope) }
        initDone = true
        // загрузки по расписанию: будильник на ближайшую (после чтения истории)
        scope.launch { DownloadRepo.loaded.first { it }; safe("Расписание") { Scheduler.arm(this@App) } }
        // виджет на рабочем столе следит за очередью
        safe("Виджет") { GrabbitWidget.observe(this, scope) }
    }

    private fun enableStrictMode() {
        if (!BuildConfig.DEBUG) return
        // отладочная сборка подсвечивает в логах работу с диском и сетью на главном потоке
        android.os.StrictMode.setThreadPolicy(
            android.os.StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites().detectNetwork().penaltyLog().build()
        )
        // незакрытые потоки/курсоры и утечки активити — тоже в лог (LeakCanary покажет цепочку ссылок)
        android.os.StrictMode.setVmPolicy(
            android.os.StrictMode.VmPolicy.Builder().detectLeakedClosableObjects().detectActivityLeaks()
                .detectLeakedRegistrationObjects().penaltyLog().build()
        )
    }

    /** Необязательный шаг: ошибка пишется в лог и отчёт, приложение продолжает работу. */
    private inline fun safe(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            if (e is OutOfMemoryError || e is VirtualMachineError) throw e
            CrashReport.recordNonFatal("запуск: $what", e)
        }
    }

    companion object {
        lateinit var instance: App
            private set

        @Volatile private var started = 0
        /** Было ли открыто хоть одно окно (тогда падение показываем на экране ошибки) */
        @Volatile private var uiShown = false
        @Volatile private var initDone = false

        /** Пользователь сейчас в приложении. */
        val isForeground get() = started > 0

        /** Ошибка в фоновой задаче пишется в лог, а не роняет приложение. */
        val crashGuard = kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
            // фоновая задача сломалась, но приложение живо — сохраняем в отчёт как нефатальную ошибку
            CrashReport.recordNonFatal("фоновая задача", e)
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + crashGuard)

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

    private fun processName(): String =
        if (Build.VERSION.SDK_INT >= 28) Application.getProcessName()
        else runCatching { java.io.File("/proc/self/cmdline").readText().trim('\u0000', ' ') }.getOrDefault("")

    /**
     * Пишет падение в лог и файл; если пользователь в приложении (или оно падает при запуске) —
     * открывает экран с текстом ошибки вместо молчаливого закрытия.
     */
    private class CrashLogger(private val app: App, private val next: Thread.UncaughtExceptionHandler?) :
        Thread.UncaughtExceptionHandler {
        override fun uncaughtException(t: Thread, e: Throwable) {
            // Robolectric runs the application inside Gradle's JVM. Let the test runner report the exception.
            if (Build.FINGERPRINT == "robolectric") {
                e.printStackTrace()
                next?.uncaughtException(t, e)
                return
            }
            CrashReport.record(t, e)
            runCatching {
                AppLog.e("CRASH", "Падение в потоке ${t.name}", e)
                AppLog.flush()
            }
            val visible = uiShown || isForeground || !initDone
            // упало в фоне (загрузка, будильник) — не мешаем, но оставляем уведомление с отчётом
            if (!visible) runCatching { Notifications.crashed(app) }
            if (visible && runCatching {
                    app.startActivity(
                        android.content.Intent(app, com.ytloader.app.ui.CrashActivity::class.java)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    )
                }.isSuccess
            ) {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
            next?.uncaughtException(t, e)
        }
    }
}

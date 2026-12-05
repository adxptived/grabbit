package com.ytloader.benchmark

import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Замеры холодного старта и плавности прокрутки вкладки «Загрузки» (Фаза 7 / §12).
 */
@RunWith(AndroidJUnit4::class)
class StartupAndDownloadsBenchmark {

    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun startupColdNone() = measureStartup(CompilationMode.None())

    @Test
    fun startupColdBaselineProfile() = measureStartup(
        CompilationMode.Partial(BaselineProfileMode.Require),
    )

    @Test
    fun scrollDownloadsFrameTiming() {
        benchmarkRule.measureRepeated(
            packageName = TARGET_PACKAGE,
            metrics = listOf(FrameTimingMetric()),
            compilationMode = CompilationMode.Partial(),
            iterations = 5,
            startupMode = StartupMode.WARM,
            setupBlock = {
                pressHome()
                startActivityAndWait()
                device.findObject(By.res(TARGET_PACKAGE, "navDownloads"))?.click()
                device.wait(Until.hasObject(By.res(TARGET_PACKAGE, "tasksList")), 5_000)
            },
        ) {
            val list = device.findObject(By.res(TARGET_PACKAGE, "tasksList")) ?: return@measureRepeated
            list.setGestureMargin(device.displayWidth / 5)
            list.fling(Direction.DOWN)
            device.waitForIdle()
            list.fling(Direction.UP)
            device.waitForIdle()
        }
    }

    private fun measureStartup(mode: CompilationMode) {
        benchmarkRule.measureRepeated(
            packageName = TARGET_PACKAGE,
            metrics = listOf(StartupTimingMetric()),
            compilationMode = mode,
            iterations = 5,
            startupMode = StartupMode.COLD,
        ) {
            pressHome()
            startActivityAndWait()
        }
    }

    private companion object {
        const val TARGET_PACKAGE = "com.ytloader.app"
    }
}

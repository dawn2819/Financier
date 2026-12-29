package com.financier.benchmark

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Generates an AOT Baseline Profile covering Login -> Dashboard -> Transactions scroll ->
 * Services Hub -> Reports -> Profile so release builds avoid cold JIT warmup overhead.
 */
@LargeTest
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {

    @get:Rule
    val rule = BaselineProfileRule()

    @Test
    fun generate() {
        rule.collect(
            packageName = ScreenNavigationAndScrollBenchmark.TARGET_PACKAGE,
            includeInStartupProfile = true
        ) {
            pressHome()
            startActivityAndWait()

            // Exercise Auth screen and, if already unlocked or logged in, exercise bottom tabs.
            if (device.wait(Until.hasObject(By.res(packageName, "bottom_nav")), 2_000L)) {
                for (tabId in listOf("transactionsFragment", "budgetFragment", "reportsFragment", "profileFragment", "dashboardFragment")) {
                    device.wait(Until.findObject(By.res(packageName, tabId)), 3_000L)?.click()
                    device.waitForIdle()
                    device.findObject(By.scrollable(true))?.apply {
                        setGestureMargin(device.displayWidth / 5)
                        fling(Direction.DOWN)
                        fling(Direction.UP)
                    }
                    device.waitForIdle()
                }
            }
        }
    }
}

package com.financier.benchmark

import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Measures frame timing (P50 / P90 / P95 / P99 and CPU frame duration) across bottom-tab
 * switches and RecyclerView scrolling inside MainActivity on a connected Android USB device.
 */
@LargeTest
@RunWith(AndroidJUnit4::class)
class ScreenNavigationAndScrollBenchmark {

    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun measureTabNavigationAndTransactionScroll() {
        benchmarkRule.measureRepeated(
            packageName = TARGET_PACKAGE,
            metrics = listOf(FrameTimingMetric()),
            compilationMode = CompilationMode.Partial(),
            startupMode = StartupMode.WARM,
            iterations = 5,
            setupBlock = {
                pressHome()
                startActivityAndWait()
                ensureLoggedIn()
            }
        ) {
            // 1. Scroll Dashboard screen
            device.findObject(By.scrollable(true))?.apply {
                setGestureMargin(device.displayWidth / 5)
                fling(Direction.DOWN)
                fling(Direction.UP)
            }
            device.waitForIdle()

            // 2. Switch to Transactions tab, filter/search, and scroll RecyclerView
            tapBottomTab("transactionsFragment")
            val txList = device.wait(
                Until.findObject(By.res(TARGET_PACKAGE, "rv_transactions")),
                UI_TIMEOUT_MS
            )
            txList?.apply {
                setGestureMargin(device.displayWidth / 5)
                fling(Direction.DOWN)
                fling(Direction.DOWN)
                fling(Direction.UP)
            }
            device.findObject(By.res(TARGET_PACKAGE, "et_search"))?.apply {
                text = "cafe"
                device.waitForIdle()
                text = ""
            }
            device.waitForIdle()

            // 3. Switch to Budget tab
            tapBottomTab("budgetFragment")
            device.findObject(By.scrollable(true))?.apply {
                setGestureMargin(device.displayWidth / 5)
                fling(Direction.DOWN)
                fling(Direction.UP)
            }
            device.waitForIdle()

            // 4. Switch to Reports tab
            tapBottomTab("reportsFragment")
            device.findObject(By.scrollable(true))?.apply {
                setGestureMargin(device.displayWidth / 5)
                fling(Direction.DOWN)
                fling(Direction.UP)
            }
            device.waitForIdle()

            // 5. Switch to Profile tab
            tapBottomTab("profileFragment")
            device.waitForIdle()

            // 6. Return to Dashboard & verify card_balance
            tapBottomTab("dashboardFragment")
            device.wait(Until.findObject(By.res(TARGET_PACKAGE, "iv_avatar")), UI_TIMEOUT_MS)?.click()
            device.waitForIdle()
            device.pressBack()
            device.wait(Until.hasObject(By.res(TARGET_PACKAGE, "card_balance")), UI_TIMEOUT_MS)
            device.waitForIdle()
        }
    }

    private fun MacrobenchmarkScope.tapBottomTab(tabResName: String) {
        val tab = device.wait(
            Until.findObject(By.res(TARGET_PACKAGE, tabResName)),
            UI_TIMEOUT_MS
        ) ?: return
        tab.click()
        device.waitForIdle()
    }

    private fun MacrobenchmarkScope.ensureLoggedIn() {
        val alreadyHome = device.wait(
            Until.hasObject(By.res(TARGET_PACKAGE, "bottom_nav")),
            AUTH_CHECK_TIMEOUT_MS
        )
        if (alreadyHome) return

        val args = InstrumentationRegistry.getArguments()
        val username = args.getString("demo_user") ?: DEFAULT_DEMO_USER
        val password = args.getString("demo_pass") ?: DEFAULT_DEMO_PASS

        // First attempt login in case the benchmark account already exists on this device.
        attemptLogin(username, password)
        if (device.wait(Until.hasObject(By.res(TARGET_PACKAGE, "bottom_nav")), AUTH_CHECK_TIMEOUT_MS)) {
            return
        }

        // Otherwise open RegisterDialog, create the account, and log in if needed.
        val registerBtn = device.findObject(By.res(TARGET_PACKAGE, "tv_register"))
        if (registerBtn != null) {
            registerBtn.click()
            val saveBtn = device.wait(
                Until.findObject(By.res(TARGET_PACKAGE, "btn_register_save")),
                UI_TIMEOUT_MS
            )
            if (saveBtn != null) {
                device.findObject(By.res(TARGET_PACKAGE, "et_display_name"))?.text = "Benchmark Demo"
                device.findObject(By.res(TARGET_PACKAGE, "et_reg_username"))?.text = username
                device.findObject(By.res(TARGET_PACKAGE, "et_reg_password"))?.text = password
                saveBtn.click()
                device.waitForIdle()
            }
        }

        if (!device.wait(Until.hasObject(By.res(TARGET_PACKAGE, "bottom_nav")), AUTH_CHECK_TIMEOUT_MS)) {
            attemptLogin(username, password)
            device.wait(Until.hasObject(By.res(TARGET_PACKAGE, "bottom_nav")), UI_TIMEOUT_MS)
        }
    }

    private fun MacrobenchmarkScope.attemptLogin(username: String, password: String) {
        val loginBtn = device.wait(
            Until.findObject(By.res(TARGET_PACKAGE, "btn_login")),
            UI_TIMEOUT_MS
        ) ?: return
        device.findObject(By.res(TARGET_PACKAGE, "et_username"))?.text = username
        device.findObject(By.res(TARGET_PACKAGE, "et_password"))?.text = password
        loginBtn.click()
        device.waitForIdle()
    }

    companion object {
        val TARGET_PACKAGE: String = BuildConfig.TARGET_PACKAGE
        private const val UI_TIMEOUT_MS = 5_000L
        private const val AUTH_CHECK_TIMEOUT_MS = 2_500L
        private const val DEFAULT_DEMO_USER = "bench_demo"
        private const val DEFAULT_DEMO_PASS = "BenchPass123!"
    }
}

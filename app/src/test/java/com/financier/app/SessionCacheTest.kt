package com.financier.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.financier.app.common.AuthVault
import com.financier.app.common.SecureStorageException
import com.financier.app.common.SessionManager
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionCacheTest {

    private lateinit var context: Context
    private val prefsOpenCount = AtomicInteger(0)
    private val throwOnPrefsAccess = AtomicBoolean(false)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        prefsOpenCount.set(0)
        throwOnPrefsAccess.set(false)
        context.getSharedPreferences("sc_test_financier_session", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("sc_test_financier_auth_vault", Context.MODE_PRIVATE).edit().clear().commit()
        AuthVault.setTestProviders(
            prefsProvider = { ctx, name ->
                if (throwOnPrefsAccess.get()) {
                    throw SecureStorageException("Simulated Keystore outage")
                }
                prefsOpenCount.incrementAndGet()
                ctx.getSharedPreferences("sc_test_$name", Context.MODE_PRIVATE)
            },
            pinProtector = null
        )
    }

    @After
    fun tearDown() {
        SessionManager.resetForTest()
        AuthVault.setTestProviders(null, null)
        context.getSharedPreferences("sc_test_financier_session", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("sc_test_financier_auth_vault", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun hotReadsAndUserActivityTouch_serveFromRamWithoutReopeningPrefs() {
        SessionManager.saveSession(
            context = context,
            userId = 42L,
            username = "alice",
            displayName = "Alice",
            role = "user",
            avatarColor = "#9A4771",
            nowElapsedMs = 1_000L,
            bootCount = 1
        )
        val opensAfterSave = prefsOpenCount.get()
        assertEquals(1, opensAfterSave)

        // Repeated UI reads & touches within 15s window never re-open EncryptedSharedPreferences
        repeat(200) { idx ->
            val t = 1_000L + (idx * 50L) // max 10_950L (< 15s threshold from 1_000L)
            SessionManager.recordUserActivity(context, nowElapsedMs = t, bootCount = 1)
            assertFalse(SessionManager.requiresReauthentication(context, nowElapsedMs = t, bootCount = 1))
            assertEquals(42L, SessionManager.getUserId(context))
            assertEquals("alice", SessionManager.getUsername(context))
            assertEquals("Alice", SessionManager.getDisplayName(context))
            assertTrue(SessionManager.isLoggedIn(context))
            assertFalse(SessionManager.isLocked(context))
        }
        SessionManager.awaitFlushForTest()

        assertEquals(opensAfterSave, prefsOpenCount.get())
    }

    @Test
    fun activityFlush_throttlesUnder15sFlushesOnThresholdAndNeverLeavesDiskNewerThanRam() {
        val rawPrefs = context.getSharedPreferences("sc_test_financier_session", Context.MODE_PRIVATE)
        SessionManager.saveSession(
            context = context,
            userId = 7L,
            username = "alice",
            displayName = "Alice",
            role = "user",
            avatarColor = "#9A4771",
            nowElapsedMs = 10_000L,
            bootCount = 1
        )
        assertEquals(10_000L, rawPrefs.getLong("last_activity_elapsed_ms", -1L))

        // Activity at +5s updates RAM immediately (extends timeout window) but does NOT flush to disk yet
        SessionManager.recordUserActivity(context, nowElapsedMs = 15_000L, bootCount = 1)
        SessionManager.awaitFlushForTest()
        assertEquals(10_000L, rawPrefs.getLong("last_activity_elapsed_ms", -1L))

        // Timeout evaluated against RAM (194_999 - 15_000 < 180_000 -> unlocked)
        assertTrue(SessionManager.isSessionUnlocked(context, nowElapsedMs = 194_999L, bootCount = 1))

        // Simulate explicit onPause/onStop flush -> writes 15_000L to disk in background
        SessionManager.flushActivity(context)
        SessionManager.awaitFlushForTest()
        assertEquals(15_000L, rawPrefs.getLong("last_activity_elapsed_ms", -1L))

        // Passing 15s from last flush triggers throttled async flush
        SessionManager.recordUserActivity(context, nowElapsedMs = 31_000L, bootCount = 1)
        SessionManager.awaitFlushForTest()
        assertEquals(31_000L, rawPrefs.getLong("last_activity_elapsed_ms", -1L))

        // Backgrounding + clearing background keeps disk accurate after async flush
        SessionManager.markBackgrounded(context, nowElapsedMs = 35_000L, bootCount = 1)
        assertEquals(35_000L, rawPrefs.getLong("backgrounded_elapsed_ms", -1L))

        SessionManager.clearBackgroundedAt(context, nowElapsedMs = 40_000L, bootCount = 1)
        SessionManager.awaitFlushForTest()
        assertEquals(-1L, rawPrefs.getLong("backgrounded_elapsed_ms", -1L))
        assertEquals(40_000L, rawPrefs.getLong("last_activity_elapsed_ms", -1L))
    }

    @Test
    fun lockTransition_writesSynchronouslyAndFailClosesWhenKeystoreBreaks() {
        val rawPrefs = context.getSharedPreferences("sc_test_financier_session", Context.MODE_PRIVATE)
        SessionManager.saveSession(
            context = context,
            userId = 9L,
            username = "bob",
            displayName = "Bob",
            role = "user",
            avatarColor = "#9A4771",
            nowElapsedMs = 5_000L,
            bootCount = 1
        )

        // Queued activity followed by lockSession must end locked both in RAM and on disk
        SessionManager.recordUserActivity(context, nowElapsedMs = 25_000L, bootCount = 1)
        SessionManager.lockSession(context)
        SessionManager.awaitFlushForTest()

        assertTrue(SessionManager.isLocked(context))
        assertFalse(SessionManager.isSessionUnlocked(context, nowElapsedMs = 26_000L, bootCount = 1))
        assertTrue(rawPrefs.getBoolean("is_locked", false))
        assertEquals("", rawPrefs.getString("session_token", ""))

        // Simulating Keystore failure while uncached fails closed cleanly
        SessionManager.resetForTest()
        throwOnPrefsAccess.set(true)
        assertFalse(SessionManager.isSecureStorageHealthy(context))
        assertTrue(SessionManager.isLocked(context))
        assertFalse(SessionManager.isSessionUnlocked(context, nowElapsedMs = 26_000L, bootCount = 1))
        assertTrue(SessionManager.requiresReauthentication(context, nowElapsedMs = 26_000L, bootCount = 1))
        assertEquals("", SessionManager.getSessionToken(context, nowElapsedMs = 26_000L, bootCount = 1))
    }

    @Test
    fun concurrentReadsActivitiesAndLock_neverExposeUnlockedStateAfterLock() {
        SessionManager.saveSession(
            context = context,
            userId = 15L,
            username = "alice",
            displayName = "Alice",
            role = "user",
            avatarColor = "#9A4771",
            nowElapsedMs = 1_000L,
            bootCount = 1
        )

        val workerCount = 16
        val pool = Executors.newFixedThreadPool(workerCount)
        val startLatch = CountDownLatch(1)
        val lockComplete = AtomicBoolean(false)
        val sawUnlockedAfterLock = AtomicBoolean(false)

        try {
            val futures = (0 until workerCount).map { threadIdx ->
                pool.submit {
                    startLatch.await()
                    repeat(150) { step ->
                        val t = 1_000L + step * 500L + threadIdx
                        if (threadIdx == 0 && step == 50) {
                            SessionManager.lockSession(context)
                            lockComplete.set(true)
                        } else {
                            SessionManager.recordUserActivity(context, nowElapsedMs = t, bootCount = 1)
                            val unlocked = SessionManager.isSessionUnlocked(context, nowElapsedMs = t, bootCount = 1)
                            val token = SessionManager.getSessionToken(context, nowElapsedMs = t, bootCount = 1)
                            if (lockComplete.get() && (unlocked || token.isNotEmpty())) {
                                sawUnlockedAfterLock.set(true)
                            }
                        }
                    }
                }
            }
            startLatch.countDown()
            futures.forEach { it.get(15, TimeUnit.SECONDS) }
            SessionManager.awaitFlushForTest()

            assertTrue(lockComplete.get())
            assertFalse("No thread may observe an unlocked session after lockSession committed", sawUnlockedAfterLock.get())
            assertTrue(SessionManager.isLocked(context))
            assertEquals("", SessionManager.getSessionToken(context, nowElapsedMs = 10_000L, bootCount = 1))
        } finally {
            pool.shutdownNow()
        }
    }
}

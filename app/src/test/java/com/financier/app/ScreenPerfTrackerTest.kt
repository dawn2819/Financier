package com.financier.app

import android.app.Activity
import com.financier.app.common.ScreenMetricsRecorder
import com.financier.app.common.ScreenPerfTracker
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScreenPerfTrackerTest {

    @Test
    fun recorder_computesPercentilesAndJankRatePerScreen() {
        val recorder = ScreenMetricsRecorder()
        for (ms in 1..20) {
            val isJank = ms > 16
            recorder.recordFrame("transactionsFragment", ms * 1_000_000L, isJank)
        }
        recorder.recordFrame("dashboardFragment", 8_000_000L, false)

        val txSnap = recorder.snapshotFor("transactionsFragment")!!
        assertEquals(20L, txSnap.totalFrames)
        assertEquals(4L, txSnap.jankFrames)
        assertEquals(20.0, txSnap.jankPercent, 0.01)
        assertEquals(10.5, txSnap.avgUiMs, 0.01)
        assertEquals(10.0, txSnap.p50UiMs, 0.01)
        assertEquals(19.0, txSnap.p95UiMs, 0.01)
        assertEquals(20.0, txSnap.p99UiMs, 0.01)
        assertEquals(20.0, txSnap.maxUiMs, 0.01)

        val dashSnap = recorder.snapshotFor("dashboardFragment")!!
        assertEquals(1L, dashSnap.totalFrames)
        assertEquals(0L, dashSnap.jankFrames)
        assertEquals(8.0, dashSnap.p95UiMs, 0.01)
    }

    @Test
    fun recorder_boundsSampleBufferWhilePreservingTotalsAndMax() {
        val recorder = ScreenMetricsRecorder(sampleCapacity = 5)
        repeat(5) {
            recorder.recordFrame("reportsFragment", 100_000_000L, true)
        }
        repeat(5) {
            recorder.recordFrame("reportsFragment", 5_000_000L, false)
        }

        val snap = recorder.snapshotFor("reportsFragment")!!
        assertEquals(10L, snap.totalFrames)
        assertEquals(5L, snap.jankFrames)
        assertEquals(50.0, snap.jankPercent, 0.01)
        assertEquals(100.0, snap.maxUiMs, 0.01)
        assertEquals(5.0, snap.p95UiMs, 0.01)
    }

    @Test
    fun sanitizeAndJsonSerialization_produceValidPayload() {
        assertEquals("unknown", ScreenMetricsRecorder.sanitizeScreenName(null))
        assertEquals("unknown", ScreenMetricsRecorder.sanitizeScreenName("   "))
        val weird = "screen:\"dashboard\"\n\$amount=" + "x".repeat(60)
        val sanitized = ScreenMetricsRecorder.sanitizeScreenName(weird)
        assertTrue(sanitized.length <= 48)
        assertTrue(!sanitized.contains("\""))
        assertTrue(!sanitized.contains("\n"))

        val recorder = ScreenMetricsRecorder()
        recorder.recordFrame("dashboardFragment", 12_500_000L, false)
        val json = JSONObject(recorder.toJson(1_700_000_000_000L))
        assertEquals(1L, json.getLong("totalFrames"))
        assertEquals(0L, json.getLong("jankFrames"))
        val screens = json.getJSONArray("screens")
        assertEquals(1, screens.length())
        assertEquals("dashboardFragment", screens.getJSONObject(0).getString("screen"))
        assertEquals(12.5, screens.getJSONObject(0).getDouble("p95UiMs"), 0.01)
    }

    @Test
    fun trackerLifecycle_handlesActivityLifecycleSafelyUnderRobolectric() {
        ScreenPerfTracker.resetForTest()
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()

        ScreenPerfTracker.setCurrentScreen(activity, "dashboardFragment")
        ScreenPerfTracker.setInteractionState(activity, "scrolling")
        ScreenPerfTracker.onActivityResumed(activity)
        ScreenPerfTracker.setCurrentScreen(activity, "transactionsFragment")
        ScreenPerfTracker.onActivityPaused(activity)
        ScreenPerfTracker.onActivityDestroyed(activity)

        val traceResult = ScreenPerfTracker.traceSection("ScreenPerfTrackerTest#section") { 42 }
        assertEquals(42, traceResult)
    }

    @Test
    fun recorder_tracksPerScreenInteractionMetrics() {
        val recorder = ScreenMetricsRecorder()
        recorder.recordFrame("transactionsFragment", "scrolling", 22_000_000L, true)
        recorder.recordFrame("transactionsFragment", "scrolling", 8_000_000L, false)
        recorder.recordFrame("transactionsFragment", "idle", 5_000_000L, false)

        val scrollSnap = recorder.snapshotForInteraction("transactionsFragment", "scrolling")!!
        assertEquals(2L, scrollSnap.totalFrames)
        assertEquals(1L, scrollSnap.jankFrames)
        assertEquals(50.0, scrollSnap.jankPercent, 0.01)

        val json = JSONObject(recorder.toJson(1_700_000_000_000L))
        val interactions = json.getJSONArray("interactions")
        assertEquals(2, interactions.length())
    }
}

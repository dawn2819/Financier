package com.financier.app.common

import android.app.Activity
import android.content.Context
import android.os.Trace
import android.util.Log
import androidx.metrics.performance.FrameData
import androidx.metrics.performance.JankStats
import androidx.metrics.performance.PerformanceMetricsState
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.Executors
import kotlin.math.ceil

/**
 * Aggregated frame timing and jank statistics for a single logical screen.
 */
data class ScreenPerfSnapshot(
    val screenName: String,
    val totalFrames: Long,
    val jankFrames: Long,
    val jankPercent: Double,
    val avgUiMs: Double,
    val p50UiMs: Double,
    val p95UiMs: Double,
    val p99UiMs: Double,
    val maxUiMs: Double
) {
    fun formatLogLine(): String = String.format(
        Locale.US,
        "SUMMARY screen=%s frames=%d jank=%d (%.2f%%) avg=%.2fms p50=%.2fms p95=%.2fms p99=%.2fms max=%.2fms",
        screenName,
        totalFrames,
        jankFrames,
        jankPercent,
        avgUiMs,
        p50UiMs,
        p95UiMs,
        p99UiMs,
        maxUiMs
    )
}

/**
 * Thread-safe, zero-PII frame duration accumulator used by [ScreenPerfTracker].
 * Separated from Android window APIs so percentile math and JSON export are directly unit-testable.
 */
class ScreenMetricsRecorder(
    private val sampleCapacity: Int = DEFAULT_SAMPLE_CAPACITY
) {
    private class Accumulator(
        val screenName: String,
        sampleCapacity: Int
    ) {
        var totalFrames: Long = 0L
        var jankFrames: Long = 0L
        var totalDurationNanos: Long = 0L
        var maxDurationNanos: Long = 0L
        private val samples = LongArray(sampleCapacity.coerceAtLeast(1))
        private var sampleCount = 0
        private var writeIndex = 0

        fun record(durationNanos: Long, isJank: Boolean) {
            val safeNanos = durationNanos.coerceAtLeast(0L)
            totalFrames++
            if (isJank) {
                jankFrames++
            }
            totalDurationNanos += safeNanos
            if (safeNanos > maxDurationNanos) {
                maxDurationNanos = safeNanos
            }
            samples[writeIndex] = safeNanos
            writeIndex = (writeIndex + 1) % samples.size
            if (sampleCount < samples.size) {
                sampleCount++
            }
        }

        fun snapshot(): ScreenPerfSnapshot {
            if (totalFrames == 0L || sampleCount == 0) {
                return ScreenPerfSnapshot(
                    screenName = screenName,
                    totalFrames = totalFrames,
                    jankFrames = jankFrames,
                    jankPercent = 0.0,
                    avgUiMs = 0.0,
                    p50UiMs = 0.0,
                    p95UiMs = 0.0,
                    p99UiMs = 0.0,
                    maxUiMs = 0.0
                )
            }
            val sorted = samples.copyOf(sampleCount)
            sorted.sort()
            return ScreenPerfSnapshot(
                screenName = screenName,
                totalFrames = totalFrames,
                jankFrames = jankFrames,
                jankPercent = (jankFrames * 100.0) / totalFrames,
                avgUiMs = (totalDurationNanos.toDouble() / totalFrames) / NANOS_PER_MS,
                p50UiMs = percentileSorted(sorted, 0.50) / NANOS_PER_MS,
                p95UiMs = percentileSorted(sorted, 0.95) / NANOS_PER_MS,
                p99UiMs = percentileSorted(sorted, 0.99) / NANOS_PER_MS,
                maxUiMs = maxDurationNanos.toDouble() / NANOS_PER_MS
            )
        }
    }

    private val lock = Any()
    private val buckets = LinkedHashMap<String, Accumulator>()
    private val interactionBuckets = LinkedHashMap<String, Accumulator>()

    fun recordFrame(screenName: String?, durationNanos: Long, isJank: Boolean) {
        recordFrame(screenName = screenName, interaction = null, durationNanos = durationNanos, isJank = isJank)
    }

    fun recordFrame(
        screenName: String?,
        interaction: String?,
        durationNanos: Long,
        isJank: Boolean
    ) {
        val safeName = sanitizeScreenName(screenName)
        val safeInteraction = interaction?.takeIf { it.isNotBlank() }?.let { sanitizeScreenName(it) }
        synchronized(lock) {
            val acc = buckets.getOrPut(safeName) { Accumulator(safeName, sampleCapacity) }
            acc.record(durationNanos, isJank)
            if (safeInteraction != null) {
                val interKey = "$safeName:$safeInteraction"
                val interAcc = interactionBuckets.getOrPut(interKey) { Accumulator(interKey, sampleCapacity) }
                interAcc.record(durationNanos, isJank)
            }
        }
    }

    fun snapshotForInteraction(screenName: String?, interaction: String?): ScreenPerfSnapshot? {
        val interKey = "${sanitizeScreenName(screenName)}:${sanitizeScreenName(interaction)}"
        synchronized(lock) {
            return interactionBuckets[interKey]?.snapshot()
        }
    }

    fun allInteractionSnapshots(): List<ScreenPerfSnapshot> = synchronized(lock) {
        interactionBuckets.values.map { it.snapshot() }
    }

    fun snapshotFor(screenName: String?): ScreenPerfSnapshot? {
        val safeName = sanitizeScreenName(screenName)
        synchronized(lock) {
            return buckets[safeName]?.snapshot()
        }
    }

    fun allSnapshots(): List<ScreenPerfSnapshot> = synchronized(lock) {
        buckets.values.map { it.snapshot() }
    }

    fun reset() {
        synchronized(lock) {
            buckets.clear()
            interactionBuckets.clear()
        }
    }

    fun toJson(updatedAtEpochMs: Long): String {
        val list = allSnapshots()
        val interactions = allInteractionSnapshots()
        var overallFrames = 0L
        var overallJank = 0L
        for (item in list) {
            overallFrames += item.totalFrames
            overallJank += item.jankFrames
        }
        val overallJankPct = if (overallFrames == 0L) 0.0 else (overallJank * 100.0) / overallFrames

        val sb = StringBuilder(256)
        sb.append("{\n")
        sb.append("  \"updatedAtEpochMs\": ").append(updatedAtEpochMs).append(",\n")
        sb.append("  \"totalFrames\": ").append(overallFrames).append(",\n")
        sb.append("  \"jankFrames\": ").append(overallJank).append(",\n")
        sb.append(String.format(Locale.US, "  \"overallJankPercent\": %.2f,\n", overallJankPct))
        sb.append("  \"screens\": [\n")
        list.forEachIndexed { idx, s ->
            sb.append("    {\n")
            sb.append("      \"screen\": \"").append(escapeJson(s.screenName)).append("\",\n")
            sb.append("      \"frames\": ").append(s.totalFrames).append(",\n")
            sb.append("      \"jankFrames\": ").append(s.jankFrames).append(",\n")
            sb.append(String.format(Locale.US, "      \"jankPercent\": %.2f,\n", s.jankPercent))
            sb.append(String.format(Locale.US, "      \"avgUiMs\": %.2f,\n", s.avgUiMs))
            sb.append(String.format(Locale.US, "      \"p50UiMs\": %.2f,\n", s.p50UiMs))
            sb.append(String.format(Locale.US, "      \"p95UiMs\": %.2f,\n", s.p95UiMs))
            sb.append(String.format(Locale.US, "      \"p99UiMs\": %.2f,\n", s.p99UiMs))
            sb.append(String.format(Locale.US, "      \"maxUiMs\": %.2f\n", s.maxUiMs))
            sb.append("    }")
            if (idx < list.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ],\n")
        sb.append("  \"interactions\": [\n")
        interactions.forEachIndexed { idx, s ->
            sb.append("    {\n")
            sb.append("      \"key\": \"").append(escapeJson(s.screenName)).append("\",\n")
            sb.append("      \"frames\": ").append(s.totalFrames).append(",\n")
            sb.append("      \"jankFrames\": ").append(s.jankFrames).append(",\n")
            sb.append(String.format(Locale.US, "      \"jankPercent\": %.2f,\n", s.jankPercent))
            sb.append(String.format(Locale.US, "      \"p95UiMs\": %.2f,\n", s.p95UiMs))
            sb.append(String.format(Locale.US, "      \"maxUiMs\": %.2f\n", s.maxUiMs))
            sb.append("    }")
            if (idx < interactions.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ]\n")
        sb.append("}\n")
        return sb.toString()
    }

    companion object {
        const val DEFAULT_SAMPLE_CAPACITY = 1024
        private const val MAX_SCREEN_NAME_LEN = 48
        private const val NANOS_PER_MS = 1_000_000.0

        fun sanitizeScreenName(raw: String?): String {
            if (raw.isNullOrBlank()) return "unknown"
            val builder = StringBuilder(raw.length.coerceAtMost(MAX_SCREEN_NAME_LEN))
            for (ch in raw) {
                if (builder.length >= MAX_SCREEN_NAME_LEN) break
                val valid = (ch in 'a'..'z') ||
                    (ch in 'A'..'Z') ||
                    (ch in '0'..'9') ||
                    ch == '_' ||
                    ch == '-' ||
                    ch == '.' ||
                    ch == '/'
                builder.append(if (valid) ch else '_')
            }
            val cleaned = builder.toString().trim('_')
            return cleaned.ifEmpty { "unknown" }
        }

        private fun percentileSorted(sorted: LongArray, fraction: Double): Double {
            if (sorted.isEmpty()) return 0.0
            val index = (ceil(fraction * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
            return sorted[index].toDouble()
        }

        private fun escapeJson(value: String): String = buildString(value.length) {
            for (ch in value) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }
    }
}

/**
 * Application-wide JankStats coordinator that tracks per-screen frame timing and jank rates
 * without recording any user or financial data.
 */
object ScreenPerfTracker {

    const val TAG = "FinancierJank"
    private const val STATE_KEY_SCREEN = "screen"
    private const val STATE_KEY_INTERACTION = "interaction"
    private const val INTERACTION_IDLE = "idle"
    private const val PERF_DIR_NAME = "perf"
    private const val SUMMARY_FILE_NAME = "jank_summary.json"
    private const val MAX_TRACE_NAME_LEN = 127

    private val recorder = ScreenMetricsRecorder()
    private val trackedWindows = WeakHashMap<Activity, JankStats>()
    private val activityScreens = WeakHashMap<Activity, String>()
    private val activityInteractions = WeakHashMap<Activity, String>()
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "financier-jank-io").apply { isDaemon = true }
    }

    private val frameListener = JankStats.OnFrameListener { frameData: FrameData ->
        var screen = "unknown"
        var interaction = INTERACTION_IDLE
        val states = frameData.states
        for (i in 0 until states.size) {
            val state = states[i]
            if (state.key == STATE_KEY_SCREEN) {
                screen = state.value
            } else if (state.key == STATE_KEY_INTERACTION) {
                interaction = state.value
            }
        }
        recorder.recordFrame(screen, interaction, frameData.frameDurationUiNanos, frameData.isJank)
    }

    fun setCurrentScreen(activity: Activity, screenName: String) {
        val safeName = ScreenMetricsRecorder.sanitizeScreenName(screenName)
        val previous = synchronized(this) {
            activityScreens.put(activity, safeName)
        }
        if (previous != null && previous != safeName) {
            logScreenSummary(previous)
        }
        pushState(activity, STATE_KEY_SCREEN, safeName)
    }

    fun setInteractionState(activity: Activity, interaction: String) {
        val safeInteraction = ScreenMetricsRecorder.sanitizeScreenName(interaction)
        synchronized(this) {
            if (activityInteractions[activity] == safeInteraction) return
            activityInteractions[activity] = safeInteraction
        }
        pushState(activity, STATE_KEY_INTERACTION, safeInteraction)
    }

    fun attachRecyclerViewScrollTracking(activity: Activity?, recyclerView: RecyclerView) {
        if (activity == null) return
        recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                val stateLabel = if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    INTERACTION_IDLE
                } else {
                    "scrolling"
                }
                setInteractionState(activity, stateLabel)
            }
        })
    }

    inline fun <T> traceSection(label: String, block: () -> T): T {
        val safeLabel = label.take(127)
        val started = runCatching {
            Trace.beginSection(safeLabel)
            true
        }.getOrDefault(false)
        return try {
            block()
        } finally {
            if (started) {
                runCatching { Trace.endSection() }
            }
        }
    }

    fun onActivityResumed(activity: Activity) {
        val (activeScreen, activeInteraction) = synchronized(this) {
            val screen = activityScreens[activity]
                ?: ScreenMetricsRecorder.sanitizeScreenName(activity.javaClass.simpleName).also {
                    activityScreens[activity] = it
                }
            val interaction = activityInteractions[activity] ?: INTERACTION_IDLE.also {
                activityInteractions[activity] = it
            }
            screen to interaction
        }
        val window = activity.window ?: return
        val decorView = runCatching { window.peekDecorView() }.getOrNull() ?: return

        runCatching {
            val state = PerformanceMetricsState.getHolderForHierarchy(decorView).state
            state?.putState(STATE_KEY_SCREEN, activeScreen)
            state?.putState(STATE_KEY_INTERACTION, activeInteraction)
        }

        val stats = synchronized(this) {
            trackedWindows[activity] ?: runCatching {
                JankStats.createAndTrack(window, frameListener)
            }.getOrNull()?.also { created ->
                trackedWindows[activity] = created
            }
        } ?: return

        runCatching { stats.isTrackingEnabled = true }
    }

    fun onActivityPaused(activity: Activity) {
        val currentScreen = synchronized(this) {
            runCatching { trackedWindows[activity]?.isTrackingEnabled = false }
            activityScreens[activity]
        }
        if (currentScreen != null) {
            logScreenSummary(currentScreen)
        }
        flushSnapshotAsync(activity.applicationContext)
    }

    fun onActivityDestroyed(activity: Activity) {
        synchronized(this) {
            trackedWindows.remove(activity)
            activityScreens.remove(activity)
            activityInteractions.remove(activity)
        }
    }

    fun flushSnapshotAsync(context: Context) {
        val appContext = context.applicationContext
        val payload = recorder.toJson(System.currentTimeMillis())
        runCatching {
            ioExecutor.execute {
                runCatching {
                    val dir = File(appContext.filesDir, PERF_DIR_NAME)
                    if (!dir.exists()) {
                        dir.mkdirs()
                    }
                    File(dir, SUMMARY_FILE_NAME).writeText(payload)
                }
            }
        }
    }

    fun currentSnapshots(): List<ScreenPerfSnapshot> = recorder.allSnapshots()

    fun resetForTest() {
        recorder.reset()
        synchronized(this) {
            trackedWindows.clear()
            activityScreens.clear()
            activityInteractions.clear()
        }
    }

    private fun pushState(activity: Activity, key: String, value: String) {
        val decorView = runCatching { activity.window?.peekDecorView() }.getOrNull() ?: return
        runCatching {
            PerformanceMetricsState.getHolderForHierarchy(decorView).state
                ?.putState(key, value)
        }
    }

    private fun logScreenSummary(screenName: String) {
        val snap = recorder.snapshotFor(screenName) ?: return
        if (snap.totalFrames == 0L) return
        runCatching {
            Log.i(TAG, snap.formatLogLine())
        }
    }
}

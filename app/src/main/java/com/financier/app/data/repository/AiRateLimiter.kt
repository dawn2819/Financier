package com.financier.app.data.repository

import android.content.Context
import android.os.SystemClock
import com.financier.app.common.AuthVault
import com.financier.app.common.SecureStorageException
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-profile rate limiter and single in-flight request coordinator for Gemini Cloud calls.
 * Enforces:
 * - At most 1 active in-flight cloud/AI dispatch per userId.
 * - Persistent per-profile sliding window quota and finite exponential backoff on HTTP 429.
 * - Honoring HTTP Retry-After headers within bounded limits without auto-retrying write actions.
 */
object AiRateLimiter {

    private const val PREF_NAME = "financier_auth_vault"
    const val WINDOW_MS = 60_000L
    const val MAX_REQUESTS_PER_WINDOW = 8
    const val MIN_RETRY_AFTER_MS = 1_000L
    const val MAX_COOLDOWN_MS = 120_000L
    private val BACKOFF_429_SECONDS = intArrayOf(5, 15, 30, 60, 120)

    private val inFlightProfiles = ConcurrentHashMap<Long, String>()

    sealed class AcquireResult {
        data class Acquired(val requestTag: String) : AcquireResult()
        object AlreadyInFlight : AcquireResult()
        data class RateLimited(val waitSeconds: Long) : AcquireResult()
    }

    fun tryAcquire(
        context: Context,
        userId: Long,
        requestTag: String,
        isCloudRequest: Boolean,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        bootCount: Int = AuthVault.readBootCount(context)
    ): AcquireResult {
        if (userId <= 0L) return AcquireResult.RateLimited(1L)

        // Enforce max 1 concurrent request per profile across button + keyboard triggers.
        if (inFlightProfiles.putIfAbsent(userId, requestTag) != null) {
            return AcquireResult.AlreadyInFlight
        }

        if (!isCloudRequest) {
            return AcquireResult.Acquired(requestTag)
        }

        val remainingCooldown = getRemainingCooldownMs(context, userId, nowElapsedMs, bootCount)
        if (remainingCooldown > 0L) {
            inFlightProfiles.remove(userId, requestTag)
            return AcquireResult.RateLimited(((remainingCooldown + 999L) / 1000L).coerceAtLeast(1L))
        }

        val windowWait = checkAndRecordWindowRequest(context, userId, nowElapsedMs, bootCount)
        if (windowWait > 0L) {
            inFlightProfiles.remove(userId, requestTag)
            return AcquireResult.RateLimited(((windowWait + 999L) / 1000L).coerceAtLeast(1L))
        }

        return AcquireResult.Acquired(requestTag)
    }

    fun release(userId: Long, requestTag: String) {
        inFlightProfiles.remove(userId, requestTag)
    }

    fun getRemainingCooldownMs(
        context: Context,
        userId: Long,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        bootCount: Int = AuthVault.readBootCount(context)
    ): Long {
        val prefs = try {
            AuthVault.openEncryptedPrefs(context, PREF_NAME)
        } catch (_: SecureStorageException) {
            return MAX_COOLDOWN_MS
        }
        val durationMs = prefs.getLong("ai_rl_dur_$userId", 0L)
        if (durationMs <= 0L) return 0L

        val savedElapsed = prefs.getLong("ai_rl_elapsed_$userId", -1L)
        val savedBoot = prefs.getInt("ai_rl_boot_$userId", -1)

        if (savedElapsed < 0L || savedBoot < 0 || bootCount < 0 || savedBoot != bootCount || nowElapsedMs < savedElapsed) {
            prefs.edit()
                .putLong("ai_rl_elapsed_$userId", nowElapsedMs)
                .putInt("ai_rl_boot_$userId", bootCount)
                .commit()
            return durationMs
        }

        val elapsed = nowElapsedMs - savedElapsed
        val remaining = durationMs - elapsed
        return if (remaining <= 0L) {
            prefs.edit().putLong("ai_rl_dur_$userId", 0L).commit()
            0L
        } else {
            remaining
        }
    }

    fun recordHttp429Cooldown(
        context: Context,
        userId: Long,
        retryAfterHeader: String?,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        bootCount: Int = AuthVault.readBootCount(context)
    ): Long {
        if (userId <= 0L) return 0L
        val prefs = try {
            AuthVault.openEncryptedPrefs(context, PREF_NAME)
        } catch (_: SecureStorageException) {
            return MAX_COOLDOWN_MS
        }

        val streak = prefs.getInt("ai_rl_429_streak_$userId", 0)
        val backoffSec = BACKOFF_429_SECONDS[streak.coerceIn(0, BACKOFF_429_SECONDS.lastIndex)]
        val retryAfterMs = parseRetryAfterMs(retryAfterHeader) ?: 0L
        val cooldownMs = maxOf(backoffSec * 1000L, retryAfterMs).coerceIn(MIN_RETRY_AFTER_MS, MAX_COOLDOWN_MS)

        prefs.edit()
            .putInt("ai_rl_429_streak_$userId", streak + 1)
            .putLong("ai_rl_dur_$userId", cooldownMs)
            .putLong("ai_rl_elapsed_$userId", nowElapsedMs)
            .putInt("ai_rl_boot_$userId", bootCount)
            .commit()

        return (cooldownMs + 999L) / 1000L
    }

    fun recordCloudSuccess(context: Context, userId: Long) {
        if (userId <= 0L) return
        runCatching {
            AuthVault.openEncryptedPrefs(context, PREF_NAME).edit()
                .putInt("ai_rl_429_streak_$userId", 0)
                .putLong("ai_rl_dur_$userId", 0L)
                .commit()
        }
    }

    internal fun parseRetryAfterMs(headerValue: String?): Long? {
        val raw = headerValue?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val seconds = raw.toLongOrNull() ?: return null
        if (seconds <= 0L) return MIN_RETRY_AFTER_MS
        return (seconds * 1000L).coerceAtMost(MAX_COOLDOWN_MS)
    }

    private fun checkAndRecordWindowRequest(
        context: Context,
        userId: Long,
        nowElapsedMs: Long,
        bootCount: Int
    ): Long {
        val prefs = try {
            AuthVault.openEncryptedPrefs(context, PREF_NAME)
        } catch (_: SecureStorageException) {
            return MAX_COOLDOWN_MS
        }
        val savedBoot = prefs.getInt("ai_rl_win_boot_$userId", -1)
        val raw = if (savedBoot == bootCount && bootCount >= 0) {
            prefs.getString("ai_rl_win_$userId", "").orEmpty()
        } else {
            ""
        }
        val recent = raw.split(',')
            .mapNotNull { it.toLongOrNull() }
            .filter { ts -> ts <= nowElapsedMs && (nowElapsedMs - ts) < WINDOW_MS }
            .toMutableList()

        if (recent.size >= MAX_REQUESTS_PER_WINDOW) {
            val oldest = recent.minOrNull() ?: nowElapsedMs
            val waitMs = (WINDOW_MS - (nowElapsedMs - oldest)).coerceAtLeast(MIN_RETRY_AFTER_MS)
            prefs.edit()
                .putString("ai_rl_win_$userId", recent.joinToString(","))
                .putInt("ai_rl_win_boot_$userId", bootCount)
                .commit()
            return waitMs
        }

        recent.add(nowElapsedMs)
        prefs.edit()
            .putString("ai_rl_win_$userId", recent.joinToString(","))
            .putInt("ai_rl_win_boot_$userId", bootCount)
            .commit()
        return 0L
    }

    fun clearAllInFlightForTest() {
        inFlightProfiles.clear()
    }
}

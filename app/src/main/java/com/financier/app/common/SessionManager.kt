package com.financier.app.common

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.financier.app.BuildConfig
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Quản lý trạng thái phiên đăng nhập hiện hành với bộ nhớ đệm RAM bất biến [SessionSnapshot]
 * và kho mã hóa [EncryptedSharedPreferences].
 * - Mọi thao tác đọc trạng thái phục vụ từ RAM, không chạm Keystore/I/O trên luồng chính.
 * - Các đột biến bảo mật (lưu/khóa/mở khóa/xóa/background) ghi đồng bộ write-through + commit().
 * - [recordUserActivity] và [clearBackgroundedAt] cập nhật RAM tức thì và flush bất đồng bộ theo nhịp <= 15 giây.
 * - Không fallback sang SharedPreferences thường nếu Keystore lỗi; thất bại sẽ fail-closed.
 */
object SessionManager {

    private const val PREF_NAME = "financier_session"
    private const val KEY_USER_ID = "user_id"
    private const val KEY_USERNAME = "username"
    private const val KEY_DISPLAY_NAME = "display_name"
    private const val KEY_ROLE = "role"
    private const val KEY_AVATAR_COLOR = "avatar_color"
    private const val KEY_AVATAR_PATH = "avatar_path"
    private const val KEY_IS_LOGGED_IN = "is_logged_in"
    private const val KEY_IS_LOCKED = "is_locked"
    private const val KEY_SESSION_TOKEN = "session_token"
    private const val KEY_LAST_ACTIVITY_ELAPSED_MS = "last_activity_elapsed_ms"
    private const val KEY_LAST_BOOT_COUNT = "last_boot_count"
    private const val KEY_BACKGROUNDED_ELAPSED_MS = "backgrounded_elapsed_ms"
    private const val KEY_BACKGROUNDED_BOOT_COUNT = "backgrounded_boot_count"
    private const val KEY_LEGACY_CUSTOM_GEMINI_KEY = "custom_gemini_api_key"

    const val REAUTHENTICATION_TIMEOUT_MS = 3 * 60 * 1000L
    internal const val ACTIVITY_FLUSH_INTERVAL_MS = 15_000L

    private val stateLock = Any()
    private val snapshotRef = AtomicReference<SessionSnapshot?>(null)
    private val dirtyActivity = AtomicBoolean(false)
    private val pendingBgClear = AtomicBoolean(false)
    private val flushScheduled = AtomicBoolean(false)
    private val lastFlushElapsedMs = AtomicLong(0L)

    private val flushExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "financier-session-flush").apply { isDaemon = true }
    }

    private fun appCtx(context: Context): Context = context.applicationContext ?: context

    private fun getPrefs(context: Context): SharedPreferences {
        return try {
            val prefs = AuthVault.openEncryptedPrefs(appCtx(context), PREF_NAME)
            if (prefs.contains(KEY_LEGACY_CUSTOM_GEMINI_KEY)) {
                prefs.edit().remove(KEY_LEGACY_CUSTOM_GEMINI_KEY).apply()
            }
            prefs
        } catch (e: SecureStorageException) {
            AuthVault.invalidatePrefsCache(PREF_NAME)
            snapshotRef.set(null)
            throw e
        } catch (e: Exception) {
            AuthVault.invalidatePrefsCache(PREF_NAME)
            snapshotRef.set(null)
            throw SecureStorageException("Secure Keystore storage is unavailable.", e)
        }
    }

    private fun readSnapshotFromPrefs(prefs: SharedPreferences): SessionSnapshot {
        val isLoggedIn = prefs.getBoolean(KEY_IS_LOGGED_IN, false)
        val isLocked = prefs.getBoolean(KEY_IS_LOCKED, false)
        val hasToken = isLoggedIn && !isLocked && !prefs.getString(KEY_SESSION_TOKEN, "").isNullOrBlank()
        return SessionSnapshot(
            userId = prefs.getLong(KEY_USER_ID, -1L),
            username = prefs.getString(KEY_USERNAME, "") ?: "",
            displayName = prefs.getString(KEY_DISPLAY_NAME, "User") ?: "User",
            role = prefs.getString(KEY_ROLE, "user") ?: "user",
            avatarColor = prefs.getString(KEY_AVATAR_COLOR, "#7046D2") ?: "#7046D2",
            avatarPath = prefs.getString(KEY_AVATAR_PATH, null),
            isLoggedIn = isLoggedIn,
            isLocked = isLocked,
            hasToken = hasToken,
            lastActivityElapsedMs = prefs.getLong(KEY_LAST_ACTIVITY_ELAPSED_MS, -1L),
            lastBootCount = prefs.getInt(KEY_LAST_BOOT_COUNT, -1),
            backgroundedElapsedMs = prefs.getLong(KEY_BACKGROUNDED_ELAPSED_MS, -1L),
            backgroundedBootCount = prefs.getInt(KEY_BACKGROUNDED_BOOT_COUNT, -1)
        )
    }

    private fun ensureLoaded(context: Context): SessionSnapshot {
        snapshotRef.get()?.let { return it }
        synchronized(stateLock) {
            snapshotRef.get()?.let { return it }
            val loaded = try {
                readSnapshotFromPrefs(getPrefs(context))
            } catch (e: SecureStorageException) {
                throw e
            } catch (e: Exception) {
                AuthVault.invalidatePrefsCache(PREF_NAME)
                snapshotRef.set(null)
                throw SecureStorageException("Secure Keystore storage is unavailable.", e)
            }
            snapshotRef.set(loaded)
            return loaded
        }
    }

    fun isSecureStorageHealthy(context: Context): Boolean {
        return try {
            ensureLoaded(context)
            true
        } catch (_: SecureStorageException) {
            false
        }
    }

    fun saveSession(
        context: Context,
        userId: Long,
        username: String,
        displayName: String,
        role: String,
        avatarColor: String,
        avatarPath: String? = null,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        bootCount: Int = AuthVault.readBootCount(context)
    ) {
        synchronized(stateLock) {
            dirtyActivity.set(false)
            pendingBgClear.set(false)
            val token = SecurityUtils.generateRandomTokenHex(32)
            getPrefs(context).edit().apply {
                putLong(KEY_USER_ID, userId)
                putString(KEY_USERNAME, username)
                putString(KEY_DISPLAY_NAME, displayName)
                putString(KEY_ROLE, role)
                putString(KEY_AVATAR_COLOR, avatarColor)
                putString(KEY_AVATAR_PATH, avatarPath)
                putBoolean(KEY_IS_LOGGED_IN, true)
                putBoolean(KEY_IS_LOCKED, false)
                putString(KEY_SESSION_TOKEN, token)
                putLong(KEY_LAST_ACTIVITY_ELAPSED_MS, nowElapsedMs)
                putInt(KEY_LAST_BOOT_COUNT, bootCount)
                remove(KEY_BACKGROUNDED_ELAPSED_MS)
                remove(KEY_BACKGROUNDED_BOOT_COUNT)
                remove(KEY_LEGACY_CUSTOM_GEMINI_KEY)
                commit()
            }
            lastFlushElapsedMs.set(nowElapsedMs)
            snapshotRef.set(
                SessionSnapshot(
                    userId = userId,
                    username = username,
                    displayName = displayName,
                    role = role,
                    avatarColor = avatarColor,
                    avatarPath = avatarPath,
                    isLoggedIn = true,
                    isLocked = false,
                    hasToken = true,
                    lastActivityElapsedMs = nowElapsedMs,
                    lastBootCount = bootCount,
                    backgroundedElapsedMs = -1L,
                    backgroundedBootCount = -1
                )
            )
        }
    }

    fun clearSession(context: Context) {
        synchronized(stateLock) {
            dirtyActivity.set(false)
            pendingBgClear.set(false)
            val cleared = runCatching {
                getPrefs(context).edit().clear().commit()
            }.getOrDefault(false)
            snapshotRef.set(if (cleared) SessionSnapshot() else null)
        }
    }

    fun lockSession(context: Context) {
        synchronized(stateLock) {
            dirtyActivity.set(false)
            pendingBgClear.set(false)
            try {
                val cur = snapshotRef.get() ?: readSnapshotFromPrefs(getPrefs(context)).also {
                    snapshotRef.set(it)
                }
                if (!cur.isLoggedIn) return
                getPrefs(context).edit()
                    .putBoolean(KEY_IS_LOCKED, true)
                    .remove(KEY_SESSION_TOKEN)
                    .commit()
                snapshotRef.set(cur.copy(isLocked = true, hasToken = false))
            } catch (_: SecureStorageException) {
                AuthVault.invalidatePrefsCache(PREF_NAME)
                snapshotRef.set(null)
            }
        }
    }

    fun unlockSession(
        context: Context,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        bootCount: Int = AuthVault.readBootCount(context)
    ) {
        synchronized(stateLock) {
            dirtyActivity.set(false)
            pendingBgClear.set(false)
            val cur = snapshotRef.get() ?: readSnapshotFromPrefs(getPrefs(context)).also {
                snapshotRef.set(it)
            }
            if (!cur.isLoggedIn) return
            getPrefs(context).edit()
                .putBoolean(KEY_IS_LOCKED, false)
                .putString(KEY_SESSION_TOKEN, SecurityUtils.generateRandomTokenHex(32))
                .putLong(KEY_LAST_ACTIVITY_ELAPSED_MS, nowElapsedMs)
                .putInt(KEY_LAST_BOOT_COUNT, bootCount)
                .remove(KEY_BACKGROUNDED_ELAPSED_MS)
                .remove(KEY_BACKGROUNDED_BOOT_COUNT)
                .commit()
            lastFlushElapsedMs.set(nowElapsedMs)
            snapshotRef.set(
                cur.copy(
                    isLocked = false,
                    hasToken = true,
                    lastActivityElapsedMs = nowElapsedMs,
                    lastBootCount = bootCount,
                    backgroundedElapsedMs = -1L,
                    backgroundedBootCount = -1
                )
            )
        }
    }

    fun markBackgrounded(
        context: Context,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        bootCount: Int = AuthVault.readBootCount(context)
    ) {
        synchronized(stateLock) {
            try {
                val cur = snapshotRef.get() ?: readSnapshotFromPrefs(getPrefs(context)).also {
                    snapshotRef.set(it)
                }
                if (!cur.isLoggedIn) return
                val needActivitySync = !cur.isLocked && cur.hasToken && dirtyActivity.compareAndSet(true, false)
                val needBgMark = cur.backgroundedElapsedMs < 0L
                if (!needActivitySync && !needBgMark) return

                val editor = getPrefs(context).edit()
                if (needActivitySync) {
                    editor.putLong(KEY_LAST_ACTIVITY_ELAPSED_MS, cur.lastActivityElapsedMs)
                    editor.putInt(KEY_LAST_BOOT_COUNT, cur.lastBootCount)
                }
                if (needBgMark) {
                    editor.putLong(KEY_BACKGROUNDED_ELAPSED_MS, nowElapsedMs)
                    editor.putInt(KEY_BACKGROUNDED_BOOT_COUNT, bootCount)
                }
                editor.commit()
                if (needActivitySync) lastFlushElapsedMs.set(cur.lastActivityElapsedMs)
                if (needBgMark) {
                    snapshotRef.set(
                        cur.copy(
                            backgroundedElapsedMs = nowElapsedMs,
                            backgroundedBootCount = bootCount
                        )
                    )
                }
            } catch (_: SecureStorageException) {
                AuthVault.invalidatePrefsCache(PREF_NAME)
                snapshotRef.set(null)
            }
        }
    }

    fun recordUserActivity(
        context: Context,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        bootCount: Int = AuthVault.readBootCount(context)
    ) {
        val current = try {
            snapshotRef.get() ?: ensureLoaded(context)
        } catch (_: SecureStorageException) {
            return
        }
        if (!current.isLoggedIn || current.isLocked || !current.hasToken) return

        var snap = current
        while (true) {
            if (!snap.isLoggedIn || snap.isLocked || !snap.hasToken) return
            if (snap.lastBootCount == bootCount && nowElapsedMs <= snap.lastActivityElapsedMs) {
                return
            }
            val updated = snap.copy(
                lastActivityElapsedMs = nowElapsedMs,
                lastBootCount = bootCount
            )
            if (snapshotRef.compareAndSet(snap, updated)) {
                dirtyActivity.set(true)
                val lastFlush = lastFlushElapsedMs.get()
                if (nowElapsedMs < lastFlush || (nowElapsedMs - lastFlush) >= ACTIVITY_FLUSH_INTERVAL_MS) {
                    scheduleAsyncFlush(appCtx(context))
                }
                return
            }
            snap = snapshotRef.get() ?: return
        }
    }

    fun clearBackgroundedAt(
        context: Context,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        bootCount: Int = AuthVault.readBootCount(context)
    ) {
        val current = try {
            snapshotRef.get() ?: ensureLoaded(context)
        } catch (_: SecureStorageException) {
            return
        }
        if (!current.isLoggedIn || current.isLocked || !current.hasToken) return

        var snap = current
        while (true) {
            if (!snap.isLoggedIn || snap.isLocked || !snap.hasToken) return
            val hadBackgroundMark = snap.backgroundedElapsedMs >= 0L
            val updated = snap.copy(
                lastActivityElapsedMs = nowElapsedMs,
                lastBootCount = bootCount,
                backgroundedElapsedMs = -1L,
                backgroundedBootCount = -1
            )
            if (snapshotRef.compareAndSet(snap, updated)) {
                dirtyActivity.set(true)
                if (hadBackgroundMark) {
                    pendingBgClear.set(true)
                    scheduleAsyncFlush(appCtx(context))
                }
                return
            }
            snap = snapshotRef.get() ?: return
        }
    }

    fun flushActivity(context: Context) {
        val snap = snapshotRef.get() ?: return
        if (!snap.isLoggedIn || snap.isLocked || !snap.hasToken) return
        if (!dirtyActivity.get() && !pendingBgClear.get()) return
        scheduleAsyncFlush(appCtx(context))
    }

    private fun scheduleAsyncFlush(appContext: Context) {
        if (flushScheduled.compareAndSet(false, true)) {
            try {
                flushExecutor.execute { flushActivityNow(appContext) }
            } catch (_: Exception) {
                flushScheduled.set(false)
            }
        }
    }

    private fun flushActivityNow(appContext: Context) {
        synchronized(stateLock) {
            flushScheduled.set(false)
            val snap = snapshotRef.get()
            if (snap == null || !snap.isLoggedIn || snap.isLocked || !snap.hasToken) {
                dirtyActivity.set(false)
                pendingBgClear.set(false)
                return
            }
            val needsActivityWrite = dirtyActivity.compareAndSet(true, false)
            val needsBgClear = pendingBgClear.compareAndSet(true, false)
            if (!needsActivityWrite && !needsBgClear) return

            try {
                val editor = getPrefs(appContext).edit()
                    .putLong(KEY_LAST_ACTIVITY_ELAPSED_MS, snap.lastActivityElapsedMs)
                    .putInt(KEY_LAST_BOOT_COUNT, snap.lastBootCount)
                if (snap.backgroundedElapsedMs < 0L) {
                    editor.remove(KEY_BACKGROUNDED_ELAPSED_MS)
                    editor.remove(KEY_BACKGROUNDED_BOOT_COUNT)
                }
                editor.commit()
                lastFlushElapsedMs.set(snap.lastActivityElapsedMs)
            } catch (_: SecureStorageException) {
                AuthVault.invalidatePrefsCache(PREF_NAME)
                snapshotRef.set(null)
            }
        }
    }

    /**
     * Checks session lock and monotonic timeout/reboot rules from the RAM snapshot. If expired,
     * transitions synchronously to locked state BEFORE returning true so UI recreation cannot bypass lock.
     */
    fun requiresReauthentication(
        context: Context,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        bootCount: Int = AuthVault.readBootCount(context)
    ): Boolean {
        val snap = try {
            snapshotRef.get() ?: ensureLoaded(context)
        } catch (_: SecureStorageException) {
            return true
        }
        if (!snap.isLoggedIn) return false
        if (snap.isLocked) return true
        if (!snap.hasToken) {
            lockSession(context)
            return true
        }

        val lastElapsed = snap.lastActivityElapsedMs
        val lastBoot = snap.lastBootCount
        val bgElapsed = snap.backgroundedElapsedMs
        val bgBoot = snap.backgroundedBootCount

        val bootChanged = lastBoot < 0 || bootCount < 0 || lastBoot != bootCount ||
            (bgElapsed >= 0L && bgBoot != bootCount)
        val activityExpired = lastElapsed < 0L || nowElapsedMs < lastElapsed ||
            (nowElapsedMs - lastElapsed) >= REAUTHENTICATION_TIMEOUT_MS
        val backgroundExpired = bgElapsed >= 0L &&
            (nowElapsedMs < bgElapsed || (nowElapsedMs - bgElapsed) >= REAUTHENTICATION_TIMEOUT_MS)

        if (bootChanged || activityExpired || backgroundExpired) {
            lockSession(context)
            return true
        }
        return false
    }

    fun isSessionUnlocked(
        context: Context,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        bootCount: Int = AuthVault.readBootCount(context)
    ): Boolean {
        val snap = try {
            snapshotRef.get() ?: ensureLoaded(context)
        } catch (_: SecureStorageException) {
            return false
        }
        if (!snap.isLoggedIn || snap.userId <= 0L) return false
        return !requiresReauthentication(context, nowElapsedMs, bootCount)
    }

    fun isLoggedIn(context: Context): Boolean {
        return try {
            (snapshotRef.get() ?: ensureLoaded(context)).isLoggedIn
        } catch (_: SecureStorageException) {
            false
        }
    }

    fun isLocked(context: Context): Boolean {
        return try {
            val snap = snapshotRef.get() ?: ensureLoaded(context)
            snap.isLoggedIn && snap.isLocked
        } catch (_: SecureStorageException) {
            true
        }
    }

    fun getSessionToken(
        context: Context,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        bootCount: Int = AuthVault.readBootCount(context)
    ): String {
        return try {
            if (!isSessionUnlocked(context, nowElapsedMs, bootCount)) return ""
            getPrefs(context).getString(KEY_SESSION_TOKEN, "").orEmpty()
        } catch (_: SecureStorageException) {
            ""
        }
    }

    fun getUserId(context: Context): Long {
        return try {
            (snapshotRef.get() ?: ensureLoaded(context)).userId
        } catch (_: SecureStorageException) {
            -1L
        }
    }

    fun getUsername(context: Context): String {
        return try {
            (snapshotRef.get() ?: ensureLoaded(context)).username
        } catch (_: SecureStorageException) {
            ""
        }
    }

    fun getDisplayName(context: Context): String {
        return try {
            (snapshotRef.get() ?: ensureLoaded(context)).displayName
        } catch (_: SecureStorageException) {
            "User"
        }
    }

    fun getRole(context: Context): String {
        return try {
            (snapshotRef.get() ?: ensureLoaded(context)).role
        } catch (_: SecureStorageException) {
            "user"
        }
    }

    fun getAvatarColor(context: Context): String {
        return try {
            (snapshotRef.get() ?: ensureLoaded(context)).avatarColor
        } catch (_: SecureStorageException) {
            "#7046D2"
        }
    }

    fun getAvatarPath(context: Context): String? {
        return try {
            (snapshotRef.get() ?: ensureLoaded(context)).avatarPath
        } catch (_: SecureStorageException) {
            null
        }
    }

    fun saveAvatarPath(context: Context, path: String?) {
        synchronized(stateLock) {
            val updatedSnap = runCatching {
                val cur = snapshotRef.get() ?: readSnapshotFromPrefs(getPrefs(context))
                getPrefs(context).edit().putString(KEY_AVATAR_PATH, path).apply()
                cur.copy(avatarPath = path)
            }.getOrNull()
            if (updatedSnap != null) {
                snapshotRef.set(updatedSnap)
            }
        }
    }

    /**
     * Chỉ cho phép cổng doanh nghiệp demo ở bản debug với tài khoản có role admin.
     */
    fun isEnterpriseAdmin(context: Context): Boolean {
        if (!BuildConfig.DEBUG) return false
        return getRole(context).equals("admin", ignoreCase = true)
    }

    /**
     * Thu hồi phiên nếu bản release đang giữ phiên admin/demo cũ hoặc tài khoản đã bị vô hiệu.
     */
    fun revokeDemoSessionIfInvalid(
        context: Context,
        userRole: String?,
        passwordHash: String?
    ): Boolean {
        if (BuildConfig.DEBUG || !isLoggedIn(context)) return false
        val hasAdminRole = getRole(context).equals("admin", ignoreCase = true) ||
            userRole.equals("admin", ignoreCase = true)
        val hasRevokedCredential = SecurityUtils.isRevokedCredential(passwordHash)
        if (hasAdminRole || hasRevokedCredential) {
            clearSession(context)
            return true
        }
        return false
    }

    /**
     * Quản lý API Key của Google Gemini theo từng hồ sơ (không dùng chung giữa các user).
     */
    fun getGeminiApiKey(context: Context): String {
        val userId = getUserId(context)
        if (userId <= 0L) return ""
        return try {
            AuthVault.getGeminiApiKey(context, userId)
        } catch (_: SecureStorageException) {
            ""
        }
    }

    fun saveGeminiApiKey(context: Context, key: String?) {
        val userId = getUserId(context)
        if (userId <= 0L) return
        AuthVault.saveGeminiApiKey(context, userId, key)
    }

    fun getEffectiveGeminiApiKey(context: Context): String {
        if (!isSessionUnlocked(context)) return ""
        val customKey = getGeminiApiKey(context)
        if (customKey.isNotBlank()) return customKey
        return if (BuildConfig.DEBUG) BuildConfig.GEMINI_API_KEY.trim() else ""
    }

    fun hasGeminiApiKey(context: Context): Boolean {
        return getEffectiveGeminiApiKey(context).isNotBlank()
    }

    @VisibleForTesting
    internal fun resetForTest() {
        awaitFlushForTest()
        synchronized(stateLock) {
            snapshotRef.set(null)
            dirtyActivity.set(false)
            pendingBgClear.set(false)
            flushScheduled.set(false)
            lastFlushElapsedMs.set(0L)
        }
    }

    @VisibleForTesting
    internal fun awaitFlushForTest() {
        runCatching { flushExecutor.submit {}.get() }
    }
}

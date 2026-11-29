package com.financier.app.common

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import com.financier.app.BuildConfig

/**
 * Quản lý trạng thái phiên đăng nhập hiện hành trong EncryptedSharedPreferences.
 * Không fallback sang SharedPreferences thường nếu Keystore lỗi; khóa/mở phiên dùng đồng hồ đơn điệu.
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

    private fun getPrefs(context: Context): SharedPreferences {
        val prefs = AuthVault.openEncryptedPrefs(context, PREF_NAME)
        if (prefs.contains(KEY_LEGACY_CUSTOM_GEMINI_KEY)) {
            prefs.edit().remove(KEY_LEGACY_CUSTOM_GEMINI_KEY).apply()
        }
        return prefs
    }

    fun isSecureStorageHealthy(context: Context): Boolean {
        return try {
            getPrefs(context)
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
    }

    fun clearSession(context: Context) {
        runCatching {
            getPrefs(context).edit().clear().commit()
        }
    }

    fun lockSession(context: Context) {
        try {
            val prefs = getPrefs(context)
            if (!prefs.getBoolean(KEY_IS_LOGGED_IN, false)) return
            prefs.edit()
                .putBoolean(KEY_IS_LOCKED, true)
                .remove(KEY_SESSION_TOKEN)
                .commit()
        } catch (_: SecureStorageException) {
            // If Keystore is unavailable, session is already treated as locked.
        }
    }

    fun unlockSession(
        context: Context,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        bootCount: Int = AuthVault.readBootCount(context)
    ) {
        val prefs = getPrefs(context)
        if (!prefs.getBoolean(KEY_IS_LOGGED_IN, false)) return
        prefs.edit()
            .putBoolean(KEY_IS_LOCKED, false)
            .putString(KEY_SESSION_TOKEN, SecurityUtils.generateRandomTokenHex(32))
            .putLong(KEY_LAST_ACTIVITY_ELAPSED_MS, nowElapsedMs)
            .putInt(KEY_LAST_BOOT_COUNT, bootCount)
            .remove(KEY_BACKGROUNDED_ELAPSED_MS)
            .remove(KEY_BACKGROUNDED_BOOT_COUNT)
            .commit()
    }

    fun markBackgrounded(
        context: Context,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        bootCount: Int = AuthVault.readBootCount(context)
    ) {
        try {
            val prefs = getPrefs(context)
            if (!prefs.getBoolean(KEY_IS_LOGGED_IN, false)) return
            if (prefs.getLong(KEY_BACKGROUNDED_ELAPSED_MS, -1L) < 0L) {
                prefs.edit()
                    .putLong(KEY_BACKGROUNDED_ELAPSED_MS, nowElapsedMs)
                    .putInt(KEY_BACKGROUNDED_BOOT_COUNT, bootCount)
                    .commit()
            }
        } catch (_: SecureStorageException) {
            // Treated as locked.
        }
    }

    fun recordUserActivity(
        context: Context,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        bootCount: Int = AuthVault.readBootCount(context)
    ) {
        try {
            val prefs = getPrefs(context)
            if (!prefs.getBoolean(KEY_IS_LOGGED_IN, false) || prefs.getBoolean(KEY_IS_LOCKED, false)) {
                return
            }
            prefs.edit()
                .putLong(KEY_LAST_ACTIVITY_ELAPSED_MS, nowElapsedMs)
                .putInt(KEY_LAST_BOOT_COUNT, bootCount)
                .apply()
        } catch (_: SecureStorageException) {
            // Treated as locked.
        }
    }

    fun clearBackgroundedAt(
        context: Context,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        bootCount: Int = AuthVault.readBootCount(context)
    ) {
        try {
            val prefs = getPrefs(context)
            if (!prefs.getBoolean(KEY_IS_LOGGED_IN, false) || prefs.getBoolean(KEY_IS_LOCKED, false)) {
                return
            }
            prefs.edit()
                .remove(KEY_BACKGROUNDED_ELAPSED_MS)
                .remove(KEY_BACKGROUNDED_BOOT_COUNT)
                .putLong(KEY_LAST_ACTIVITY_ELAPSED_MS, nowElapsedMs)
                .putInt(KEY_LAST_BOOT_COUNT, bootCount)
                .apply()
        } catch (_: SecureStorageException) {
            // Treated as locked.
        }
    }

    /**
     * Checks session lock and monotonic timeout/reboot rules. If expired, transitions to locked
     * state BEFORE returning true so navigation or Activity recreation cannot bypass the lock.
     */
    fun requiresReauthentication(
        context: Context,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        bootCount: Int = AuthVault.readBootCount(context)
    ): Boolean {
        val prefs = try {
            getPrefs(context)
        } catch (_: SecureStorageException) {
            return true
        }
        if (!prefs.getBoolean(KEY_IS_LOGGED_IN, false)) return false
        if (prefs.getBoolean(KEY_IS_LOCKED, false)) return true
        if (prefs.getString(KEY_SESSION_TOKEN, "").isNullOrBlank()) {
            lockSession(context)
            return true
        }

        val lastElapsed = prefs.getLong(KEY_LAST_ACTIVITY_ELAPSED_MS, -1L)
        val lastBoot = prefs.getInt(KEY_LAST_BOOT_COUNT, -1)
        val bgElapsed = prefs.getLong(KEY_BACKGROUNDED_ELAPSED_MS, -1L)
        val bgBoot = prefs.getInt(KEY_BACKGROUNDED_BOOT_COUNT, -1)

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
        val prefs = try {
            getPrefs(context)
        } catch (_: SecureStorageException) {
            return false
        }
        if (!prefs.getBoolean(KEY_IS_LOGGED_IN, false)) return false
        if (prefs.getLong(KEY_USER_ID, -1L) <= 0L) return false
        return !requiresReauthentication(context, nowElapsedMs, bootCount)
    }

    fun isLoggedIn(context: Context): Boolean {
        return try {
            getPrefs(context).getBoolean(KEY_IS_LOGGED_IN, false)
        } catch (_: SecureStorageException) {
            false
        }
    }

    fun isLocked(context: Context): Boolean {
        return try {
            val prefs = getPrefs(context)
            prefs.getBoolean(KEY_IS_LOGGED_IN, false) && prefs.getBoolean(KEY_IS_LOCKED, false)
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
            getPrefs(context).getLong(KEY_USER_ID, -1L)
        } catch (_: SecureStorageException) {
            -1L
        }
    }

    fun getUsername(context: Context): String {
        return try {
            getPrefs(context).getString(KEY_USERNAME, "") ?: ""
        } catch (_: SecureStorageException) {
            ""
        }
    }

    fun getDisplayName(context: Context): String {
        return try {
            getPrefs(context).getString(KEY_DISPLAY_NAME, "User") ?: "User"
        } catch (_: SecureStorageException) {
            "User"
        }
    }

    fun getRole(context: Context): String {
        return try {
            getPrefs(context).getString(KEY_ROLE, "user") ?: "user"
        } catch (_: SecureStorageException) {
            "user"
        }
    }

    fun getAvatarColor(context: Context): String {
        return try {
            getPrefs(context).getString(KEY_AVATAR_COLOR, "#7046D2") ?: "#7046D2"
        } catch (_: SecureStorageException) {
            "#7046D2"
        }
    }

    fun getAvatarPath(context: Context): String? {
        return try {
            getPrefs(context).getString(KEY_AVATAR_PATH, null)
        } catch (_: SecureStorageException) {
            null
        }
    }

    fun saveAvatarPath(context: Context, path: String?) {
        runCatching {
            getPrefs(context).edit().putString(KEY_AVATAR_PATH, path).apply()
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
}

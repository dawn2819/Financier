package com.financier.app.common

/**
 * Immutable in-memory projection of session state for lock-free reads and UI-thread touch handling.
 * Does not hold plaintext session tokens; tokens are read on demand from EncryptedSharedPreferences.
 */
internal data class SessionSnapshot(
    val userId: Long = -1L,
    val username: String = "",
    val displayName: String = "User",
    val role: String = "user",
    val avatarColor: String = "#7046D2",
    val avatarPath: String? = null,
    val isLoggedIn: Boolean = false,
    val isLocked: Boolean = false,
    val hasToken: Boolean = false,
    val lastActivityElapsedMs: Long = -1L,
    val lastBootCount: Int = -1,
    val backgroundedElapsedMs: Long = -1L,
    val backgroundedBootCount: Int = -1
)

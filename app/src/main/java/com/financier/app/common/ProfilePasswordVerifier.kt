package com.financier.app.common

import android.content.Context
import com.financier.app.R
import com.financier.app.data.local.dao.UserDao
import com.financier.app.data.local.entity.UserEntity
import kotlin.math.ceil

/**
 * Verifies the active profile's account password against persistent lockout counters
 * and upgrades legacy SHA-256 hashes to PBKDF2-HMAC-SHA-256 after verification.
 */
object ProfilePasswordVerifier {

    sealed class Result {
        data class Verified(val user: UserEntity) : Result()
        data class LockedOut(val remainingMs: Long) : Result()
        data class Invalid(val lockoutMs: Long) : Result()
        object UserUnavailable : Result()
        object StorageError : Result()
    }

    suspend fun verifyOwnerPassword(
        context: Context,
        userDao: UserDao,
        userId: Long,
        enteredPassword: String
    ): Result {
        if (userId <= 0L) return Result.UserUnavailable
        val scope = AuthVault.profileLockoutScope(userId)

        val remainingLockout = try {
            AuthVault.getRemainingLockoutMs(context, scope)
        } catch (_: SecureStorageException) {
            return Result.StorageError
        }
        if (remainingLockout > 0L) {
            return Result.LockedOut(remainingLockout)
        }

        val user = userDao.getUserById(userId) ?: return Result.UserUnavailable
        if (SecurityUtils.isRevokedCredential(user.passwordHash)) {
            return Result.UserUnavailable
        }

        return if (SecurityUtils.verifyPassword(enteredPassword, user.passwordHash)) {
            val activeUser = if (SecurityUtils.needsHashUpgrade(user.passwordHash)) {
                val upgraded = user.copy(passwordHash = SecurityUtils.hashPassword(enteredPassword))
                userDao.updateUser(upgraded)
                upgraded
            } else {
                user
            }
            try {
                AuthVault.resetAttempts(context, scope)
            } catch (_: SecureStorageException) {
                return Result.StorageError
            }
            Result.Verified(activeUser)
        } else {
            val lockMs = try {
                AuthVault.recordFailedAttempt(context, scope)
            } catch (_: SecureStorageException) {
                return Result.StorageError
            }
            Result.Invalid(lockMs)
        }
    }

    fun formatLockoutMessage(context: Context, remainingMs: Long): String {
        val seconds = ceil(remainingMs / 1000.0).toInt().coerceAtLeast(1)
        return context.getString(R.string.lockout_wait_seconds, seconds)
    }
}

package com.financier.app.common

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.VisibleForTesting
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecureStorageException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * Keystore-backed per-profile vault persisted independently of active login session state.
 * Production code never falls back to unencrypted SharedPreferences on Keystore failure.
 */
object AuthVault {

    private const val VAULT_PREF_NAME = "financier_auth_vault"
    private const val PIN_WRAP_KEY_ALIAS = "financier_pin_wrap_v1"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val GCM_TAG_BITS = 128

    private const val MAX_FREE_ATTEMPTS = 5
    private const val BASE_LOCKOUT_MS = 30_000L
    private const val MAX_LOCKOUT_MS = 15 * 60 * 1000L

    data class BiometricEnvelope(
        val iv: ByteArray,
        val ciphertext: ByteArray,
        val secretDigestHex: String
    )

    data class CryptoWatchlist(
        val address: String,
        val tokenContract: String
    )

    data class CheckinState(
        val lastDate: String,
        val streak: Int
    )

    data class SimulatedRewardsState(
        val points: Long,
        val spinDate: String,
        val spinsToday: Int
    )

    sealed class SimulatedRewardOutcome {
        data class Awarded(val totalPoints: Long, val remainingSpinsToday: Int) : SimulatedRewardOutcome()
        object DuplicateEvent : SimulatedRewardOutcome()
        object DailyLimitReached : SimulatedRewardOutcome()
    }

    const val MAX_DAILY_SIMULATED_SPINS = 3

    internal interface PinEnvelopeProtector {
        fun wrap(userId: Long, plainVerifier: String): String
        fun unwrap(userId: Long, wrapped: String): String?
    }

    @Volatile
    private var testPrefsProvider: ((Context, String) -> SharedPreferences)? = null

    @Volatile
    private var testPinProtector: PinEnvelopeProtector? = null

    @Volatile
    private var cachedMasterKey: MasterKey? = null

    private val prefsCache = ConcurrentHashMap<String, SharedPreferences>()
    private val prefsCacheLock = Any()

    @Volatile
    private var cachedBootCount: Int? = null

    @VisibleForTesting
    internal fun setTestProviders(
        prefsProvider: ((Context, String) -> SharedPreferences)?,
        pinProtector: PinEnvelopeProtector?
    ) {
        testPrefsProvider = prefsProvider
        testPinProtector = pinProtector
        invalidatePrefsCache()
        cachedBootCount = null
        SessionManager.resetForTest()
    }

    internal fun invalidatePrefsCache(prefName: String? = null) {
        if (prefName == null) {
            prefsCache.clear()
            cachedMasterKey = null
        } else {
            prefsCache.remove(prefName)
        }
    }

    internal fun openEncryptedPrefs(context: Context, prefName: String): SharedPreferences {
        testPrefsProvider?.let { return it(context, prefName) }
        prefsCache[prefName]?.let { return it }
        synchronized(prefsCacheLock) {
            testPrefsProvider?.let { return it(context, prefName) }
            prefsCache[prefName]?.let { return it }
            return try {
                val appContext = context.applicationContext ?: context
                val masterKey = cachedMasterKey ?: MasterKey.Builder(appContext)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                    .also { cachedMasterKey = it }
                val created = EncryptedSharedPreferences.create(
                    appContext,
                    prefName,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
                prefsCache[prefName] = created
                created
            } catch (e: Exception) {
                cachedMasterKey = null
                prefsCache.remove(prefName)
                throw SecureStorageException("Secure Keystore storage is unavailable.", e)
            }
        }
    }

    private fun prefs(context: Context): SharedPreferences = openEncryptedPrefs(context, VAULT_PREF_NAME)

    private fun pinProtector(): PinEnvelopeProtector = testPinProtector ?: KeystorePinEnvelopeProtector

    // ===== App PIN (per userId, Keystore-wrapped PBKDF2 verifier) =====

    fun hasAppPin(context: Context, userId: Long): Boolean {
        if (userId <= 0L) return false
        return try {
            !prefs(context).getString(pinKey(userId), null).isNullOrBlank()
        } catch (_: SecureStorageException) {
            false
        }
    }

    fun saveAppPin(context: Context, userId: Long, pin: String) {
        require(userId > 0L) { "Invalid userId for App PIN." }
        require(isValidPinFormat(pin)) { "PIN must contain at least 6 digits." }
        val verifier = SecurityUtils.hashPassword(pin)
        val wrapped = pinProtector().wrap(userId, verifier)
        prefs(context).edit().putString(pinKey(userId), wrapped).apply()
    }

    fun verifyAppPin(context: Context, userId: Long, pin: String): Boolean {
        if (userId <= 0L || pin.isEmpty()) return false
        val wrapped = prefs(context).getString(pinKey(userId), null) ?: return false
        val verifier = pinProtector().unwrap(userId, wrapped) ?: return false
        return SecurityUtils.verifyPassword(pin, verifier)
    }

    fun clearAppPin(context: Context, userId: Long) {
        if (userId <= 0L) return
        prefs(context).edit().remove(pinKey(userId)).apply()
    }

    fun isValidPinFormat(pin: String): Boolean = pin.length >= 6 && pin.all { it.isDigit() }

    private fun pinKey(userId: Long) = "app_pin_env_$userId"

    // ===== Persistent Rate Limiting / Lockout (per profile & login key, reboot-safe) =====

    fun profileLockoutScope(userId: Long): String = "user_$userId"

    fun usernameLockoutScope(username: String): String =
        "uname_${SecurityUtils.sha256Hex(username.trim().lowercase())}"

    fun getRemainingLockoutMs(
        context: Context,
        scopeKey: String,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        currentBootCount: Int = readBootCount(context)
    ): Long {
        val store = prefs(context)
        val durationMs = store.getLong(lockDurationKey(scopeKey), 0L)
        if (durationMs <= 0L) return 0L

        val savedElapsed = store.getLong(lockElapsedKey(scopeKey), -1L)
        val savedBootCount = store.getInt(lockBootCountKey(scopeKey), -1)

        // Reboot or non-monotonic clock detected: conservatively re-anchor remaining lockout.
        if (savedElapsed < 0L || savedBootCount < 0 ||
            currentBootCount < 0 || savedBootCount != currentBootCount || nowElapsedMs < savedElapsed
        ) {
            store.edit()
                .putLong(lockElapsedKey(scopeKey), nowElapsedMs)
                .putInt(lockBootCountKey(scopeKey), currentBootCount)
                .apply()
            return durationMs
        }

        val elapsedSinceLock = nowElapsedMs - savedElapsed
        val remaining = durationMs - elapsedSinceLock
        return if (remaining <= 0L) {
            store.edit().putLong(lockDurationKey(scopeKey), 0L).apply()
            0L
        } else {
            store.edit()
                .putLong(lockDurationKey(scopeKey), remaining)
                .putLong(lockElapsedKey(scopeKey), nowElapsedMs)
                .apply()
            remaining
        }
    }

    /**
     * Records a failed verification attempt atomically and returns the new lockout duration (ms),
     * or 0L if still within free attempts.
     */
    fun recordFailedAttempt(
        context: Context,
        scopeKey: String,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        currentBootCount: Int = readBootCount(context)
    ): Long {
        synchronized(this) {
            val store = prefs(context)
            val newFailures = store.getInt(failCountKey(scopeKey), 0) + 1
            val lockDuration = calculateLockoutDurationMs(newFailures)
            store.edit().apply {
                putInt(failCountKey(scopeKey), newFailures)
                putLong(lockDurationKey(scopeKey), lockDuration)
                putLong(lockElapsedKey(scopeKey), nowElapsedMs)
                putInt(lockBootCountKey(scopeKey), currentBootCount)
                commit()
            }
            return lockDuration
        }
    }

    fun resetAttempts(context: Context, scopeKey: String) {
        synchronized(this) {
            prefs(context).edit()
                .remove(failCountKey(scopeKey))
                .remove(lockDurationKey(scopeKey))
                .remove(lockElapsedKey(scopeKey))
                .remove(lockBootCountKey(scopeKey))
                .commit()
        }
    }

    internal fun calculateLockoutDurationMs(failureCount: Int): Long {
        if (failureCount < MAX_FREE_ATTEMPTS) return 0L
        val exponent = (failureCount - MAX_FREE_ATTEMPTS).coerceAtMost(10)
        val raw = BASE_LOCKOUT_MS shl exponent
        return raw.coerceAtMost(MAX_LOCKOUT_MS)
    }

    fun readBootCount(context: Context): Int {
        cachedBootCount?.let { return it }
        val value = try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
        } catch (_: Exception) {
            0
        }
        cachedBootCount = value
        return value
    }

    private fun failCountKey(scope: String) = "fail_count_$scope"
    private fun lockDurationKey(scope: String) = "lock_dur_$scope"
    private fun lockElapsedKey(scope: String) = "lock_elapsed_$scope"
    private fun lockBootCountKey(scope: String) = "lock_boot_$scope"

    // ===== Per-Profile BYOK Gemini API Key =====

    fun getGeminiApiKey(context: Context, userId: Long): String {
        if (userId <= 0L) return ""
        return prefs(context).getString(geminiKey(userId), "")?.trim().orEmpty()
    }

    fun saveGeminiApiKey(context: Context, userId: Long, key: String?) {
        if (userId <= 0L) return
        val trimmed = key?.trim().orEmpty()
        prefs(context).edit().apply {
            if (trimmed.isEmpty()) remove(geminiKey(userId)) else putString(geminiKey(userId), trimmed)
            apply()
        }
    }

    private fun geminiKey(userId: Long) = "gemini_api_key_$userId"

    // ===== Per-Profile Biometric Keystore Envelope =====

    fun saveBiometricEnvelope(context: Context, userId: Long, envelope: BiometricEnvelope) {
        if (userId <= 0L) return
        prefs(context).edit()
            .putString("bio_iv_$userId", Base64.encodeToString(envelope.iv, Base64.NO_WRAP))
            .putString("bio_ct_$userId", Base64.encodeToString(envelope.ciphertext, Base64.NO_WRAP))
            .putString("bio_digest_$userId", envelope.secretDigestHex)
            .apply()
    }

    fun getBiometricEnvelope(context: Context, userId: Long): BiometricEnvelope? {
        if (userId <= 0L) return null
        val store = prefs(context)
        val ivStr = store.getString("bio_iv_$userId", null) ?: return null
        val ctStr = store.getString("bio_ct_$userId", null) ?: return null
        val digest = store.getString("bio_digest_$userId", null) ?: return null
        return try {
            BiometricEnvelope(
                iv = Base64.decode(ivStr, Base64.NO_WRAP),
                ciphertext = Base64.decode(ctStr, Base64.NO_WRAP),
                secretDigestHex = digest
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun clearBiometricEnvelope(context: Context, userId: Long) {
        if (userId <= 0L) return
        prefs(context).edit()
            .remove("bio_iv_$userId")
            .remove("bio_ct_$userId")
            .remove("bio_digest_$userId")
            .apply()
    }

    // ===== Per-Profile Watch-Only Crypto Wallet =====

    fun getCryptoWatchlist(context: Context, userId: Long): CryptoWatchlist {
        if (userId <= 0L) return CryptoWatchlist("", "")
        val store = prefs(context)
        return CryptoWatchlist(
            address = store.getString("crypto_addr_$userId", "").orEmpty(),
            tokenContract = store.getString("crypto_token_$userId", "").orEmpty()
        )
    }

    fun saveCryptoWatchlist(context: Context, userId: Long, address: String, tokenContract: String) {
        if (userId <= 0L) return
        prefs(context).edit()
            .putString("crypto_addr_$userId", address)
            .putString("crypto_token_$userId", tokenContract)
            .apply()
    }

    // ===== Per-Profile Entertainment Check-In State =====

    fun getCheckinState(context: Context, userId: Long): CheckinState {
        if (userId <= 0L) return CheckinState("", 0)
        val store = prefs(context)
        return CheckinState(
            lastDate = store.getString("checkin_date_$userId", "").orEmpty(),
            streak = store.getInt("checkin_streak_$userId", 0)
        )
    }

    fun saveCheckinState(context: Context, userId: Long, lastDate: String, streak: Int) {
        if (userId <= 0L) return
        prefs(context).edit()
            .putString("checkin_date_$userId", lastDate)
            .putInt("checkin_streak_$userId", streak)
            .apply()
    }

    // ===== Per-Profile Simulated Game Rewards (strictly isolated from financial ledger) =====

    fun getSimulatedRewards(context: Context, userId: Long, todayDate: String): SimulatedRewardsState {
        if (userId <= 0L) return SimulatedRewardsState(0L, todayDate, 0)
        val store = prefs(context)
        val savedDate = store.getString("reward_spin_date_$userId", "").orEmpty()
        val spins = if (savedDate == todayDate) store.getInt("reward_spins_today_$userId", 0) else 0
        return SimulatedRewardsState(
            points = store.getLong("reward_points_$userId", 0L),
            spinDate = todayDate,
            spinsToday = spins
        )
    }

    fun applySimulatedRewardEvent(
        context: Context,
        userId: Long,
        eventId: String,
        pointsDelta: Long,
        isSpin: Boolean,
        todayDate: String,
        maxDailySpins: Int = MAX_DAILY_SIMULATED_SPINS
    ): SimulatedRewardOutcome {
        require(userId > 0L) { "Invalid userId for simulated rewards" }
        val cleanEventId = eventId.trim()
        require(cleanEventId.isNotEmpty()) { "Unique eventId required" }

        synchronized(this) {
            val store = prefs(context)
            val seenEventsKey = "reward_events_$userId"
            val seenList = store.getString(seenEventsKey, "").orEmpty()
                .split('|')
                .filter { it.isNotEmpty() }
                .toMutableList()
            if (cleanEventId in seenList) {
                return SimulatedRewardOutcome.DuplicateEvent
            }

            val savedDate = store.getString("reward_spin_date_$userId", "").orEmpty()
            val currentSpins = if (savedDate == todayDate) store.getInt("reward_spins_today_$userId", 0) else 0
            if (isSpin && currentSpins >= maxDailySpins) {
                return SimulatedRewardOutcome.DailyLimitReached
            }

            val nextSpins = if (isSpin) currentSpins + 1 else currentSpins
            val currentPoints = store.getLong("reward_points_$userId", 0L)
            val safeDelta = pointsDelta.coerceAtLeast(0L)
            val updatedPoints = currentPoints + safeDelta

            seenList.add(cleanEventId)
            val trimmedEvents = seenList.takeLast(100)

            store.edit()
                .putLong("reward_points_$userId", updatedPoints)
                .putString("reward_spin_date_$userId", todayDate)
                .putInt("reward_spins_today_$userId", nextSpins)
                .putString(seenEventsKey, trimmedEvents.joinToString("|"))
                .commit()

            return SimulatedRewardOutcome.Awarded(
                totalPoints = updatedPoints,
                remainingSpinsToday = (maxDailySpins - nextSpins).coerceAtLeast(0)
            )
        }
    }

    // ===== Per-Profile AI Preferences (Local vs Cloud separated from BYOK presence) =====

    fun isAiCloudModeEnabled(context: Context, userId: Long): Boolean {
        if (userId <= 0L) return false
        return try {
            prefs(context).getBoolean("ai_cloud_enabled_$userId", false)
        } catch (_: SecureStorageException) {
            false
        }
    }

    fun hasAcceptedAiCloudConsent(context: Context, userId: Long): Boolean {
        if (userId <= 0L) return false
        return try {
            prefs(context).getBoolean("ai_cloud_consent_$userId", false)
        } catch (_: SecureStorageException) {
            false
        }
    }

    fun setAiCloudMode(
        context: Context,
        userId: Long,
        enabled: Boolean,
        consentAccepted: Boolean? = null
    ) {
        if (userId <= 0L) return
        prefs(context).edit().apply {
            putBoolean("ai_cloud_enabled_$userId", enabled)
            if (consentAccepted != null) {
                putBoolean("ai_cloud_consent_$userId", consentAccepted)
            }
            commit()
        }
    }

    fun isAiShareAggregatedSummary(context: Context, userId: Long): Boolean {
        if (userId <= 0L) return true
        return try {
            prefs(context).getBoolean("ai_share_summary_$userId", true)
        } catch (_: SecureStorageException) {
            true
        }
    }

    fun setAiShareAggregatedSummary(context: Context, userId: Long, share: Boolean) {
        if (userId <= 0L) return
        prefs(context).edit().putBoolean("ai_share_summary_$userId", share).commit()
    }

    fun getSelectedAiModel(context: Context, userId: Long): String {
        if (userId <= 0L) return ""
        return try {
            val saved = prefs(context).getString("ai_selected_model_$userId", "").orEmpty().trim()
            if (Constants.ALLOWED_GEMINI_MODEL_REGEX.matches(saved)) saved else ""
        } catch (_: SecureStorageException) {
            ""
        }
    }

    fun saveSelectedAiModel(context: Context, userId: Long, modelId: String?) {
        if (userId <= 0L) return
        val clean = modelId?.trim().orEmpty()
        prefs(context).edit().apply {
            if (clean.isEmpty() || !Constants.ALLOWED_GEMINI_MODEL_REGEX.matches(clean)) {
                remove("ai_selected_model_$userId")
            } else {
                putString("ai_selected_model_$userId", clean)
            }
            commit()
        }
    }

    fun hasCryptoNetworkConsent(context: Context, userId: Long): Boolean {
        if (userId <= 0L) return false
        return try {
            prefs(context).getBoolean("crypto_net_consent_$userId", false)
        } catch (_: SecureStorageException) {
            false
        }
    }

    fun setCryptoNetworkConsent(context: Context, userId: Long, accepted: Boolean) {
        if (userId <= 0L) return
        prefs(context).edit().putBoolean("crypto_net_consent_$userId", accepted).commit()
    }

    private object KeystorePinEnvelopeProtector : PinEnvelopeProtector {
        override fun wrap(userId: Long, plainVerifier: String): String {
            return try {
                val key = getOrCreateWrapKey()
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key)
                cipher.updateAAD(aad(userId))
                val ct = cipher.doFinal(plainVerifier.toByteArray(StandardCharsets.UTF_8))
                val ivB64 = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
                val ctB64 = Base64.encodeToString(ct, Base64.NO_WRAP)
                "v1:$ivB64:$ctB64"
            } catch (e: Exception) {
                throw SecureStorageException("Unable to protect App PIN in Keystore.", e)
            }
        }

        override fun unwrap(userId: Long, wrapped: String): String? {
            val parts = wrapped.split(':')
            if (parts.size != 3 || parts[0] != "v1") return null
            return try {
                val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                val key = keyStore.getKey(PIN_WRAP_KEY_ALIAS, null) as? SecretKey ?: return null
                val iv = Base64.decode(parts[1], Base64.NO_WRAP)
                val ct = Base64.decode(parts[2], Base64.NO_WRAP)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                cipher.updateAAD(aad(userId))
                String(cipher.doFinal(ct), StandardCharsets.UTF_8)
            } catch (_: Exception) {
                null
            }
        }

        private fun aad(userId: Long): ByteArray =
            "financier|app_pin_v1|$userId".toByteArray(StandardCharsets.UTF_8)

        private fun getOrCreateWrapKey(): SecretKey {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            (keyStore.getKey(PIN_WRAP_KEY_ALIAS, null) as? SecretKey)?.let { return it }

            val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                PIN_WRAP_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            keyGen.init(spec)
            return keyGen.generateKey()
        }
    }
}

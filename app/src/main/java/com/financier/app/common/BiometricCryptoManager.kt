package com.financier.app.common

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricManager
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Manages per-profile BIOMETRIC_STRONG Android Keystore keys and CryptoObject verification.
 */
object BiometricCryptoManager {

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS_PREFIX = "financier_bio_strong_v1_"
    private const val GCM_TAG_BITS = 128

    sealed class UnlockCipherResult {
        data class Ready(val cipher: Cipher) : UnlockCipherResult()
        object Invalidated : UnlockCipherResult()
        object Unavailable : UnlockCipherResult()
    }

    fun canUseStrongBiometric(context: Context): Boolean {
        return BiometricManager.from(context).canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG
        ) == BiometricManager.BIOMETRIC_SUCCESS
    }

    fun isProfileBiometricReady(context: Context, userId: Long): Boolean {
        if (userId <= 0L || !canUseStrongBiometric(context)) return false
        return when (prepareUnlockCipher(context, userId)) {
            is UnlockCipherResult.Ready -> true
            UnlockCipherResult.Invalidated, UnlockCipherResult.Unavailable -> false
        }
    }

    fun prepareEnrollmentCipher(userId: Long): Cipher? {
        if (userId <= 0L) return null
        return try {
            val key = generateFreshBiometricKey(userId)
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, key)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun completeEnrollment(context: Context, userId: Long, authenticatedCipher: Cipher?): Boolean {
        if (userId <= 0L || authenticatedCipher == null) return false
        val secret = ByteArray(32)
        SecureRandom().nextBytes(secret)
        return try {
            val ciphertext = authenticatedCipher.doFinal(secret)
            val digestHex = SecurityUtils.sha256Hex(secret)
            AuthVault.saveBiometricEnvelope(
                context,
                userId,
                AuthVault.BiometricEnvelope(
                    iv = authenticatedCipher.iv,
                    ciphertext = ciphertext,
                    secretDigestHex = digestHex
                )
            )
            true
        } catch (_: Exception) {
            false
        } finally {
            secret.fill(0)
        }
    }

    fun prepareUnlockCipher(context: Context, userId: Long): UnlockCipherResult {
        if (userId <= 0L) return UnlockCipherResult.Unavailable
        val envelope = try {
            AuthVault.getBiometricEnvelope(context, userId)
        } catch (_: SecureStorageException) {
            return UnlockCipherResult.Unavailable
        } ?: return UnlockCipherResult.Unavailable

        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val key = keyStore.getKey(keyAlias(userId), null) as? SecretKey
            if (key == null) {
                invalidateEnrollment(context, userId)
                return UnlockCipherResult.Invalidated
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, envelope.iv))
            UnlockCipherResult.Ready(cipher)
        } catch (_: KeyPermanentlyInvalidatedException) {
            invalidateEnrollment(context, userId)
            UnlockCipherResult.Invalidated
        } catch (_: Exception) {
            invalidateEnrollment(context, userId)
            UnlockCipherResult.Invalidated
        }
    }

    fun verifyUnlockResult(context: Context, userId: Long, authenticatedCipher: Cipher?): Boolean {
        if (userId <= 0L || authenticatedCipher == null) return false
        val envelope = try {
            AuthVault.getBiometricEnvelope(context, userId)
        } catch (_: SecureStorageException) {
            return false
        } ?: return false

        var decrypted: ByteArray? = null
        return try {
            decrypted = authenticatedCipher.doFinal(envelope.ciphertext)
            val actualDigest = SecurityUtils.sha256Hex(decrypted).toByteArray(Charsets.UTF_8)
            val expectedDigest = envelope.secretDigestHex.toByteArray(Charsets.UTF_8)
            MessageDigest.isEqual(actualDigest, expectedDigest)
        } catch (_: Exception) {
            false
        } finally {
            decrypted?.fill(0)
        }
    }

    fun invalidateEnrollment(context: Context, userId: Long) {
        if (userId <= 0L) return
        runCatching { AuthVault.clearBiometricEnvelope(context, userId) }
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val alias = keyAlias(userId)
            if (keyStore.containsAlias(alias)) {
                keyStore.deleteEntry(alias)
            }
        }
    }

    private fun generateFreshBiometricKey(userId: Long): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val alias = keyAlias(userId)
        if (keyStore.containsAlias(alias)) {
            keyStore.deleteEntry(alias)
        }

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
            .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    private fun keyAlias(userId: Long): String = "$KEY_ALIAS_PREFIX$userId"
}

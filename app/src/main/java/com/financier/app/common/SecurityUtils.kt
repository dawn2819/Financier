package com.financier.app.common

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

object SecurityUtils {

    private const val LEGACY_SALT = "financier_salt_2024"
    const val REVOKED_CREDENTIAL_PREFIX = "REVOKED_DEMO:"
    const val PBKDF2_PREFIX = "pbkdf2_sha256$"
    const val DEFAULT_PBKDF2_ITERATIONS = 210_000
    private const val MIN_PBKDF2_ITERATIONS = 10_000
    private const val MAX_PBKDF2_ITERATIONS = 2_000_000
    private const val SALT_BYTES = 16
    private const val KEY_BITS = 256

    // SHA-256 digest of the legacy seeded demo credential so the plaintext password is not embedded.
    const val LEGACY_DEMO_DAWN_HASH =
        "457f2f110afa7d0b201fbc83d64043d63dabd4329241a6441d04b1f40ddcc4dd"

    private val secureRandom = SecureRandom()

    /**
     * Hashes a password or PIN with PBKDF2-HMAC-SHA-256 and a per-secret random salt.
     */
    fun hashPassword(password: String, iterations: Int = DEFAULT_PBKDF2_ITERATIONS): String {
        val safeIterations = iterations.coerceIn(MIN_PBKDF2_ITERATIONS, MAX_PBKDF2_ITERATIONS)
        val salt = ByteArray(SALT_BYTES)
        secureRandom.nextBytes(salt)
        val derived = derivePbkdf2(password.toCharArray(), salt, safeIterations)
        return try {
            "$PBKDF2_PREFIX$safeIterations$${salt.toHex()}$${derived.toHex()}"
        } finally {
            derived.fill(0)
        }
    }

    /**
     * Legacy single-round SHA-256 helper retained solely for verifying and upgrading v5 hashes.
     */
    fun hashLegacySha256(password: String): String {
        val input = "$LEGACY_SALT:$password"
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.toHex()
    }

    fun isRevokedCredential(hash: String?): Boolean {
        return hash.isNullOrBlank() || hash.startsWith(REVOKED_CREDENTIAL_PREFIX)
    }

    fun needsHashUpgrade(storedHash: String?): Boolean {
        if (isRevokedCredential(storedHash)) return false
        return storedHash?.startsWith(PBKDF2_PREFIX) != true
    }

    /**
     * Verifies a password or PIN against either PBKDF2-HMAC-SHA-256 or legacy SHA-256 in constant time.
     */
    fun verifyPassword(password: String, hash: String): Boolean {
        if (isRevokedCredential(hash)) return false
        if (hash.startsWith(PBKDF2_PREFIX)) {
            return verifyPbkdf2(password, hash)
        }
        val actual = hashLegacySha256(password).toByteArray(Charsets.UTF_8)
        val expected = hash.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(actual, expected)
    }

    private fun verifyPbkdf2(password: String, encoded: String): Boolean {
        val parts = encoded.split('$')
        if (parts.size != 4 || parts[0] != "pbkdf2_sha256") return false
        val iterations = parts[1].toIntOrNull() ?: return false
        if (iterations !in MIN_PBKDF2_ITERATIONS..MAX_PBKDF2_ITERATIONS) return false
        val salt = parts[2].hexToBytesOrNull() ?: return false
        val expected = parts[3].hexToBytesOrNull() ?: return false
        if (salt.size < SALT_BYTES || expected.size != KEY_BITS / 8) return false

        val derived = derivePbkdf2(password.toCharArray(), salt, iterations)
        return try {
            MessageDigest.isEqual(derived, expected)
        } finally {
            derived.fill(0)
        }
    }

    private fun derivePbkdf2(chars: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(chars, salt, iterations, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
            chars.fill('\u0000')
        }
    }

    fun generateRandomTokenHex(numBytes: Int = 32): String {
        val bytes = ByteArray(numBytes)
        secureRandom.nextBytes(bytes)
        return bytes.toHex()
    }

    fun sha256Hex(bytes: ByteArray): String {
        return MessageDigest.getInstance("SHA-256").digest(bytes).toHex()
    }

    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun String.hexToBytesOrNull(): ByteArray? {
        if (length % 2 != 0) return null
        return try {
            ByteArray(length / 2) { idx ->
                substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
            }
        } catch (_: NumberFormatException) {
            null
        }
    }
}

package com.financier.app.data.local

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.VisibleForTesting
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class DatabaseKeyException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * Generates random 256-bit SQLCipher passphrases and wraps/unwraps them using a non-exportable
 * AES-256-GCM master key in AndroidKeyStore with authenticated envelope metadata.
 */
object DatabaseKeyManager {

    private const val ENVELOPE_FILE_NAME = "db_key_envelope_v1.json"
    private const val ENVELOPE_TMP_NAME = "db_key_envelope_v1.json.tmp"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEYSTORE_ALIAS = "financier_sqlcipher_wrap_v1"
    private const val ENVELOPE_VERSION = 1
    private const val GCM_TAG_BITS = 128
    private const val KEY_ENTROPY_BYTES = 32

    internal interface KeyProtector {
        fun wrap(aad: ByteArray, plaintext: ByteArray): WrappedSecret
        fun unwrap(aad: ByteArray, wrapped: WrappedSecret): ByteArray
    }

    internal data class WrappedSecret(
        val keyAlias: String,
        val iv: ByteArray,
        val ciphertext: ByteArray
    )

    @Volatile
    private var testKeyProtector: KeyProtector? = null

    @VisibleForTesting
    internal fun setTestKeyProtector(protector: KeyProtector?) {
        testKeyProtector = protector
    }

    private fun activeProtector(): KeyProtector = testKeyProtector ?: AndroidKeystoreProtector

    fun envelopeFile(context: Context): File =
        File(context.noBackupFilesDir, ENVELOPE_FILE_NAME)

    fun hasEnvelope(context: Context): Boolean = envelopeFile(context).exists()

    fun generateRandomPassphraseBytes(): ByteArray {
        val randomBytes = ByteArray(KEY_ENTROPY_BYTES)
        SecureRandom().nextBytes(randomBytes)
        return try {
            // 64 lowercase hex ASCII bytes carry 256 bits of entropy while avoiding NUL/quote hazards.
            randomBytes.joinToString("") { "%02x".format(it) }.toByteArray(StandardCharsets.UTF_8)
        } finally {
            randomBytes.fill(0)
        }
    }

    fun saveWrappedKey(context: Context, keyBytes: ByteArray) {
        val aad = envelopeAad(context)
        val wrapped = activeProtector().wrap(aad, keyBytes)
        val json = JSONObject().apply {
            put("version", ENVELOPE_VERSION)
            put("keyAlias", wrapped.keyAlias)
            put("iv", Base64.encodeToString(wrapped.iv, Base64.NO_WRAP))
            put("ciphertext", Base64.encodeToString(wrapped.ciphertext, Base64.NO_WRAP))
        }.toString()

        val parent = context.noBackupFilesDir
        if (!parent.exists() && !parent.mkdirs()) {
            throw DatabaseKeyException("Unable to create noBackupFilesDir for DB key envelope.")
        }
        val tmpFile = File(parent, ENVELOPE_TMP_NAME)
        val targetFile = envelopeFile(context)
        tmpFile.writeText(json, StandardCharsets.UTF_8)
        if (targetFile.exists() && !targetFile.delete()) {
            tmpFile.delete()
            throw DatabaseKeyException("Unable to replace DB key envelope atomically.")
        }
        if (!tmpFile.renameTo(targetFile)) {
            tmpFile.copyTo(targetFile, overwrite = true)
            tmpFile.delete()
        }
    }

    fun unwrapKey(context: Context): ByteArray {
        val file = envelopeFile(context)
        if (!file.exists()) {
            throw DatabaseKeyException("Missing encrypted database key envelope.")
        }
        val parsed = try {
            val obj = JSONObject(file.readText(StandardCharsets.UTF_8))
            val version = obj.optInt("version", -1)
            if (version != ENVELOPE_VERSION) {
                throw DatabaseKeyException("Unsupported DB key envelope version: $version")
            }
            val keyAlias = obj.getString("keyAlias")
            val iv = Base64.decode(obj.getString("iv"), Base64.NO_WRAP)
            val ciphertext = Base64.decode(obj.getString("ciphertext"), Base64.NO_WRAP)
            WrappedSecret(keyAlias, iv, ciphertext)
        } catch (e: DatabaseKeyException) {
            throw e
        } catch (e: Exception) {
            throw DatabaseKeyException("Corrupted database key envelope.", e)
        }

        val decrypted = activeProtector().unwrap(envelopeAad(context), parsed)
        if (decrypted.isEmpty()) {
            throw DatabaseKeyException("Unwrapped database key is empty.")
        }
        return decrypted
    }

    private fun envelopeAad(context: Context): ByteArray =
        "financier|sqlcipher_key_v1|${context.packageName}".toByteArray(StandardCharsets.UTF_8)

    private object AndroidKeystoreProtector : KeyProtector {
        override fun wrap(aad: ByteArray, plaintext: ByteArray): WrappedSecret {
            return try {
                val secretKey = getOrCreateMasterKey()
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, secretKey)
                cipher.updateAAD(aad)
                val ciphertext = cipher.doFinal(plaintext)
                WrappedSecret(KEYSTORE_ALIAS, cipher.iv, ciphertext)
            } catch (e: Exception) {
                throw DatabaseKeyException("Failed to wrap SQLCipher key with AndroidKeyStore.", e)
            }
        }

        override fun unwrap(aad: ByteArray, wrapped: WrappedSecret): ByteArray {
            return try {
                val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                val secretKey = keyStore.getKey(wrapped.keyAlias, null) as? SecretKey
                    ?: throw DatabaseKeyException("Missing AndroidKeyStore key '${wrapped.keyAlias}'.")
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, wrapped.iv))
                cipher.updateAAD(aad)
                cipher.doFinal(wrapped.ciphertext)
            } catch (e: DatabaseKeyException) {
                throw e
            } catch (e: Exception) {
                throw DatabaseKeyException("Failed to unwrap SQLCipher key from AndroidKeyStore.", e)
            }
        }

        private fun getOrCreateMasterKey(): SecretKey {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            (keyStore.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }

            val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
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

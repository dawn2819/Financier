package com.financier.app.data.backup

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.VisibleForTesting
import androidx.room.withTransaction
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.MoneyValidator
import com.financier.app.common.SecurityUtils
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.AppSettingsEntity
import com.financier.app.data.local.entity.BudgetAlertEventEntity
import com.financier.app.data.local.entity.BudgetEntity
import com.financier.app.data.local.entity.CategoryEntity
import com.financier.app.data.local.entity.FinancialAccountEntity
import com.financier.app.data.local.entity.TransactionEntity
import com.financier.app.data.local.entity.UserEntity
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class BackupException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/**
 * Authenticated, encrypted portable profile backup (.fnbak) and staged fail-closed restore.
 *
 * Security properties:
 * - Random 256-bit content encryption key (DEK) per export, wrapped with a PBKDF2-HMAC-SHA256 KEK.
 * - Header bytes are authenticated as AES-GCM AAD on the compressed JSON payload (tamper-evident).
 * - Excludes sensitive secrets (PIN, password hash, Gemini API keys, machine Keystore keys, raw SMS).
 * - Bounded file size, header length, decompressed size (anti-zip-bomb), KDF cost, and record counts.
 * - Stages verified snapshots encrypted in noBackupFilesDir (excluded from OS cloud/device backups)
 *   before atomic transaction commit into a clean/non-conflicting profile on destination device.
 */
object ProfileBackupManager {

    private const val MAGIC = "FNBK"
    private const val FORMAT_VERSION = 1
    private const val CURRENT_SCHEMA_VERSION = 10
    private const val KDF_ALGORITHM = "PBKDF2WithHmacSHA256"
    const val DEFAULT_KDF_ITERATIONS = 310_000
    const val MIN_KDF_ITERATIONS = 100_000
    const val MAX_KDF_ITERATIONS = 1_000_000
    const val MIN_RECOVERY_PASSWORD_LEN = 10

    private const val MAX_FILE_BYTES = 25 * 1024 * 1024
    private const val MAX_HEADER_BYTES = 64 * 1024
    private const val MAX_UNCOMPRESSED_BYTES = 50 * 1024 * 1024
    private const val MAX_ACCOUNTS = 200
    private const val MAX_CATEGORIES = 500
    private const val MAX_BUDGETS = 2_000
    private const val MAX_TRANSACTIONS = 100_000
    private const val MAX_ALERTS = 10_000
    private const val MAX_READONLY_HISTORY = 50_000

    private const val KEY_WRAP_AAD = "financier|backup_dek_v1|1"
    private const val STAGING_DIR = "backup_staging"
    private const val STAGING_KEY_ALIAS = "financier_backup_staging_v1"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"

    internal interface StagingProtector {
        fun wrap(aad: ByteArray, plaintext: ByteArray): Pair<ByteArray, ByteArray> // iv to ciphertext
        fun unwrap(aad: ByteArray, iv: ByteArray, ciphertext: ByteArray): ByteArray
    }

    @Volatile
    private var testStagingProtector: StagingProtector? = null

    @VisibleForTesting
    internal fun setTestStagingProtector(protector: StagingProtector?) {
        testStagingProtector = protector
    }

    private fun stagingProtector(): StagingProtector = testStagingProtector ?: KeystoreStagingProtector

    data class StagedBackupPreview(
        val stagingId: String,
        val originalUsername: String,
        val displayName: String,
        val exportedAtMs: Long,
        val preferredCurrency: String,
        val accountCount: Int,
        val categoryCount: Int,
        val transactionCount: Int,
        val budgetCount: Int,
        val readOnlyP2pCount: Int,
        val readOnlyInvoiceCount: Int,
        val totalsByCurrency: Map<String, BigDecimal>
    )

    data class RestoreCommitResult(
        val newUserId: Long,
        val username: String,
        val displayName: String,
        val importedAccounts: Int,
        val importedCategories: Int,
        val importedTransactions: Int,
        val importedBudgets: Int
    )

    data class ExportSummary(
        val username: String,
        val accountCount: Int,
        val categoryCount: Int,
        val transactionCount: Int,
        val budgetCount: Int
    )

    suspend fun exportProfileBackup(
        db: AppDatabase,
        userId: Long,
        outputStream: OutputStream,
        recoveryPassword: String,
        kdfIterations: Int = DEFAULT_KDF_ITERATIONS,
        nowMs: Long = System.currentTimeMillis()
    ): ExportSummary {
        if (userId <= 0L) throw BackupException("Invalid user profile for export.")
        if (recoveryPassword.length < MIN_RECOVERY_PASSWORD_LEN) {
            throw BackupException("Recovery password must be at least $MIN_RECOVERY_PASSWORD_LEN characters.")
        }
        if (kdfIterations !in MIN_KDF_ITERATIONS..MAX_KDF_ITERATIONS) {
            throw BackupException("KDF iterations out of safe bounds.")
        }

        val (payloadJson, summary) = buildSnapshotJson(db, userId, nowMs)
        val compressedPayload = gzipCompress(payloadJson.toString().toByteArray(StandardCharsets.UTF_8))

        val rng = SecureRandom()
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val dek = ByteArray(32).also { rng.nextBytes(it) }
        val kekNonce = ByteArray(12).also { rng.nextBytes(it) }
        val payloadNonce = ByteArray(12).also { rng.nextBytes(it) }

        try {
            val kek = deriveKek(recoveryPassword, salt, kdfIterations)
            val wrappedDek = aesGcmEncrypt(kek, kekNonce, KEY_WRAP_AAD.toByteArray(StandardCharsets.UTF_8), dek)

            val headerObj = JSONObject().apply {
                put("format", "FINANCIER_BACKUP")
                put("formatVersion", FORMAT_VERSION)
                put("schemaVersion", CURRENT_SCHEMA_VERSION)
                put("exportedAtMs", nowMs)
                put("kdf", KDF_ALGORITHM)
                put("kdfIterations", kdfIterations)
                put("saltB64", Base64.encodeToString(salt, Base64.NO_WRAP))
                put("kekNonceB64", Base64.encodeToString(kekNonce, Base64.NO_WRAP))
                put("wrappedDekB64", Base64.encodeToString(wrappedDek, Base64.NO_WRAP))
                put("payloadNonceB64", Base64.encodeToString(payloadNonce, Base64.NO_WRAP))
                put("compression", "GZIP")
                put("username", summary.username)
                put("accountCount", summary.accountCount)
                put("categoryCount", summary.categoryCount)
                put("transactionCount", summary.transactionCount)
                put("budgetCount", summary.budgetCount)
            }
            val headerBytes = headerObj.toString().toByteArray(StandardCharsets.UTF_8)
            if (headerBytes.size > MAX_HEADER_BYTES) {
                throw BackupException("Backup header exceeded maximum safe size.")
            }

            // Header bytes are bound as AES-GCM AAD on the payload so header tampering fails tag verification.
            val payloadCiphertext = aesGcmEncrypt(dek, payloadNonce, headerBytes, compressedPayload)

            DataOutputStream(outputStream).use { dos ->
                dos.write(MAGIC.toByteArray(StandardCharsets.US_ASCII))
                dos.writeShort(FORMAT_VERSION)
                dos.writeInt(headerBytes.size)
                dos.write(headerBytes)
                dos.write(payloadCiphertext)
                dos.flush()
            }
            return summary
        } finally {
            dek.fill(0)
        }
    }

    suspend fun stageBackupFromStream(
        context: Context,
        inputStream: InputStream,
        recoveryPassword: String
    ): StagedBackupPreview {
        if (recoveryPassword.isBlank()) {
            throw BackupException("Recovery password is required.")
        }
        val rawBytes = readBoundedBytes(inputStream, MAX_FILE_BYTES)
        if (rawBytes.size < 4 + 2 + 4 + 32) {
            throw BackupException("Backup file is invalid or truncated.")
        }

        val dis = DataInputStream(ByteArrayInputStream(rawBytes))
        val magicBytes = ByteArray(4)
        dis.readFully(magicBytes)
        if (String(magicBytes, StandardCharsets.US_ASCII) != MAGIC) {
            throw BackupException("Unrecognized backup file signature.")
        }
        val formatVer = dis.readUnsignedShort()
        if (formatVer != FORMAT_VERSION) {
            throw BackupException("Unsupported backup version: $formatVer")
        }
        val headerLen = dis.readInt()
        if (headerLen <= 0 || headerLen > MAX_HEADER_BYTES || headerLen > dis.available()) {
            throw BackupException("Corrupted backup header length.")
        }
        val headerBytes = ByteArray(headerLen)
        dis.readFully(headerBytes)
        val payloadCiphertext = ByteArray(dis.available())
        dis.readFully(payloadCiphertext)
        if (payloadCiphertext.size < 16) {
            throw BackupException("Truncated backup payload.")
        }

        val headerObj = try {
            JSONObject(String(headerBytes, StandardCharsets.UTF_8))
        } catch (e: Exception) {
            throw BackupException("Malformed backup header JSON.", e)
        }

        val format = headerObj.optString("format")
        val kdf = headerObj.optString("kdf")
        val iterations = headerObj.optInt("kdfIterations", -1)
        val compression = headerObj.optString("compression")
        if (format != "FINANCIER_BACKUP" || kdf != KDF_ALGORITHM || compression != "GZIP") {
            throw BackupException("Unsupported backup envelope parameters.")
        }
        if (iterations !in MIN_KDF_ITERATIONS..MAX_KDF_ITERATIONS) {
            throw BackupException("Backup KDF iterations outside allowed bounds.")
        }

        val salt = decodeB64(headerObj.optString("saltB64"), expectedLen = 16)
        val kekNonce = decodeB64(headerObj.optString("kekNonceB64"), expectedLen = 12)
        val wrappedDek = decodeB64(headerObj.optString("wrappedDekB64"))
        val payloadNonce = decodeB64(headerObj.optString("payloadNonceB64"), expectedLen = 12)

        val dek = ByteArray(32)
        try {
            val kek = deriveKek(recoveryPassword, salt, iterations)
            val unwrapped = try {
                aesGcmDecrypt(kek, kekNonce, KEY_WRAP_AAD.toByteArray(StandardCharsets.UTF_8), wrappedDek)
            } catch (e: Exception) {
                throw BackupException("Incorrect recovery password or corrupted key envelope.", e)
            }
            if (unwrapped.size != 32) {
                throw BackupException("Invalid decrypted backup key length.")
            }
            unwrapped.copyInto(dek)

            val compressedPayload = try {
                aesGcmDecrypt(dek, payloadNonce, headerBytes, payloadCiphertext)
            } catch (e: Exception) {
                throw BackupException("Backup authentication tag verification failed.", e)
            }

            val uncompressedBytes = gzipDecompressBounded(compressedPayload, MAX_UNCOMPRESSED_BYTES)
            val snapshotObj = try {
                JSONObject(String(uncompressedBytes, StandardCharsets.UTF_8))
            } catch (e: Exception) {
                throw BackupException("Malformed backup payload JSON.", e)
            }

            val preview = validateSnapshotIntegrityAndSummarize(snapshotObj, headerObj)
            val stagingId = UUID.randomUUID().toString()
            saveEncryptedStaging(context, stagingId, uncompressedBytes)
            return preview.copy(stagingId = stagingId)
        } finally {
            dek.fill(0)
        }
    }

    suspend fun commitStagedRestore(
        context: Context,
        db: AppDatabase,
        stagingId: String,
        targetUsername: String,
        newAccountPassword: String
    ): RestoreCommitResult {
        val cleanUsername = targetUsername.trim().lowercase(Locale.US)
        if (cleanUsername.isEmpty() || cleanUsername.length > 50) {
            throw BackupException("Target username is invalid.")
        }
        if (newAccountPassword.length < 8) {
            throw BackupException("New profile password must be at least 8 characters.")
        }

        val snapshotBytes = loadEncryptedStaging(context, stagingId)
        val snapshotObj = try {
            JSONObject(String(snapshotBytes, StandardCharsets.UTF_8))
        } catch (e: Exception) {
            throw BackupException("Corrupted staged backup snapshot.", e)
        }

        try {
            val preview = validateSnapshotIntegrityAndSummarize(snapshotObj, null)

            return db.withTransaction {
                if (db.userDao().getUserByUsername(cleanUsername) != null) {
                    throw BackupException("Username @$cleanUsername already exists. Choose a different username.")
                }

                val profileObj = snapshotObj.getJSONObject("profile")
                val newUserId = db.userDao().insertUser(
                    UserEntity(
                        username = cleanUsername,
                        displayName = profileObj.optString("displayName").ifBlank { cleanUsername },
                        passwordHash = SecurityUtils.hashPassword(newAccountPassword),
                        role = "user",
                        avatarColor = CategoryCatalog.validColorOrDefault(profileObj.optString("avatarColor", "#7046D2")),
                        avatarPath = null,
                        createdAt = profileObj.optLong("createdAt", System.currentTimeMillis())
                    )
                )

                val catArr = snapshotObj.getJSONArray("categories")
                val categoryIdMap = mutableMapOf<Long, Long>()
                for (i in 0 until catArr.length()) {
                    val obj = catArr.getJSONObject(i)
                    val srcId = obj.getLong("sourceId")
                    val insertedCatId = db.categoryDao().insertCategory(
                        CategoryEntity(
                            userId = newUserId,
                            code = obj.getString("code"),
                            name = obj.getString("name"),
                            type = obj.getString("type"),
                            iconKey = obj.optString("iconKey", "others"),
                            colorHex = CategoryCatalog.validColorOrDefault(obj.optString("colorHex")),
                            isDefault = obj.optBoolean("isDefault", false),
                            isArchived = obj.optBoolean("isArchived", false),
                            sortOrder = obj.optInt("sortOrder", i + 1),
                            createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                        )
                    )
                    categoryIdMap[srcId] = insertedCatId
                }
                CategoryCatalog.ensureDefaultsForUser(db.categoryDao(), newUserId, context)

                val accArr = snapshotObj.getJSONArray("accounts")
                val accountIdMap = mutableMapOf<Long, Long>()
                for (i in 0 until accArr.length()) {
                    val obj = accArr.getJSONObject(i)
                    val srcId = obj.getLong("sourceId")
                    val insertedAccId = db.financialAccountDao().insertAccount(
                        FinancialAccountEntity(
                            userId = newUserId,
                            name = obj.getString("name"),
                            accountType = obj.optString("accountType", "CASH"),
                            initialBalance = obj.getDouble("initialBalance"),
                            currency = obj.getString("currency"),
                            colorHex = CategoryCatalog.validColorOrDefault(obj.optString("colorHex", "#7046D2")),
                            icon = obj.optString("icon", "account_balance_wallet"),
                            isActive = obj.optBoolean("isActive", true),
                            cardLast4 = obj.optString("cardLast4", "").takeIf { it.isNotEmpty() },
                            isLinked = obj.optBoolean("isLinked", false),
                            walletType = obj.optString("walletType", "").takeIf { it.isNotEmpty() },
                            createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                        )
                    )
                    accountIdMap[srcId] = insertedAccId
                }

                val settingsObj = snapshotObj.getJSONObject("settings")
                val mappedSelAccId = settingsObj.optLong("selectedAccountSourceId", -1L).let { src ->
                    if (src > 0L) accountIdMap[src] ?: -1L else -1L
                }
                db.settingsDao().insertSettings(
                    AppSettingsEntity(
                        userId = newUserId,
                        language = settingsObj.optString("language", "vi"),
                        currency = preview.preferredCurrency,
                        darkMode = settingsObj.optBoolean("darkMode", true),
                        notificationsOn = settingsObj.optBoolean("notificationsOn", true),
                        biometricEnabled = false,
                        selectedAccountId = mappedSelAccId
                    )
                )

                val txArr = snapshotObj.getJSONArray("transactions")
                for (i in 0 until txArr.length()) {
                    val obj = txArr.getJSONObject(i)
                    val newAccId = accountIdMap[obj.getLong("sourceAccountId")]
                        ?: throw BackupException("Transaction references missing account.")
                    val newCatId = if (obj.has("sourceCategoryId") && !obj.isNull("sourceCategoryId")) {
                        categoryIdMap[obj.getLong("sourceCategoryId")]
                            ?: throw BackupException("Transaction references missing category.")
                    } else null
                    db.transactionDao().insertTransaction(
                        TransactionEntity(
                            userId = newUserId,
                            accountId = newAccId,
                            amount = obj.getDouble("amount"),
                            type = obj.getString("type"),
                            category = obj.getString("category"),
                            categoryId = newCatId,
                            note = obj.optString("note", ""),
                            dateMs = obj.getLong("dateMs"),
                            isSmsSynced = obj.optBoolean("isSmsSynced", false),
                            linkType = obj.optString("linkType", "").takeIf { it.isNotEmpty() },
                            linkId = obj.optString("linkId", "").takeIf { it.isNotEmpty() },
                            version = obj.optInt("version", 1).coerceAtLeast(1),
                            createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                        )
                    )
                }

                val budgetArr = snapshotObj.getJSONArray("budgets")
                val budgetIdMap = mutableMapOf<Long, Long>()
                for (i in 0 until budgetArr.length()) {
                    val obj = budgetArr.getJSONObject(i)
                    val srcBudgetId = obj.getLong("sourceId")
                    val newCatId = if (obj.has("sourceCategoryId") && !obj.isNull("sourceCategoryId")) {
                        categoryIdMap[obj.getLong("sourceCategoryId")]
                            ?: throw BackupException("Budget references missing category.")
                    } else null
                    val insertedBudgetId = db.budgetDao().insertBudget(
                        BudgetEntity(
                            userId = newUserId,
                            category = obj.getString("category"),
                            categoryId = newCatId,
                            limitAmount = obj.getDouble("limitAmount"),
                            currency = obj.optString("currency", preview.preferredCurrency)
                                .uppercase(Locale.US)
                                .takeIf { it in MoneyValidator.SUPPORTED_CURRENCIES }
                                ?: preview.preferredCurrency,
                            month = obj.getInt("month"),
                            year = obj.getInt("year"),
                            version = obj.optInt("version", 1).coerceAtLeast(1)
                        )
                    )
                    budgetIdMap[srcBudgetId] = insertedBudgetId
                }

                val alertArr = snapshotObj.optJSONArray("budgetAlerts") ?: JSONArray()
                for (i in 0 until alertArr.length()) {
                    val obj = alertArr.getJSONObject(i)
                    val mappedBudgetId = budgetIdMap[obj.getLong("sourceBudgetId")]
                        ?: throw BackupException("Budget alert references missing budget.")
                    db.budgetAlertDao().insertAlertIgnore(
                        BudgetAlertEventEntity(
                            userId = newUserId,
                            budgetId = mappedBudgetId,
                            periodKey = obj.getString("periodKey"),
                            thresholdPercent = obj.getInt("thresholdPercent"),
                            spentAmount = obj.getDouble("spentAmount"),
                            limitAmount = obj.getDouble("limitAmount"),
                            overageAmount = obj.getDouble("overageAmount"),
                            notified = obj.optBoolean("notified", true),
                            createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                        )
                    )
                }

                RestoreCommitResult(
                    newUserId = newUserId,
                    username = cleanUsername,
                    displayName = profileObj.optString("displayName").ifBlank { cleanUsername },
                    importedAccounts = accArr.length(),
                    importedCategories = catArr.length(),
                    importedTransactions = txArr.length(),
                    importedBudgets = budgetArr.length()
                )
            }.also {
                discardStagedBackup(context, stagingId)
            }
        } catch (e: Exception) {
            if (e is BackupException) throw e
            throw BackupException("Restore aborted cleanly without modifying destination ledger.", e)
        }
    }

    fun discardStagedBackup(context: Context, stagingId: String) {
        stagingFile(context, stagingId).delete()
    }

    private suspend fun buildSnapshotJson(
        db: AppDatabase,
        userId: Long,
        exportedAtMs: Long
    ): Pair<JSONObject, ExportSummary> {
        return db.withTransaction {
            val user = db.userDao().getUserById(userId)
                ?: throw BackupException("User profile not found.")
            val settings = db.settingsDao().getSettingsByUser(userId)
            val categories = db.categoryDao().getCategoriesForUserSync(userId)
            val accounts = db.financialAccountDao().getAllAccountsIncludingArchivedSync(userId)
            val transactions = db.transactionDao().getAllTransactionsSync(userId)
            val budgets = db.budgetDao().getAllBudgetsForUserSync(userId)
            val alerts = db.budgetAlertDao().getAllAlertsForUserSync(userId)
            val p2pTransfers = db.p2pTransferDao().getTransfersForUserSync(userId)
            val invoices = db.invoiceDao().getOwnedOrPaidInvoicesSync(userId)

            val root = JSONObject().apply {
                put("snapshotVersion", 1)
                put("exportedAtMs", exportedAtMs)
                put("profile", JSONObject().apply {
                    put("username", user.username)
                    put("displayName", user.displayName)
                    put("avatarColor", user.avatarColor)
                    put("createdAt", user.createdAt)
                })
                put("settings", JSONObject().apply {
                    put("language", settings?.language ?: "vi")
                    put("currency", settings?.currency ?: "VND")
                    put("darkMode", settings?.darkMode ?: true)
                    put("notificationsOn", settings?.notificationsOn ?: true)
                    put("selectedAccountSourceId", settings?.selectedAccountId ?: -1L)
                })
                put("categories", JSONArray().apply {
                    categories.forEach { c ->
                        put(JSONObject().apply {
                            put("sourceId", c.id)
                            put("code", c.code)
                            put("name", c.name)
                            put("type", c.type)
                            put("iconKey", c.iconKey)
                            put("colorHex", c.colorHex)
                            put("isDefault", c.isDefault)
                            put("isArchived", c.isArchived)
                            put("sortOrder", c.sortOrder)
                            put("createdAt", c.createdAt)
                        })
                    }
                })
                put("accounts", JSONArray().apply {
                    accounts.forEach { a ->
                        put(JSONObject().apply {
                            put("sourceId", a.id)
                            put("name", a.name)
                            put("accountType", a.accountType)
                            put("initialBalance", a.initialBalance)
                            put("currency", a.currency)
                            put("colorHex", a.colorHex)
                            put("icon", a.icon)
                            put("isActive", a.isActive)
                            if (a.cardLast4 != null) put("cardLast4", a.cardLast4)
                            put("isLinked", a.isLinked)
                            if (a.walletType != null) put("walletType", a.walletType)
                            put("createdAt", a.createdAt)
                        })
                    }
                })
                put("transactions", JSONArray().apply {
                    transactions.forEach { t ->
                        put(JSONObject().apply {
                            put("sourceId", t.id)
                            put("sourceAccountId", t.accountId)
                            if (t.categoryId != null) put("sourceCategoryId", t.categoryId)
                            put("amount", t.amount)
                            put("type", t.type)
                            put("category", t.category)
                            put("note", t.note)
                            put("dateMs", t.dateMs)
                            put("isSmsSynced", t.isSmsSynced)
                            if (t.linkType != null) put("linkType", t.linkType)
                            if (t.linkId != null) put("linkId", t.linkId)
                            put("version", t.version)
                            put("createdAt", t.createdAt)
                        })
                    }
                })
                put("budgets", JSONArray().apply {
                    budgets.forEach { b ->
                        put(JSONObject().apply {
                            put("sourceId", b.id)
                            if (b.categoryId != null) put("sourceCategoryId", b.categoryId)
                            put("category", b.category)
                            put("limitAmount", b.limitAmount)
                            put("currency", b.currency)
                            put("month", b.month)
                            put("year", b.year)
                            put("version", b.version)
                        })
                    }
                })
                put("budgetAlerts", JSONArray().apply {
                    alerts.forEach { al ->
                        put(JSONObject().apply {
                            put("sourceBudgetId", al.budgetId)
                            put("periodKey", al.periodKey)
                            put("thresholdPercent", al.thresholdPercent)
                            put("spentAmount", al.spentAmount)
                            put("limitAmount", al.limitAmount)
                            put("overageAmount", al.overageAmount)
                            put("notified", al.notified)
                            put("createdAt", al.createdAt)
                        })
                    }
                })
                put("p2pHistoryReadOnly", JSONArray().apply {
                    p2pTransfers.forEach { p ->
                        put(JSONObject().apply {
                            put("txCode", p.txCode)
                            put("direction", if (p.senderUserId == userId) "SENT" else "RECEIVED")
                            put("currency", p.currency)
                            put("amount", p.amount)
                            put("note", p.note)
                            put("status", p.status)
                            put("createdAt", p.createdAt)
                        })
                    }
                })
                put("invoiceHistoryReadOnly", JSONArray().apply {
                    invoices.forEach { inv ->
                        put(JSONObject().apply {
                            put("billCode", inv.billCode)
                            put("title", inv.title)
                            put("category", inv.category)
                            put("amount", inv.amount)
                            put("status", inv.status)
                            put("relation", if (inv.creatorId == userId) "CREATOR" else "PAYER")
                            if (inv.paidAtMs != null) put("paidAtMs", inv.paidAtMs)
                            put("createdAt", inv.createdAt)
                        })
                    }
                })
            }

            root to ExportSummary(
                username = user.username,
                accountCount = accounts.size,
                categoryCount = categories.size,
                transactionCount = transactions.size,
                budgetCount = budgets.size
            )
        }
    }

    private fun validateSnapshotIntegrityAndSummarize(
        snapshotObj: JSONObject,
        headerObj: JSONObject?
    ): StagedBackupPreview {
        if (snapshotObj.optInt("snapshotVersion", -1) != 1) {
            throw BackupException("Unsupported snapshot payload version.")
        }
        val profile = snapshotObj.optJSONObject("profile")
            ?: throw BackupException("Snapshot missing profile metadata.")
        val username = profile.optString("username").trim().lowercase(Locale.US)
        val displayName = profile.optString("displayName").trim()
        if (username.isEmpty() || displayName.isEmpty()) {
            throw BackupException("Snapshot contains blank profile identity.")
        }

        val settings = snapshotObj.optJSONObject("settings")
            ?: throw BackupException("Snapshot missing settings.")
        val prefCurrency = settings.optString("currency", "VND").uppercase(Locale.US)
        if (prefCurrency !in MoneyValidator.SUPPORTED_CURRENCIES) {
            throw BackupException("Unsupported settings currency in snapshot: $prefCurrency")
        }

        val catArr = snapshotObj.optJSONArray("categories") ?: throw BackupException("Snapshot missing categories.")
        val accArr = snapshotObj.optJSONArray("accounts") ?: throw BackupException("Snapshot missing accounts.")
        val txArr = snapshotObj.optJSONArray("transactions") ?: throw BackupException("Snapshot missing transactions.")
        val budgetArr = snapshotObj.optJSONArray("budgets") ?: throw BackupException("Snapshot missing budgets.")
        val alertArr = snapshotObj.optJSONArray("budgetAlerts") ?: JSONArray()
        val p2pArr = snapshotObj.optJSONArray("p2pHistoryReadOnly") ?: JSONArray()
        val invArr = snapshotObj.optJSONArray("invoiceHistoryReadOnly") ?: JSONArray()

        if (catArr.length() > MAX_CATEGORIES ||
            accArr.length() > MAX_ACCOUNTS ||
            txArr.length() > MAX_TRANSACTIONS ||
            budgetArr.length() > MAX_BUDGETS ||
            alertArr.length() > MAX_ALERTS ||
            p2pArr.length() > MAX_READONLY_HISTORY ||
            invArr.length() > MAX_READONLY_HISTORY
        ) {
            throw BackupException("Backup record count exceeds safe limits.")
        }

        if (headerObj != null) {
            if (headerObj.optInt("categoryCount", -1) != catArr.length() ||
                headerObj.optInt("accountCount", -1) != accArr.length() ||
                headerObj.optInt("transactionCount", -1) != txArr.length() ||
                headerObj.optInt("budgetCount", -1) != budgetArr.length()
            ) {
                throw BackupException("Backup header counts do not match payload.")
            }
        }

        val categoryIds = mutableSetOf<Long>()
        for (i in 0 until catArr.length()) {
            val obj = catArr.getJSONObject(i)
            val srcId = obj.getLong("sourceId")
            if (srcId <= 0L || !categoryIds.add(srcId)) {
                throw BackupException("Duplicate or invalid category ID in backup.")
            }
            val type = obj.optString("type")
            if (type != "EXPENSE" && type != "INCOME") {
                throw BackupException("Invalid category type in backup.")
            }
            if (obj.optString("code").isBlank() || obj.optString("name").isBlank()) {
                throw BackupException("Blank category code or name in backup.")
            }
        }

        val accountCurrencies = mutableMapOf<Long, String>()
        val totalsByCurrency = linkedMapOf<String, BigDecimal>()
        for (i in 0 until accArr.length()) {
            val obj = accArr.getJSONObject(i)
            val srcId = obj.getLong("sourceId")
            if (srcId <= 0L || accountCurrencies.containsKey(srcId)) {
                throw BackupException("Duplicate or invalid account ID in backup.")
            }
            val currency = obj.optString("currency").uppercase(Locale.US)
            if (currency !in MoneyValidator.SUPPORTED_CURRENCIES) {
                throw BackupException("Unsupported account currency: $currency")
            }
            val initBal = obj.getDouble("initialBalance")
            val scale = MoneyValidator.scaleForCurrency(currency)
            val initCheck = MoneyValidator.validateInitialBalance(initBal, currency)
            if (initCheck !is MoneyValidator.ValidationResult.Valid) {
                throw BackupException("Invalid initial balance in backup.")
            }
            accountCurrencies[srcId] = currency
            totalsByCurrency[currency] = (totalsByCurrency[currency] ?: BigDecimal.ZERO)
                .add(initCheck.decimal)
                .setScale(scale, RoundingMode.HALF_UP)
        }

        for (i in 0 until txArr.length()) {
            val obj = txArr.getJSONObject(i)
            val accId = obj.getLong("sourceAccountId")
            val currency = accountCurrencies[accId]
                ?: throw BackupException("Dangling account reference in backup transaction.")
            if (obj.has("sourceCategoryId") && !obj.isNull("sourceCategoryId")) {
                val catId = obj.getLong("sourceCategoryId")
                if (catId !in categoryIds) {
                    throw BackupException("Dangling category reference in backup transaction.")
                }
            }
            val type = obj.optString("type")
            if (type != "INCOME" && type != "EXPENSE") {
                throw BackupException("Invalid transaction type in backup.")
            }
            val amt = obj.getDouble("amount")
            val amtCheck = MoneyValidator.validatePositiveAmount(amt, currency)
            if (amtCheck !is MoneyValidator.ValidationResult.Valid) {
                throw BackupException("Invalid monetary amount in backup transaction.")
            }
            val scale = MoneyValidator.scaleForCurrency(currency)
            val curTotal = totalsByCurrency[currency] ?: BigDecimal.ZERO
            val updated = if (type == "INCOME") curTotal.add(amtCheck.decimal) else curTotal.subtract(amtCheck.decimal)
            totalsByCurrency[currency] = updated.setScale(scale, RoundingMode.HALF_UP)
        }

        val budgetIds = mutableSetOf<Long>()
        for (i in 0 until budgetArr.length()) {
            val obj = budgetArr.getJSONObject(i)
            val srcId = obj.getLong("sourceId")
            if (srcId <= 0L || !budgetIds.add(srcId)) {
                throw BackupException("Duplicate or invalid budget ID in backup.")
            }
            if (obj.has("sourceCategoryId") && !obj.isNull("sourceCategoryId")) {
                val catId = obj.getLong("sourceCategoryId")
                if (catId !in categoryIds) {
                    throw BackupException("Dangling category reference in backup budget.")
                }
            }
            val month = obj.getInt("month")
            val year = obj.getInt("year")
            if (month !in 1..12 || year !in 2000..2100) {
                throw BackupException("Invalid budget period in backup.")
            }
            val budgetCurrency = obj.optString("currency", prefCurrency).uppercase(Locale.US)
            if (budgetCurrency !in MoneyValidator.SUPPORTED_CURRENCIES) {
                throw BackupException("Unsupported budget currency in backup.")
            }
            val limit = obj.getDouble("limitAmount")
            if (MoneyValidator.validatePositiveAmount(limit, budgetCurrency) !is MoneyValidator.ValidationResult.Valid) {
                throw BackupException("Invalid budget limit in backup.")
            }
        }

        for (i in 0 until alertArr.length()) {
            val obj = alertArr.getJSONObject(i)
            val budgetId = obj.getLong("sourceBudgetId")
            if (budgetId !in budgetIds) {
                throw BackupException("Dangling budget alert reference in backup.")
            }
        }

        return StagedBackupPreview(
            stagingId = "",
            originalUsername = username,
            displayName = displayName,
            exportedAtMs = snapshotObj.optLong("exportedAtMs", 0L),
            preferredCurrency = prefCurrency,
            accountCount = accArr.length(),
            categoryCount = catArr.length(),
            transactionCount = txArr.length(),
            budgetCount = budgetArr.length(),
            readOnlyP2pCount = p2pArr.length(),
            readOnlyInvoiceCount = invArr.length(),
            totalsByCurrency = totalsByCurrency
        )
    }

    private fun stagingFile(context: Context, stagingId: String): File {
        require(stagingId.matches(Regex("^[a-zA-Z0-9_-]{8,64}$"))) { "Invalid staging ID." }
        val dir = File(context.applicationContext.noBackupFilesDir, STAGING_DIR)
        return File(dir, "$stagingId.enc")
    }

    private fun saveEncryptedStaging(context: Context, stagingId: String, plaintext: ByteArray) {
        val file = stagingFile(context, stagingId)
        file.parentFile?.mkdirs()
        val aad = "financier|backup_staging_v1|$stagingId".toByteArray(StandardCharsets.UTF_8)
        val (iv, ciphertext) = stagingProtector().wrap(aad, plaintext)
        val envelope = JSONObject().apply {
            put("v", 1)
            put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            put("ct", Base64.encodeToString(ciphertext, Base64.NO_WRAP))
        }.toString()
        val tmp = File(file.parentFile, "$stagingId.tmp")
        tmp.writeText(envelope, StandardCharsets.UTF_8)
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    private fun loadEncryptedStaging(context: Context, stagingId: String): ByteArray {
        val file = stagingFile(context, stagingId)
        if (!file.exists()) throw BackupException("Staged backup snapshot expired or missing.")
        return try {
            val json = JSONObject(file.readText(StandardCharsets.UTF_8))
            val iv = Base64.decode(json.getString("iv"), Base64.DEFAULT)
            val ct = Base64.decode(json.getString("ct"), Base64.DEFAULT)
            val aad = "financier|backup_staging_v1|$stagingId".toByteArray(StandardCharsets.UTF_8)
            stagingProtector().unwrap(aad, iv, ct)
        } catch (e: Exception) {
            throw BackupException("Staged backup integrity verification failed.", e)
        }
    }

    private fun deriveKek(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        return try {
            val factory = SecretKeyFactory.getInstance(KDF_ALGORITHM)
            factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun aesGcmEncrypt(key: ByteArray, iv: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    private fun aesGcmDecrypt(key: ByteArray, iv: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

    private fun gzipCompress(data: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(data) }
        return bos.toByteArray()
    }

    private fun gzipDecompressBounded(compressed: ByteArray, maxBytes: Int): ByteArray {
        val bos = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        GZIPInputStream(ByteArrayInputStream(compressed)).use { gis ->
            while (true) {
                val read = gis.read(buf)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw BackupException("Backup uncompressed payload exceeds safe limit.")
                }
                bos.write(buf, 0, read)
            }
        }
        return bos.toByteArray()
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
        val bos = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw BackupException("Backup file exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MB).")
            }
            bos.write(buf, 0, read)
        }
        return bos.toByteArray()
    }

    private fun decodeB64(raw: String, expectedLen: Int? = null): ByteArray {
        if (raw.isBlank()) throw BackupException("Missing required base64 field in backup header.")
        val decoded = try {
            Base64.decode(raw, Base64.DEFAULT)
        } catch (e: Exception) {
            throw BackupException("Invalid base64 encoding in backup header.", e)
        }
        if (expectedLen != null && decoded.size != expectedLen) {
            throw BackupException("Unexpected byte length in backup header.")
        }
        return decoded
    }

    private object KeystoreStagingProtector : StagingProtector {
        private fun getOrCreateKey(): SecretKey {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = ks.getKey(STAGING_KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing
            val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            kg.init(
                KeyGenParameterSpec.Builder(
                    STAGING_KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            return kg.generateKey()
        }

        override fun wrap(aad: ByteArray, plaintext: ByteArray): Pair<ByteArray, ByteArray> {
            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
                cipher.updateAAD(aad)
                cipher.iv to cipher.doFinal(plaintext)
            } catch (e: Exception) {
                throw BackupException("Unable to encrypt backup staging area with Keystore.", e)
            }
        }

        override fun unwrap(aad: ByteArray, iv: ByteArray, ciphertext: ByteArray): ByteArray {
            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
                cipher.updateAAD(aad)
                cipher.doFinal(ciphertext)
            } catch (e: Exception) {
                throw BackupException("Unable to decrypt backup staging area with Keystore.", e)
            }
        }
    }
}

package com.financier.app.data.local

import android.content.Context
import android.database.DatabaseUtils
import androidx.annotation.VisibleForTesting
import net.sqlcipher.database.SQLiteDatabase
import org.json.JSONObject
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.charset.StandardCharsets

/**
 * Coordinates recoverable, atomic SQLCipher database re-keying from legacy deterministic
 * passphrases to Keystore-wrapped random 256-bit keys, separated from v5->v6 schema cleanup.
 */
object DatabaseRekeyCoordinator {

    private const val DATABASE_NAME = "financier_db"
    private const val REKEY_STATE_FILE = "db_rekey_state_v1.json"
    private const val REKEY_TMP_NAME = "financier_db_rekey_tmp.db"
    private const val PRE_REKEY_BACKUP_DIR = "pre_rekey_encrypted_backup"

    internal const val STATE_PREPARING_TMP = "PREPARING_TMP"
    internal const val STATE_TMP_VERIFIED_AND_KEY_WRAPPED = "TMP_VERIFIED_AND_KEY_WRAPPED"
    internal const val STATE_SWAPPING_BACKUP = "SWAPPING_BACKUP"
    internal const val STATE_ACTIVE = "ACTIVE"

    private val TRACKED_TABLES = listOf(
        "users",
        "financial_accounts",
        "transactions",
        "budgets",
        "app_settings",
        "bank_sms_logs",
        "invoices",
        "p2p_transfers",
        "categories",
        "budget_alert_events",
        "ai_action_drafts",
        "ai_action_audit_logs"
    )

    internal data class LedgerFingerprint(
        val userVersion: Int,
        val rowCounts: Map<String, Int>,
        val accountBalances: Map<String, BigDecimal>
    )

    internal interface Backend {
        fun canOpenWithPassphrase(context: Context, dbFile: File, passphrase: ByteArray): Int?
        fun computeFingerprint(context: Context, dbFile: File, passphrase: ByteArray): LedgerFingerprint
        fun exportAndRekey(
            context: Context,
            sourceFile: File,
            sourcePassphrase: ByteArray,
            destTempFile: File,
            destPassphrase: ByteArray,
            targetUserVersion: Int
        )

        fun verifyOpenedIntegrityAndFingerprint(
            context: Context,
            dbFile: File,
            passphrase: ByteArray,
            expectedVersion: Int,
            expectedFingerprint: LedgerFingerprint?
        )
    }

    @Volatile
    private var testBackend: Backend? = null

    @VisibleForTesting
    internal fun setTestBackend(backend: Backend?) {
        testBackend = backend
    }

    private fun backend(): Backend = testBackend ?: AndroidSqlCipherBackend

    fun markDatabaseActive(context: Context, verifiedSchemaVersion: Int = -1) {
        writeState(File(context.noBackupFilesDir, REKEY_STATE_FILE), STATE_ACTIVE, verifiedSchemaVersion)
    }

    fun resolvePassphraseAndMigrateIfNeeded(
        context: Context,
        dbName: String = DATABASE_NAME,
        targetVersion: Int,
        legacyPassphrase: ByteArray,
        schemaUpgradeAction: (ByteArray) -> Unit
    ): ByteArray {
        val dbFile = context.getDatabasePath(dbName)
        val tmpFile = File(context.noBackupFilesDir, REKEY_TMP_NAME)
        val backupDir = File(context.noBackupFilesDir, PRE_REKEY_BACKUP_DIR)
        val stateFile = File(context.noBackupFilesDir, REKEY_STATE_FILE)

        val currentState = readState(stateFile)

        // 1. Resume/recover any interrupted rekey checkpoint first.
        when (currentState) {
            STATE_PREPARING_TMP -> {
                deleteDbAndSidecars(tmpFile)
                stateFile.delete()
            }
            STATE_TMP_VERIFIED_AND_KEY_WRAPPED, STATE_SWAPPING_BACKUP -> {
                return recoverInterruptedSwap(
                    context = context,
                    dbFile = dbFile,
                    tmpFile = tmpFile,
                    backupDir = backupDir,
                    stateFile = stateFile,
                    targetVersion = targetVersion
                )
            }
        }

        val hasEnvelope = DatabaseKeyManager.hasEnvelope(context)
        val dbExists = dbFile.exists()

        // 2. Envelope already exists: fail closed if unwrap or decryption fails. Never create blank DB over existing data.
        if (hasEnvelope) {
            val activeKey = DatabaseKeyManager.unwrapKey(context)
            if (dbExists) {
                val stateJson = readStateJson(stateFile)
                val verifiedSchema = stateJson?.optInt("schemaVersion", -1) ?: -1
                if (testBackend == null && currentState == STATE_ACTIVE && verifiedSchema == targetVersion && !tmpFile.exists()) {
                    // Normal launch on active schema: Room + SQLCipher decrypts and verifies DB in a single open pass.
                    return activeKey
                }
                val version = backend().canOpenWithPassphrase(context, dbFile, activeKey)
                    ?: throw DatabaseKeyException("Existing encrypted database failed verification with Keystore-wrapped key.")
                if (version in 5 until targetVersion) {
                    schemaUpgradeAction(activeKey)
                }
                writeState(stateFile, STATE_ACTIVE, targetVersion)
                return activeKey
            } else {
                // Only valid if first-install Room DB hasn't been materialized yet.
                if (currentState == STATE_ACTIVE) {
                    throw DatabaseKeyException("Encrypted database file is missing despite active Keystore envelope.")
                }
                return activeKey
            }
        }

        // 3. Fresh install: no DB and no envelope yet -> provision random 256-bit wrapped key.
        if (!dbExists) {
            val freshKey = DatabaseKeyManager.generateRandomPassphraseBytes()
            DatabaseKeyManager.saveWrappedKey(context, freshKey)
            return freshKey
        }

        // 4. Legacy DB exists without Keystore envelope -> verify schema source BEFORE rekeying.
        val sourceVersion = backend().canOpenWithPassphrase(context, dbFile, legacyPassphrase)
            ?: throw DatabaseKeyException("Existing database could not be unlocked; refusing to overwrite with blank database.")

        if (sourceVersion !in 5..targetVersion) {
            throw DatabaseKeyException("Unsupported legacy database version: $sourceVersion")
        }

        // Machines upgrading straight from v5 must run v5->v6 sanitization & v6->v7 schema migration first.
        if (sourceVersion < targetVersion) {
            schemaUpgradeAction(legacyPassphrase)
        }

        val sourceAfterUpgradeVersion = backend().canOpenWithPassphrase(context, dbFile, legacyPassphrase)
        if (sourceAfterUpgradeVersion != targetVersion) {
            throw DatabaseKeyException("Database did not reach schema v$targetVersion before SQLCipher re-key.")
        }

        // Separate rekey pass on quiescent migrated DB.
        val baseline = backend().computeFingerprint(context, dbFile, legacyPassphrase)
        ensureStorageHeadroom(context, dbFile)

        val newKey = DatabaseKeyManager.generateRandomPassphraseBytes()
        writeState(stateFile, STATE_PREPARING_TMP)
        try {
            backend().exportAndRekey(
                context = context,
                sourceFile = dbFile,
                sourcePassphrase = legacyPassphrase,
                destTempFile = tmpFile,
                destPassphrase = newKey,
                targetUserVersion = targetVersion
            )
            backend().verifyOpenedIntegrityAndFingerprint(
                context = context,
                dbFile = tmpFile,
                passphrase = newKey,
                expectedVersion = targetVersion,
                expectedFingerprint = baseline
            )

            // Persist wrapped new key and checkpoint BEFORE swapping the live DB file.
            DatabaseKeyManager.saveWrappedKey(context, newKey)
            writeState(stateFile, STATE_TMP_VERIFIED_AND_KEY_WRAPPED)

            writeState(stateFile, STATE_SWAPPING_BACKUP)
            swapDatabaseFilesPreservingBackup(dbFile, tmpFile, backupDir)

            val persistedKey = DatabaseKeyManager.unwrapKey(context)
            backend().verifyOpenedIntegrityAndFingerprint(
                context = context,
                dbFile = dbFile,
                passphrase = persistedKey,
                expectedVersion = targetVersion,
                expectedFingerprint = baseline
            )

            writeState(stateFile, STATE_ACTIVE, targetVersion)
            backupDir.deleteRecursively()
            deleteDbAndSidecars(tmpFile)
            return persistedKey
        } catch (e: Exception) {
            throw if (e is DatabaseKeyException) e
            else DatabaseKeyException("SQLCipher re-key failed safely; original data preserved.", e)
        }
    }

    private fun recoverInterruptedSwap(
        context: Context,
        dbFile: File,
        tmpFile: File,
        backupDir: File,
        stateFile: File,
        targetVersion: Int
    ): ByteArray {
        val persistedKey = DatabaseKeyManager.unwrapKey(context)

        if (tmpFile.exists()) {
            val tmpVer = backend().canOpenWithPassphrase(context, tmpFile, persistedKey)
            if (tmpVer == targetVersion) {
                swapDatabaseFilesPreservingBackup(dbFile, tmpFile, backupDir)
            }
        }

        if (!dbFile.exists()) {
            throw DatabaseKeyException("Interrupted rekey recovery failed: database missing; backup kept in ${backupDir.name}.")
        }

        backend().verifyOpenedIntegrityAndFingerprint(
            context = context,
            dbFile = dbFile,
            passphrase = persistedKey,
            expectedVersion = targetVersion,
            expectedFingerprint = null
        )

        writeState(stateFile, STATE_ACTIVE, targetVersion)
        backupDir.deleteRecursively()
        deleteDbAndSidecars(tmpFile)
        return persistedKey
    }

    private fun swapDatabaseFilesPreservingBackup(
        dbFile: File,
        tmpFile: File,
        backupDir: File
    ) {
        if (dbFile.exists()) {
            val existingBackups = dbSidecars(dbFile).filter { it.exists() }
            if (existingBackups.isNotEmpty() && !backupDir.exists()) {
                val stageBackup = File(backupDir.parentFile, "${PRE_REKEY_BACKUP_DIR}_tmp")
                if (stageBackup.exists()) stageBackup.deleteRecursively()
                if (!stageBackup.mkdirs()) {
                    throw DatabaseKeyException("Unable to create pre-rekey backup staging directory.")
                }
                for (src in existingBackups) {
                    src.copyTo(File(stageBackup, src.name), overwrite = true)
                }
                if (!stageBackup.renameTo(backupDir)) {
                    throw DatabaseKeyException("Unable to finalize pre-rekey backup directory.")
                }
            }
            deleteDbAndSidecars(dbFile)
        } else {
            // Remove any orphan WAL/SHM/journal sidecars before moving new encrypted DB into place.
            deleteDbAndSidecars(dbFile)
        }

        dbFile.parentFile?.mkdirs()
        if (!tmpFile.renameTo(dbFile)) {
            tmpFile.copyTo(dbFile, overwrite = true)
            tmpFile.delete()
        }
        deleteSidecarsOnly(tmpFile)
    }

    private fun ensureStorageHeadroom(context: Context, dbFile: File) {
        val totalBytes = dbSidecars(dbFile).filter { it.exists() }.sumOf { it.length() }
        val usable = context.noBackupFilesDir.usableSpace
        if (usable < totalBytes * 3 + 2_097_152L) {
            throw DatabaseKeyException("Insufficient storage space to safely perform SQLCipher re-key.")
        }
    }

    private fun dbSidecars(dbFile: File): List<File> = listOf(
        dbFile,
        File("${dbFile.path}-wal"),
        File("${dbFile.path}-shm"),
        File("${dbFile.path}-journal")
    )

    private fun deleteSidecarsOnly(dbFile: File) {
        listOf(
            File("${dbFile.path}-wal"),
            File("${dbFile.path}-shm"),
            File("${dbFile.path}-journal")
        ).forEach { if (it.exists()) it.delete() }
    }

    private fun deleteDbAndSidecars(dbFile: File) {
        dbSidecars(dbFile).forEach { if (it.exists()) it.delete() }
    }

    private fun readStateJson(stateFile: File): JSONObject? {
        if (!stateFile.exists()) return null
        return try {
            JSONObject(stateFile.readText(StandardCharsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    private fun readState(stateFile: File): String? {
        return readStateJson(stateFile)?.optString("state")?.takeIf { it.isNotBlank() }
    }

    private fun writeState(stateFile: File, state: String, verifiedSchemaVersion: Int = -1) {
        stateFile.parentFile?.mkdirs()
        val tmp = File(stateFile.parentFile, "${REKEY_STATE_FILE}.tmp")
        val content = JSONObject().apply {
            put("version", 1)
            put("state", state)
            if (verifiedSchemaVersion > 0) {
                put("schemaVersion", verifiedSchemaVersion)
            }
        }.toString()
        tmp.writeText(content, StandardCharsets.UTF_8)
        if (stateFile.exists()) stateFile.delete()
        if (!tmp.renameTo(stateFile)) {
            tmp.copyTo(stateFile, overwrite = true)
            tmp.delete()
        }
    }

    private object AndroidSqlCipherBackend : Backend {
        private fun openWithPassphrase(dbFile: File, passphrase: ByteArray, flags: Int): SQLiteDatabase {
            val chars = CharArray(passphrase.size) { (passphrase[it].toInt() and 0xFF).toChar() }
            return try {
                SQLiteDatabase.openDatabase(dbFile.absolutePath, chars, null, flags)
            } finally {
                chars.fill('\u0000')
            }
        }

        private inline fun <T> net.sqlcipher.Cursor.useCursor(block: (net.sqlcipher.Cursor) -> T): T {
            return try {
                block(this)
            } finally {
                close()
            }
        }

        override fun canOpenWithPassphrase(context: Context, dbFile: File, passphrase: ByteArray): Int? {
            SQLiteDatabase.loadLibs(context)
            var db: SQLiteDatabase? = null
            return try {
                db = openWithPassphrase(dbFile, passphrase, SQLiteDatabase.OPEN_READWRITE)
                db.rawQuery("PRAGMA user_version", null).useCursor { c ->
                    if (c.moveToFirst()) c.getInt(0) else null
                }
            } catch (_: Exception) {
                null
            } finally {
                db?.close()
            }
        }

        override fun computeFingerprint(context: Context, dbFile: File, passphrase: ByteArray): LedgerFingerprint {
            SQLiteDatabase.loadLibs(context)
            val db = openWithPassphrase(dbFile, passphrase, SQLiteDatabase.OPEN_READWRITE)
            return try {
                db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).useCursor { c -> c.moveToFirst() }
                readFingerprintFromSqlCipher(db)
            } finally {
                db.close()
            }
        }

        override fun exportAndRekey(
            context: Context,
            sourceFile: File,
            sourcePassphrase: ByteArray,
            destTempFile: File,
            destPassphrase: ByteArray,
            targetUserVersion: Int
        ) {
            SQLiteDatabase.loadLibs(context)
            deleteDbAndSidecars(destTempFile)
            destTempFile.parentFile?.mkdirs()

            val sourceDb = openWithPassphrase(sourceFile, sourcePassphrase, SQLiteDatabase.OPEN_READWRITE)
            try {
                sourceDb.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).useCursor { c -> c.moveToFirst() }
                val escapedPath = DatabaseUtils.sqlEscapeString(destTempFile.absolutePath)
                val escapedKey = DatabaseUtils.sqlEscapeString(String(destPassphrase, StandardCharsets.UTF_8))
                sourceDb.execSQL("ATTACH DATABASE $escapedPath AS encrypted KEY $escapedKey;")
                try {
                    sourceDb.rawQuery("SELECT sqlcipher_export('encrypted');", null).useCursor { c -> c.moveToFirst() }
                    sourceDb.execSQL("PRAGMA encrypted.user_version = $targetUserVersion;")
                } finally {
                    runCatching { sourceDb.execSQL("DETACH DATABASE encrypted;") }
                }
            } finally {
                sourceDb.close()
            }
        }

        override fun verifyOpenedIntegrityAndFingerprint(
            context: Context,
            dbFile: File,
            passphrase: ByteArray,
            expectedVersion: Int,
            expectedFingerprint: LedgerFingerprint?
        ) {
            SQLiteDatabase.loadLibs(context)
            val db = openWithPassphrase(dbFile, passphrase, SQLiteDatabase.OPEN_READONLY)
            try {
                val integrity = db.rawQuery("PRAGMA integrity_check;", null).useCursor { c ->
                    if (c.moveToFirst()) c.getString(0) else ""
                }
                if (!integrity.equals("ok", ignoreCase = true)) {
                    throw DatabaseKeyException("SQLite integrity check failed: $integrity")
                }

                db.rawQuery("PRAGMA foreign_key_check;", null).useCursor { c ->
                    if (c.moveToFirst()) {
                        throw DatabaseKeyException("Foreign key violation detected during re-key verification.")
                    }
                }

                val actual = readFingerprintFromSqlCipher(db)
                if (actual.userVersion != expectedVersion) {
                    throw DatabaseKeyException("Schema version mismatch after re-key: ${actual.userVersion} != $expectedVersion")
                }
                if (expectedFingerprint != null && actual != expectedFingerprint) {
                    throw DatabaseKeyException("Ledger parity mismatch after SQLCipher re-key.")
                }
            } finally {
                db.close()
            }
        }

        private fun readFingerprintFromSqlCipher(db: SQLiteDatabase): LedgerFingerprint {
            val userVersion = db.rawQuery("PRAGMA user_version;", null).useCursor { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            val rowCounts = mutableMapOf<String, Int>()
            for (table in TRACKED_TABLES) {
                val exists = db.rawQuery(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?",
                    arrayOf(table)
                ).useCursor { c -> c.moveToFirst() && c.getInt(0) > 0 }
                rowCounts[table] = if (exists) {
                    db.rawQuery("SELECT COUNT(*) FROM `$table`", null).useCursor { c ->
                        if (c.moveToFirst()) c.getInt(0) else 0
                    }
                } else {
                    0
                }
            }

            val balances = computeAccountBalances(db)
            return LedgerFingerprint(userVersion, rowCounts, balances)
        }

        private fun computeAccountBalances(db: SQLiteDatabase): Map<String, BigDecimal> {
            val map = linkedMapOf<String, BigDecimal>()
            val currencyByAccount = mutableMapOf<Long, String>()

            db.rawQuery(
                "SELECT id, user_id, currency, initial_balance FROM financial_accounts ORDER BY id ASC",
                null
            ).useCursor { c ->
                while (c.moveToNext()) {
                    val accId = c.getLong(0)
                    val uid = c.getLong(1)
                    val currency = c.getString(2) ?: "VND"
                    val initBal = BigDecimal.valueOf(c.getDouble(3))
                        .setScale(if (currency == "USD") 2 else 0, RoundingMode.HALF_UP)
                    currencyByAccount[accId] = currency
                    map["$uid|$accId|$currency"] = initBal
                }
            }

            db.rawQuery(
                "SELECT user_id, account_id, type, amount FROM transactions ORDER BY id ASC",
                null
            ).useCursor { c ->
                while (c.moveToNext()) {
                    val uid = c.getLong(0)
                    val accId = c.getLong(1)
                    val type = c.getString(2)
                    val amt = BigDecimal.valueOf(c.getDouble(3))
                    val currency = currencyByAccount[accId] ?: "VND"
                    val key = "$uid|$accId|$currency"
                    val current = map[key] ?: BigDecimal.ZERO
                    val delta = if (type == "INCOME") amt else amt.negate()
                    map[key] = current.add(delta)
                        .setScale(if (currency == "USD") 2 else 0, RoundingMode.HALF_UP)
                }
            }
            return map
        }
    }
}

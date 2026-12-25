package com.financier.app

import android.content.Context
import android.content.Intent
import android.provider.Telephony
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.financier.app.common.AuthVault
import com.financier.app.common.Constants
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.MoneyValidator
import com.financier.app.common.SecurityUtils
import com.financier.app.common.SessionManager
import com.financier.app.data.bank.BankSmsParser
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.DatabaseKeyException
import com.financier.app.data.local.DatabaseKeyManager
import com.financier.app.data.local.DatabaseRekeyCoordinator
import com.financier.app.data.local.entity.FinancialAccountEntity
import com.financier.app.data.local.entity.InvoiceEntity
import com.financier.app.data.local.entity.TransactionEntity
import com.financier.app.data.local.entity.UserEntity
import com.financier.app.data.repository.LedgerRepository
import com.financier.app.receiver.SmsReceiver
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class P2SecurityTest {

    private lateinit var context: Context

    // Deterministic test AES-256-GCM protector simulating hardware AndroidKeyStore wrapping on JVM.
    private var wrapSecretBytes = ByteArray(32) { (it + 7).toByte() }
    private var failUnwrap = false

    private val testKeyProtector = object : DatabaseKeyManager.KeyProtector {
        override fun wrap(aad: ByteArray, plaintext: ByteArray): DatabaseKeyManager.WrappedSecret {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(wrapSecretBytes, "AES"))
            cipher.updateAAD(aad)
            return DatabaseKeyManager.WrappedSecret("test_wrap_v1", cipher.iv, cipher.doFinal(plaintext))
        }

        override fun unwrap(aad: ByteArray, wrapped: DatabaseKeyManager.WrappedSecret): ByteArray {
            if (failUnwrap) throw DatabaseKeyException("Simulated Keystore loss")
            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(wrapSecretBytes, "AES"), GCMParameterSpec(128, wrapped.iv))
                cipher.updateAAD(aad)
                cipher.doFinal(wrapped.ciphertext)
            } catch (e: Exception) {
                throw DatabaseKeyException("Simulated AEAD unwrap failure", e)
            }
        }
    }

    /**
     * JVM-runnable SQLite re-key backend simulating page-level passphrase isolation on top of real SQLite files
     * so full v5 -> v6 -> v7 upgrade + rekey + crash recovery + fail-closed refusal can run in Robolectric.
     */
    private class TestSqliteRekeyBackend : DatabaseRekeyCoordinator.Backend {

        private fun keyTag(passphrase: ByteArray): Int {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(passphrase)
            return java.nio.ByteBuffer.wrap(digest).int.let { if (it == 0) 1 else it }
        }

        private fun readApplicationId(db: android.database.sqlite.SQLiteDatabase): Int {
            return db.rawQuery("PRAGMA application_id", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        }

        override fun canOpenWithPassphrase(context: Context, dbFile: File, passphrase: ByteArray): Int? {
            if (!dbFile.exists()) return null
            return try {
                val db = openRawSqlite(dbFile)
                try {
                    val appId = readApplicationId(db)
                    if (appId != 0 && appId != keyTag(passphrase)) {
                        return null
                    }
                    db.rawQuery("PRAGMA user_version", null).use { c ->
                        if (c.moveToFirst()) c.getInt(0) else null
                    }
                } finally {
                    db.close()
                }
            } catch (_: Exception) {
                null
            }
        }

        override fun computeFingerprint(context: Context, dbFile: File, passphrase: ByteArray): DatabaseRekeyCoordinator.LedgerFingerprint {
            val db = openRawSqlite(dbFile)
            return try {
                readFingerprint(db)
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
            val sourceDb = openRawSqlite(sourceFile)
            val sourceTag = try { readApplicationId(sourceDb) } finally { sourceDb.close() }
            if (sourceTag != 0 && sourceTag != keyTag(sourcePassphrase)) {
                throw DatabaseKeyException("Wrong source passphrase")
            }
            destTempFile.parentFile?.mkdirs()
            sourceFile.copyTo(destTempFile, overwrite = true)
            assignKeyTag(destTempFile, destPassphrase)
        }

        override fun verifyOpenedIntegrityAndFingerprint(
            context: Context,
            dbFile: File,
            passphrase: ByteArray,
            expectedVersion: Int,
            expectedFingerprint: DatabaseRekeyCoordinator.LedgerFingerprint?
        ) {
            val db = openRawSqlite(dbFile)
            try {
                val appId = readApplicationId(db)
                if (appId != 0 && appId != keyTag(passphrase)) {
                    throw DatabaseKeyException("Key mismatch opening ${dbFile.name}")
                }
                db.rawQuery("PRAGMA foreign_key_check", null).use { c ->
                    if (c.moveToFirst()) throw DatabaseKeyException("FK failure")
                }
                val actual = readFingerprint(db)
                if (actual.userVersion != expectedVersion) {
                    throw DatabaseKeyException("Version mismatch ${actual.userVersion} != $expectedVersion")
                }
                if (expectedFingerprint != null && actual != expectedFingerprint) {
                    throw DatabaseKeyException("Ledger parity mismatch")
                }
            } finally {
                db.close()
            }
        }

        fun assignKeyTag(dbFile: File, passphrase: ByteArray) {
            val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                android.database.sqlite.SQLiteDatabase.OPEN_READWRITE
            )
            try {
                db.rawQuery("PRAGMA application_id = ${keyTag(passphrase)}", null).use { it.moveToFirst() }
            } finally {
                db.close()
            }
        }

        private fun openRawSqlite(dbFile: File): android.database.sqlite.SQLiteDatabase {
            return android.database.sqlite.SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                android.database.sqlite.SQLiteDatabase.OPEN_READONLY
            )
        }

        private fun readFingerprint(db: android.database.sqlite.SQLiteDatabase): DatabaseRekeyCoordinator.LedgerFingerprint {
            val version = db.rawQuery("PRAGMA user_version", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            val tables = listOf(
                "users", "financial_accounts", "transactions", "budgets",
                "app_settings", "bank_sms_logs", "invoices", "p2p_transfers",
                "categories", "budget_alert_events",
                "ai_action_drafts", "ai_action_audit_logs"
            )
            val counts = mutableMapOf<String, Int>()
            for (t in tables) {
                val exists = db.rawQuery(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?",
                    arrayOf(t)
                ).use { c -> c.moveToFirst() && c.getInt(0) > 0 }
                counts[t] = if (exists) {
                    db.rawQuery("SELECT COUNT(*) FROM `$t`", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
                } else 0
            }
            val balances = linkedMapOf<String, BigDecimal>()
            val currencyByAcc = mutableMapOf<Long, String>()
            db.rawQuery("SELECT id, user_id, currency, initial_balance FROM financial_accounts ORDER BY id ASC", null).use { c ->
                while (c.moveToNext()) {
                    val accId = c.getLong(0)
                    val uid = c.getLong(1)
                    val cur = c.getString(2)
                    currencyByAcc[accId] = cur
                    balances["$uid|$accId|$cur"] = BigDecimal.valueOf(c.getDouble(3))
                        .setScale(if (cur == "USD") 2 else 0, RoundingMode.HALF_UP)
                }
            }
            db.rawQuery("SELECT user_id, account_id, type, amount FROM transactions ORDER BY id ASC", null).use { c ->
                while (c.moveToNext()) {
                    val uid = c.getLong(0)
                    val accId = c.getLong(1)
                    val type = c.getString(2)
                    val amt = BigDecimal.valueOf(c.getDouble(3))
                    val cur = currencyByAcc[accId] ?: "VND"
                    val key = "$uid|$accId|$cur"
                    val curBal = balances[key] ?: BigDecimal.ZERO
                    balances[key] = (if (type == "INCOME") curBal.add(amt) else curBal.subtract(amt))
                        .setScale(if (cur == "USD") 2 else 0, RoundingMode.HALF_UP)
                }
            }
            return DatabaseRekeyCoordinator.LedgerFingerprint(version, counts, balances)
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        failUnwrap = false
        wrapSecretBytes = ByteArray(32) { (it + 7).toByte() }
        DatabaseKeyManager.setTestKeyProtector(testKeyProtector)
        DatabaseRekeyCoordinator.setTestBackend(null)
        AuthVault.setTestProviders(
            prefsProvider = { ctx, name -> ctx.getSharedPreferences("p2_test_$name", Context.MODE_PRIVATE) },
            pinProtector = null
        )
        cleanFiles()
    }

    @After
    fun tearDown() {
        cleanFiles()
        DatabaseKeyManager.setTestKeyProtector(null)
        DatabaseRekeyCoordinator.setTestBackend(null)
        AuthVault.setTestProviders(null, null)
    }

    private fun cleanFiles() {
        context.noBackupFilesDir.listFiles()?.forEach { it.deleteRecursively() }
        context.databaseList().forEach { name ->
            context.getDatabasePath(name).delete()
            File("${context.getDatabasePath(name).path}.keytag").delete()
        }
        context.getSharedPreferences("p2_test_financier_session", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("p2_test_financier_auth_vault", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun databaseKeyManager_generatesRandom256BitKeysAndFailsClosedWithoutValidKeystore() {
        val k1 = DatabaseKeyManager.generateRandomPassphraseBytes()
        val k2 = DatabaseKeyManager.generateRandomPassphraseBytes()
        assertEquals(64, k1.size)
        assertFalse(k1.contentEquals(k2))

        DatabaseKeyManager.saveWrappedKey(context, k1)
        assertTrue(DatabaseKeyManager.hasEnvelope(context))
        assertArrayEquals(k1, DatabaseKeyManager.unwrapKey(context))

        // Losing Keystore key (simulated by wrong key / unavailable keystore) fails closed
        wrapSecretBytes = ByteArray(32) { 99 }
        var threw = false
        try {
            DatabaseKeyManager.unwrapKey(context)
        } catch (_: DatabaseKeyException) {
            threw = true
        }
        assertTrue("Wrong Keystore key must fail closed", threw)

        // Removing test protector in Robolectric JVM fails closed rather than storing unencrypted key
        DatabaseKeyManager.setTestKeyProtector(null)
        var keystoreError = false
        try {
            DatabaseKeyManager.saveWrappedKey(context, k2)
        } catch (_: DatabaseKeyException) {
            keystoreError = true
        }
        assertTrue(keystoreError)
    }

    @Test
    fun databaseRekeyCoordinator_upgradesV5AndVerifiesParityAndFailsClosedOnBadKey() {
        val dbName = "p2_rekey_v5_test.db"
        val dbFile = context.getDatabasePath(dbName)
        val backend = TestSqliteRekeyBackend()
        DatabaseRekeyCoordinator.setTestBackend(backend)

        val legacyPass = "legacy_static_key_bytes".toByteArray(Charsets.UTF_8)
        val now = 1_760_000_000_000L

        // Build legacy v5 database from exported 5.json schema
        val schema5 = listOf(
            File("schemas/com.financier.app.data.local.AppDatabase/5.json"),
            File("app/schemas/com.financier.app.data.local.AppDatabase/5.json")
        ).first { it.exists() }.readText()
        val databaseObj = JSONObject(schema5).getJSONObject("database")
        val entities = databaseObj.getJSONArray("entities")
        val identityHash = databaseObj.getString("identityHash")

        val v5Helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(5) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        for (i in 0 until entities.length()) {
                            val ent = entities.getJSONObject(i)
                            val name = ent.getString("tableName")
                            db.execSQL(ent.getString("createSql").replace("\${TABLE_NAME}", name))
                            val idx = ent.getJSONArray("indices")
                            for (j in 0 until idx.length()) {
                                db.execSQL(idx.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", name))
                            }
                        }
                        db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
                        db.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '$identityHash')")
                        db.execSQL("INSERT INTO `users` VALUES (1, 'dawn', 'Dawn', '${SecurityUtils.LEGACY_DEMO_DAWN_HASH}', 'admin', '#7046D2', NULL, $now)")
                        db.execSQL("INSERT INTO `users` VALUES (2, 'alice', 'Alice', 'h', 'user', '#E9789A', NULL, $now)")
                        db.execSQL("INSERT INTO `financial_accounts` VALUES (10, 2, 'Visa', 'CREDIT_CARD', 5000000.0, 'VND', '#7046D2', 'credit_card', 1, '4111222233339999', '12/29', '1234', 0, NULL, $now)")
                        db.execSQL("INSERT INTO `financial_accounts` VALUES (11, 2, 'USD Box', 'CASH', 100.50, 'USD', '#659CEB', 'wallet', 1, NULL, NULL, NULL, 0, NULL, $now)")
                        db.execSQL("INSERT INTO `transactions` VALUES (100, 2, 10, 250000.0, 'EXPENSE', 'food', 'Pho', $now, 0, $now)")
                        db.execSQL("INSERT INTO `transactions` VALUES (101, 2, 11, 20.25, 'INCOME', 'income', 'Bonus', $now, 0, $now)")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        v5Helper.writableDatabase.close()
        v5Helper.close()
        backend.assignKeyTag(dbFile, legacyPass)

        // Upgrade straight from v5 -> v6 -> v7 -> v8 -> v9 -> v10 + separate rekey
        val newActiveKey = DatabaseRekeyCoordinator.resolvePassphraseAndMigrateIfNeeded(
            context = context,
            dbName = dbName,
            targetVersion = 10,
            legacyPassphrase = legacyPass,
            schemaUpgradeAction = { pass ->
                assertArrayEquals(legacyPass, pass)
                val upgraded = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
                    .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
                    .addMigrations(
                        AppDatabase.createMigration5To6(isDebugBuild = false),
                        AppDatabase.MIGRATION_6_7,
                        AppDatabase.MIGRATION_7_8,
                        AppDatabase.MIGRATION_8_9,
                        AppDatabase.MIGRATION_9_10
                    )
                    .allowMainThreadQueries()
                    .build()
                try {
                    val writable = upgraded.openHelper.writableDatabase
                    writable.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
                } finally {
                    upgraded.close()
                }
            }
        )

        assertFalse(newActiveKey.contentEquals(legacyPass))
        assertTrue(DatabaseKeyManager.hasEnvelope(context))
        // Legacy key can no longer open re-keyed DB; wrapped key can
        assertNull(backend.canOpenWithPassphrase(context, dbFile, legacyPass))
        assertEquals(10, backend.canOpenWithPassphrase(context, dbFile, newActiveKey))

        val fpAfter = backend.computeFingerprint(context, dbFile, newActiveKey)
        assertEquals(BigDecimal("4750000"), fpAfter.accountBalances["2|10|VND"])
        assertEquals(BigDecimal("120.75"), fpAfter.accountBalances["2|11|USD"])

        // Wrong Keystore key must fail closed and NOT overwrite existing DB bytes!
        val beforeFailSha = SecurityUtils.sha256Hex(dbFile.readBytes())
        failUnwrap = true
        var failClosedThrew = false
        try {
            DatabaseRekeyCoordinator.resolvePassphraseAndMigrateIfNeeded(
                context = context,
                dbName = dbName,
                targetVersion = 10,
                legacyPassphrase = legacyPass,
                schemaUpgradeAction = {}
            )
        } catch (_: DatabaseKeyException) {
            failClosedThrew = true
        }
        assertTrue(failClosedThrew)
        assertTrue(dbFile.exists())
        assertEquals(beforeFailSha, SecurityUtils.sha256Hex(dbFile.readBytes()))
    }

    @Test
    fun databaseRekeyCoordinator_recoversFromInterruptedSwapWithoutDataLoss() {
        val dbName = "p2_rekey_interrupt.db"
        val dbFile = context.getDatabasePath(dbName)
        val backend = TestSqliteRekeyBackend()
        DatabaseRekeyCoordinator.setTestBackend(backend)

        val tmpFile = File(context.noBackupFilesDir, "financier_db_rekey_tmp.db")
        val stateFile = File(context.noBackupFilesDir, "db_rekey_state_v1.json")
        val newKey = DatabaseKeyManager.generateRandomPassphraseBytes()
        DatabaseKeyManager.saveWrappedKey(context, newKey)

        // Create a valid verified v10 temp DB at tmpFile, simulate original dbFile removed mid-swap
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(tmpFile.absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(10) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE `users` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `username` TEXT NOT NULL, `display_name` TEXT NOT NULL, `password_hash` TEXT NOT NULL, `role` TEXT NOT NULL, `avatar_color` TEXT NOT NULL, `avatar_path` TEXT, `created_at` INTEGER NOT NULL)")
                        db.execSQL("CREATE TABLE `financial_accounts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `user_id` INTEGER NOT NULL, `name` TEXT NOT NULL, `account_type` TEXT NOT NULL, `initial_balance` REAL NOT NULL, `currency` TEXT NOT NULL, `color_hex` TEXT NOT NULL, `icon` TEXT NOT NULL, `is_active` INTEGER NOT NULL, `card_last4` TEXT, `is_linked` INTEGER NOT NULL, `wallet_type` TEXT, `created_at` INTEGER NOT NULL)")
                        db.execSQL("CREATE TABLE `transactions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `user_id` INTEGER NOT NULL, `account_id` INTEGER NOT NULL, `amount` REAL NOT NULL, `type` TEXT NOT NULL, `category` TEXT NOT NULL, `category_id` INTEGER, `note` TEXT NOT NULL, `date_ms` INTEGER NOT NULL, `is_sms_synced` INTEGER NOT NULL, `link_type` TEXT, `link_id` TEXT, `version` INTEGER NOT NULL DEFAULT 1, `created_at` INTEGER NOT NULL)")
                        db.execSQL("CREATE TABLE `budgets` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL)")
                        db.execSQL("CREATE TABLE `app_settings` (`user_id` INTEGER PRIMARY KEY NOT NULL)")
                        db.execSQL("CREATE TABLE `bank_sms_logs` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL)")
                        db.execSQL("CREATE TABLE `invoices` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL)")
                        db.execSQL("CREATE TABLE `p2p_transfers` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL)")
                        db.execSQL("CREATE TABLE `categories` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL)")
                        db.execSQL("CREATE TABLE `budget_alert_events` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL)")
                        db.execSQL("CREATE TABLE `ai_action_drafts` (`draft_id` TEXT PRIMARY KEY NOT NULL)")
                        db.execSQL("CREATE TABLE `ai_action_audit_logs` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL)")
                        db.execSQL("INSERT INTO `users` VALUES (1, 'alice', 'Alice', 'h', 'user', '#7046D2', NULL, 1)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase.close()
        helper.close()
        backend.assignKeyTag(tmpFile, newKey)
        stateFile.writeText("""{"version":1,"state":"SWAPPING_BACKUP"}""")

        val recoveredKey = DatabaseRekeyCoordinator.resolvePassphraseAndMigrateIfNeeded(
            context = context,
            dbName = dbName,
            targetVersion = 10,
            legacyPassphrase = "old".toByteArray(),
            schemaUpgradeAction = {}
        )

        assertArrayEquals(newKey, recoveredKey)
        assertTrue(dbFile.exists())
        assertFalse(tmpFile.exists())
        assertEquals(10, backend.canOpenWithPassphrase(context, dbFile, recoveredKey))
    }

    @Test
    fun moneyValidator_rejectsNaNInfinityScaleOverflowNegativeAndOverCap() {
        assertTrue(MoneyValidator.validatePositiveAmount(Double.NaN, "VND") is MoneyValidator.ValidationResult.Invalid)
        assertTrue(MoneyValidator.validatePositiveAmount(Double.POSITIVE_INFINITY, "USD") is MoneyValidator.ValidationResult.Invalid)
        assertTrue(MoneyValidator.validatePositiveAmount(Double.NEGATIVE_INFINITY, "USD") is MoneyValidator.ValidationResult.Invalid)
        assertTrue(MoneyValidator.validatePositiveAmount(-1.0, "VND") is MoneyValidator.ValidationResult.Invalid)
        assertTrue(MoneyValidator.validatePositiveAmount(0.0, "USD") is MoneyValidator.ValidationResult.Invalid)
        assertTrue(MoneyValidator.validatePositiveAmount(100.5, "VND") is MoneyValidator.ValidationResult.Invalid)
        assertTrue(MoneyValidator.validatePositiveAmount(12.345, "USD") is MoneyValidator.ValidationResult.Invalid)
        assertTrue(MoneyValidator.validatePositiveAmount(2_000_000_000_000.0, "VND") is MoneyValidator.ValidationResult.Invalid)
        assertTrue(MoneyValidator.validatePositiveAmount(100.0, "EUR") is MoneyValidator.ValidationResult.Invalid)

        val okVnd = MoneyValidator.validatePositiveAmount(150_000.0, "VND")
        assertTrue(okVnd is MoneyValidator.ValidationResult.Valid)
        val okUsd = MoneyValidator.validatePositiveAmount(12.34, "USD")
        assertTrue(okUsd is MoneyValidator.ValidationResult.Valid)

        assertNull(MoneyValidator.parsePositiveAmountString("NaN", "USD"))
        assertNull(MoneyValidator.parsePositiveAmountString("1e5", "VND"))
        assertNull(MoneyValidator.parsePositiveAmountString("12.345", "USD"))
        assertEquals(BigDecimal("12.34"), MoneyValidator.parsePositiveAmountString("12.34", "USD"))

        // Exact BigDecimal sum eliminates IEEE-754 0.1 + 0.2 = 0.30000000000000004 drift
        assertEquals(BigDecimal("0.30"), MoneyValidator.sumDecimals(listOf(0.1, 0.2), "USD"))
    }

    @Test
    fun ledgerRepository_p2pEnforcesSameCurrencyAtomicBalanceAndIdempotency() = runBlocking {
        val dbFile = context.getDatabasePath("test_p2_p2p.db")
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
            .allowMainThreadQueries()
            .build()

        try {
            val aliceId = db.userDao().insertUser(UserEntity(username = "alice", displayName = "Alice", passwordHash = "h"))
            val bobId = db.userDao().insertUser(UserEntity(username = "bob", displayName = "Bob", passwordHash = "h"))
            val carolId = db.userDao().insertUser(UserEntity(username = "carol", displayName = "Carol", passwordHash = "h"))

            val aliceVndId = db.financialAccountDao().insertAccount(
                FinancialAccountEntity(userId = aliceId, name = "Ví VND", currency = "VND", initialBalance = 1_000_000.0)
            )
            val aliceUsdId = db.financialAccountDao().insertAccount(
                FinancialAccountEntity(userId = aliceId, name = "USD Wallet", currency = "USD", initialBalance = 50.0)
            )
            val bobVndId = db.financialAccountDao().insertAccount(
                FinancialAccountEntity(userId = bobId, name = "Ví Bob", currency = "VND", initialBalance = 0.0)
            )
            val carolUsdId = db.financialAccountDao().insertAccount(
                FinancialAccountEntity(userId = carolId, name = "Carol USD", currency = "USD", initialBalance = 10.0)
            )

            // Cross-currency P2P (USD -> user with only VND wallet) must reject with 0 writes
            val cross = LedgerRepository.executeP2pTransfer(
                db, aliceId, "bob", aliceUsdId, 10.0, "Pay", "req-cross-1"
            )
            assertTrue(cross is LedgerRepository.P2pTransferResult.CurrencyMismatch)
            assertTrue(db.transactionDao().getAllTransactionsSync(aliceId).isEmpty())

            // Overdraft fails cleanly
            val overdraft = LedgerRepository.executeP2pTransfer(
                db, aliceId, "bob", aliceVndId, 2_000_000.0, "Over", "req-over-1"
            )
            assertTrue(overdraft is LedgerRepository.P2pTransferResult.InsufficientFunds)

            // Same-currency transfer commits atomically and replays idempotently
            val first = LedgerRepository.executeP2pTransfer(
                db, aliceId, "bob", aliceVndId, 400_000.0, "Lunch", "req-vnd-001", timestampMs = 1_760_000_123_000L
            )
            assertTrue(first is LedgerRepository.P2pTransferResult.Success)
            val firstSuccess = first as LedgerRepository.P2pTransferResult.Success
            assertFalse(firstSuccess.idempotentReplay)

            val replay = LedgerRepository.executeP2pTransfer(
                db, aliceId, "bob", aliceVndId, 400_000.0, "Lunch", "req-vnd-001", timestampMs = 1_760_000_999_000L
            )
            assertTrue(replay is LedgerRepository.P2pTransferResult.Success)
            val replaySuccess = replay as LedgerRepository.P2pTransferResult.Success
            assertTrue(replaySuccess.idempotentReplay)
            assertEquals(firstSuccess.txCode, replaySuccess.txCode)

            assertEquals(BigDecimal("600000"), LedgerRepository.computeAccountBalance(
                db.financialAccountDao().getAccountByIdForUser(aliceVndId, aliceId)!!,
                db.transactionDao().getTransactionsForAccountSync(aliceId, aliceVndId)
            ))
            assertEquals(BigDecimal("400000"), LedgerRepository.computeAccountBalance(
                db.financialAccountDao().getAccountByIdForUser(bobVndId, bobId)!!,
                db.transactionDao().getTransactionsForAccountSync(bobId, bobVndId)
            ))

            // Same-currency USD transfer with decimals succeeds cleanly
            val usdOk = LedgerRepository.executeP2pTransfer(
                db, aliceId, "carol", aliceUsdId, 12.25, "Split", "req-usd-001"
            )
            assertTrue(usdOk is LedgerRepository.P2pTransferResult.Success)
            assertEquals(BigDecimal("22.25"), LedgerRepository.computeAccountBalance(
                db.financialAccountDao().getAccountByIdForUser(carolUsdId, carolId)!!,
                db.transactionDao().getTransactionsForAccountSync(carolId, carolUsdId)
            ))
        } finally {
            db.close()
        }
    }

    @Test
    fun ledgerRepository_billPaymentRequiresVndAccountAndAtomicStatus() = runBlocking {
        val db = Room.databaseBuilder(context, AppDatabase::class.java, context.getDatabasePath("test_p2_bill.db").absolutePath)
            .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
            .allowMainThreadQueries()
            .build()
        try {
            val issuerId = db.userDao().insertUser(UserEntity(username = "evn", displayName = "EVN", passwordHash = "h"))
            val userId = db.userDao().insertUser(UserEntity(username = "alice", displayName = "Alice", passwordHash = "h"))
            db.financialAccountDao().insertAccount(FinancialAccountEntity(userId = issuerId, name = "EVN VND", currency = "VND"))
            val usdAccId = db.financialAccountDao().insertAccount(FinancialAccountEntity(userId = userId, name = "USD", currency = "USD", initialBalance = 1000.0))

            val invId = db.invoiceDao().insertInvoice(
                InvoiceEntity(creatorId = issuerId, creatorUsername = "evn", billCode = "EVN-1", targetUsername = "alice", title = "Electric", amount = 300_000.0)
            )
            val invoice = db.invoiceDao().getPayableInvoiceByCode("EVN-1", "alice")!!

            // User without VND account cannot pay VND invoice on USD wallet
            val noVnd = LedgerRepository.executeBillPayment(db, userId, "alice", usdAccId, invoice.title, invoice.category, invoice.billCode, invoice.amount, invoice)
            assertTrue(noVnd is LedgerRepository.BillPayResult.VndAccountRequired)

            val vndAccId = db.financialAccountDao().insertAccount(FinancialAccountEntity(userId = userId, name = "Cash VND", currency = "VND", initialBalance = 500_000.0))
            val paid = LedgerRepository.executeBillPayment(db, userId, "alice", vndAccId, invoice.title, invoice.category, invoice.billCode, invoice.amount, invoice)
            assertTrue(paid is LedgerRepository.BillPayResult.Success)
            assertEquals("PAID", db.invoiceDao().getPayableInvoiceByCode("EVN-1", "alice")!!.status)
            assertEquals(invId, db.invoiceDao().getPayableInvoiceByCode("EVN-1", "alice")!!.id)

            // Replaying same bill returns AccessDeniedOrAlreadyPaid with no double debit
            val replay = LedgerRepository.executeBillPayment(db, userId, "alice", vndAccId, invoice.title, invoice.category, invoice.billCode, invoice.amount, invoice)
            assertTrue(replay is LedgerRepository.BillPayResult.AccessDeniedOrAlreadyPaid)
        } finally {
            db.close()
        }
    }

    @Test
    fun bankSmsParser_parsesGroupingAndDecimalsExactlyAndRejectsAmbiguousFormats() {
        val vcbPlus = BankSmsParser.parse("VCB", "SD TK 0011001234 +150,000.00 VND luc 29/11/2026 ND: Nhan luong")
        assertNotNull(vcbPlus)
        assertEquals(150_000.0, vcbPlus!!.amount, 0.0001)
        assertEquals("INCOME", vcbPlus.type)
        assertEquals("VND", vcbPlus.currency)

        val tcbDot = BankSmsParser.parse("Techcombank", "TK 1903 -50.000đ tai Circle K")
        assertNotNull(tcbDot)
        assertEquals(50_000.0, tcbDot!!.amount, 0.0001)
        assertEquals("EXPENSE", tcbDot.type)
        assertEquals("VND", tcbDot.currency)

        val usdSms = BankSmsParser.parse("ACB", "GD +1,250.50 USD tai ACME")
        assertNotNull(usdSms)
        assertEquals(1_250.50, usdSms!!.amount, 0.0001)
        assertEquals("USD", usdSms.currency)

        val usdPrefix = BankSmsParser.parse("BIDV", "Thanh toan -\$19.99 ND: App")
        assertNotNull(usdPrefix)
        assertEquals(19.99, usdPrefix!!.amount, 0.0001)
        assertEquals("USD", usdPrefix.type.let { usdPrefix.currency })

        // Sacombank & leap day 29/02/2024 preserved cleanly without 1970 rollover
        val stbLeap = BankSmsParser.parse("Sacombank", "TK *8888 -100,000 VND ngay 29/02/2024 ND: Ca phe")
        assertNotNull(stbLeap)
        assertEquals("Sacombank", stbLeap!!.bankName)
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = stbLeap.dateMs }
        assertEquals(2024, cal.get(java.util.Calendar.YEAR))
        assertEquals(java.util.Calendar.FEBRUARY, cal.get(java.util.Calendar.MONTH))
        assertEquals(29, cal.get(java.util.Calendar.DAY_OF_MONTH))

        // Fractional VND rejected; malformed separators rejected; non-bank / no currency rejected
        assertNull(BankSmsParser.parse("VCB", "GD +150,000.50 VND"))
        assertNull(BankSmsParser.parse("VCB", "GD +1,23.45 VND"))
        assertNull(BankSmsParser.parse("VCB", "GD +1.500 USD"))
        assertNull(BankSmsParser.parse("+84909123456", "Chuyen +150,000 VND"))
        assertNull(BankSmsParser.parse("VCB", "Lien he +84 909123456 ngay"))
    }

    @Test
    fun smsImport_deduplicatesReceiverVsInboxAndHandlesMultipleSameBankAccountsSafely() = runBlocking {
        val db = Room.databaseBuilder(context, AppDatabase::class.java, context.getDatabasePath("test_p2_sms.db").absolutePath)
            .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
            .allowMainThreadQueries()
            .build()
        try {
            val uid = db.userDao().insertUser(UserEntity(username = "alice", displayName = "Alice", passwordHash = "h"))
            // Only unlinked Cash wallet initially -> SMS must NOT write into Cash wallet!
            db.financialAccountDao().insertAccount(FinancialAccountEntity(userId = uid, name = "Tiền mặt", accountType = "CASH", isLinked = false))

            val smsText = "TK *1234 +150,000.00 VND ND: Chuyen khoan"
            val missing = LedgerRepository.importBankSms(db, uid, "VCB", smsText, 1_760_000_000_000L)
            assertTrue(missing is LedgerRepository.SmsImportResult.MissingLinkedAccount)
            assertTrue(db.transactionDao().getAllTransactionsSync(uid).isEmpty())

            // Two linked Vietcombank accounts without distinct last4 in SMS body -> ambiguous, 0 writes
            db.financialAccountDao().insertAccount(
                FinancialAccountEntity(userId = uid, name = "Vietcombank Bank 1", accountType = "BANK", currency = "VND", cardLast4 = "1111", isLinked = true)
            )
            db.financialAccountDao().insertAccount(
                FinancialAccountEntity(userId = uid, name = "Vietcombank Bank 2", accountType = "BANK", currency = "VND", cardLast4 = "2222", isLinked = true)
            )
            val ambig = LedgerRepository.importBankSms(db, uid, "VCB", smsText, 1_760_000_000_000L)
            assertTrue(ambig is LedgerRepository.SmsImportResult.AmbiguousLinkedAccounts)
            assertTrue(db.transactionDao().getAllTransactionsSync(uid).isEmpty())

            // Disambiguating SMS referencing *2222 imports once; subsequent inbox scan 15s later is deduplicated!
            val clearSms = "TK *2222 +150,000.00 VND ND: Luong"
            val ok = LedgerRepository.importBankSms(db, uid, "VCB", clearSms, 1_760_000_000_000L)
            assertTrue(ok is LedgerRepository.SmsImportResult.Imported)
            assertEquals("2222", (ok as LedgerRepository.SmsImportResult.Imported).account.cardLast4)

            val savedLogs = db.bankSmsLogDao().getLogsByUserSync(uid)
            assertEquals(1, savedLogs.size)
            assertTrue("SMS log must store fingerprint rather than raw SMS text", savedLogs.single().smsBody.startsWith("sha256:"))
            assertFalse(savedLogs.single().smsBody.contains("150,000"))

            val dupInbox = LedgerRepository.importBankSms(db, uid, "VCB", clearSms, 1_760_000_015_000L)
            assertTrue(dupInbox is LedgerRepository.SmsImportResult.Duplicate)
            assertEquals(1, db.transactionDao().getAllTransactionsSync(uid).size)

            // Locked session prevents SmsReceiver auto-import
            SessionManager.saveSession(context, uid, "alice", "Alice", "user", "#7046D2")
            SessionManager.lockSession(context)
            SmsReceiver().onReceive(context, Intent(Telephony.Sms.Intents.SMS_RECEIVED_ACTION))
            assertEquals(1, db.transactionDao().getAllTransactionsSync(uid).size)
        } finally {
            db.close()
        }
    }

    @Test
    fun simulatedRewards_areScopedPerUserLimitedDailyAndLeaveRoomLedgerUntouched() = runBlocking {
        val db = Room.databaseBuilder(context, AppDatabase::class.java, context.getDatabasePath("test_p2_rewards.db").absolutePath)
            .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
            .allowMainThreadQueries()
            .build()
        try {
            val aliceId = db.userDao().insertUser(UserEntity(username = "alice", displayName = "Alice", passwordHash = "h"))
            val bobId = db.userDao().insertUser(UserEntity(username = "bob", displayName = "Bob", passwordHash = "h"))
            val accId = db.financialAccountDao().insertAccount(FinancialAccountEntity(userId = aliceId, name = "Ví", currency = "VND", initialBalance = 100_000.0))

            val today = "2026-11-29"
            val r1 = AuthVault.applySimulatedRewardEvent(context, aliceId, "wheel_1", 100L, isSpin = true, todayDate = today)
            assertTrue(r1 is AuthVault.SimulatedRewardOutcome.Awarded)
            assertEquals(100L, (r1 as AuthVault.SimulatedRewardOutcome.Awarded).totalPoints)

            // Replaying same eventId does not duplicate points
            val dup = AuthVault.applySimulatedRewardEvent(context, aliceId, "wheel_1", 100L, isSpin = true, todayDate = today)
            assertTrue(dup is AuthVault.SimulatedRewardOutcome.DuplicateEvent)

            // Uses up 2nd and 3rd spin; 4th spin on same day hits daily limit
            assertTrue(AuthVault.applySimulatedRewardEvent(context, aliceId, "wheel_2", 500L, isSpin = true, todayDate = today) is AuthVault.SimulatedRewardOutcome.Awarded)
            assertTrue(AuthVault.applySimulatedRewardEvent(context, aliceId, "wheel_3", 1000L, isSpin = true, todayDate = today) is AuthVault.SimulatedRewardOutcome.Awarded)
            assertTrue(AuthVault.applySimulatedRewardEvent(context, aliceId, "wheel_4", 100L, isSpin = true, todayDate = today) is AuthVault.SimulatedRewardOutcome.DailyLimitReached)

            // Bob's simulated points & spin count remain completely isolated from Alice
            assertEquals(1600L, AuthVault.getSimulatedRewards(context, aliceId, today).points)
            assertEquals(0L, AuthVault.getSimulatedRewards(context, bobId, today).points)
            assertEquals(0, AuthVault.getSimulatedRewards(context, bobId, today).spinsToday)

            // Real financial ledger and balance in Room remain untouched
            assertTrue(db.transactionDao().getAllTransactionsSync(aliceId).isEmpty())
            assertEquals(BigDecimal("100000"), LedgerRepository.computeAccountBalance(
                db.financialAccountDao().getAccountByIdForUser(accId, aliceId)!!,
                emptyList()
            ))
        } finally {
            db.close()
        }
    }

    @Test
    fun appDatabase_resetCorruptedStorageForRecovery_wipesBrokenKeyAndAllowsFreshDb() {
        val dbName = "financier_db"
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        dbFile.writeText("corrupt-db-bytes")
        File("${dbFile.path}-wal").writeText("corrupt-wal")
        File(context.noBackupFilesDir, "db_rekey_state_v1.json").writeText("{\"state\":\"IN_PROGRESS\"}")

        val oldKey = DatabaseKeyManager.generateRandomPassphraseBytes()
        DatabaseKeyManager.saveWrappedKey(context, oldKey)
        assertTrue(DatabaseKeyManager.hasEnvelope(context))

        // Simulate broken Keystore (failUnwrap + null AuthVault provider)
        failUnwrap = true
        AuthVault.setTestProviders(null, null)
        var failClosed = false
        try {
            DatabaseRekeyCoordinator.resolvePassphraseAndMigrateIfNeeded(
                context = context,
                dbName = dbName,
                targetVersion = 10,
                legacyPassphrase = "legacy".toByteArray(),
                schemaUpgradeAction = {}
            )
        } catch (_: DatabaseKeyException) {
            failClosed = true
        }
        assertTrue("Corrupted key envelope must fail closed before explicit reset", failClosed)

        // Reset wipes corrupt DB + envelope + rekey state safely even when AuthVault fails
        AppDatabase.resetCorruptedStorageForRecovery(context)
        assertFalse(dbFile.exists())
        assertFalse(File("${dbFile.path}-wal").exists())
        assertFalse(DatabaseKeyManager.hasEnvelope(context))
        assertFalse(File(context.noBackupFilesDir, "db_rekey_state_v1.json").exists())

        // Once Keystore is healthy again, fresh key minting works cleanly
        failUnwrap = false
        val backend = TestSqliteRekeyBackend()
        DatabaseRekeyCoordinator.setTestBackend(backend)
        val freshKey = DatabaseRekeyCoordinator.resolvePassphraseAndMigrateIfNeeded(
            context = context,
            dbName = dbName,
            targetVersion = 10,
            legacyPassphrase = "legacy".toByteArray(),
            schemaUpgradeAction = {}
        )
        assertEquals(64, freshKey.size)
        assertFalse(freshKey.contentEquals(oldKey))
        assertTrue(DatabaseKeyManager.hasEnvelope(context))
    }

    @Test
    fun constantsAndCurrencyFormatter_enforceUsernameRulesAndUsdShortUnits() {
        assertTrue(Constants.isValidUsername("alice.99"))
        assertTrue(Constants.isValidUsername("  bob_dev-1 "))
        assertFalse(Constants.isValidUsername("ab"))
        assertFalse(Constants.isValidUsername("all"))
        assertFalse(Constants.isValidUsername("system"))
        assertFalse(Constants.isValidUsername("admin"))
        assertFalse(Constants.isValidUsername("bad user!"))

        assertEquals("1.5B $", CurrencyFormatter.formatShort(1_500_000_000.0, "USD"))
        assertEquals("-2.3M $", CurrencyFormatter.formatShort(-2_300_000.0, "USD"))
        assertEquals("1.5T ₫", CurrencyFormatter.formatShort(1_500_000_000.0, "VND"))
        assertEquals("2.3Tr ₫", CurrencyFormatter.formatShort(2_300_000.0, "VND"))
        assertEquals("-500.0K ₫", CurrencyFormatter.formatShort(-500_000.0, "VND"))
    }
}

package com.financier.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import com.financier.app.BuildConfig
import com.financier.app.common.CardAccountSanitizer
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.SecurityUtils
import com.financier.app.data.local.dao.*
import com.financier.app.data.local.entity.*
import net.sqlcipher.database.SQLiteDatabase
import net.sqlcipher.database.SupportFactory
import java.io.File

@Database(
    entities = [
        UserEntity::class,
        FinancialAccountEntity::class,
        TransactionEntity::class,
        BudgetEntity::class,
        AppSettingsEntity::class,
        BankSmsLogEntity::class,
        InvoiceEntity::class,
        P2pTransferEntity::class,
        CategoryEntity::class,
        BudgetAlertEventEntity::class,
        AiActionDraftEntity::class,
        AiActionAuditEntity::class
    ],
    version = 10,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun userDao(): UserDao
    abstract fun financialAccountDao(): FinancialAccountDao
    abstract fun transactionDao(): TransactionDao
    abstract fun budgetDao(): BudgetDao
    abstract fun settingsDao(): SettingsDao
    abstract fun bankSmsLogDao(): BankSmsLogDao
    abstract fun invoiceDao(): InvoiceDao
    abstract fun p2pTransferDao(): P2pTransferDao
    abstract fun categoryDao(): CategoryDao
    abstract fun budgetAlertDao(): BudgetAlertDao
    abstract fun aiActionDao(): AiActionDao

    companion object {
        private const val DATABASE_NAME = "financier_db"
        private const val MIGRATION_BACKUP_DIR = "pre_v6_encrypted_backup"
        private const val MIGRATION_BACKUP_TMP_DIR = "pre_v6_encrypted_backup_tmp"
        private const val V6_VERIFIED_MARKER = "schema_v6_verified.marker"
        private const val V10_VERIFIED_MARKER = "schema_v10_verified.marker"

        @Volatile
        private var INSTANCE: AppDatabase? = null

        val MIGRATION_5_6: Migration = createMigration5To6(BuildConfig.DEBUG)
        val MIGRATION_6_7: Migration = createMigration6To7()
        val MIGRATION_7_8: Migration = createMigration7To8()
        val MIGRATION_8_9: Migration = createMigration8To9()
        val MIGRATION_9_10: Migration = createMigration9To10()

        fun createMigration9To10(): Migration = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `budgets` ADD COLUMN `currency` TEXT NOT NULL DEFAULT 'VND'")
                db.execSQL(
                    """
                    UPDATE `budgets`
                    SET `currency` = CASE
                        WHEN UPPER(COALESCE((SELECT s.`currency` FROM `app_settings` s WHERE s.`user_id` = `budgets`.`user_id` LIMIT 1), 'VND')) = 'USD'
                        THEN 'USD'
                        ELSE 'VND'
                    END
                    """.trimIndent()
                )

                db.execSQL("ALTER TABLE `transactions` ADD COLUMN `link_type` TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE `transactions` ADD COLUMN `link_id` TEXT DEFAULT NULL")

                db.execSQL(
                    """
                    UPDATE `transactions`
                    SET `link_type` = 'P2P_SENT',
                        `link_id` = (SELECT p.`tx_code` FROM `p2p_transfers` p WHERE p.`sender_tx_id` = `transactions`.`id` LIMIT 1)
                    WHERE EXISTS (SELECT 1 FROM `p2p_transfers` p WHERE p.`sender_tx_id` = `transactions`.`id`)
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    UPDATE `transactions`
                    SET `link_type` = 'P2P_RECEIVED',
                        `link_id` = (SELECT p.`tx_code` FROM `p2p_transfers` p WHERE p.`recipient_tx_id` = `transactions`.`id` LIMIT 1)
                    WHERE EXISTS (SELECT 1 FROM `p2p_transfers` p WHERE p.`recipient_tx_id` = `transactions`.`id`)
                    """.trimIndent()
                )
                db.execSQL(
                    "UPDATE `transactions` SET `link_type` = 'P2P_REVERSAL_SENT' " +
                        "WHERE `link_type` IS NULL AND `note` LIKE 'Đảo giao dịch P2P %'"
                )
                db.execSQL(
                    "UPDATE `transactions` SET `link_type` = 'P2P_REVERSAL_RECEIVED' " +
                        "WHERE `link_type` IS NULL AND `note` LIKE 'Thu hồi giao dịch P2P %'"
                )
                db.execSQL(
                    "UPDATE `transactions` SET `link_type` = 'BILL_RECEIPT' " +
                        "WHERE `link_type` IS NULL AND `note` LIKE 'Thu cước hóa đơn % từ @%'"
                )
                db.execSQL(
                    "UPDATE `transactions` SET `link_type` = 'BILL_PAYMENT' " +
                        "WHERE `link_type` IS NULL AND `type` = 'EXPENSE' AND `note` LIKE 'Thanh toán % (%)' AND LENGTH(`note`) >= 18"
                )

                verifyForeignKeys(db)
            }
        }

        fun createMigration8To9(): Migration = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `ai_action_drafts` (
                        `draft_id` TEXT NOT NULL,
                        `user_id` INTEGER NOT NULL,
                        `session_token_hash` TEXT NOT NULL,
                        `action_type` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `tx_type` TEXT,
                        `account_id` INTEGER,
                        `account_name` TEXT,
                        `currency` TEXT NOT NULL,
                        `category_id` INTEGER,
                        `category_code` TEXT NOT NULL,
                        `category_name` TEXT NOT NULL,
                        `amount` REAL NOT NULL,
                        `old_limit_amount` REAL,
                        `note` TEXT NOT NULL,
                        `date_ms` INTEGER NOT NULL,
                        `budget_id` INTEGER,
                        `budget_month` INTEGER,
                        `budget_year` INTEGER,
                        `target_version` INTEGER NOT NULL,
                        `created_at` INTEGER NOT NULL,
                        `expires_at` INTEGER NOT NULL,
                        `consumed_at` INTEGER,
                        PRIMARY KEY(`draft_id`),
                        FOREIGN KEY(`user_id`) REFERENCES `users`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_ai_action_drafts_user_id` ON `ai_action_drafts` (`user_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_ai_action_drafts_user_id_status` ON `ai_action_drafts` (`user_id`, `status`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `ai_action_audit_logs` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `user_id` INTEGER NOT NULL,
                        `action_type` TEXT NOT NULL,
                        `draft_id` TEXT NOT NULL,
                        `target_internal_id` INTEGER,
                        `timestamp_ms` INTEGER NOT NULL,
                        `outcome` TEXT NOT NULL,
                        FOREIGN KEY(`user_id`) REFERENCES `users`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_ai_action_audit_logs_user_id` ON `ai_action_audit_logs` (`user_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_ai_action_audit_logs_user_id_timestamp_ms` ON `ai_action_audit_logs` (`user_id`, `timestamp_ms`)")

                verifyForeignKeys(db)
            }
        }

        fun createMigration7To8(): Migration = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `categories` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `user_id` INTEGER NOT NULL,
                        `code` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `type` TEXT NOT NULL,
                        `icon_key` TEXT NOT NULL,
                        `color_hex` TEXT NOT NULL,
                        `is_default` INTEGER NOT NULL,
                        `is_archived` INTEGER NOT NULL,
                        `sort_order` INTEGER NOT NULL,
                        `created_at` INTEGER NOT NULL,
                        FOREIGN KEY(`user_id`) REFERENCES `users`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_categories_user_id` ON `categories` (`user_id`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_categories_user_id_type_code` ON `categories` (`user_id`, `type`, `code`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_categories_user_id_type_is_archived_sort_order` ON `categories` (`user_id`, `type`, `is_archived`, `sort_order`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `budget_alert_events` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `user_id` INTEGER NOT NULL,
                        `budget_id` INTEGER NOT NULL,
                        `period_key` TEXT NOT NULL,
                        `threshold_percent` INTEGER NOT NULL,
                        `spent_amount` REAL NOT NULL,
                        `limit_amount` REAL NOT NULL,
                        `overage_amount` REAL NOT NULL,
                        `notified` INTEGER NOT NULL,
                        `created_at` INTEGER NOT NULL,
                        FOREIGN KEY(`user_id`) REFERENCES `users`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                        FOREIGN KEY(`budget_id`) REFERENCES `budgets`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_budget_alert_events_user_id` ON `budget_alert_events` (`user_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_budget_alert_events_budget_id` ON `budget_alert_events` (`budget_id`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_budget_alert_events_user_id_budget_id_period_key_threshold_percent` ON `budget_alert_events` (`user_id`, `budget_id`, `period_key`, `threshold_percent`)")

                db.execSQL("ALTER TABLE `transactions` ADD COLUMN `category_id` INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE `transactions` ADD COLUMN `version` INTEGER NOT NULL DEFAULT 1")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_user_id_category_id` ON `transactions` (`user_id`, `category_id`)")

                db.execSQL("ALTER TABLE `budgets` ADD COLUMN `category_id` INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE `budgets` ADD COLUMN `version` INTEGER NOT NULL DEFAULT 1")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_budgets_user_id_category_id` ON `budgets` (`user_id`, `category_id`)")

                val nowMs = System.currentTimeMillis()
                val userIds = mutableListOf<Long>()
                db.query("SELECT `id` FROM `users`").use { cursor ->
                    while (cursor.moveToNext()) {
                        userIds.add(cursor.getLong(0))
                    }
                }
                for (uid in userIds) {
                    CategoryCatalog.seedDefaultsViaSql(db, uid, nowMs)
                }

                // Ensure any non-standard legacy category strings on transactions/budgets get a category row per user.
                db.query("SELECT DISTINCT `user_id`, UPPER(`type`), LOWER(TRIM(`category`)) FROM `transactions`").use { cursor ->
                    while (cursor.moveToNext()) {
                        val uid = cursor.getLong(0)
                        val type = cursor.getString(1).let { if (it == "INCOME") "INCOME" else "EXPENSE" }
                        val code = cursor.getString(2).ifBlank { "others" }
                        insertCustomFallbackCategory(db, uid, type, code, nowMs)
                    }
                }
                db.query("SELECT DISTINCT `user_id`, LOWER(TRIM(`category`)) FROM `budgets`").use { cursor ->
                    while (cursor.moveToNext()) {
                        val uid = cursor.getLong(0)
                        val code = cursor.getString(1).ifBlank { "others" }
                        insertCustomFallbackCategory(db, uid, "EXPENSE", code, nowMs)
                    }
                }

                db.execSQL(
                    """
                    UPDATE `transactions`
                    SET `category` = CASE WHEN TRIM(`category`) = '' THEN 'others' ELSE LOWER(TRIM(`category`)) END,
                        `category_id` = (
                            SELECT c.`id` FROM `categories` c
                            WHERE c.`user_id` = `transactions`.`user_id`
                              AND UPPER(c.`type`) = CASE WHEN UPPER(`transactions`.`type`) = 'INCOME' THEN 'INCOME' ELSE 'EXPENSE' END
                              AND LOWER(c.`code`) = CASE WHEN TRIM(`transactions`.`category`) = '' THEN 'others' ELSE LOWER(TRIM(`transactions`.`category`)) END
                            LIMIT 1
                        )
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    UPDATE `budgets`
                    SET `category` = CASE WHEN TRIM(`category`) = '' THEN 'others' ELSE LOWER(TRIM(`category`)) END,
                        `category_id` = (
                            SELECT c.`id` FROM `categories` c
                            WHERE c.`user_id` = `budgets`.`user_id`
                              AND UPPER(c.`type`) = 'EXPENSE'
                              AND LOWER(c.`code`) = CASE WHEN TRIM(`budgets`.`category`) = '' THEN 'others' ELSE LOWER(TRIM(`budgets`.`category`)) END
                            LIMIT 1
                        )
                    """.trimIndent()
                )

                verifyForeignKeys(db)
            }

            private fun insertCustomFallbackCategory(
                db: SupportSQLiteDatabase,
                userId: Long,
                type: String,
                code: String,
                nowMs: Long
            ) {
                val cv = android.content.ContentValues().apply {
                    put("user_id", userId)
                    put("code", code)
                    put("name", code.replaceFirstChar { it.uppercase() })
                    put("type", type)
                    put("icon_key", "others")
                    put("color_hex", "#788397")
                    put("is_default", 0)
                    put("is_archived", 0)
                    put("sort_order", 100)
                    put("created_at", nowMs)
                }
                db.insert("categories", android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE, cv)
            }
        }

        fun createMigration6To7(): Migration = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `p2p_transfers` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `client_request_id` TEXT NOT NULL,
                        `sender_user_id` INTEGER NOT NULL,
                        `recipient_user_id` INTEGER NOT NULL,
                        `sender_account_id` INTEGER NOT NULL,
                        `recipient_account_id` INTEGER NOT NULL,
                        `currency` TEXT NOT NULL,
                        `amount` REAL NOT NULL,
                        `note` TEXT NOT NULL,
                        `tx_code` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `sender_tx_id` INTEGER NOT NULL,
                        `recipient_tx_id` INTEGER NOT NULL,
                        `created_at` INTEGER NOT NULL,
                        FOREIGN KEY(`sender_user_id`) REFERENCES `users`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                        FOREIGN KEY(`recipient_user_id`) REFERENCES `users`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                        FOREIGN KEY(`sender_account_id`) REFERENCES `financial_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                        FOREIGN KEY(`recipient_account_id`) REFERENCES `financial_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_p2p_transfers_client_request_id` ON `p2p_transfers` (`client_request_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_p2p_transfers_sender_user_id` ON `p2p_transfers` (`sender_user_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_p2p_transfers_recipient_user_id` ON `p2p_transfers` (`recipient_user_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_p2p_transfers_sender_account_id` ON `p2p_transfers` (`sender_account_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_p2p_transfers_recipient_account_id` ON `p2p_transfers` (`recipient_account_id`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `bank_sms_logs_new` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `user_id` INTEGER NOT NULL,
                        `sms_body` TEXT NOT NULL,
                        `sender` TEXT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `transaction_id` INTEGER NOT NULL,
                        `dedup_key` TEXT NOT NULL,
                        `created_at` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `bank_sms_logs_new` (
                        `id`, `user_id`, `sms_body`, `sender`, `timestamp`, `transaction_id`, `dedup_key`, `created_at`
                    )
                    SELECT
                        l.`id`,
                        COALESCE((SELECT t.`user_id` FROM `transactions` t WHERE t.`id` = l.`transaction_id` LIMIT 1), 0),
                        l.`sms_body`,
                        l.`sender`,
                        l.`timestamp`,
                        l.`transaction_id`,
                        'legacy_' || l.`id`,
                        l.`timestamp`
                    FROM `bank_sms_logs` l
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `bank_sms_logs`")
                db.execSQL("ALTER TABLE `bank_sms_logs_new` RENAME TO `bank_sms_logs`")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_bank_sms_logs_user_id_dedup_key` ON `bank_sms_logs` (`user_id`, `dedup_key`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_bank_sms_logs_user_id_timestamp` ON `bank_sms_logs` (`user_id`, `timestamp`)")

                verifyForeignKeys(db)
            }
        }

        fun createMigration5To6(isDebugBuild: Boolean): Migration = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `financial_accounts_new` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `user_id` INTEGER NOT NULL,
                        `name` TEXT NOT NULL,
                        `account_type` TEXT NOT NULL,
                        `initial_balance` REAL NOT NULL,
                        `currency` TEXT NOT NULL,
                        `color_hex` TEXT NOT NULL,
                        `icon` TEXT NOT NULL,
                        `is_active` INTEGER NOT NULL,
                        `card_last4` TEXT,
                        `is_linked` INTEGER NOT NULL,
                        `wallet_type` TEXT,
                        `created_at` INTEGER NOT NULL,
                        FOREIGN KEY(`user_id`) REFERENCES `users`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    INSERT INTO `financial_accounts_new` (
                        `id`, `user_id`, `name`, `account_type`, `initial_balance`, `currency`,
                        `color_hex`, `icon`, `is_active`, `card_last4`, `is_linked`, `wallet_type`, `created_at`
                    )
                    SELECT
                        `id`, `user_id`, `name`, `account_type`, `initial_balance`, `currency`,
                        `color_hex`, `icon`, `is_active`, NULL, `is_linked`, `wallet_type`, `created_at`
                    FROM `financial_accounts`
                    """.trimIndent()
                )

                db.query("SELECT `id`, `card_number` FROM `financial_accounts` WHERE `card_number` IS NOT NULL").use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow("id")
                    val numberCol = cursor.getColumnIndexOrThrow("card_number")
                    while (cursor.moveToNext()) {
                        val accountId = cursor.getLong(idCol)
                        val last4 = CardAccountSanitizer.extractLast4Digits(cursor.getString(numberCol))
                        if (last4 != null) {
                            db.execSQL(
                                "UPDATE `financial_accounts_new` SET `card_last4` = ? WHERE `id` = ?",
                                arrayOf<Any>(last4, accountId)
                            )
                        }
                    }
                }

                db.execSQL("DROP TABLE `financial_accounts`")
                db.execSQL("ALTER TABLE `financial_accounts_new` RENAME TO `financial_accounts`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_financial_accounts_user_id` ON `financial_accounts` (`user_id`)")

                verifyForeignKeys(db)

                if (!isDebugBuild) {
                    revokeDemoPrivilegesAndCredentials(db)
                }
            }
        }

        fun getDatabase(context: Context): AppDatabase {
            val appContext = context.applicationContext
            return INSTANCE ?: synchronized(this) {
                INSTANCE?.let { return it }
                com.financier.app.common.ScreenPerfTracker.traceSection("AppDatabase.getDatabase") {
                    val activePassphrase = DatabaseRekeyCoordinator.resolvePassphraseAndMigrateIfNeeded(
                        context = appContext,
                        dbName = DATABASE_NAME,
                        targetVersion = 10,
                        legacyPassphrase = buildLegacyPassphrase(appContext),
                        schemaUpgradeAction = { pass ->
                            migrateSchemaWithPassphrase(appContext, pass)
                        }
                    )
                    val instance = buildRoomInstance(appContext, activePassphrase, allowCreate = true)
                    try {
                        instance.openHelper.writableDatabase
                    } catch (e: Exception) {
                        runCatching { instance.close() }
                        if (e is DatabaseKeyException) throw e
                        throw DatabaseKeyException(
                            "Existing encrypted database failed verification with Keystore-wrapped key.",
                            e
                        )
                    }
                    INSTANCE = instance
                    instance
                }
            }
        }

        /**
         * Explicit recovery reset invoked ONLY after the user confirms replacing an unrecoverable
         * local Keystore/DB key envelope with an already decrypted and verified .fnbak backup.
         */
        fun resetCorruptedStorageForRecovery(context: Context) {
            val appContext = context.applicationContext
            synchronized(this) {
                runCatching { INSTANCE?.close() }
                INSTANCE = null

                val dbFile = appContext.getDatabasePath(DATABASE_NAME)
                listOf(
                    dbFile,
                    File("${dbFile.path}-wal"),
                    File("${dbFile.path}-shm"),
                    File("${dbFile.path}-journal")
                ).forEach { it.delete() }

                DatabaseKeyManager.envelopeFile(appContext).delete()
                File(appContext.noBackupFilesDir, "db_key_envelope_v1.json.tmp").delete()
                File(appContext.noBackupFilesDir, "db_rekey_state_v1.json").delete()

                val tmpRekey = File(appContext.noBackupFilesDir, "financier_db_rekey_tmp.db")
                listOf(
                    tmpRekey,
                    File("${tmpRekey.path}-wal"),
                    File("${tmpRekey.path}-shm"),
                    File("${tmpRekey.path}-journal")
                ).forEach { it.delete() }

                File(appContext.noBackupFilesDir, "pre_rekey_encrypted_backup").deleteRecursively()
                File(appContext.noBackupFilesDir, MIGRATION_BACKUP_DIR).deleteRecursively()
                File(appContext.noBackupFilesDir, MIGRATION_BACKUP_TMP_DIR).deleteRecursively()
                File(appContext.noBackupFilesDir, V6_VERIFIED_MARKER).delete()
                File(appContext.noBackupFilesDir, V10_VERIFIED_MARKER).delete()

                runCatching { com.financier.app.common.SessionManager.clearSession(appContext) }
            }
        }

        private fun migrateSchemaWithPassphrase(appContext: Context, passphrase: ByteArray) {
            val tempDb = buildRoomInstance(appContext, passphrase.copyOf(), allowCreate = false)
            try {
                val writable = tempDb.openHelper.writableDatabase
                writable.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
            } finally {
                tempDb.close()
            }
        }

        private fun buildRoomInstance(
            appContext: Context,
            passphrase: ByteArray,
            allowCreate: Boolean
        ): AppDatabase {
            val baseFactory = SupportFactory(passphrase)
            val preservingFactory = PreservingOpenHelperFactory(baseFactory, appContext)
            return Room.databaseBuilder(
                appContext,
                AppDatabase::class.java,
                DATABASE_NAME
            )
                .openHelperFactory(preservingFactory)
                .addMigrations(MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)
                .addCallback(object : Callback() {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        super.onCreate(db)
                        if (!allowCreate) {
                            throw DatabaseKeyException("Refusing to create blank database during schema upgrade.")
                        }
                        if (BuildConfig.DEBUG) {
                            DemoDatabaseSeeder.seedIfNewDebugDatabase(db)
                        }
                    }

                    override fun onOpen(db: SupportSQLiteDatabase) {
                        super.onOpen(db)
                        db.execSQL("PRAGMA foreign_keys = ON")
                        if (!isSchemaV10Verified(appContext)) {
                            verifyForeignKeys(db)
                            markSchemaV10Verified(appContext)
                        }
                        if (!BuildConfig.DEBUG && hasUnrevokedPrivilegedAccounts(db)) {
                            revokeDemoPrivilegesAndCredentials(db)
                        }
                        markMigrationV6Verified(appContext)
                        DatabaseRekeyCoordinator.markDatabaseActive(appContext, verifiedSchemaVersion = 10)
                    }
                })
                .build()
        }

        private fun hasUnrevokedPrivilegedAccounts(db: SupportSQLiteDatabase): Boolean {
            db.query(
                "SELECT 1 FROM `users` WHERE LOWER(`role`) != 'user' OR `password_hash` = ? LIMIT 1",
                arrayOf<Any>(SecurityUtils.LEGACY_DEMO_DAWN_HASH)
            ).use { cursor ->
                return cursor.moveToFirst()
            }
        }

        private fun isSchemaV10Verified(context: Context): Boolean {
            return File(context.noBackupFilesDir, V10_VERIFIED_MARKER).exists()
        }

        private fun markSchemaV10Verified(context: Context) {
            val marker = File(context.noBackupFilesDir, V10_VERIFIED_MARKER)
            if (!marker.exists()) {
                marker.parentFile?.mkdirs()
                marker.writeText("v10")
            }
        }

        private fun verifyForeignKeys(db: SupportSQLiteDatabase) {
            db.query("PRAGMA foreign_key_check").use { cursor ->
                if (cursor.moveToFirst()) {
                    throw IllegalStateException("Database foreign key integrity check failed.")
                }
            }
        }

        internal fun revokeDemoPrivilegesAndCredentials(db: SupportSQLiteDatabase) {
            db.execSQL("UPDATE `users` SET `role` = 'user' WHERE LOWER(`role`) != 'user'")
            db.execSQL(
                "UPDATE `users` SET `password_hash` = ? WHERE `password_hash` = ?",
                arrayOf<Any>(
                    "${SecurityUtils.REVOKED_CREDENTIAL_PREFIX}dawn",
                    SecurityUtils.LEGACY_DEMO_DAWN_HASH
                )
            )
        }

        private fun preserveEncryptedSourceBeforeOpen(context: Context) {
            synchronized(this) {
                val markerFile = File(context.noBackupFilesDir, V6_VERIFIED_MARKER)
                if (markerFile.exists()) return

                val dbFile = context.getDatabasePath(DATABASE_NAME)
                if (!dbFile.exists()) return

                val backupDir = File(context.noBackupFilesDir, MIGRATION_BACKUP_DIR)
                if (backupDir.exists()) return

                val dbSidecarFiles = listOf(
                    dbFile,
                    File("${dbFile.path}-wal"),
                    File("${dbFile.path}-shm"),
                    File("${dbFile.path}-journal")
                ).filter { it.exists() }

                val totalBytes = dbSidecarFiles.sumOf { it.length() }
                val availableBytes = context.noBackupFilesDir.usableSpace
                if (availableBytes < totalBytes * 2 + 1_048_576L) {
                    throw IllegalStateException("Insufficient storage to safely preserve encrypted database before migration.")
                }

                val tmpDir = File(context.noBackupFilesDir, MIGRATION_BACKUP_TMP_DIR)
                if (tmpDir.exists()) {
                    tmpDir.deleteRecursively()
                }
                if (!tmpDir.mkdirs()) {
                    throw IllegalStateException("Unable to create pre-migration backup directory.")
                }

                try {
                    for (src in dbSidecarFiles) {
                        src.copyTo(File(tmpDir, src.name), overwrite = true)
                    }
                    if (!tmpDir.renameTo(backupDir)) {
                        throw IllegalStateException("Unable to finalize pre-migration backup snapshot.")
                    }
                } catch (e: Exception) {
                    tmpDir.deleteRecursively()
                    throw e
                }
            }
        }

        private fun markMigrationV6Verified(context: Context) {
            synchronized(this) {
                val markerFile = File(context.noBackupFilesDir, V6_VERIFIED_MARKER)
                if (!markerFile.exists()) {
                    markerFile.parentFile?.mkdirs()
                    markerFile.writeText("v6")
                }
                val backupDir = File(context.noBackupFilesDir, MIGRATION_BACKUP_DIR)
                if (backupDir.exists()) {
                    backupDir.deleteRecursively()
                }
            }
        }

        private fun buildLegacyPassphrase(context: Context): ByteArray {
            val raw = "${BuildConfig.DB_SALT}_${context.packageName}"
            return SQLiteDatabase.getBytes(raw.toCharArray())
        }
    }

    private class PreservingOpenHelperFactory(
        private val delegate: SupportSQLiteOpenHelper.Factory,
        private val context: Context
    ) : SupportSQLiteOpenHelper.Factory {
        override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
            val inner = delegate.create(configuration)
            return object : SupportSQLiteOpenHelper by inner {
                override val writableDatabase: SupportSQLiteDatabase
                    get() {
                        preserveEncryptedSourceBeforeOpen(context)
                        return inner.writableDatabase
                    }

                override val readableDatabase: SupportSQLiteDatabase
                    get() {
                        preserveEncryptedSourceBeforeOpen(context)
                        return inner.readableDatabase
                    }
            }
        }
    }
}

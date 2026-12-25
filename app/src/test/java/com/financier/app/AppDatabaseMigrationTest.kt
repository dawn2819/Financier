package com.financier.app

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.financier.app.common.SecurityUtils
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.DemoDatabaseSeeder
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppDatabaseMigrationTest {

    private fun resolveSchemaFile(version: Int): File {
        val candidates = listOf(
            File("schemas/com.financier.app.data.local.AppDatabase/$version.json"),
            File("app/schemas/com.financier.app.data.local.AppDatabase/$version.json")
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Missing exported Room schema file for version $version")
    }

    private fun createV5DatabaseFromExportedSchema(
        context: Context,
        dbName: String,
        populate: (SupportSQLiteDatabase) -> Unit
    ): File {
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        if (dbFile.exists()) dbFile.delete()

        val schemaJson = JSONObject(resolveSchemaFile(5).readText())
        val databaseObj = schemaJson.getJSONObject("database")
        val identityHash = databaseObj.getString("identityHash")
        val entities = databaseObj.getJSONArray("entities")

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(5) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        for (i in 0 until entities.length()) {
                            val entity = entities.getJSONObject(i)
                            val tableName = entity.getString("tableName")
                            val createSql = entity.getString("createSql").replace("\${TABLE_NAME}", tableName)
                            db.execSQL(createSql)
                            val indices = entity.getJSONArray("indices")
                            for (j in 0 until indices.length()) {
                                val indexSql = indices.getJSONObject(j)
                                    .getString("createSql")
                                    .replace("\${TABLE_NAME}", tableName)
                                db.execSQL(indexSql)
                            }
                        }
                        db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
                        db.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '$identityHash')")
                        populate(db)
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase.close()
        helper.close()
        return dbFile
    }

    @Test
    fun migrate5To6_release_stripsCardSecretsPreservesLedgerAndRevokesDemoAdmin() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_v5_to_v6_release.db"
        val aliceHash = SecurityUtils.hashLegacySha256("alice_pass_99")
        val now = 1_760_000_000_000L

        val dbFile = createV5DatabaseFromExportedSchema(context, dbName) { db ->
            db.execSQL(
                """
                INSERT INTO `users` (`id`, `username`, `display_name`, `password_hash`, `role`, `avatar_color`, `avatar_path`, `created_at`)
                VALUES
                  (1, 'dawn', 'Dawn', '${SecurityUtils.LEGACY_DEMO_DAWN_HASH}', 'admin', '#7046D2', NULL, $now),
                  (2, 'alice', 'Alice', '$aliceHash', 'user', '#E9789A', NULL, $now)
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO `financial_accounts`
                  (`id`, `user_id`, `name`, `account_type`, `initial_balance`, `currency`, `color_hex`, `icon`, `is_active`, `card_number`, `card_expiry`, `card_pin`, `is_linked`, `wallet_type`, `created_at`)
                VALUES
                  (10, 2, 'Visa Platinum', 'CREDIT_CARD', 5000000.0, 'VND', '#7046D2', 'credit_card', 1, '4111 2222 3333 4444', '12/28', '654321', 0, NULL, $now),
                  (11, 2, 'Tiền mặt', 'CASH', 1000000.0, 'VND', '#659CEB', 'account_balance_wallet', 1, NULL, NULL, NULL, 0, NULL, $now)
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO `transactions`
                  (`id`, `user_id`, `account_id`, `amount`, `type`, `category`, `note`, `date_ms`, `is_sms_synced`, `created_at`)
                VALUES
                  (100, 2, 10, 250000.0, 'EXPENSE', 'food', 'Lunch', $now, 0, $now),
                  (101, 2, 11, 5000000.0, 'INCOME', 'salary', 'Payday', $now, 0, $now)
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO `budgets` (`id`, `user_id`, `category`, `limit_amount`, `month`, `year`)
                VALUES (200, 2, 'food', 3000000.0, 11, 2026)
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO `invoices` (`id`, `creator_id`, `creator_username`, `bill_code`, `target_username`, `title`, `category`, `amount`, `status`, `due_date_ms`, `paid_at_ms`, `paid_by_user_id`, `created_at`)
                VALUES (300, 1, 'dawn', 'EVN-2024', 'ALL', 'Electric', 'bills', 450000.0, 'UNPAID', $now, NULL, NULL, $now)
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO `bank_sms_logs` (`id`, `sms_body`, `sender`, `timestamp`, `transaction_id`)
                VALUES (400, 'GD -150,000 VND', 'VCB', $now, 100)
                """.trimIndent()
            )
        }

        val migratedRoomDb = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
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
            val writableDb = migratedRoomDb.openHelper.writableDatabase
            val columns = mutableSetOf<String>()
            writableDb.query("PRAGMA table_info(`financial_accounts`)").use { cursor ->
                val nameIdx = cursor.getColumnIndexOrThrow("name")
                while (cursor.moveToNext()) {
                    columns.add(cursor.getString(nameIdx))
                }
            }
            assertTrue(columns.contains("card_last4"))
            assertFalse(columns.contains("card_number"))
            assertFalse(columns.contains("card_expiry"))
            assertFalse(columns.contains("card_pin"))

            val accounts = migratedRoomDb.financialAccountDao().getAccountsByUserSync(2L)
            assertEquals(2, accounts.size)
            assertEquals("4444", accounts.first { it.id == 10L }.cardLast4)
            assertNull(accounts.first { it.id == 11L }.cardLast4)

            val txs = migratedRoomDb.transactionDao().getAllTransactionsSync(2L)
            assertEquals(2, txs.size)
            val expTx = txs.first { it.id == 100L }
            val incTx = txs.first { it.id == 101L }
            assertEquals(250000.0, expTx.amount, 0.001)
            assertNotNull("v8 migration must backfill expense category_id", expTx.categoryId)
            assertNotNull("v8 migration must backfill income category_id", incTx.categoryId)
            assertEquals(1, expTx.version)

            val aliceCategories = migratedRoomDb.categoryDao().getCategoriesForUserSync(2L)
            assertTrue(aliceCategories.any { it.type == "EXPENSE" && it.code == "food" && it.id == expTx.categoryId })
            assertTrue(aliceCategories.any { it.type == "INCOME" && it.code == "salary" && it.id == incTx.categoryId })

            val aliceBudgets = migratedRoomDb.budgetDao().getBudgetsByMonthSync(2L, 11, 2026)
            assertEquals(1, aliceBudgets.size)
            assertEquals(expTx.categoryId, aliceBudgets.first().categoryId)

            val dawn = migratedRoomDb.userDao().getUserById(1L)!!
            assertEquals("user", dawn.role)
            assertTrue(SecurityUtils.isRevokedCredential(dawn.passwordHash))
            assertFalse(SecurityUtils.verifyPassword("dawn123", dawn.passwordHash))

            val alice = migratedRoomDb.userDao().getUserById(2L)!!
            assertTrue(SecurityUtils.verifyPassword("alice_pass_99", alice.passwordHash))

            val migratedLogs = migratedRoomDb.bankSmsLogDao().getLogsByUserSync(2L)
            assertEquals(1, migratedLogs.size)
            assertEquals("legacy_400", migratedLogs.first().dedupKey)
        } finally {
            migratedRoomDb.close()
            dbFile.delete()
        }
    }

    @Test
    fun freshInstall_respectsBuildTypeDemoSeedPolicy() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_fresh_v6_seed.db"
        val dbFile = context.getDatabasePath(dbName)
        if (dbFile.exists()) dbFile.delete()

        val roomDb = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
            .addCallback(object : RoomDatabase.Callback() {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    super.onCreate(db)
                    if (BuildConfig.DEBUG) {
                        DemoDatabaseSeeder.seedIfNewDebugDatabase(db)
                    }
                }
            })
            .allowMainThreadQueries()
            .build()

        try {
            val userCount = roomDb.userDao().getUserCount()
            val invoiceCount = roomDb.invoiceDao().getInvoiceCount()
            if (BuildConfig.DEBUG) {
                assertEquals(1, userCount)
                assertEquals(2, invoiceCount)
                assertNotNull(roomDb.userDao().getUserByUsername("dawn"))
            } else {
                assertEquals(0, userCount)
                assertEquals(0, invoiceCount)
                assertNull(roomDb.userDao().getUserByUsername("dawn"))
            }
        } finally {
            roomDb.close()
            dbFile.delete()
        }
    }

    @Test
    fun unmigratedLegacyVersion_failsWithoutDestructiveWipe() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_missing_migration_no_wipe.db"
        val dbFile = context.getDatabasePath(dbName)
        if (dbFile.exists()) dbFile.delete()

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(4) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS `legacy_marker` (`id` INTEGER PRIMARY KEY)")
                        db.execSQL("INSERT INTO `legacy_marker` (`id`) VALUES (77)")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase.close()
        helper.close()

        val roomDb = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
            .addMigrations(AppDatabase.MIGRATION_5_6, AppDatabase.MIGRATION_6_7, AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10)
            .allowMainThreadQueries()
            .build()

        try {
            var threw = false
            try {
                roomDb.openHelper.writableDatabase
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue("Expected IllegalStateException when migration is missing", threw)

            // Verify original file/table was NOT destroyed by fallbackToDestructiveMigration.
            val verifyHelper = FrameworkSQLiteOpenHelperFactory().create(
                SupportSQLiteOpenHelper.Configuration.builder(context)
                    .name(dbFile.absolutePath)
                    .callback(object : SupportSQLiteOpenHelper.Callback(4) {
                        override fun onCreate(db: SupportSQLiteDatabase) = Unit
                        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                    })
                    .build()
            )
            try {
                verifyHelper.readableDatabase.query("SELECT `id` FROM `legacy_marker`").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals(77, c.getInt(0))
                }
            } finally {
                verifyHelper.close()
            }
        } finally {
            roomDb.close()
            dbFile.delete()
        }
    }

    @Test
    fun migrate7To8_preservesCustomLegacyCategoriesBackfillsIdsAndCreatesBudgetAlerts() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_v7_to_v8_direct.db"
        val dbFile = context.getDatabasePath(dbName)
        if (dbFile.exists()) dbFile.delete()

        val now = 1_760_000_000_000L
        val schema7 = JSONObject(resolveSchemaFile(7).readText()).getJSONObject("database")
        val identityHash = schema7.getString("identityHash")
        val entities = schema7.getJSONArray("entities")

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(7) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        for (i in 0 until entities.length()) {
                            val entity = entities.getJSONObject(i)
                            val tableName = entity.getString("tableName")
                            db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", tableName))
                            val indices = entity.getJSONArray("indices")
                            for (j in 0 until indices.length()) {
                                db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", tableName))
                            }
                        }
                        db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
                        db.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '$identityHash')")
                        db.execSQL("INSERT INTO `users` VALUES (1, 'alice', 'Alice', 'h', 'user', '#7046D2', NULL, $now)")
                        db.execSQL("INSERT INTO `financial_accounts` VALUES (10, 1, 'Ví chính', 'CASH', 1000000.0, 'VND', '#7046D2', 'wallet', 1, NULL, 0, NULL, $now)")
                        db.execSQL("INSERT INTO `transactions` VALUES (50, 1, 10, 125000.0, 'EXPENSE', 'services', 'Custom v7 svc', $now, 0, $now)")
                        db.execSQL("INSERT INTO `budgets` VALUES (60, 1, 'services', 500000.0, 11, 2026)")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase.close()
        helper.close()

        val upgraded = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
            .addMigrations(AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10)
            .allowMainThreadQueries()
            .build()
        try {
            val cats = upgraded.categoryDao().getCategoriesForUserSync(1L)
            val svcCat = cats.firstOrNull { it.type == "EXPENSE" && it.code == "services" }
            assertNotNull("Custom legacy category string must receive a dynamic CategoryEntity on v7->v8", svcCat)

            val tx = upgraded.transactionDao().getTransactionByIdForUser(50L, 1L)!!
            assertEquals(svcCat!!.id, tx.categoryId)
            assertEquals(1, tx.version)
            assertEquals(125000.0, tx.amount, 0.001)

            val budget = upgraded.budgetDao().getBudgetByIdForUser(60L, 1L)!!
            assertEquals(svcCat.id, budget.categoryId)
            assertEquals(1, budget.version)
            assertTrue(upgraded.budgetAlertDao().getAlertsForUserSyncOrEmpty(1L).isEmpty())
            assertTrue(upgraded.aiActionDao().getPendingDraftsForUserSync(1L).isEmpty())
            assertTrue(upgraded.aiActionDao().getAuditLogsForUserSync(1L).isEmpty())
        } finally {
            upgraded.close()
            dbFile.delete()
        }
    }

    private suspend fun com.financier.app.data.local.dao.BudgetAlertDao.getAlertsForUserSyncOrEmpty(uid: Long) =
        getAllAlertsForUserSync(uid)

    @Test
    fun migrate9To10_backfillsBudgetCurrencyAndTransactionLinks() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_v9_to_v10_direct.db"
        val dbFile = context.getDatabasePath(dbName)
        if (dbFile.exists()) dbFile.delete()

        val now = 1_760_000_000_000L
        val schema9 = JSONObject(resolveSchemaFile(9).readText()).getJSONObject("database")
        val identityHash = schema9.getString("identityHash")
        val entities = schema9.getJSONArray("entities")

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(9) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        for (i in 0 until entities.length()) {
                            val entity = entities.getJSONObject(i)
                            val tableName = entity.getString("tableName")
                            db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", tableName))
                            val indices = entity.getJSONArray("indices")
                            for (j in 0 until indices.length()) {
                                db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", tableName))
                            }
                        }
                        db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
                        db.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '$identityHash')")
                        db.execSQL("INSERT INTO `users` VALUES (1, 'alice', 'Alice', 'h', 'user', '#9A4771', NULL, $now)")
                        db.execSQL("INSERT INTO `users` VALUES (2, 'bob', 'Bob', 'h', 'user', '#E9789A', NULL, $now)")
                        db.execSQL("INSERT INTO `app_settings` VALUES (1, 'vi', 'USD', 1, 1, 0, -1)")
                        db.execSQL("INSERT INTO `financial_accounts` VALUES (10, 1, 'Main', 'CASH', 500.0, 'USD', '#9A4771', 'wallet', 1, NULL, 0, NULL, $now)")
                        db.execSQL("INSERT INTO `financial_accounts` VALUES (11, 2, 'Main2', 'CASH', 1000000.0, 'VND', '#E9789A', 'wallet', 1, NULL, 0, NULL, $now)")
                        db.execSQL("INSERT INTO `budgets` VALUES (60, 1, 'food', NULL, 250.0, 11, 2026, 1)")
                        db.execSQL("INSERT INTO `budgets` VALUES (61, 2, 'food', NULL, 3000000.0, 11, 2026, 1)")
                        db.execSQL("INSERT INTO `transactions` VALUES (50, 1, 10, 20.0, 'EXPENSE', 'transfer', NULL, 'Chuyển tiền tới @bob: hi', $now, 0, 1, $now)")
                        db.execSQL("INSERT INTO `transactions` VALUES (51, 2, 11, 500000.0, 'INCOME', 'transfer', NULL, 'Nhận tiền từ @alice: hi', $now, 0, 1, $now)")
                        db.execSQL("INSERT INTO `transactions` VALUES (52, 2, 11, 100000.0, 'EXPENSE', 'bills', NULL, 'Thanh toán Tiền điện EVN (EVN12345)', $now, 0, 1, $now)")
                        db.execSQL("INSERT INTO `transactions` VALUES (53, 1, 10, 10.0, 'EXPENSE', 'food', NULL, 'Lunch', $now, 0, 1, $now)")
                        db.execSQL("INSERT INTO `p2p_transfers` VALUES (70, 'req-1', 1, 2, 10, 11, 'USD', 20.0, 'hi', 'FN123456', 'COMPLETED', 50, 51, $now)")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase.close()
        helper.close()

        val upgraded = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
            .addMigrations(AppDatabase.MIGRATION_9_10)
            .allowMainThreadQueries()
            .build()
        try {
            val b1 = upgraded.budgetDao().getBudgetByIdForUser(60L, 1L)!!
            val b2 = upgraded.budgetDao().getBudgetByIdForUser(61L, 2L)!!
            assertEquals("USD", b1.currency)
            assertEquals("VND", b2.currency)

            val tx50 = upgraded.transactionDao().getTransactionByIdForUser(50L, 1L)!!
            val tx51 = upgraded.transactionDao().getTransactionByIdForUser(51L, 2L)!!
            val tx52 = upgraded.transactionDao().getTransactionByIdForUser(52L, 2L)!!
            val tx53 = upgraded.transactionDao().getTransactionByIdForUser(53L, 1L)!!
            assertEquals("P2P_SENT", tx50.linkType)
            assertEquals("FN123456", tx50.linkId)
            assertEquals("P2P_RECEIVED", tx51.linkType)
            assertEquals("FN123456", tx51.linkId)
            assertEquals("BILL_PAYMENT", tx52.linkType)
            assertNull(tx53.linkType)
        } finally {
            upgraded.close()
            dbFile.delete()
        }
    }
}

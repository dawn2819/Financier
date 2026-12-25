package com.financier.app

import android.Manifest
import android.app.Application
import android.content.Context
import android.util.Base64
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.financier.app.common.AuthVault
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.DeviceEnvironmentAdvisor
import com.financier.app.common.SecurityUtils
import com.financier.app.common.SessionManager
import com.financier.app.data.backup.ProfileBackupManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.AppSettingsEntity
import com.financier.app.data.local.entity.FinancialAccountEntity
import com.financier.app.data.local.entity.UserEntity
import com.financier.app.data.news.FinancialNewsManager
import com.financier.app.data.news.NewsUrlPolicy
import com.financier.app.data.remote.RetrofitClient
import com.financier.app.data.repository.AiActionManager
import com.financier.app.data.repository.AiGuardrails
import com.financier.app.data.repository.BudgetAlertManager
import com.financier.app.data.repository.LedgerRepository
import com.financier.app.receiver.SmsReceiver
import com.financier.app.ui.nearby.NearbyPlacesRepository
import com.financier.app.ui.reports.CategorySpending
import com.financier.app.ui.reports.ReportExportHelper
import kotlinx.coroutines.runBlocking
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class P5ReleaseVerificationTest {

    private lateinit var context: Context
    private val stagingKeyBytes = ByteArray(32) { (it + 37).toByte() }

    private val testStagingProtector = object : ProfileBackupManager.StagingProtector {
        override fun wrap(aad: ByteArray, plaintext: ByteArray): Pair<ByteArray, ByteArray> {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(stagingKeyBytes, "AES"))
            cipher.updateAAD(aad)
            return cipher.iv to cipher.doFinal(plaintext)
        }

        override fun unwrap(aad: ByteArray, iv: ByteArray, ciphertext: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(stagingKeyBytes, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            return cipher.doFinal(ciphertext)
        }
    }

    private val testPinProtector = object : AuthVault.PinEnvelopeProtector {
        override fun wrap(userId: Long, plainVerifier: String): String {
            val payload = Base64.encodeToString(plainVerifier.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            return "testv1:$userId:$payload"
        }

        override fun unwrap(userId: Long, wrapped: String): String? {
            val parts = wrapped.split(':')
            if (parts.size != 3 || parts[0] != "testv1" || parts[1].toLongOrNull() != userId) return null
            return String(Base64.decode(parts[2], Base64.NO_WRAP), Charsets.UTF_8)
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ProfileBackupManager.setTestStagingProtector(testStagingProtector)
        AuthVault.setTestProviders(
            prefsProvider = { ctx, prefName ->
                ctx.getSharedPreferences("p5_test_$prefName", Context.MODE_PRIVATE)
            },
            pinProtector = testPinProtector
        )
        cleanAllStores()
    }

    @After
    fun tearDown() {
        cleanAllStores()
        ProfileBackupManager.setTestStagingProtector(null)
        AuthVault.setTestProviders(null, null)
    }

    private fun cleanAllStores() {
        context.noBackupFilesDir.listFiles()?.forEach { it.deleteRecursively() }
        context.getSharedPreferences("p5_test_financier_auth_vault", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("financier_session", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.databaseList().forEach { name ->
            context.getDatabasePath(name).delete()
        }
    }

    private fun resolveSchemaFile(version: Int): File {
        val candidates = listOf(
            File("schemas/com.financier.app.data.local.AppDatabase/$version.json"),
            File("app/schemas/com.financier.app.data.local.AppDatabase/$version.json")
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Missing exported Room schema file for version $version")
    }

    @Test
    fun deviceEnvironmentAdvisor_treatsUnknownDevOptionsAndRootSignalsStrictlyAsAdvisory() {
        val unknownDev = DeviceEnvironmentAdvisor.evaluate(
            developerOptionsEnabled = null,
            buildTags = "release-keys",
            pathExists = { false }
        )
        assertEquals(DeviceEnvironmentAdvisor.AdvisoryLevel.NORMAL, unknownDev.level)
        assertTrue(unknownDev.canContinueLedger)

        val devOnly = DeviceEnvironmentAdvisor.evaluate(
            developerOptionsEnabled = true,
            buildTags = "release-keys",
            pathExists = { false }
        )
        assertEquals(DeviceEnvironmentAdvisor.AdvisoryLevel.DEVELOPER_OPTIONS_ONLY, devOnly.level)
        assertTrue(devOnly.canContinueLedger)

        val rootTestKeys = DeviceEnvironmentAdvisor.evaluate(
            developerOptionsEnabled = false,
            buildTags = "test-keys",
            pathExists = { false }
        )
        assertEquals(DeviceEnvironmentAdvisor.AdvisoryLevel.ROOT_SUSPECTED, rootTestKeys.level)
        assertTrue(rootTestKeys.matchedRootSignals.contains("test-keys"))
        assertTrue(rootTestKeys.canContinueLedger)

        val rootSuBinary = DeviceEnvironmentAdvisor.evaluate(
            developerOptionsEnabled = null,
            buildTags = "release-keys",
            pathExists = { it == "/system/xbin/su" }
        )
        assertEquals(DeviceEnvironmentAdvisor.AdvisoryLevel.ROOT_SUSPECTED, rootSuBinary.level)
        assertTrue(rootSuBinary.matchedRootSignals.contains("/system/xbin/su"))
        assertTrue(rootSuBinary.canContinueLedger)
    }

    @Test
    fun api31To34Guards_httpsTlsEnforced_noLogging_notificationsPermissionChecked() {
        if (!BuildConfig.DEBUG) {
            assertEquals("", BuildConfig.GEMINI_API_KEY)
        }

        val retrofitClientMethod = RetrofitClient::class.java.getDeclaredMethod("getOkHttpClient")
        retrofitClientMethod.isAccessible = true
        val retrofitOkHttp = retrofitClientMethod.invoke(RetrofitClient) as OkHttpClient
        val clients = listOf(
            retrofitOkHttp,
            NearbyPlacesRepository.client,
            FinancialNewsManager.httpClient
        )
        clients.forEach { client ->
            assertTrue(
                "All OkHttp clients must enforce TLS 1.2+ ConnectionSpecs without cleartext",
                client.connectionSpecs.contains(ConnectionSpec.RESTRICTED_TLS) &&
                    !client.connectionSpecs.contains(ConnectionSpec.CLEARTEXT)
            )
            assertTrue(
                "HttpLoggingInterceptor must never be attached",
                client.interceptors.none { it::class.java.name.contains("HttpLoggingInterceptor") } &&
                    client.networkInterceptors.none { it::class.java.name.contains("HttpLoggingInterceptor") }
            )
        }

        assertFalse(NewsUrlPolicy.isAllowedArticleUrl("http://vnexpress.net/kinh-doanh"))
        assertFalse(NewsUrlPolicy.isAllowedArticleUrl("https://evil.example/phish"))
        assertTrue(NewsUrlPolicy.isAllowedArticleUrl("https://vnexpress.net/kinh-doanh-123.html"))
        assertTrue(NewsUrlPolicy.isAllowedArticleUrl("https://dantri.com.vn/kinh-doanh.htm"))

        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApp = Shadows.shadowOf(app)
        shadowApp.denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(SmsReceiver().canPostNotifications(context))
        assertFalse(BudgetAlertManager.canPostNotifications(context))

        shadowApp.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(SmsReceiver().canPostNotifications(context))
        assertTrue(BudgetAlertManager.canPostNotifications(context))
    }

    @Test
    fun migrationDirectV5ToV9_preservesLedgerStripsCardSecretsAndSupportsP4AiDrafts() = runBlocking {
        val dbName = "p5_v5_to_v9.db"
        val dbFile = context.getDatabasePath(dbName)
        if (dbFile.exists()) dbFile.delete()
        val now = 1_764_000_000_000L
        val aliceHash = SecurityUtils.hashLegacySha256("alice_secret_pw")

        val schema5 = JSONObject(resolveSchemaFile(5).readText()).getJSONObject("database")
        val identityHash = schema5.getString("identityHash")
        val entities = schema5.getJSONArray("entities")

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(5) {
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
                        db.execSQL(
                            "INSERT INTO `users` VALUES (1, 'dawn', 'Dawn', '${SecurityUtils.LEGACY_DEMO_DAWN_HASH}', 'admin', '#7046D2', NULL, $now)"
                        )
                        db.execSQL(
                            "INSERT INTO `users` VALUES (2, 'alice', 'Alice', '$aliceHash', 'user', '#E9789A', NULL, $now)"
                        )
                        db.execSQL(
                            "INSERT INTO `financial_accounts` VALUES (10, 2, 'Visa', 'CREDIT_CARD', 5000000.0, 'VND', '#7046D2', 'credit_card', 1, '4111 2222 3333 4444', '12/28', '654321', 0, NULL, $now)"
                        )
                        db.execSQL(
                            "INSERT INTO `transactions` VALUES (100, 2, 10, 250000.0, 'EXPENSE', 'food', 'Pho v5', $now, 0, $now)"
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase.close()
        helper.close()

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
            val dawn = upgraded.userDao().getUserById(1L)!!
            assertTrue("Demo credential must be revoked on release migration", SecurityUtils.isRevokedCredential(dawn.passwordHash))

            val acc = upgraded.financialAccountDao().getAccountByIdForUser(10L, 2L)!!
            assertEquals("4444", acc.cardLast4)

            val txs = upgraded.transactionDao().getAllTransactionsSync(2L)
            assertEquals(1, txs.size)
            assertEquals(250_000.0, txs.single().amount, 0.001)

            // Ensure v9 tables are operational right on the migrated DB
            SessionManager.saveSession(context, 2L, "alice", "Alice", "user", "#E9789A")
            val token = SessionManager.getSessionToken(context)
            val draft = AiActionManager.createNormalizedDraft(
                context = context,
                db = upgraded,
                userId = 2L,
                sessionToken = token,
                proposal = AiGuardrails.ProposedAction(
                    actionType = AiGuardrails.ACTION_ADD_MANUAL_TRANSACTION,
                    txType = "EXPENSE",
                    amount = 45_000.0,
                    category = "food",
                    note = "V9 post-migration coffee"
                ),
                nowMs = now + 5_000L
            )!!
            val confirmed = AiActionManager.confirmDraft(context, upgraded, draft.draftId, 2L, token, now + 6_000L)
            assertTrue(confirmed is AiActionManager.DraftConfirmResult.Executed)
            assertEquals(2, upgraded.transactionDao().getAllTransactionsSync(2L).size)
            assertEquals(1, upgraded.aiActionDao().getAuditLogsForUserSync(2L).size)
        } finally {
            upgraded.close()
            dbFile.delete()
        }
    }

    @Test
    fun endToEndReleaseIntegration_txCsvFormulaGuardAndBackupRestorePreservesLedger() = runBlocking {
        val db = Room.databaseBuilder(
            context,
            AppDatabase::class.java,
            context.getDatabasePath("p5_e2e_integration.db").absolutePath
        ).openHelperFactory(FrameworkSQLiteOpenHelperFactory())
            .allowMainThreadQueries()
            .build()

        try {
            val aliceId = db.userDao().insertUser(
                UserEntity(
                    username = "alice",
                    displayName = "Alice",
                    passwordHash = SecurityUtils.hashPassword("AliceStrongPw#2026")
                )
            )
            CategoryCatalog.ensureDefaultsForUser(db.categoryDao(), aliceId, context)
            val accId = db.financialAccountDao().insertAccount(
                FinancialAccountEntity(userId = aliceId, name = "Main Wallet", currency = "VND", initialBalance = 3_000_000.0)
            )
            db.settingsDao().insertSettings(
                AppSettingsEntity(userId = aliceId, currency = "VND", selectedAccountId = accId)
            )

            SessionManager.saveSession(context, aliceId, "alice", "Alice", "user", "#7046D2")
            SessionManager.saveGeminiApiKey(context, "AIzaSyAlicePersonalSecretKey123456")
            AuthVault.saveAppPin(context, aliceId, "194827")

            val foodCat = db.categoryDao().getCategoryByCodeForUser(aliceId, "EXPENSE", "food")!!
            val saved = LedgerRepository.saveManualTransactionWithOutcome(
                db = db,
                userId = aliceId,
                accountId = accId,
                amount = 150_000.0,
                type = "EXPENSE",
                category = foodCat.code,
                note = "Team lunch",
                dateMs = 1_764_100_000_000L,
                categoryId = foodCat.id
            )
            assertTrue(saved is LedgerRepository.ManualTxOutcome.Saved)

            // Verify F08 CSV formula injection neutrality
            val csvOut = ByteArrayOutputStream()
            ReportExportHelper.exportToCsv(
                outputStream = csvOut,
                filterText = "=HYPERLINK(\"http://evil\")",
                currency = "VND",
                totalIncome = 0.0,
                totalExpense = 150_000.0,
                categories = listOf(
                    CategorySpending("food", "=CMD|'/C calc'!A0", "#E9789A", 150_000.0, 100.0f, foodCat.id)
                )
            )
            val csvText = csvOut.toString("UTF-8")
            assertTrue(csvText.contains("\"'=CMD|'/C calc'!A0\""))
            assertTrue(csvText.contains("\"'=HYPERLINK("))

            // Export encrypted backup & restore into fresh profile excluding PIN and BYOK key
            val backupBytes = ByteArrayOutputStream()
            val summary = ProfileBackupManager.exportProfileBackup(
                db = db,
                userId = aliceId,
                outputStream = backupBytes,
                recoveryPassword = "Recovery-Passphrase-9876",
                kdfIterations = ProfileBackupManager.MIN_KDF_ITERATIONS
            )
            assertEquals(1, summary.transactionCount)

            val staged = ProfileBackupManager.stageBackupFromStream(
                context = context,
                inputStream = ByteArrayInputStream(backupBytes.toByteArray()),
                recoveryPassword = "Recovery-Passphrase-9876"
            )
            val commit = ProfileBackupManager.commitStagedRestore(
                context = context,
                db = db,
                stagingId = staged.stagingId,
                targetUsername = "alice_restored",
                newAccountPassword = "RestoredStrongPw#2026"
            )
            val restoredUser = db.userDao().getUserByUsername("alice_restored")!!
            assertNotEquals(aliceId, restoredUser.id)
            assertEquals(1, commit.importedTransactions)
            assertEquals(150_000.0, db.transactionDao().getAllTransactionsSync(restoredUser.id).single().amount, 0.001)
            assertFalse(AuthVault.hasAppPin(context, restoredUser.id))
            assertEquals("", AuthVault.getGeminiApiKey(context, restoredUser.id))
        } finally {
            db.close()
        }
    }
}

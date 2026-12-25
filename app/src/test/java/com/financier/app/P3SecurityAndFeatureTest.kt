package com.financier.app

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.DateFormatter
import com.financier.app.common.SecurityUtils
import com.financier.app.data.backup.BackupException
import com.financier.app.data.backup.ProfileBackupManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.AppSettingsEntity
import com.financier.app.data.local.entity.BankSmsLogEntity
import com.financier.app.data.local.entity.FinancialAccountEntity
import com.financier.app.data.local.entity.P2pTransferEntity
import com.financier.app.data.local.entity.TransactionEntity
import com.financier.app.data.local.entity.UserEntity
import com.financier.app.data.repository.BudgetAlertManager
import com.financier.app.data.repository.LedgerRepository
import com.financier.app.data.repository.TransactionFilter
import com.financier.app.data.repository.TransactionFilterCriteria
import com.financier.app.data.repository.TransactionPeriod
import com.financier.app.ui.profile.ManageAccountsViewModel
import com.financier.app.ui.reports.CategorySpending
import com.financier.app.ui.reports.ReportExportHelper
import com.financier.app.ui.reports.ReportsViewModel
import com.financier.app.ui.reports.TimeFilter
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.TimeZone
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class P3SecurityAndFeatureTest {

    private lateinit var context: Context
    private val stagingKeyBytes = ByteArray(32) { (it + 19).toByte() }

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

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ProfileBackupManager.setTestStagingProtector(testStagingProtector)
        cleanTempFiles()
    }

    @After
    fun tearDown() {
        cleanTempFiles()
        ProfileBackupManager.setTestStagingProtector(null)
    }

    private fun cleanTempFiles() {
        context.noBackupFilesDir.listFiles()?.forEach { it.deleteRecursively() }
        context.databaseList().forEach { name ->
            context.getDatabasePath(name).delete()
        }
    }

    private fun openTestDb(name: String): AppDatabase {
        return Room.databaseBuilder(context, AppDatabase::class.java, context.getDatabasePath(name).absolutePath)
            .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
            .allowMainThreadQueries()
            .build()
    }

    @Test
    fun dateBoundariesAndFilterEngine_alignCalendarListAndReportsAcrossTimezoneEdges() = runBlocking {
        val db = openTestDb("p3_dates_filter.db")
        try {
            val tzVn = TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
            val userId = db.userDao().insertUser(UserEntity(username = "alice", displayName = "Alice", passwordHash = "h"))
            CategoryCatalog.ensureDefaultsForUser(db.categoryDao(), userId, context)
            val cashId = db.financialAccountDao().insertAccount(
                FinancialAccountEntity(userId = userId, name = "Ví chính", currency = "VND", initialBalance = 1_000_000.0)
            )
            val usdId = db.financialAccountDao().insertAccount(
                FinancialAccountEntity(userId = userId, name = "USD Savings", currency = "USD", initialBalance = 100.0)
            )

            // 2026-11-01 00:30:00+07:00 == 2026-10-31 17:30:00 UTC
            val novRange = DateFormatter.monthRange(11, 2026, tzVn)
            val nov1Early = novRange.startInclusiveMs + 30 * 60_000L
            // End boundary is exclusive (2026-12-01 00:00:00+07:00 belongs to December, NOT November!)
            val dec1Exact = novRange.endExclusiveMs
            val nov30Late = dec1Exact - 1L

            assertTrue(novRange.contains(nov1Early))
            assertTrue(novRange.contains(nov30Late))
            assertFalse("End bound must be exclusive", novRange.contains(dec1Exact))
            assertTrue(DateFormatter.isSameLocalDay(nov1Early, nov1Early + 22 * 3600_000L, tzVn))
            assertFalse(DateFormatter.isSameLocalDay(nov1Early, nov1Early + 24 * 3600_000L, tzVn))

            val customFood = db.categoryDao().getCategoryByCodeForUser(userId, "EXPENSE", "food")!!
            val customSalary = db.categoryDao().getCategoryByCodeForUser(userId, "INCOME", "salary")!!

            val r1 = LedgerRepository.saveManualTransactionWithOutcome(
                db, userId, cashId, 80_000.0, "EXPENSE", customFood.code, "Phở sáng 1/11",
                nov1Early, categoryId = customFood.id
            )
            val r2 = LedgerRepository.saveManualTransactionWithOutcome(
                db, userId, usdId, 50.0, "INCOME", customSalary.code, "Bonus cuối tháng",
                nov30Late, categoryId = customSalary.id
            )
            val r3 = LedgerRepository.saveManualTransactionWithOutcome(
                db, userId, cashId, 120_000.0, "EXPENSE", customFood.code, "Ăn khuya 1/12",
                dec1Exact, categoryId = customFood.id
            )
            assertTrue(r1 is LedgerRepository.ManualTxOutcome.Saved)
            assertTrue(r2 is LedgerRepository.ManualTxOutcome.Saved)
            assertTrue(r3 is LedgerRepository.ManualTxOutcome.Saved)

            // Room DAO range queries must exclude dec1Exact and keep nov1Early in November
            val novDaoList = db.transactionDao().getTransactionsInRangeSync(userId, novRange.startInclusiveMs, novRange.endExclusiveMs)
            assertEquals(2, novDaoList.size)
            assertEquals(80_000.0, db.transactionDao().getTotalExpenseRange(userId, novRange.startInclusiveMs, novRange.endExclusiveMs), 0.001)

            // Calendar filter for 2026-11-01 + category Food + cash account matches exact transaction
            val allCats = db.categoryDao().getCategoriesForUserSync(userId)
            val allTxs = db.transactionDao().getAllTransactionsSync(userId)
            val filtered = TransactionFilter.filter(
                transactions = allTxs,
                criteria = TransactionFilterCriteria(
                    query = "phở",
                    accountId = cashId,
                    categoryId = customFood.id,
                    categoryCode = customFood.code,
                    categoryType = customFood.type,
                    period = TransactionPeriod.SELECTED_DAY,
                    selectedDay = Triple(2026, 11, 1),
                    timeZone = tzVn
                ),
                categoriesById = allCats.associateBy { it.id },
                categoriesByTypeAndCode = CategoryCatalog.indexByTypeAndCode(allCats),
                context = context
            )
            assertEquals(1, filtered.size)
            assertEquals("Phở sáng 1/11", filtered.first().note)

            // Reports WEEK range must strictly equal Dashboard rolling 7-day range
            val anchor = DateFormatter.dayRange(2026, 11, 15, tzVn).startInclusiveMs + 14 * 3600_000L
            assertEquals(
                DateFormatter.rollingDaysRange(7, anchor, tzVn),
                ReportsViewModel.resolveFilterRange(TimeFilter.WEEK, anchor, tzVn)
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun dynamicCategories_supportIncomeExpenseRenameArchiveAndOptimisticLock() = runBlocking {
        val db = openTestDb("p3_categories.db")
        try {
            val aliceId = db.userDao().insertUser(UserEntity(username = "alice", displayName = "Alice", passwordHash = "h"))
            val bobId = db.userDao().insertUser(UserEntity(username = "bob", displayName = "Bob", passwordHash = "h"))
            CategoryCatalog.ensureDefaultsForUser(db.categoryDao(), aliceId, context)
            CategoryCatalog.ensureDefaultsForUser(db.categoryDao(), bobId, context)

            val aliceCash = db.financialAccountDao().insertAccount(FinancialAccountEntity(userId = aliceId, name = "Ví", currency = "VND"))

            // Create custom INCOME and EXPENSE categories
            val sideHustle = (LedgerRepository.createCategory(db, aliceId, "Thưởng dự án", "INCOME", "income", "#188B76")
                as LedgerRepository.CategoryOpResult.Success).category
            val coffee = (LedgerRepository.createCategory(db, aliceId, "Cà phê", "EXPENSE", "food", "#E9789A")
                as LedgerRepository.CategoryOpResult.Success).category

            // Save INCOME tx -> preserves custom INCOME category ID instead of overwriting to "income"
            val incRes = LedgerRepository.saveManualTransactionWithOutcome(
                db, aliceId, aliceCash, 2_500_000.0, "INCOME", sideHustle.code, "Project A",
                System.currentTimeMillis(), categoryId = sideHustle.id
            ) as LedgerRepository.ManualTxOutcome.Saved

            val savedInc = db.transactionDao().getTransactionByIdForUser(incRes.transactionId, aliceId)!!
            assertEquals(sideHustle.id, savedInc.categoryId)
            assertEquals(sideHustle.code, savedInc.category)

            val expRes = LedgerRepository.saveManualTransactionWithOutcome(
                db, aliceId, aliceCash, 55_000.0, "EXPENSE", coffee.code, "Highlands",
                System.currentTimeMillis(), categoryId = coffee.id
            ) as LedgerRepository.ManualTxOutcome.Saved

            // Optimistic version check blocks stale edit & updates version on valid edit
            val staleConflict = LedgerRepository.saveManualTransactionWithOutcome(
                db, aliceId, aliceCash, 60_000.0, "EXPENSE", coffee.code, "Stale",
                System.currentTimeMillis(), existingTransactionId = expRes.transactionId,
                categoryId = coffee.id, expectedVersion = 99
            )
            assertTrue(staleConflict is LedgerRepository.ManualTxOutcome.VersionConflict)

            val validEdit = LedgerRepository.saveManualTransactionWithOutcome(
                db, aliceId, aliceCash, 65_000.0, "EXPENSE", coffee.code, "Highlands updated",
                System.currentTimeMillis(), existingTransactionId = expRes.transactionId,
                categoryId = coffee.id, expectedVersion = 1
            )
            assertTrue(validEdit is LedgerRepository.ManualTxOutcome.Saved)
            assertEquals(2, db.transactionDao().getTransactionByIdForUser(expRes.transactionId, aliceId)!!.version)

            // Renaming & archiving a used category cannot be deleted, stays isolated to Alice, & preserves history
            assertTrue(LedgerRepository.deleteUnusedCategory(db, aliceId, coffee.id) is LedgerRepository.CategoryOpResult.InUseArchiveOnly)
            val renamed = (LedgerRepository.renameOrUpdateCategory(db, aliceId, coffee.id, "Đồ uống sáng")
                as LedgerRepository.CategoryOpResult.Success).category
            LedgerRepository.setCategoryArchived(db, aliceId, renamed.id, true)

            assertFalse(db.categoryDao().getActiveCategoriesByTypeSync(aliceId, "EXPENSE").any { it.id == coffee.id })
            val bobExpenseCats = db.categoryDao().getCategoriesForUserSync(bobId)
            assertFalse("Alice custom category must not leak to Bob", bobExpenseCats.any { it.code == coffee.code })

            // Search by new renamed category name still matches historical transaction!
            val updatedCats = db.categoryDao().getCategoriesForUserSync(aliceId)
            val found = TransactionFilter.filter(
                transactions = db.transactionDao().getAllTransactionsSync(aliceId),
                criteria = TransactionFilterCriteria(query = "đồ uống sáng", categoryId = coffee.id, categoryCode = coffee.code, categoryType = "EXPENSE"),
                categoriesById = updatedCats.associateBy { it.id },
                categoriesByTypeAndCode = CategoryCatalog.indexByTypeAndCode(updatedCats),
                context = context
            )
            assertEquals(1, found.size)
            assertEquals(65_000.0, found.first().amount, 0.001)
        } finally {
            db.close()
        }
    }

    @Test
    fun budgetAlerts_compareRawDecimalsTriggerHighestThresholdOncePerPeriodAndHandleJumps() = runBlocking {
        val db = openTestDb("p3_budget_alerts.db")
        try {
            val uid = db.userDao().insertUser(UserEntity(username = "alice", displayName = "Alice", passwordHash = "h"))
            CategoryCatalog.ensureDefaultsForUser(db.categoryDao(), uid, context)
            val cashId = db.financialAccountDao().insertAccount(FinancialAccountEntity(userId = uid, name = "Ví", currency = "VND"))
            db.settingsDao().insertSettings(AppSettingsEntity(userId = uid, currency = "VND"))

            val foodCat = db.categoryDao().getCategoryByCodeForUser(uid, "EXPENSE", "food")!!
            val shopCat = db.categoryDao().getCategoryByCodeForUser(uid, "EXPENSE", "shopping")!!
            val novDateMs = DateFormatter.dayRange(2026, 11, 10).startInclusiveMs + 10_000L

            LedgerRepository.saveOrUpdateBudget(db, uid, foodCat.code, foodCat.id, 1_000_000.0, 11, 2026)
            val foodBudget = db.budgetDao().getBudgetsByMonthSync(uid, 11, 2026).first { it.categoryId == foodCat.id }

            // 799,999 VND = 79.9999% (< 80%) -> MUST NOT round up and trigger 80% early warning!
            val under80 = LedgerRepository.saveManualTransactionWithOutcome(
                db, uid, cashId, 799_999.0, "EXPENSE", foodCat.code, "Just below 80%",
                novDateMs, categoryId = foodCat.id
            ) as LedgerRepository.ManualTxOutcome.Saved
            assertTrue("79.9999% must not cross 80%", under80.alerts.isEmpty())

            // +1 VND brings total to exact 800,000 VND (80%) -> triggers 80% alert ONCE
            val hit80 = LedgerRepository.saveManualTransactionWithOutcome(
                db, uid, cashId, 1.0, "EXPENSE", foodCat.code, "Hit 80%",
                novDateMs + 1000L, categoryId = foodCat.id
            ) as LedgerRepository.ManualTxOutcome.Saved
            assertEquals(1, hit80.alerts.size)
            assertEquals(80, hit80.alerts.first().thresholdPercent)

            // Another +50,000 VND (85%) -> does NOT repeat 80% alert
            val stay85 = LedgerRepository.saveManualTransactionWithOutcome(
                db, uid, cashId, 50_000.0, "EXPENSE", foodCat.code, "85%",
                novDateMs + 2000L, categoryId = foodCat.id
            ) as LedgerRepository.ManualTxOutcome.Saved
            assertTrue(stay85.alerts.isEmpty())

            // Exceed 100% -> triggers 100% ONCE with exact overage
            val hit105 = LedgerRepository.saveManualTransactionWithOutcome(
                db, uid, cashId, 200_000.0, "EXPENSE", foodCat.code, "Over",
                novDateMs + 3000L, categoryId = foodCat.id
            ) as LedgerRepository.ManualTxOutcome.Saved
            assertEquals(1, hit105.alerts.size)
            assertEquals(100, hit105.alerts.first().thresholdPercent)
            assertEquals(50_000.0, hit105.alerts.first().overageAmount, 0.001)

            // Even after deleting and re-spending in same period/budget, thresholds remain capped once per period
            val secondOver = LedgerRepository.saveManualTransactionWithOutcome(
                db, uid, cashId, 10_000.0, "EXPENSE", foodCat.code, "Still over",
                novDateMs + 4000L, categoryId = foodCat.id
            ) as LedgerRepository.ManualTxOutcome.Saved
            assertTrue(secondOver.alerts.isEmpty())
            assertEquals(2, db.budgetAlertDao().getAlertsForBudgetPeriodSync(uid, foodBudget.id, "2026-11").size)

            // Single transaction jumping from 0% straight to 120% marks BOTH 80 & 100 in DB and emits ONLY 100% alert
            LedgerRepository.saveOrUpdateBudget(db, uid, shopCat.code, shopCat.id, 1_000_000.0, 11, 2026)
            val shopBudget = db.budgetDao().getBudgetsByMonthSync(uid, 11, 2026).first { it.categoryId == shopCat.id }
            val jump = LedgerRepository.saveManualTransactionWithOutcome(
                db, uid, cashId, 1_200_000.0, "EXPENSE", shopCat.code, "Big laptop spend",
                novDateMs, categoryId = shopCat.id
            ) as LedgerRepository.ManualTxOutcome.Saved
            assertEquals(1, jump.alerts.size)
            assertEquals(100, jump.alerts.first().thresholdPercent)
            assertEquals(200_000.0, jump.alerts.first().overageAmount, 0.001)
            val recordedThresholds = db.budgetAlertDao().getAlertsForBudgetPeriodSync(uid, shopBudget.id, "2026-11")
                .map { it.thresholdPercent }
                .sorted()
            assertEquals(listOf(80, 100), recordedThresholds)
        } finally {
            db.close()
        }
    }

    @Test
    fun encryptedBackupAndRestore_roundTripsExactProfileDetectsTamperAndExcludesSecrets() = runBlocking {
        val sourceDb = openTestDb("p3_backup_src.db")
        val destDb = openTestDb("p3_backup_dst.db")
        try {
            val secretPasswordHash = SecurityUtils.hashPassword("OriginalProfilePw#2026")
            val aliceId = sourceDb.userDao().insertUser(
                UserEntity(username = "alice", displayName = "Alice Nguyen", passwordHash = secretPasswordHash, role = "admin")
            )
            val bobId = sourceDb.userDao().insertUser(
                UserEntity(username = "bob", displayName = "Bob Private", passwordHash = "BOB_SECRET_HASH", role = "user")
            )
            CategoryCatalog.ensureDefaultsForUser(sourceDb.categoryDao(), aliceId, context)
            val aliceVnd = sourceDb.financialAccountDao().insertAccount(
                FinancialAccountEntity(userId = aliceId, name = "VCB", accountType = "BANK", initialBalance = 2_000_000.0, currency = "VND", cardLast4 = "8899", isLinked = true)
            )
            val aliceUsd = sourceDb.financialAccountDao().insertAccount(
                FinancialAccountEntity(userId = aliceId, name = "USD Cash", accountType = "CASH", initialBalance = 100.0, currency = "USD")
            )
            // Bob has private ledger data that must never enter Alice's backup
            val bobAcc = sourceDb.financialAccountDao().insertAccount(FinancialAccountEntity(userId = bobId, name = "Bob Secret", currency = "VND", initialBalance = 9_999_999.0))
            sourceDb.transactionDao().insertTransaction(
                TransactionEntity(userId = bobId, accountId = bobAcc, amount = 777_777.0, type = "EXPENSE", category = "food", note = "BOB_PRIVATE_NOTE")
            )
            // Raw SMS log must never be exported
            sourceDb.bankSmsLogDao().insertLog(
                BankSmsLogEntity(userId = aliceId, smsBody = "RAW_OTP_OR_SMS_SECRET_1234", sender = "VCB", timestamp = 1_760_000_000_000L, transactionId = 0L, dedupKey = "k1")
            )

            sourceDb.settingsDao().insertSettings(AppSettingsEntity(userId = aliceId, language = "vi", currency = "VND", biometricEnabled = true, selectedAccountId = aliceVnd))
            val customCat = (LedgerRepository.createCategory(sourceDb, aliceId, "Học phí AI", "EXPENSE", "education", "#42AEB8")
                as LedgerRepository.CategoryOpResult.Success).category
            LedgerRepository.renameOrUpdateCategory(sourceDb, aliceId, customCat.id, "Học phí LLM")
            LedgerRepository.setCategoryArchived(sourceDb, aliceId, customCat.id, true)

            val novMs = DateFormatter.dayRange(2026, 11, 12).startInclusiveMs + 5000L
            LedgerRepository.saveManualTransactionWithOutcome(sourceDb, aliceId, aliceVnd, 350_000.0, "EXPENSE", customCat.code, "Course fee", novMs, categoryId = customCat.id)
            LedgerRepository.saveManualTransactionWithOutcome(sourceDb, aliceId, aliceUsd, 25.50, "INCOME", "salary", "Part-time USD", novMs)
            LedgerRepository.saveOrUpdateBudget(sourceDb, aliceId, customCat.code, customCat.id, 400_000.0, 11, 2026)

            val baos = ByteArrayOutputStream()
            val recoveryPass = "RecoverySecret#2026!"
            val exportSummary = ProfileBackupManager.exportProfileBackup(
                db = sourceDb,
                userId = aliceId,
                outputStream = baos,
                recoveryPassword = recoveryPass,
                kdfIterations = 120_000
            )
            assertEquals("alice", exportSummary.username)
            assertEquals(2, exportSummary.transactionCount)

            val backupBytes = baos.toByteArray()
            val backupAscii = String(backupBytes, StandardCharsets.ISO_8859_1)
            assertFalse("Password hash must not be exported", backupAscii.contains(secretPasswordHash))
            assertFalse("Raw SMS must not be exported", backupAscii.contains("RAW_OTP_OR_SMS_SECRET_1234"))
            assertFalse("Other user data must not leak", backupAscii.contains("BOB_PRIVATE_NOTE"))

            // Wrong password fails closed
            var wrongPwThrew = false
            try {
                ProfileBackupManager.stageBackupFromStream(context, ByteArrayInputStream(backupBytes), "WrongRecovery#1")
            } catch (_: BackupException) {
                wrongPwThrew = true
            }
            assertTrue(wrongPwThrew)

            // 1-bit tamper in ciphertext fails GCM tag verification
            val tampered = backupBytes.copyOf()
            tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
            var tamperThrew = false
            try {
                ProfileBackupManager.stageBackupFromStream(context, ByteArrayInputStream(tampered), recoveryPass)
            } catch (_: BackupException) {
                tamperThrew = true
            }
            assertTrue(tamperThrew)

            // 1-byte tamper in header (AAD) also fails GCM authentication tag
            val headerLen = ByteBuffer.wrap(backupBytes, 6, 4).int
            val headerTampered = backupBytes.copyOf()
            val flipIndex = 10 + (headerLen / 2)
            val origByte = headerTampered[flipIndex].toInt()
            headerTampered[flipIndex] = if (origByte == ' '.code) '_'.code.toByte() else ' '.code.toByte()
            var headerTamperThrew = false
            try {
                ProfileBackupManager.stageBackupFromStream(context, ByteArrayInputStream(headerTampered), recoveryPass)
            } catch (_: BackupException) {
                headerTamperThrew = true
            }
            assertTrue(headerTamperThrew)

            // Valid staging verifies integrity, totals, and creates encrypted staging file
            val preview = ProfileBackupManager.stageBackupFromStream(context, ByteArrayInputStream(backupBytes), recoveryPass)
            assertEquals("alice", preview.originalUsername)
            assertEquals(2, preview.accountCount)
            assertEquals(2, preview.transactionCount)
            assertEquals(1, preview.budgetCount)
            assertEquals(BigDecimal("1650000"), preview.totalsByCurrency["VND"])
            assertEquals(BigDecimal("125.50"), preview.totalsByCurrency["USD"])

            // Restoring into destination DB commits atomically with fresh local user password, role="user", biometric=false
            val existingCountBefore = destDb.userDao().getUserCount()
            assertEquals(0, existingCountBefore)
            val restored = ProfileBackupManager.commitStagedRestore(
                context = context,
                db = destDb,
                stagingId = preview.stagingId,
                targetUsername = "alice",
                newAccountPassword = "NewDevicePassword#99"
            )
            assertEquals(2, restored.importedAccounts)
            assertEquals(2, restored.importedTransactions)
            assertEquals(1, restored.importedBudgets)

            val restoredUser = destDb.userDao().getUserById(restored.newUserId)!!
            assertEquals("user", restoredUser.role)
            assertTrue(SecurityUtils.verifyPassword("NewDevicePassword#99", restoredUser.passwordHash))
            assertFalse(destDb.settingsDao().getSettingsByUser(restored.newUserId)!!.biometricEnabled)

            val restoredCats = destDb.categoryDao().getCategoriesForUserSync(restored.newUserId)
            val restoredCustomCat = restoredCats.first { it.name == "Học phí LLM" }
            assertTrue(restoredCustomCat.isArchived)

            val restoredTxs = destDb.transactionDao().getAllTransactionsSync(restored.newUserId)
            assertEquals(2, restoredTxs.size)
            assertTrue(restoredTxs.any { it.categoryId == restoredCustomCat.id && it.amount == 350_000.0 })

            val restoredBudgets = destDb.budgetDao().getBudgetsByMonthSync(restored.newUserId, 11, 2026)
            assertEquals(1, restoredBudgets.size)
            assertEquals(restoredCustomCat.id, restoredBudgets.first().categoryId)

            // Importing again with colliding username rejects cleanly without overwriting restored profile
            val preview2 = ProfileBackupManager.stageBackupFromStream(context, ByteArrayInputStream(backupBytes), recoveryPass)
            var collisionThrew = false
            try {
                ProfileBackupManager.commitStagedRestore(context, destDb, preview2.stagingId, "alice", "AnotherPw#99")
            } catch (_: BackupException) {
                collisionThrew = true
            }
            assertTrue(collisionThrew)
            ProfileBackupManager.discardStagedBackup(context, preview2.stagingId)
            assertEquals(2, destDb.transactionDao().getAllTransactionsSync(restored.newUserId).size)
        } finally {
            sourceDb.close()
            destDb.close()
        }
    }

    @Test
    fun csvExport_neutralizesFormulaInjectionInCustomCategoryAndFilterCells() {
        val baos = ByteArrayOutputStream()
        ReportExportHelper.exportToCsv(
            outputStream = baos,
            filterText = "=HYPERLINK(\"http://evil\",\"Click\")",
            currency = "VND",
            totalIncome = 500_000.0,
            totalExpense = 120_000.0,
            categories = listOf(
                CategorySpending("c1", "+cmd|' /C calc'!A0", "#7046D2", 70_000.0, 58.3f),
                CategorySpending("c2", "-1+1", "#659CEB", 30_000.0, 25.0f),
                CategorySpending("c3", "@SUM(1+1)", "#E9789A", 20_000.0, 16.7f),
                CategorySpending("c4", "\t=2+2", "#42AEB8", 0.0, 0.0f)
            )
        )
        val csv = baos.toString("UTF-8")
        assertTrue(csv.contains("\"'=HYPERLINK("))
        assertTrue(csv.contains("\"'+cmd|"))
        assertTrue(csv.contains("\"'-1+1\""))
        assertTrue(csv.contains("\"'@SUM(1+1)\""))
        assertTrue(csv.contains("\"'\t=2+2\""))
    }

    @Test
    fun lockedBudgetCurrencyAndLinkedTransactions_enforceCurrencyConversionAndImmutability() = runBlocking {
        val db = openTestDb("p3_v10_currency_links.db")
        try {
            val uid = db.userDao().insertUser(UserEntity(username = "alice", displayName = "Alice", passwordHash = "h"))
            CategoryCatalog.ensureDefaultsForUser(db.categoryDao(), uid, context)
            val vndAccId = db.financialAccountDao().insertAccount(
                FinancialAccountEntity(userId = uid, name = "VND Wallet", currency = "VND", initialBalance = 10_000_000.0)
            )
            val settings = AppSettingsEntity(userId = uid, currency = "VND", selectedAccountId = vndAccId)
            db.settingsDao().insertSettings(settings)

            val foodCat = db.categoryDao().getCategoryByCodeForUser(uid, "EXPENSE", "food")!!
            val novDateMs = DateFormatter.dayRange(2026, 11, 15).startInclusiveMs + 5_000L

            // Budget created under VND locks currency="VND"
            LedgerRepository.saveOrUpdateBudget(db, uid, foodCat.code, foodCat.id, 2_500_000.0, 11, 2026)
            var budget = db.budgetDao().getBudgetsByMonthSync(uid, 11, 2026).single()
            assertEquals("VND", budget.currency)

            // Switch user display currency to USD -> alerts convert 2,500,000 VND to 100.00 USD (NOT 2,500,000 USD)
            db.settingsDao().updateSettings(settings.copy(currency = "USD"))

            // Spend 2,000,000 VND = $80.00 USD (80% of $100 USD limit) -> triggers 80% early warning!
            val hit80 = LedgerRepository.saveManualTransactionWithOutcome(
                db, uid, vndAccId, 2_000_000.0, "EXPENSE", foodCat.code, "Dinner",
                novDateMs, categoryId = foodCat.id
            ) as LedgerRepository.ManualTxOutcome.Saved
            assertEquals(1, hit80.alerts.size)
            assertEquals(80, hit80.alerts.single().thresholdPercent)
            assertEquals(100.0, hit80.alerts.single().limitAmount, 0.01)

            // Updating budget while viewing USD keeps locked budget.currency == "VND" and converts limit cleanly
            LedgerRepository.saveOrUpdateBudget(db, uid, foodCat.code, foodCat.id, 120.0, 11, 2026)
            budget = db.budgetDao().getBudgetsByMonthSync(uid, 11, 2026).single()
            assertEquals("VND", budget.currency)
            assertEquals(3_000_000.0, budget.limitAmount, 0.01)

            // Bill payment creates linked BILL_PAYMENT tx that cannot be edited or deleted via manual routes
            val billRes = LedgerRepository.executeBillPayment(
                db = db,
                payerUserId = uid,
                payerUsername = "alice",
                preferredAccountId = vndAccId,
                title = "Tiền điện EVN",
                category = "bills",
                code = "EVN998877",
                amount = 200_000.0,
                invoice = null,
                timestampMs = novDateMs + 1_000L
            )
            assertTrue(billRes is LedgerRepository.BillPayResult.Success)
            val billTx = db.transactionDao().getAllTransactionsSync(uid)
                .first { it.linkType == LedgerRepository.LINK_BILL_PAYMENT }
            assertEquals("EVN998877", billTx.linkId)

            val editRes = LedgerRepository.saveManualTransactionWithOutcome(
                db, uid, vndAccId, 100_000.0, "EXPENSE", "bills", "Tamper bill",
                novDateMs + 2_000L, existingTransactionId = billTx.id
            )
            assertTrue(editRes is LedgerRepository.ManualTxOutcome.ImmutableLinkedTransaction)

            val deleteRes = LedgerRepository.deleteOrReverseTransaction(db, uid, billTx.id)
            assertTrue(deleteRes is LedgerRepository.DeleteTxOutcome.NotAllowedOrAlreadyReversed)
        } finally {
            db.close()
        }
    }

    @Test
    fun manageAccounts_softArchivesTxAndP2pReferencedAccountsWithoutCascadeOrphan() = runBlocking {
        val db = openTestDb("p3_archive_accounts.db")
        try {
            val aliceId = db.userDao().insertUser(UserEntity(username = "alice", displayName = "Alice", passwordHash = "h"))
            val bobId = db.userDao().insertUser(UserEntity(username = "bob", displayName = "Bob", passwordHash = "h"))

            val emptyAccId = db.financialAccountDao().insertAccount(
                FinancialAccountEntity(userId = aliceId, name = "Empty Wallet", accountType = "CASH", currency = "VND")
            )
            val txAccId = db.financialAccountDao().insertAccount(
                FinancialAccountEntity(userId = aliceId, name = "Daily Bank", accountType = "BANK", currency = "USD", isLinked = true, cardLast4 = "4321")
            )
            val p2pAccId = db.financialAccountDao().insertAccount(
                FinancialAccountEntity(userId = aliceId, name = "P2P Vault", accountType = "BANK", currency = "VND", isLinked = true, cardLast4 = "9999")
            )
            val bobAccId = db.financialAccountDao().insertAccount(
                FinancialAccountEntity(userId = bobId, name = "Bob Bank", accountType = "BANK", currency = "VND")
            )

            db.settingsDao().insertSettings(AppSettingsEntity(userId = aliceId, currency = "VND", selectedAccountId = p2pAccId))
            val senderTxId = db.transactionDao().insertTransaction(
                TransactionEntity(userId = aliceId, accountId = txAccId, amount = 25.0, type = "EXPENSE", category = "food", note = "Lunch", dateMs = 1_760_000_000_000L)
            )
            val recipientTxId = db.transactionDao().insertTransaction(
                TransactionEntity(userId = bobId, accountId = bobAccId, amount = 100_000.0, type = "INCOME", category = "transfer", note = "From Alice", dateMs = 1_760_000_001_000L)
            )
            db.p2pTransferDao().insertTransfer(
                P2pTransferEntity(
                    clientRequestId = "req-archive-check-1",
                    senderUserId = aliceId,
                    recipientUserId = bobId,
                    senderAccountId = p2pAccId,
                    recipientAccountId = bobAccId,
                    currency = "VND",
                    amount = 100_000.0,
                    note = "Split",
                    txCode = "P2P-ARCH1",
                    senderTxId = senderTxId,
                    recipientTxId = recipientTxId
                )
            )

            // Unreferenced account is hard-deleted
            val deleted = ManageAccountsViewModel.removeOrArchiveAccount(db, aliceId, emptyAccId)
            assertEquals(ManageAccountsViewModel.AccountRemoveOutcome.DELETED, deleted)
            assertNull(db.financialAccountDao().getAccountByIdForUser(emptyAccId, aliceId))

            // Account with transactions is archived instead of cascaded
            val archivedTxAcc = ManageAccountsViewModel.removeOrArchiveAccount(db, aliceId, txAccId)
            assertEquals(ManageAccountsViewModel.AccountRemoveOutcome.ARCHIVED, archivedTxAcc)
            assertEquals(1, db.transactionDao().countTransactionsForAccount(aliceId, txAccId))

            // Account referenced only in p2p_transfers is also archived (preserving P2P history & resetting selectedAccountId)
            val archivedP2pAcc = ManageAccountsViewModel.removeOrArchiveAccount(db, aliceId, p2pAccId)
            assertEquals(ManageAccountsViewModel.AccountRemoveOutcome.ARCHIVED, archivedP2pAcc)
            assertEquals(1, db.p2pTransferDao().countTransfersForAccount(p2pAccId))
            assertEquals(-1L, db.settingsDao().getSettingsByUser(aliceId)!!.selectedAccountId)

            val activeIds = db.financialAccountDao().getAccountsByUserSync(aliceId).map { it.id }
            assertTrue(activeIds.isEmpty())
            val allIncludingArchived = db.financialAccountDao().getAllAccountsIncludingArchivedSync(aliceId)
            assertEquals(listOf(txAccId, p2pAccId), allIncludingArchived.map { it.id })
            assertTrue(allIncludingArchived.all { !it.isActive && !it.isLinked })
        } finally {
            db.close()
        }
    }
}

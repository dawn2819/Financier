package com.financier.app

import android.content.Context
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.paging.AsyncPagingDataDiffer
import androidx.paging.PagingSource
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListUpdateCallback
import androidx.room.InvalidationTracker
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.CategoryEntity
import com.financier.app.data.local.entity.FinancialAccountEntity
import com.financier.app.data.local.entity.TransactionEntity
import com.financier.app.data.local.entity.UserEntity
import com.financier.app.data.repository.TransactionFilter
import com.financier.app.data.repository.TransactionFilterCriteria
import com.financier.app.data.repository.TransactionPeriod
import com.financier.app.ui.transactions.TransactionsViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TransactionPagingFilterTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private var userId: Long = 0L
    private var cashAccountId: Long = 0L
    private var bankAccountId: Long = 0L
    private var foodCategoryId: Long = 0L
    private lateinit var categories: List<CategoryEntity>

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        userId = db.userDao().insertUser(
            UserEntity(username = "paging_user", displayName = "Paging", passwordHash = "hash", role = "user")
        )
        cashAccountId = db.financialAccountDao().insertAccount(
            FinancialAccountEntity(userId = userId, name = "Cash", accountType = "CASH", initialBalance = 0.0, currency = "VND")
        )
        bankAccountId = db.financialAccountDao().insertAccount(
            FinancialAccountEntity(userId = userId, name = "Bank", accountType = "BANK", initialBalance = 0.0, currency = "VND")
        )
        foodCategoryId = db.categoryDao().insertCategory(
            CategoryEntity(userId = userId, code = "food", name = "Ăn uống", type = "EXPENSE", iconKey = "food", colorHex = "#E9789A")
        )
        val salaryCategoryId = db.categoryDao().insertCategory(
            CategoryEntity(userId = userId, code = "salary", name = "Lương", type = "INCOME", iconKey = "income", colorHex = "#188B76")
        )
        categories = db.categoryDao().getCategoriesForUserSync(userId)

        val now = 1_764_000_000_000L
        val dao = db.transactionDao()
        // Seed 125 transactions across both accounts, legacy null-categoryId row, and Unicode notes.
        for (i in 0 until 125) {
            val isIncome = i % 5 == 0
            val accId = if (i % 2 == 0) cashAccountId else bankAccountId
            val note = when {
                i == 10 -> "Cà phê sáng Sài Gòn"
                i == 25 -> "Ăn tối cuối tuần"
                else -> "Giao dịch #$i"
            }
            dao.insertTransaction(
                TransactionEntity(
                    userId = userId,
                    accountId = accId,
                    amount = 50_000.0 + i * 1_000.0,
                    type = if (isIncome) "INCOME" else "EXPENSE",
                    category = if (isIncome) "salary" else "food",
                    categoryId = if (i == 10) null else if (isIncome) salaryCategoryId else foodCategoryId,
                    note = note,
                    dateMs = now - (i * 3_600_000L),
                    createdAt = now
                )
            )
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun sqlBuilder_matchesTransactionFilterOneToOneAcrossAllNonTextCriteria() = runBlocking {
        val allRows = db.transactionDao().getAllTransactionsSync(userId)
        val tz = TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
        val cal = Calendar.getInstance(tz).apply { timeInMillis = 1_764_000_000_000L }
        val dayTriple = Triple(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))

        val scenarios = listOf(
            TransactionFilterCriteria(type = "ALL", accountId = -1L, period = TransactionPeriod.ALL, timeZone = tz),
            TransactionFilterCriteria(type = "EXPENSE", accountId = cashAccountId, period = TransactionPeriod.LAST_7_DAYS, anchorNowMs = 1_764_000_000_000L, timeZone = tz),
            TransactionFilterCriteria(type = "EXPENSE", accountId = -1L, categoryId = foodCategoryId, categoryCode = "food", categoryType = "EXPENSE", period = TransactionPeriod.MONTH, anchorNowMs = 1_764_000_000_000L, timeZone = tz),
            TransactionFilterCriteria(type = "ALL", accountId = -1L, period = TransactionPeriod.SELECTED_DAY, selectedDay = dayTriple, timeZone = tz)
        )

        for (criteria in scenarios) {
            val expectedIds = TransactionFilter.filter(allRows, criteria, context = context).map { it.id }
            val sqlRows = db.transactionDao().getFilteredTransactionsSync(
                TransactionFilter.buildFilteredSqlQuery(userId, criteria)
            )
            assertEquals("Mismatch for $criteria", expectedIds, sqlRows.map { it.id })
        }
    }

    @Test
    fun unicodeSearchPagingSource_paginatesCleanlyWithoutDuplicatesOrGaps() = runBlocking {
        val criteria = TransactionFilterCriteria(query = "cà phê")
        val pagingSource = TransactionsViewModel.UnicodeSearchPagingSource(
            db = db,
            userId = userId,
            criteria = criteria,
            categories = categories,
            appContext = context
        )
        val result = pagingSource.load(
            PagingSource.LoadParams.Refresh(key = null, loadSize = 30, placeholdersEnabled = false)
        )
        assertTrue(result is PagingSource.LoadResult.Page)
        val page = result as PagingSource.LoadResult.Page
        assertEquals(1, page.data.size)
        assertEquals("Cà phê sáng Sài Gòn", page.data.first().note)

        // Also test multi-page slicing (offset 0 size 60 + offset 60 size 30 + offset 90 size 30 + offset 120 size 30)
        val allPagingSource = TransactionsViewModel.UnicodeSearchPagingSource(
            db = db,
            userId = userId,
            criteria = TransactionFilterCriteria(query = "giao dịch"),
            categories = categories,
            appContext = context
        )
        val collectedIds = mutableListOf<Long>()
        var nextKey: Int? = null
        var first = true
        do {
            val res = allPagingSource.load(
                PagingSource.LoadParams.Refresh(
                    key = nextKey,
                    loadSize = if (first) 60 else 30,
                    placeholdersEnabled = false
                )
            ) as PagingSource.LoadResult.Page
            first = false
            collectedIds.addAll(res.data.map { it.id })
            nextKey = res.nextKey
        } while (nextKey != null)

        assertEquals(123, collectedIds.size)
        assertEquals(123, collectedIds.distinct().size)
    }

    @Test
    fun boundedSqlSearchPaging_scansChunksWithoutFullTableLoadAndPreservesOrder() = runBlocking {
        val executedQueries = CopyOnWriteArrayList<String>()
        val queryExecutor = Executors.newSingleThreadExecutor()
        val trackedDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryCallback(
                object : RoomDatabase.QueryCallback {
                    override fun onQuery(sqlQuery: String, bindArgs: List<Any?>) {
                        executedQueries.add(sqlQuery)
                    }
                },
                queryExecutor
            )
            .build()

        try {
            val uid = trackedDb.userDao().insertUser(
                UserEntity(username = "bounded_user", displayName = "Bounded", passwordHash = "hash", role = "user")
            )
            val accId = trackedDb.financialAccountDao().insertAccount(
                FinancialAccountEntity(userId = uid, name = "Wallet", accountType = "CASH", initialBalance = 0.0, currency = "VND")
            )
            val foodId = trackedDb.categoryDao().insertCategory(
                CategoryEntity(userId = uid, code = "food", name = "Ăn uống", type = "EXPENSE", iconKey = "food", colorHex = "#E9789A")
            )
            val cats = trackedDb.categoryDao().getCategoriesForUserSync(uid)

            val baseNow = 1_765_000_000_000L
            val sparseMatchIndices = setOf(10, 310, 520, 790)
            for (i in 0 until 820) {
                val note = if (i in sparseMatchIndices) "Bún bò Huế #$i" else "Chi tiêu #$i"
                trackedDb.transactionDao().insertTransaction(
                    TransactionEntity(
                        userId = uid,
                        accountId = accId,
                        amount = 45_000.0 + i,
                        type = "EXPENSE",
                        category = "food",
                        categoryId = foodId,
                        note = note,
                        dateMs = baseNow - i * 60_000L,
                        createdAt = baseNow
                    )
                )
            }

            // SQL query builder itself respects explicit LIMIT / OFFSET windowing
            val boundedRows = trackedDb.transactionDao().getFilteredTransactionsSync(
                TransactionFilter.buildFilteredSqlQuery(
                    userId = uid,
                    criteria = TransactionFilterCriteria(type = "EXPENSE"),
                    limit = 120,
                    offset = 240
                )
            )
            assertEquals(120, boundedRows.size)

            executedQueries.clear()
            val pagingSource = TransactionsViewModel.UnicodeSearchPagingSource(
                db = trackedDb,
                userId = uid,
                criteria = TransactionFilterCriteria(query = "bún bò"),
                categories = cats,
                appContext = context
            )
            try {
                val page1 = pagingSource.load(
                    PagingSource.LoadParams.Refresh(key = null, loadSize = 2, placeholdersEnabled = false)
                ) as PagingSource.LoadResult.Page
                assertEquals(listOf("Bún bò Huế #10", "Bún bò Huế #310"), page1.data.map { it.note })
                assertEquals(2, page1.nextKey)

                val page2 = pagingSource.load(
                    PagingSource.LoadParams.Append(key = page1.nextKey!!, loadSize = 2, placeholdersEnabled = false)
                ) as PagingSource.LoadResult.Page
                assertEquals(listOf("Bún bò Huế #520", "Bún bò Huế #790"), page2.data.map { it.note })

                if (page2.nextKey != null) {
                    val page3 = pagingSource.load(
                        PagingSource.LoadParams.Append(key = page2.nextKey!!, loadSize = 2, placeholdersEnabled = false)
                    ) as PagingSource.LoadResult.Page
                    assertTrue(page3.data.isEmpty())
                    assertEquals(null, page3.nextKey)
                }

                val txSelects = executedQueries.filter { it.contains("FROM transactions WHERE", ignoreCase = true) }
                assertTrue("Expected chunked SQL scans", txSelects.size >= 2)
                assertTrue(
                    "Every search SQL scan must be bounded with LIMIT and OFFSET, got: $txSelects",
                    txSelects.all { it.contains("LIMIT", ignoreCase = true) && it.contains("OFFSET", ignoreCase = true) }
                )
            } finally {
                pagingSource.unregisterObserver()
            }
        } finally {
            trackedDb.close()
            queryExecutor.shutdownNow()
        }
    }

    @Test
    fun invalidationObserverCleanup_unregistersOnInvalidateAndRapidQueryChanges() = runBlocking {
        // 1. Direct invalidation unregisters the WeakTableObserver cleanly
        assertEquals(0, countSearchObservers(db))
        val directSource = TransactionsViewModel.UnicodeSearchPagingSource(
            db = db,
            userId = userId,
            criteria = TransactionFilterCriteria(query = "cà phê"),
            categories = categories,
            appContext = context
        )
        assertEquals(1, countSearchObservers(db))
        directSource.invalidate()
        assertEquals(0, countSearchObservers(db))

        // 2. Rapid query changes in TransactionsViewModel do not leak InvalidationTracker observers
        withInjectedAppDatabase(db) {
            val store = ViewModelStore()
            val vm = ViewModelProvider(
                store,
                TransactionsViewModel.Factory(context, userId)
            )[TransactionsViewModel::class.java]

            val differ = AsyncPagingDataDiffer(
                diffCallback = object : DiffUtil.ItemCallback<TransactionEntity>() {
                    override fun areItemsTheSame(a: TransactionEntity, b: TransactionEntity) = a.id == b.id
                    override fun areContentsTheSame(a: TransactionEntity, b: TransactionEntity) = a == b
                },
                updateCallback = object : ListUpdateCallback {
                    override fun onInserted(position: Int, count: Int) = Unit
                    override fun onRemoved(position: Int, count: Int) = Unit
                    override fun onMoved(fromPosition: Int, toPosition: Int) = Unit
                    override fun onChanged(position: Int, count: Int, payload: Any?) = Unit
                },
                workerDispatcher = Dispatchers.IO
            )
            val collectScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val collectJob = collectScope.launch {
                vm.pagedTransactions.collectLatest { pagingData ->
                    differ.submitData(pagingData)
                }
            }

            try {
                waitUntilMainCondition {
                    vm.categories.value != null
                }

                for (q in listOf("cà", "phê", "ăn", "tối", "giao dịch")) {
                    vm.search(q)
                    Shadows.shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
                    waitUntilMainCondition {
                        vm.filterCriteria.value?.query == q && countSearchObservers(db) == 1
                    }
                    assertEquals(q, vm.filterCriteria.value?.query)
                    assertTrue(
                        "Search observer count leaked for query '$q': ${countSearchObservers(db)}",
                        countSearchObservers(db) <= 1
                    )
                }

                // Switching back to blank query uses SQL-only PagingSource -> 0 search observers
                vm.search("")
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
                waitUntilMainCondition {
                    vm.filterCriteria.value?.query == "" && countSearchObservers(db) == 0
                }
                assertEquals("", vm.filterCriteria.value?.query)
                assertEquals(0, countSearchObservers(db))

                // Re-entering text search registers at most 1 observer, cleared on ViewModelStore.clear()
                vm.search("sài gòn")
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
                waitUntilMainCondition {
                    vm.filterCriteria.value?.query == "sài gòn" && countSearchObservers(db) == 1
                }
                assertEquals(1, countSearchObservers(db))
            } finally {
                collectJob.cancel()
                collectScope.cancel()
                store.clear()
                Shadows.shadowOf(Looper.getMainLooper()).idle()
            }
            assertEquals(0, countSearchObservers(db))
        }
    }

    @Test
    fun vietnameseUnicodeCategoryCodeMatching_consistentBetweenSqlAndInMemoryFilter() = runBlocking {
        val uid = db.userDao().insertUser(
            UserEntity(username = "vn_cat_user", displayName = "VN", passwordHash = "hash", role = "user")
        )
        val accId = db.financialAccountDao().insertAccount(
            FinancialAccountEntity(userId = uid, name = "Ví", accountType = "CASH", initialBalance = 0.0, currency = "VND")
        )
        val drinkCatId = db.categoryDao().insertCategory(
            CategoryEntity(userId = uid, code = "Đồ Uống", name = "Đồ Uống", type = "EXPENSE", iconKey = "food", colorHex = "#E9789A")
        )
        val longCatCode = "Ăn Uống Đặc Biệt Cuối Tuần"
        val longCatId = db.categoryDao().insertCategory(
            CategoryEntity(userId = uid, code = longCatCode, name = longCatCode, type = "EXPENSE", iconKey = "food", colorHex = "#E9789A")
        )
        val vnCats = db.categoryDao().getCategoriesForUserSync(uid)
        val now = 1_766_000_000_000L

        val txUpperLegacy = db.transactionDao().insertTransaction(
            TransactionEntity(userId = uid, accountId = accId, amount = 35_000.0, type = "EXPENSE", category = "ĐỒ UỐNG", categoryId = null, note = "Trà sữa legacy upper", dateMs = now)
        )
        val txLowerLegacy = db.transactionDao().insertTransaction(
            TransactionEntity(userId = uid, accountId = accId, amount = 40_000.0, type = "EXPENSE", category = "đồ uống", categoryId = null, note = "Cà phê legacy lower", dateMs = now - 1_000L)
        )
        val txLinked = db.transactionDao().insertTransaction(
            TransactionEntity(userId = uid, accountId = accId, amount = 50_000.0, type = "EXPENSE", category = "Đồ Uống", categoryId = drinkCatId, note = "Sinh tố", dateMs = now - 2_000L)
        )
        val txLongLegacy = db.transactionDao().insertTransaction(
            TransactionEntity(userId = uid, accountId = accId, amount = 220_000.0, type = "EXPENSE", category = "ĂN UỐNG ĐẶC BIỆT CUỐI TUẦN", categoryId = null, note = "Lẩu cuối tuần", dateMs = now - 3_000L)
        )
        val txLongLinked = db.transactionDao().insertTransaction(
            TransactionEntity(userId = uid, accountId = accId, amount = 180_000.0, type = "EXPENSE", category = longCatCode, categoryId = longCatId, note = "Buffet", dateMs = now - 4_000L)
        )

        val allRows = db.transactionDao().getAllTransactionsSync(uid)

        // Short Vietnamese category code: SQL variants and Kotlin filter match identically (including categoryId = null & mixed case)
        val shortCriteriaWithId = TransactionFilterCriteria(
            categoryId = drinkCatId,
            categoryCode = "Đồ Uống",
            categoryType = "EXPENSE"
        )
        assertFalse(TransactionFilter.requiresInMemoryFilter(shortCriteriaWithId))
        val expectedShortIds = listOf(txUpperLegacy, txLowerLegacy, txLinked)
        assertEquals(expectedShortIds, TransactionFilter.filter(allRows, shortCriteriaWithId, context = context).map { it.id })
        assertEquals(
            expectedShortIds,
            db.transactionDao().getFilteredTransactionsSync(TransactionFilter.buildFilteredSqlQuery(uid, shortCriteriaWithId)).map { it.id }
        )

        // Category code filter without categoryId also matches all Vietnamese Unicode case variants in SQL
        val shortCodeOnlyCriteria = TransactionFilterCriteria(
            categoryId = null,
            categoryCode = "đồ uống",
            categoryType = "EXPENSE"
        )
        assertEquals(
            expectedShortIds,
            db.transactionDao().getFilteredTransactionsSync(TransactionFilter.buildFilteredSqlQuery(uid, shortCodeOnlyCriteria)).map { it.id }
        )

        // Long Vietnamese category code (>6 non-ASCII chars) falls back cleanly to in-memory Unicode filter
        val longCriteria = TransactionFilterCriteria(
            categoryId = longCatId,
            categoryCode = longCatCode,
            categoryType = "EXPENSE"
        )
        assertTrue(TransactionFilter.requiresInMemoryFilter(longCriteria))
        val expectedLongIds = listOf(txLongLegacy, txLongLinked)
        assertEquals(expectedLongIds, TransactionFilter.filter(allRows, longCriteria, context = context).map { it.id })

        val longPagingSource = TransactionsViewModel.UnicodeSearchPagingSource(
            db = db,
            userId = uid,
            criteria = longCriteria,
            categories = vnCats,
            appContext = context
        )
        try {
            val page = longPagingSource.load(
                PagingSource.LoadParams.Refresh(key = null, loadSize = 20, placeholdersEnabled = false)
            ) as PagingSource.LoadResult.Page
            assertEquals(expectedLongIds, page.data.map { it.id })
        } finally {
            longPagingSource.unregisterObserver()
        }
    }

    private fun countSearchObservers(database: AppDatabase): Int {
        val field = InvalidationTracker::class.java.getDeclaredField("observerMap")
        field.isAccessible = true
        val map = field.get(database.invalidationTracker) as Iterable<*>
        var count = 0
        for (entry in map) {
            val mapEntry = entry as? Map.Entry<*, *> ?: continue
            val name = mapEntry.key?.javaClass?.name.orEmpty()
            if (name.contains("WeakTableObserver") || name.contains("UnicodeSearchPagingSource")) {
                count++
            }
        }
        return count
    }

    private inline fun withInjectedAppDatabase(injected: AppDatabase, block: () -> Unit) {
        val field = AppDatabase::class.java.getDeclaredField("INSTANCE")
        field.isAccessible = true
        val previous = field.get(null)
        field.set(null, injected)
        try {
            block()
        } finally {
            field.set(null, previous)
        }
    }

    private fun waitUntilMainCondition(timeoutMs: Long = 3_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(30, TimeUnit.MILLISECONDS)
            if (condition()) return
            Thread.sleep(15L)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }
}

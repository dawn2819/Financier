package com.financier.app.ui.transactions

import android.content.Context
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.paging.cachedIn
import androidx.room.InvalidationTracker
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.MoneyValidator
import com.financier.app.common.ScreenPerfTracker
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.CategoryEntity
import com.financier.app.data.local.entity.FinancialAccountEntity
import com.financier.app.data.local.entity.TransactionEntity
import com.financier.app.data.repository.LedgerRepository
import com.financier.app.data.repository.TransactionFilter
import com.financier.app.data.repository.TransactionFilterCriteria
import com.financier.app.data.repository.TransactionPeriod
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class SelectedDaySummary(
    val day: Triple<Int, Int, Int>,
    val income: Double,
    val expense: Double,
    val currency: String
)

@OptIn(ExperimentalCoroutinesApi::class)
class TransactionsViewModel(
    context: Context,
    private val userId: Long,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle()
) : ViewModel() {

    private val appContext = context.applicationContext
    private val db: AppDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { AppDatabase.getDatabase(appContext) }
    private val txDao by lazy { db.transactionDao() }
    private val accountDao by lazy { db.financialAccountDao() }
    private val settingsDao by lazy { db.settingsDao() }
    private val categoryDao by lazy { db.categoryDao() }

    private var searchQueryValue: String = savedStateHandle[KEY_QUERY] ?: ""
    private var filterTypeValue: String = savedStateHandle[KEY_TYPE] ?: "ALL"
    private var filterAccountIdValue: Long = savedStateHandle[KEY_ACCOUNT_ID] ?: -1L
    private var filterPeriodValue: TransactionPeriod = runCatching {
        TransactionPeriod.valueOf(savedStateHandle.get<String>(KEY_PERIOD) ?: TransactionPeriod.ALL.name)
    }.getOrDefault(TransactionPeriod.ALL)
    private var selectedDayValue: Triple<Int, Int, Int>? = savedStateHandle.get<IntArray>(KEY_SELECTED_DAY)
        ?.takeIf { it.size == 3 }
        ?.let { Triple(it[0], it[1], it[2]) }
    private var savedCategoryId: Long? = savedStateHandle.get<Long>(KEY_CATEGORY_ID)?.takeIf { it > 0L }
    private var savedCategoryCode: String? = savedStateHandle.get<String>(KEY_CATEGORY_CODE)
    private var savedCategoryType: String? = savedStateHandle.get<String>(KEY_CATEGORY_TYPE)
    private var selectedCategoryEntity: CategoryEntity? = null

    private val _filterCriteria = MutableLiveData<TransactionFilterCriteria>()
    val filterCriteria: LiveData<TransactionFilterCriteria> = _filterCriteria

    private val _filterCriteriaState = MutableStateFlow(buildCriteriaSnapshot())

    val currency = MutableLiveData("VND")
    val accountCurrencyMap = MutableLiveData<Map<Long, String>>(emptyMap())
    val accounts: LiveData<List<FinancialAccountEntity>> = liveData(Dispatchers.IO) {
        emitSource(accountDao.getAccountsByUser(userId))
    }
    val categories: LiveData<List<CategoryEntity>> = liveData(Dispatchers.IO) {
        emitSource(categoryDao.getCategoriesForUser(userId))
    }

    private val activeSearchSource = AtomicReference<UnicodeSearchPagingSource?>(null)

    private fun buildCriteriaSnapshot(): TransactionFilterCriteria {
        val cat = selectedCategoryEntity
        return TransactionFilterCriteria(
            query = searchQueryValue,
            type = filterTypeValue,
            accountId = filterAccountIdValue,
            categoryId = cat?.id ?: savedCategoryId,
            categoryCode = cat?.code ?: savedCategoryCode,
            categoryType = cat?.type ?: savedCategoryType,
            period = filterPeriodValue,
            selectedDay = selectedDayValue,
            timeZone = TimeZone.getDefault()
        )
    }

    private fun persistAndPublishCriteria() {
        savedStateHandle[KEY_QUERY] = searchQueryValue
        savedStateHandle[KEY_TYPE] = filterTypeValue
        savedStateHandle[KEY_ACCOUNT_ID] = filterAccountIdValue
        savedStateHandle[KEY_PERIOD] = filterPeriodValue.name
        savedStateHandle[KEY_SELECTED_DAY] = selectedDayValue?.let { intArrayOf(it.first, it.second, it.third) }
        val cat = selectedCategoryEntity
        if (cat != null) {
            savedCategoryId = cat.id
            savedCategoryCode = cat.code
            savedCategoryType = cat.type
        }
        savedStateHandle[KEY_CATEGORY_ID] = savedCategoryId
        savedStateHandle[KEY_CATEGORY_CODE] = savedCategoryCode
        savedStateHandle[KEY_CATEGORY_TYPE] = savedCategoryType

        val updated = buildCriteriaSnapshot()
        if (_filterCriteria.value != updated) {
            _filterCriteria.value = updated
        }
        if (_filterCriteriaState.value != updated) {
            _filterCriteriaState.value = updated
        }
    }

    val pagedTransactions: Flow<PagingData<TransactionEntity>> = combine(
        _filterCriteriaState,
        categories.asFlow()
    ) { criteria, cats ->
        val relevantCats = if (TransactionFilter.requiresInMemoryFilter(criteria)) cats else emptyList()
        criteria to relevantCats
    }.distinctUntilChanged()
        .flatMapLatest { (criteria, cats) ->
            activeSearchSource.getAndSet(null)?.unregisterObserver()
            Pager(
                config = PagingConfig(
                    pageSize = PAGE_SIZE,
                    prefetchDistance = PREFETCH_DISTANCE,
                    initialLoadSize = INITIAL_LOAD_SIZE,
                    enablePlaceholders = false
                )
            ) {
                if (!TransactionFilter.requiresInMemoryFilter(criteria)) {
                    activeSearchSource.getAndSet(null)?.unregisterObserver()
                    val sqlQuery = TransactionFilter.buildFilteredSqlQuery(userId, criteria)
                    txDao.getPagedTransactions(sqlQuery)
                } else {
                    val source = UnicodeSearchPagingSource(
                        db = db,
                        userId = userId,
                        criteria = criteria,
                        categories = cats,
                        appContext = appContext
                    )
                    activeSearchSource.getAndSet(source)?.unregisterObserver()
                    source
                }
            }.flow
        }.cachedIn(viewModelScope)

    private val dayTransactions: LiveData<List<TransactionEntity>> = _filterCriteria.switchMap { criteria ->
        val day = criteria.selectedDay
        if (day == null || criteria.period != TransactionPeriod.SELECTED_DAY) {
            MutableLiveData(emptyList())
        } else {
            val range = TransactionFilter.resolveRange(criteria)
            if (range == null) MutableLiveData(emptyList())
            else liveData(Dispatchers.IO) {
                emitSource(txDao.getTransactionsInRange(userId, range.startInclusiveMs, range.endExclusiveMs))
            }
        }
    }

    val selectedDaySummary: LiveData<SelectedDaySummary?> = MediatorLiveData<SelectedDaySummary?>().apply {
        var summaryJob: Job? = null
        fun recompute() {
            val criteria = _filterCriteria.value ?: TransactionFilterCriteria()
            val day = criteria.selectedDay
            if (day == null || criteria.period != TransactionPeriod.SELECTED_DAY) {
                summaryJob?.cancel()
                value = null
                return
            }
            val targetCurrency = currency.value ?: "VND"
            val accMap = accountCurrencyMap.value.orEmpty()
            val dayRows = dayTransactions.value.orEmpty()
            val cats = categories.value.orEmpty()
            summaryJob?.cancel()
            summaryJob = viewModelScope.launch {
                val summary = withContext(Dispatchers.Default) {
                    val filtered = TransactionFilter.filter(
                        transactions = dayRows,
                        criteria = criteria,
                        categoriesById = cats.associateBy { it.id },
                        categoriesByTypeAndCode = CategoryCatalog.indexByTypeAndCode(cats),
                        context = appContext
                    )
                    val scale = MoneyValidator.scaleForCurrency(targetCurrency)
                    var incomeBd = BigDecimal.ZERO
                    var expenseBd = BigDecimal.ZERO
                    for (tx in filtered) {
                        val accCur = accMap[tx.accountId] ?: "VND"
                        val converted = MoneyValidator.convertExact(tx.amount, accCur, targetCurrency)
                        if (tx.type == "INCOME") incomeBd = incomeBd.add(converted)
                        else if (tx.type == "EXPENSE") expenseBd = expenseBd.add(converted)
                    }
                    SelectedDaySummary(
                        day = day,
                        income = incomeBd.setScale(scale, RoundingMode.HALF_UP).toDouble(),
                        expense = expenseBd.setScale(scale, RoundingMode.HALF_UP).toDouble(),
                        currency = targetCurrency
                    )
                }
                this@apply.value = summary
            }
        }
        addSource(dayTransactions) { recompute() }
        addSource(_filterCriteria) { recompute() }
        addSource(categories) { recompute() }
        addSource(currency) { recompute() }
        addSource(accountCurrencyMap) { recompute() }
    }

    init {
        _filterCriteria.value = buildCriteriaSnapshot()
        loadSettingsAndAccounts()
    }

    private fun loadSettingsAndAccounts() {
        viewModelScope.launch(Dispatchers.IO) {
            CategoryCatalog.ensureDefaultsForUser(categoryDao, userId, appContext)
            val settings = settingsDao.getSettingsByUser(userId)
            val accountsList = accountDao.getAllAccountsIncludingArchivedSync(userId)
            val restoredCat = savedCategoryId
                ?.takeIf { selectedCategoryEntity == null }
                ?.let { categoryDao.getCategoryByIdForUser(it, userId) }
            val targetCurrency = settings?.currency ?: "VND"
            val map = accountsList.associate { it.id to it.currency }
            currency.postValue(targetCurrency)
            accountCurrencyMap.postValue(map)
            if (restoredCat != null) {
                withContext(Dispatchers.Main) {
                    if (savedCategoryId == restoredCat.id && selectedCategoryEntity == null) {
                        setFilterCategory(restoredCat)
                    }
                }
            }
        }
    }

    suspend fun isP2pTransaction(txId: Long): Boolean {
        return withContext(Dispatchers.IO) {
            db.p2pTransferDao().findByTransactionId(txId) != null
        }
    }

    fun deleteOrReverseTransaction(
        tx: TransactionEntity,
        onComplete: (LedgerRepository.DeleteTxOutcome) -> Unit
    ) {
        if (!SessionManager.isSessionUnlocked(appContext) || tx.userId != userId) return
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = LedgerRepository.deleteOrReverseTransaction(db, userId, tx.id, appContext)
            withContext(Dispatchers.Main) {
                onComplete(outcome)
            }
        }
    }

    private var searchJob: Job? = null

    fun search(query: String) {
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            delay(250L)
            if (searchQueryValue != query) {
                searchQueryValue = query
                persistAndPublishCriteria()
            }
        }
    }

    fun applyInitialTypeIfUnset(type: String?) {
        if (savedStateHandle.get<Boolean>(KEY_INITIAL_ARG_APPLIED) == true) return
        savedStateHandle[KEY_INITIAL_ARG_APPLIED] = true
        if (!type.isNullOrBlank()) {
            filterTypeValue = type
            persistAndPublishCriteria()
        }
    }

    fun setFilterType(type: String) {
        filterTypeValue = type
        persistAndPublishCriteria()
    }

    fun setFilterAccount(accountId: Long) {
        filterAccountIdValue = accountId
        persistAndPublishCriteria()
    }

    fun setFilterPeriod(period: TransactionPeriod) {
        if (period != TransactionPeriod.SELECTED_DAY) {
            selectedDayValue = null
        }
        filterPeriodValue = period
        persistAndPublishCriteria()
    }

    fun selectCalendarDay(year: Int, month1To12: Int, dayOfMonth: Int) {
        selectedDayValue = Triple(year, month1To12, dayOfMonth)
        filterPeriodValue = TransactionPeriod.SELECTED_DAY
        persistAndPublishCriteria()
    }

    fun clearCalendarDay() {
        selectedDayValue = null
        if (filterPeriodValue == TransactionPeriod.SELECTED_DAY) {
            filterPeriodValue = TransactionPeriod.ALL
        }
        persistAndPublishCriteria()
    }

    fun setFilterCategory(category: CategoryEntity?) {
        selectedCategoryEntity = category
        savedCategoryId = category?.id
        savedCategoryCode = category?.code
        savedCategoryType = category?.type
        persistAndPublishCriteria()
    }

    fun setFilterCategoryById(categoryId: Long?) {
        if (categoryId == null || categoryId <= 0L) {
            setFilterCategory(null)
            return
        }
        val resolved = categories.value?.firstOrNull { it.id == categoryId }
        if (resolved != null) {
            setFilterCategory(resolved)
        } else {
            selectedCategoryEntity = null
            savedCategoryId = categoryId
            savedCategoryCode = null
            savedCategoryType = null
            persistAndPublishCriteria()
        }
    }

    fun applyFilters(
        period: TransactionPeriod,
        selectedDay: Triple<Int, Int, Int>?,
        accountId: Long,
        categoryId: Long?
    ) {
        if (selectedDay != null) {
            selectedDayValue = selectedDay
            filterPeriodValue = TransactionPeriod.SELECTED_DAY
        } else {
            selectedDayValue = null
            filterPeriodValue = period
        }
        filterAccountIdValue = accountId
        val resolved = categoryId?.takeIf { it > 0L }?.let { id ->
            categories.value?.firstOrNull { it.id == id }
        }
        selectedCategoryEntity = resolved
        if (resolved != null) {
            savedCategoryId = resolved.id
            savedCategoryCode = resolved.code
            savedCategoryType = resolved.type
        } else {
            savedCategoryId = categoryId?.takeIf { it > 0L }
            savedCategoryCode = null
            savedCategoryType = null
        }
        persistAndPublishCriteria()
    }

    fun clearFilters() {
        selectedDayValue = null
        filterPeriodValue = TransactionPeriod.ALL
        filterAccountIdValue = -1L
        selectedCategoryEntity = null
        savedCategoryId = null
        savedCategoryCode = null
        savedCategoryType = null
        persistAndPublishCriteria()
    }

    override fun onCleared() {
        activeSearchSource.getAndSet(null)?.unregisterObserver()
        searchJob?.cancel()
        super.onCleared()
    }

    private class WeakTableObserver(
        private val db: AppDatabase,
        source: UnicodeSearchPagingSource
    ) : InvalidationTracker.Observer("transactions") {
        private val sourceRef = WeakReference(source)

        override fun onInvalidated(tables: Set<String>) {
            val source = sourceRef.get()
            if (source == null) {
                db.invalidationTracker.removeObserver(this)
            } else {
                source.invalidate()
            }
        }
    }

    /**
     * PagingSource that scans indexed SQL windows (`LIMIT ? OFFSET ?`) in bounded chunks and
     * applies full Unicode-aware [TransactionFilter] semantics without loading the full ledger into RAM.
     */
    internal class UnicodeSearchPagingSource(
        private val db: AppDatabase,
        private val userId: Long,
        private val criteria: TransactionFilterCriteria,
        private val categories: List<CategoryEntity>,
        private val appContext: Context
    ) : PagingSource<Int, TransactionEntity>() {

        private val observerUnregistered = AtomicBoolean(false)
        private val observer = WeakTableObserver(db, this)

        // Maps matched item index -> SQL row offset so sequential Append calls jump directly.
        private val checkpoints = ConcurrentSkipListMap<Int, Int>().apply { put(0, 0) }
        private val categoriesById = categories.associateBy { it.id }
        private val categoriesByTypeAndCode = CategoryCatalog.indexByTypeAndCode(categories)
        private val resolvedRange = TransactionFilter.resolveRange(criteria)
        private val normalizedQuery = criteria.query.trim().lowercase(Locale.getDefault())

        init {
            db.invalidationTracker.addObserver(observer)
            registerInvalidatedCallback {
                unregisterObserver()
            }
        }

        fun unregisterObserver() {
            if (observerUnregistered.compareAndSet(false, true)) {
                db.invalidationTracker.removeObserver(observer)
            }
        }

        override fun getRefreshKey(state: PagingState<Int, TransactionEntity>): Int? {
            val anchor = state.anchorPosition ?: return null
            return (anchor - state.config.initialLoadSize / 2).coerceAtLeast(0)
        }

        override suspend fun load(params: LoadParams<Int>): LoadResult<Int, TransactionEntity> {
            return try {
                val desiredCount: Int
                val startMatched: Int
                val isPrepend: Boolean
                when (params) {
                    is LoadParams.Prepend -> {
                        isPrepend = true
                        val endMatched = params.key.coerceAtLeast(0)
                        startMatched = (endMatched - params.loadSize).coerceAtLeast(0)
                        desiredCount = (endMatched - startMatched).coerceAtLeast(0)
                    }
                    else -> {
                        isPrepend = false
                        startMatched = (params.key ?: 0).coerceAtLeast(0)
                        desiredCount = params.loadSize.coerceAtLeast(1)
                    }
                }
                if (desiredCount == 0) {
                    return LoadResult.Page(data = emptyList(), prevKey = null, nextKey = null)
                }
                val targetEnd = startMatched + desiredCount

                val pageItems = withContext(Dispatchers.IO) {
                    ScreenPerfTracker.traceSection("TransactionFilter.unicodeSearch") {
                        scanBoundedWindow(startMatched, targetEnd, desiredCount)
                    }
                }

                val prevKey = if (startMatched == 0) null else startMatched
                val nextKey = when {
                    isPrepend -> startMatched + pageItems.items.size
                    pageItems.hasMorePotential -> targetEnd
                    else -> null
                }
                LoadResult.Page(
                    data = pageItems.items,
                    prevKey = prevKey,
                    nextKey = nextKey
                )
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                LoadResult.Error(t)
            }
        }

        private data class ScanWindowResult(
            val items: List<TransactionEntity>,
            val hasMorePotential: Boolean
        )

        private suspend fun scanBoundedWindow(
            startMatched: Int,
            targetEnd: Int,
            desiredCount: Int
        ): ScanWindowResult {
            val collected = ArrayList<TransactionEntity>(desiredCount)
            val entry = checkpoints.floorEntry(startMatched)
            var currentMatched = entry?.key ?: 0
            var currentSqlOffset = entry?.value ?: 0
            var hasMorePotential = false
            val chunkSize = maxOf(SQL_CHUNK_SIZE, desiredCount * 2).coerceAtMost(MAX_SQL_CHUNK_SIZE)

            while (true) {
                currentCoroutineContext().ensureActive()
                val sqlQuery = TransactionFilter.buildFilteredSqlQuery(
                    userId = userId,
                    criteria = criteria,
                    limit = chunkSize,
                    offset = currentSqlOffset
                )
                val chunk = db.transactionDao().getFilteredTransactionsSync(sqlQuery)
                if (chunk.isEmpty()) {
                    break
                }

                for (i in chunk.indices) {
                    val tx = chunk[i]
                    val isMatch = TransactionFilter.matches(
                        tx = tx,
                        criteria = criteria,
                        categoriesById = categoriesById,
                        categoriesByTypeAndCode = categoriesByTypeAndCode,
                        context = appContext,
                        resolvedRange = resolvedRange,
                        normalizedQuery = normalizedQuery
                    )
                    if (!isMatch) continue

                    if (currentMatched == startMatched) {
                        checkpoints.putIfAbsent(startMatched, currentSqlOffset + i)
                    }
                    if (currentMatched in startMatched until targetEnd) {
                        collected.add(tx)
                    }
                    currentMatched++

                    if (currentMatched >= targetEnd) {
                        val nextSqlOffset = currentSqlOffset + i + 1
                        checkpoints[targetEnd] = nextSqlOffset
                        hasMorePotential = (i < chunk.lastIndex) || (chunk.size == chunkSize)
                        return ScanWindowResult(collected, hasMorePotential)
                    }
                }

                currentSqlOffset += chunk.size
                checkpoints.putIfAbsent(currentMatched, currentSqlOffset)
                if (chunk.size < chunkSize) {
                    break
                }
            }
            return ScanWindowResult(collected, hasMorePotential = false)
        }
    }

    class Factory(private val ctx: Context, private val userId: Long) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
            val savedStateHandle = try {
                extras.createSavedStateHandle()
            } catch (_: Throwable) {
                SavedStateHandle()
            }
            @Suppress("UNCHECKED_CAST")
            return TransactionsViewModel(ctx, userId, savedStateHandle) as T
        }

        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            @Suppress("UNCHECKED_CAST")
            return TransactionsViewModel(ctx, userId, SavedStateHandle()) as T
        }
    }

    companion object {
        const val PAGE_SIZE = 30
        const val PREFETCH_DISTANCE = 15
        const val INITIAL_LOAD_SIZE = 60
        private const val SQL_CHUNK_SIZE = 250
        private const val MAX_SQL_CHUNK_SIZE = 500

        private const val KEY_QUERY = "tx_filter_query"
        private const val KEY_TYPE = "tx_filter_type"
        private const val KEY_ACCOUNT_ID = "tx_filter_account_id"
        private const val KEY_PERIOD = "tx_filter_period"
        private const val KEY_SELECTED_DAY = "tx_filter_selected_day"
        private const val KEY_CATEGORY_ID = "tx_filter_category_id"
        private const val KEY_CATEGORY_CODE = "tx_filter_category_code"
        private const val KEY_CATEGORY_TYPE = "tx_filter_category_type"
        private const val KEY_INITIAL_ARG_APPLIED = "tx_filter_initial_arg_applied"
    }
}

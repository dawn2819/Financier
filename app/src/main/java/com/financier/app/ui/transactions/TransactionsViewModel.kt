package com.financier.app.ui.transactions

import android.content.Context
import androidx.lifecycle.*
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.MoneyValidator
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.TimeZone

data class SelectedDaySummary(
    val day: Triple<Int, Int, Int>,
    val income: Double,
    val expense: Double,
    val currency: String
)

class TransactionsViewModel(context: Context, private val userId: Long) : ViewModel() {

    private val appContext = context.applicationContext
    private val db: AppDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { AppDatabase.getDatabase(appContext) }
    private val txDao by lazy { db.transactionDao() }
    private val accountDao by lazy { db.financialAccountDao() }
    private val settingsDao by lazy { db.settingsDao() }
    private val categoryDao by lazy { db.categoryDao() }

    private val _searchQuery = MutableLiveData("")
    private val _filterType = MutableLiveData("ALL")
    private val _filterAccountId = MutableLiveData(-1L)
    private val _filterPeriod = MutableLiveData(TransactionPeriod.ALL)
    private val _selectedDay = MutableLiveData<Triple<Int, Int, Int>?>(null)
    private val _filterCategory = MutableLiveData<CategoryEntity?>(null)

    val currency = MutableLiveData("VND")
    val accountCurrencyMap = MutableLiveData<Map<Long, String>>(emptyMap())
    val accounts: LiveData<List<FinancialAccountEntity>> = liveData(Dispatchers.IO) {
        emitSource(accountDao.getAccountsByUser(userId))
    }
    val categories: LiveData<List<CategoryEntity>> = liveData(Dispatchers.IO) {
        emitSource(categoryDao.getCategoriesForUser(userId))
    }

    private val allUserTransactions: LiveData<List<TransactionEntity>> = liveData(Dispatchers.IO) {
        emitSource(txDao.getAllTransactions(userId))
    }

    private val _filterCriteria = MediatorLiveData<TransactionFilterCriteria>().apply {
        fun update() {
            val cat = _filterCategory.value
            value = TransactionFilterCriteria(
                query = _searchQuery.value.orEmpty(),
                type = _filterType.value ?: "ALL",
                accountId = _filterAccountId.value ?: -1L,
                categoryId = cat?.id,
                categoryCode = cat?.code,
                categoryType = cat?.type,
                period = _filterPeriod.value ?: TransactionPeriod.ALL,
                selectedDay = _selectedDay.value,
                timeZone = TimeZone.getDefault()
            )
        }
        addSource(_searchQuery) { update() }
        addSource(_filterType) { update() }
        addSource(_filterAccountId) { update() }
        addSource(_filterPeriod) { update() }
        addSource(_selectedDay) { update() }
        addSource(_filterCategory) { update() }
    }

    val transactions: LiveData<List<TransactionEntity>> = MediatorLiveData<List<TransactionEntity>>().apply {
        var filterJob: Job? = null
        fun recompute() {
            val list = allUserTransactions.value.orEmpty()
            val criteria = _filterCriteria.value ?: TransactionFilterCriteria()
            val cats = categories.value.orEmpty()
            filterJob?.cancel()
            filterJob = viewModelScope.launch {
                val filtered = withContext(Dispatchers.Default) {
                    TransactionFilter.filter(
                        transactions = list,
                        criteria = criteria,
                        categoriesById = cats.associateBy { it.id },
                        categoriesByTypeAndCode = CategoryCatalog.indexByTypeAndCode(cats),
                        context = appContext
                    )
                }
                this@apply.value = filtered
            }
        }
        addSource(allUserTransactions) { recompute() }
        addSource(_filterCriteria) { recompute() }
        addSource(categories) { recompute() }
    }

    val selectedDaySummary: LiveData<SelectedDaySummary?> = MediatorLiveData<SelectedDaySummary?>().apply {
        var summaryJob: Job? = null
        fun recompute() {
            val day = _selectedDay.value
            val period = _filterPeriod.value
            if (day == null || period != TransactionPeriod.SELECTED_DAY) {
                summaryJob?.cancel()
                value = null
                return
            }
            val targetCurrency = currency.value ?: "VND"
            val accMap = accountCurrencyMap.value.orEmpty()
            val filtered = transactions.value.orEmpty()
            summaryJob?.cancel()
            summaryJob = viewModelScope.launch {
                val summary = withContext(Dispatchers.Default) {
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
        addSource(transactions) { recompute() }
        addSource(_selectedDay) { recompute() }
        addSource(_filterPeriod) { recompute() }
        addSource(currency) { recompute() }
        addSource(accountCurrencyMap) { recompute() }
    }

    init {
        loadSettingsAndAccounts()
    }

    private fun loadSettingsAndAccounts() {
        viewModelScope.launch(Dispatchers.IO) {
            CategoryCatalog.ensureDefaultsForUser(categoryDao, userId, appContext)
            val settings = settingsDao.getSettingsByUser(userId)
            val accountsList = accountDao.getAllAccountsIncludingArchivedSync(userId)
            val targetCurrency = settings?.currency ?: "VND"
            val map = accountsList.associate { it.id to it.currency }
            currency.postValue(targetCurrency)
            accountCurrencyMap.postValue(map)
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
            _searchQuery.value = query
        }
    }

    fun setFilterType(type: String) {
        _filterType.value = type
    }

    fun setFilterAccount(accountId: Long) {
        _filterAccountId.value = accountId
    }

    fun setFilterPeriod(period: TransactionPeriod) {
        if (period != TransactionPeriod.SELECTED_DAY) {
            _selectedDay.value = null
        }
        _filterPeriod.value = period
    }

    fun selectCalendarDay(year: Int, month1To12: Int, dayOfMonth: Int) {
        _selectedDay.value = Triple(year, month1To12, dayOfMonth)
        _filterPeriod.value = TransactionPeriod.SELECTED_DAY
    }

    fun clearCalendarDay() {
        _selectedDay.value = null
        if (_filterPeriod.value == TransactionPeriod.SELECTED_DAY) {
            _filterPeriod.value = TransactionPeriod.ALL
        }
    }

    fun setFilterCategory(category: CategoryEntity?) {
        _filterCategory.value = category
    }

    class Factory(private val ctx: Context, private val userId: Long) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            @Suppress("UNCHECKED_CAST")
            return TransactionsViewModel(ctx, userId) as T
        }
    }
}

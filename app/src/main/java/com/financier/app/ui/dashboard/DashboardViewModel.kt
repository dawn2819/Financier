package com.financier.app.ui.dashboard

import android.content.Context
import androidx.lifecycle.*
import com.financier.app.common.DateFormatter
import com.financier.app.common.MoneyValidator
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.CategoryEntity
import com.financier.app.data.local.entity.FinancialAccountEntity
import com.financier.app.data.local.entity.TransactionEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Calendar
import java.util.TimeZone

class DashboardViewModel(context: Context, private val userId: Long) : ViewModel() {

    private val appContext = context.applicationContext
    private val db: AppDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { AppDatabase.getDatabase(appContext) }
    private val txDao by lazy { db.transactionDao() }
    private val accountDao by lazy { db.financialAccountDao() }
    private val settingsDao by lazy { db.settingsDao() }
    private val categoryDao by lazy { db.categoryDao() }

    private var loadJob: Job? = null

    var hasPlayedCardAnimation: Boolean = false
    var hasPlayedChartAnimation: Boolean = false
    var hasPlayedListAnimation: Boolean = false

    private val _budget = MutableLiveData<Pair<Double, Double>>()
    /** Pair of (monthlySpent, monthlyLimit) across all budgets for the current month. */
    val budget: LiveData<Pair<Double, Double>> = _budget

    private val _balance = MutableLiveData<Double>()
    val balance: LiveData<Double> = _balance

    private val _monthlyIncome = MutableLiveData<Double>()
    val monthlyIncome: LiveData<Double> = _monthlyIncome

    private val _monthlyExpense = MutableLiveData<Double>()
    val monthlyExpense: LiveData<Double> = _monthlyExpense

    private val _dailySpending = MutableLiveData<Double>()
    val dailySpending: LiveData<Double> = _dailySpending

    private val _weeklyTrend = MutableLiveData<List<Pair<String, Float>>>()
    val weeklyTrend: LiveData<List<Pair<String, Float>>> = _weeklyTrend

    private val _accountName = MutableLiveData<String>()
    val accountName: LiveData<String> = _accountName

    private val _selectedAccountId = MutableLiveData(-1L)
    val selectedAccountId: LiveData<Long> = _selectedAccountId

    private val _accounts = MutableLiveData<List<FinancialAccountEntity>>()
    val accounts: LiveData<List<FinancialAccountEntity>> = _accounts

    private val _currency = MutableLiveData<String>()
    val currency: LiveData<String> = _currency

    private val _accountCurrencyMap = MutableLiveData<Map<Long, String>>()
    val accountCurrencyMap: LiveData<Map<Long, String>> = _accountCurrencyMap

    val categories: LiveData<List<CategoryEntity>> = liveData(Dispatchers.IO) {
        emitSource(categoryDao.getCategoriesForUser(userId))
    }

    val recentTransactions: LiveData<List<TransactionEntity>> = _selectedAccountId.switchMap { accountId ->
        if (accountId == -1L) txDao.getRecentTransactions(userId)
        else txDao.getRecentTransactionsByAccount(userId, accountId)
    }

    init {
        loadData()
    }

    fun loadData() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            com.financier.app.common.ScreenPerfTracker.traceSection("DashboardViewModel.loadData") {
                val settings = settingsDao.getSettingsByUser(userId)
            val targetCurrency = settings?.currency ?: "VND"

            val allAccounts = accountDao.getAllAccountsIncludingArchivedSync(userId)
            val accounts = allAccounts.filter { it.isActive }
            val accountCurrencyMap = allAccounts.associate { it.id to it.currency }
            val requestedAccountId = settings?.selectedAccountId ?: -1L
            val selectedAccountId = requestedAccountId.takeIf { id ->
                id == -1L || accounts.any { it.id == id }
            } ?: -1L
            val filteredAccounts = if (selectedAccountId == -1L) allAccounts else accounts.filter { it.id == selectedAccountId }

            val tz = TimeZone.getDefault()
            val nowMs = System.currentTimeMillis()
            val (month, yearInt) = DateFormatter.monthYearFromTimestamp(nowMs, tz)
            val monthRange = DateFormatter.monthRange(month, yearInt, tz)

            val scale = MoneyValidator.scaleForCurrency(targetCurrency)

            val txList = txDao.getTransactionsInRangeSync(userId, monthRange.startInclusiveMs, monthRange.endExclusiveMs)
            val scopedTxList = if (selectedAccountId == -1L) {
                txList
            } else {
                txList.filter { it.accountId == selectedAccountId }
            }
            var incomeBd = BigDecimal.ZERO
            var expenseBd = BigDecimal.ZERO
            for (tx in scopedTxList) {
                val accCurrency = accountCurrencyMap[tx.accountId] ?: "VND"
                val converted = MoneyValidator.convertExact(tx.amount, accCurrency, targetCurrency)
                if (tx.type == "INCOME") {
                    incomeBd = incomeBd.add(converted)
                } else {
                    expenseBd = expenseBd.add(converted)
                }
            }
            val income = incomeBd.setScale(scale, RoundingMode.HALF_UP).toDouble()
            val expense = expenseBd.setScale(scale, RoundingMode.HALF_UP).toDouble()

            val accountSums = txDao.getAccountBalanceSums(userId)
                .filter { selectedAccountId == -1L || it.accountId == selectedAccountId }
            var initialBalanceBd = BigDecimal.ZERO
            for (acc in filteredAccounts) {
                initialBalanceBd = initialBalanceBd.add(
                    MoneyValidator.convertExact(acc.initialBalance, acc.currency, targetCurrency)
                )
            }
            var netTxBd = BigDecimal.ZERO
            for (sumRow in accountSums) {
                val accCurrency = accountCurrencyMap[sumRow.accountId] ?: "VND"
                val sumBd = BigDecimal.valueOf(sumRow.totalCents, 2)
                val converted = MoneyValidator.convertExact(sumBd, accCurrency, targetCurrency)
                if (sumRow.type == "INCOME") {
                    netTxBd = netTxBd.add(converted)
                } else {
                    netTxBd = netTxBd.subtract(converted)
                }
            }
            val totalBalance = initialBalanceBd.add(netTxBd).setScale(scale, RoundingMode.HALF_UP).toDouble()

            val todayRange = DateFormatter.dayRangeFromTimestamp(nowMs, tz)
            // Unified 7-day rolling period: [start of (today - 6 days), start of tomorrow)
            // Always covers todayRange, so daily spending is derived cleanly without a duplicate query.
            val weeklyRange = DateFormatter.rollingDaysRange(7, nowMs, tz)
            val weeklyTxList = txDao.getTransactionsInRangeSync(
                userId,
                weeklyRange.startInclusiveMs,
                weeklyRange.endExclusiveMs
            ).filter { selectedAccountId == -1L || it.accountId == selectedAccountId }

            var dailyBd = BigDecimal.ZERO
            for (tx in weeklyTxList) {
                if (tx.type == "EXPENSE" && todayRange.contains(tx.dateMs)) {
                    val accCurrency = accountCurrencyMap[tx.accountId] ?: "VND"
                    dailyBd = dailyBd.add(MoneyValidator.convertExact(tx.amount, accCurrency, targetCurrency))
                }
            }
            val daily = dailyBd.setScale(scale, RoundingMode.HALF_UP).toDouble()

            val days = (0..6).map { i ->
                Calendar.getInstance(tz).apply {
                    timeInMillis = weeklyRange.startInclusiveMs
                    add(Calendar.DAY_OF_YEAR, i)
                }
            }
            val trendData = days.map { c ->
                val dayRange = DateFormatter.dayRangeFromTimestamp(c.timeInMillis, tz)
                val label = DateFormatter.formatDay(c.time, tz).take(3)
                var dayBd = BigDecimal.ZERO
                for (tx in weeklyTxList) {
                    if (tx.type == "EXPENSE" && dayRange.contains(tx.dateMs)) {
                        val accCurrency = accountCurrencyMap[tx.accountId] ?: "VND"
                        dayBd = dayBd.add(MoneyValidator.convertExact(tx.amount, accCurrency, targetCurrency))
                    }
                }
                val dayExpense = dayBd.setScale(scale, RoundingMode.HALF_UP).toDouble()
                Pair(label, dayExpense.toFloat())
            }

            val selAccount = filteredAccounts.firstOrNull()

            var budgetSpentBd = BigDecimal.ZERO
            var budgetLimitBd = BigDecimal.ZERO
            val countedTxIds = HashSet<Long>()
            for (b in db.budgetDao().getBudgetsByMonthSync(userId, month, yearInt)) {
                budgetLimitBd = budgetLimitBd.add(
                    MoneyValidator.convertExact(b.limitAmount, b.currency, targetCurrency)
                )
                for (tx in scopedTxList) {
                    if (tx.type == "EXPENSE" && com.financier.app.data.repository.TransactionFilter
                            .matchesCategory(tx, b.categoryId, b.category, "EXPENSE") &&
                        countedTxIds.add(tx.id)
                    ) {
                        budgetSpentBd = budgetSpentBd.add(
                            MoneyValidator.convertExact(tx.amount, accountCurrencyMap[tx.accountId] ?: "VND", targetCurrency)
                        )
                    }
                }
            }
            val budgetSpent = budgetSpentBd.setScale(scale, RoundingMode.HALF_UP).toDouble()
            val budgetLimit = budgetLimitBd.setScale(scale, RoundingMode.HALF_UP).toDouble()

            withContext(Dispatchers.Main) {
                if (_accountCurrencyMap.value != accountCurrencyMap) {
                    _accountCurrencyMap.value = accountCurrencyMap
                }
                if (_currency.value != targetCurrency) {
                    _currency.value = targetCurrency
                }
                val newBudget = budgetSpent to budgetLimit
                if (_budget.value != newBudget) {
                    _budget.value = newBudget
                }
                if (_balance.value != totalBalance) {
                    _balance.value = totalBalance
                }
                if (_monthlyIncome.value != income) {
                    _monthlyIncome.value = income
                }
                if (_monthlyExpense.value != expense) {
                    _monthlyExpense.value = expense
                }
                if (_dailySpending.value != daily) {
                    _dailySpending.value = daily
                }
                if (_weeklyTrend.value != trendData) {
                    _weeklyTrend.value = trendData
                }
                val displayAccountName = if (selectedAccountId == -1L) "" else selAccount?.name ?: "Tài khoản"
                if (_accountName.value != displayAccountName) {
                    _accountName.value = displayAccountName
                }
                if (_accounts.value != accounts) {
                    _accounts.value = accounts
                }
                if (_selectedAccountId.value != selectedAccountId) {
                    _selectedAccountId.value = selectedAccountId
                }
            }
            }
        }
    }

    fun selectAccount(accountId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            val settings = settingsDao.getSettingsByUser(userId) ?: return@launch
            settingsDao.updateSettings(settings.copy(selectedAccountId = accountId))
            loadData()
        }
    }

    class Factory(private val context: Context, private val userId: Long) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            @Suppress("UNCHECKED_CAST")
            return DashboardViewModel(context, userId) as T
        }
    }
}

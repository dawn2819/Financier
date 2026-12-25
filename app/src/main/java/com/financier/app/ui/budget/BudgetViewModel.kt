package com.financier.app.ui.budget

import android.content.Context
import androidx.lifecycle.*
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.DateFormatter
import com.financier.app.common.MoneyValidator
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.BudgetEntity
import com.financier.app.data.repository.BudgetAlertManager
import com.financier.app.data.repository.LedgerRepository
import com.financier.app.data.repository.TransactionFilter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Calendar
import java.util.TimeZone

data class BudgetItem(
    val budget: BudgetEntity,
    val categoryDisplayName: String,
    val iconKey: String,
    val colorHex: String,
    val isArchived: Boolean,
    val spent: Double,
    val convertedLimit: Double,
    val percentage: Int, // unclipped actual percentage (can exceed 100)
    val progressPercent: Int, // clamped 0..100 for progress bar widget
    val overageAmount: Double,
    val alertLevel: Int // 0, 80, or 100 evaluated in exact BigDecimal before rounding
)

class BudgetViewModel(context: Context, private val userId: Long) : ViewModel() {

    private val appContext = context.applicationContext
    private val db: AppDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { AppDatabase.getDatabase(appContext) }
    private val budgetDao by lazy { db.budgetDao() }
    private val txDao by lazy { db.transactionDao() }
    private val accountDao by lazy { db.financialAccountDao() }
    private val settingsDao by lazy { db.settingsDao() }
    private val categoryDao by lazy { db.categoryDao() }

    private var loadJob: Job? = null

    private val _currentMonth = MutableLiveData<Int>()
    private val _currentYear = MutableLiveData<Int>()

    private val _budgetItems = MutableLiveData<List<BudgetItem>>()
    val budgetItems: LiveData<List<BudgetItem>> = _budgetItems

    private val _totalBudget = MutableLiveData<Double>()
    val totalBudget: LiveData<Double> = _totalBudget

    private val _totalSpent = MutableLiveData<Double>()
    val totalSpent: LiveData<Double> = _totalSpent

    private val _projectedSpend = MutableLiveData<Double?>()
    val projectedSpend: LiveData<Double?> = _projectedSpend

    private val _overallPercentage = MutableLiveData<Int>()
    val overallPercentage: LiveData<Int> = _overallPercentage

    private val _currency = MutableLiveData<String>()
    val currency: LiveData<String> = _currency

    val monthLabel: LiveData<String> = MediatorLiveData<String>().apply {
        addSource(_currentMonth) { updateLabel(this) }
        addSource(_currentYear) { updateLabel(this) }
    }

    init {
        val cal = Calendar.getInstance()
        _currentMonth.value = cal.get(Calendar.MONTH) + 1
        _currentYear.value = cal.get(Calendar.YEAR)
        loadBudgets()
    }

    private fun updateLabel(liveData: MediatorLiveData<String>) {
        val month = _currentMonth.value ?: return
        val year = _currentYear.value ?: return
        val monthNames = listOf(
            "", "Tháng 1", "Tháng 2", "Tháng 3", "Tháng 4", "Tháng 5", "Tháng 6",
            "Tháng 7", "Tháng 8", "Tháng 9", "Tháng 10", "Tháng 11", "Tháng 12"
        )
        liveData.value = "${monthNames[month]}, $year"
    }

    fun loadBudgets() {
        val month = _currentMonth.value ?: return
        val year = _currentYear.value ?: return

        loadJob?.cancel()
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            val settings = settingsDao.getSettingsByUser(userId)
            val targetCurrency = settings?.currency ?: "VND"
            val scale = MoneyValidator.scaleForCurrency(targetCurrency)

            val accounts = accountDao.getAllAccountsIncludingArchivedSync(userId)
            val accountCurrencyMap = accounts.associate { it.id to it.currency }

            CategoryCatalog.ensureDefaultsForUser(categoryDao, userId, appContext)
            val categories = categoryDao.getCategoriesForUserSync(userId)
            val categoriesById = categories.associateBy { it.id }
            val categoriesByKey = CategoryCatalog.indexByTypeAndCode(categories)

            val budgets = budgetDao.getBudgetsByMonthSync(userId, month, year)
            val tz = TimeZone.getDefault()
            val monthRange = DateFormatter.monthRange(month, year, tz)
            val txList = txDao.getTransactionsInRangeSync(
                userId,
                monthRange.startInclusiveMs,
                monthRange.endExclusiveMs
            )

            val eightyFactor = BigDecimal("0.80")
            val items = budgets.map { budget ->
                var spentBd = BigDecimal.ZERO
                for (tx in txList) {
                    if (!tx.type.equals("EXPENSE", ignoreCase = true) || !tx.amount.isFinite()) continue
                    if (TransactionFilter.matchesCategory(tx, budget.categoryId, budget.category, "EXPENSE")) {
                        val accCurrency = accountCurrencyMap[tx.accountId] ?: "VND"
                        spentBd = spentBd.add(MoneyValidator.convertExact(tx.amount, accCurrency, targetCurrency))
                    }
                }
                val scaledSpentBd = spentBd.setScale(scale, RoundingMode.HALF_UP)
                val limitBd = MoneyValidator.convertExact(budget.limitAmount, budget.currency, targetCurrency)
                    .setScale(scale, RoundingMode.HALF_UP)
                val overageBd = scaledSpentBd.subtract(limitBd).max(BigDecimal.ZERO).setScale(scale, RoundingMode.HALF_UP)

                val alertLevel = when {
                    limitBd <= BigDecimal.ZERO -> 0
                    scaledSpentBd >= limitBd -> BudgetAlertManager.THRESHOLD_LIMIT
                    scaledSpentBd >= limitBd.multiply(eightyFactor) -> BudgetAlertManager.THRESHOLD_EARLY
                    else -> 0
                }

                val actualPct = if (limitBd > BigDecimal.ZERO) {
                    scaledSpentBd.multiply(BigDecimal(100))
                        .divide(limitBd, 0, RoundingMode.HALF_UP)
                        .toInt()
                        .coerceAtLeast(0)
                } else 0

                val catEntity = budget.categoryId?.let { categoriesById[it] }
                    ?: categoriesByKey["EXPENSE|${budget.category.lowercase()}"]
                val appearance = CategoryCatalog.resolveAppearance(
                    context = appContext,
                    categoryId = catEntity?.id ?: budget.categoryId,
                    code = catEntity?.code ?: budget.category,
                    type = "EXPENSE",
                    categoriesById = categoriesById,
                    categoriesByTypeAndCode = categoriesByKey
                )

                BudgetItem(
                    budget = budget,
                    categoryDisplayName = appearance.displayName,
                    iconKey = catEntity?.iconKey ?: budget.category,
                    colorHex = appearance.colorHex,
                    isArchived = appearance.isArchived,
                    spent = scaledSpentBd.toDouble(),
                    convertedLimit = limitBd.toDouble(),
                    percentage = actualPct,
                    progressPercent = actualPct.coerceIn(0, 100),
                    overageAmount = overageBd.toDouble(),
                    alertLevel = alertLevel
                )
            }

            val total = MoneyValidator.sumDecimals(items.map { it.convertedLimit }, targetCurrency).toDouble()
            val spent = MoneyValidator.sumDecimals(items.map { it.spent }, targetCurrency).toDouble()
            val overallPct = if (total > 0.0) ((spent / total) * 100).toInt().coerceAtLeast(0) else 0

            val today = Calendar.getInstance(tz)
            val targetMonth = month - 1
            val isCurrentMonth = today.get(Calendar.YEAR) == year && today.get(Calendar.MONTH) == targetMonth
            val projection = if (isCurrentMonth) {
                spent / today.get(Calendar.DAY_OF_MONTH) * today.getActualMaximum(Calendar.DAY_OF_MONTH)
            } else null

            withContext(Dispatchers.Main) {
                _currency.value = targetCurrency
                _budgetItems.value = items
                _totalBudget.value = total
                _totalSpent.value = spent
                _projectedSpend.value = projection
                _overallPercentage.value = overallPct
            }
        }
    }

    fun previousMonth() {
        val m = _currentMonth.value ?: return
        val y = _currentYear.value ?: return
        if (m == 1) { _currentMonth.value = 12; _currentYear.value = y - 1 }
        else _currentMonth.value = m - 1
        loadBudgets()
    }

    fun nextMonth() {
        val m = _currentMonth.value ?: return
        val y = _currentYear.value ?: return
        if (m == 12) { _currentMonth.value = 1; _currentYear.value = y + 1 }
        else _currentMonth.value = m + 1
        loadBudgets()
    }

    fun addBudget(categoryCode: String, categoryId: Long?, limit: Double) {
        if (!SessionManager.isSessionUnlocked(appContext) || userId <= 0L) return
        val month = _currentMonth.value ?: return
        val year = _currentYear.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            LedgerRepository.saveOrUpdateBudget(
                db = db,
                userId = userId,
                categoryCode = categoryCode,
                categoryId = categoryId,
                limit = limit,
                month = month,
                year = year,
                appContext = appContext
            )
            withContext(Dispatchers.Main) { loadBudgets() }
        }
    }

    fun deleteBudget(budget: BudgetEntity) {
        if (!SessionManager.isSessionUnlocked(appContext) || budget.userId != userId) return
        viewModelScope.launch(Dispatchers.IO) {
            budgetDao.deleteBudgetByIdForUser(budget.id, userId)
            withContext(Dispatchers.Main) { loadBudgets() }
        }
    }

    class Factory(private val context: Context, private val userId: Long) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            @Suppress("UNCHECKED_CAST")
            return BudgetViewModel(context, userId) as T
        }
    }
}

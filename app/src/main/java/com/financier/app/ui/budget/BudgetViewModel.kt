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
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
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

    private val _viewedMonthYear = MutableLiveData<Pair<Int, Int>>()
    /** Pair of (month 1..12, year) currently displayed by the Budget screen. */
    val viewedMonthYear: LiveData<Pair<Int, Int>> = _viewedMonthYear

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

    private val _monthLabel = MutableLiveData<String>()
    val monthLabel: LiveData<String> = _monthLabel

    init {
        val cal = Calendar.getInstance()
        setMonthYear(cal.get(Calendar.MONTH) + 1, cal.get(Calendar.YEAR))
        loadBudgets()
    }

    private fun setMonthYear(month: Int, year: Int) {
        _viewedMonthYear.value = month to year
        updateLabel(month, year)
    }

    private fun updateLabel(month: Int, year: Int) {
        val locale = Locale.getDefault()
        val cal = Calendar.getInstance(locale).apply {
            clear()
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month - 1)
            set(Calendar.DAY_OF_MONTH, 1)
        }
        val formatted = SimpleDateFormat("LLLL yyyy", locale).format(cal.time)
        _monthLabel.value = formatted.replaceFirstChar {
            if (it.isLowerCase()) it.titlecase(locale) else it.toString()
        }
    }

    fun loadBudgets() {
        val (month, year) = _viewedMonthYear.value ?: return
        updateLabel(month, year)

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

            var totalBudgetBd = BigDecimal.ZERO
            var totalSpentBd = BigDecimal.ZERO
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
                totalBudgetBd = totalBudgetBd.add(limitBd)
                totalSpentBd = totalSpentBd.add(scaledSpentBd)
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

            val scaledTotalBd = totalBudgetBd.setScale(scale, RoundingMode.HALF_UP)
            val scaledTotalSpentBd = totalSpentBd.setScale(scale, RoundingMode.HALF_UP)
            val total = scaledTotalBd.toDouble()
            val spent = scaledTotalSpentBd.toDouble()
            val overallPct = if (scaledTotalBd > BigDecimal.ZERO) {
                scaledTotalSpentBd.multiply(BigDecimal(100))
                    .divide(scaledTotalBd, 0, RoundingMode.HALF_UP)
                    .toInt()
                    .coerceAtLeast(0)
            } else 0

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
        val (m, y) = _viewedMonthYear.value ?: return
        if (m == 1) setMonthYear(12, y - 1) else setMonthYear(m - 1, y)
        loadBudgets()
    }

    fun nextMonth() {
        val (m, y) = _viewedMonthYear.value ?: return
        if (m == 12) setMonthYear(1, y + 1) else setMonthYear(m + 1, y)
        loadBudgets()
    }

    fun addBudget(categoryCode: String, categoryId: Long?, limit: Double) {
        if (!SessionManager.isSessionUnlocked(appContext) || userId <= 0L) return
        val (month, year) = _viewedMonthYear.value ?: return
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

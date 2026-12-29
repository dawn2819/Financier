package com.financier.app.ui.reports

import android.content.Context
import androidx.lifecycle.*
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.DateFormatter
import com.financier.app.common.HalfOpenDateRange
import com.financier.app.common.MoneyValidator
import com.financier.app.data.local.AppDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Calendar
import java.util.TimeZone

data class CategorySpending(
    val category: String,
    val displayName: String,
    val colorHex: String,
    val amount: Double,
    val percentage: Float,
    val categoryId: Long? = null
)

data class MonthlyComparison(val label: String, val income: Double, val expense: Double)

enum class TimeFilter { DAY, WEEK, MONTH, YEAR }

class ReportsViewModel(context: Context, private val userId: Long) : ViewModel() {

    private val appContext = context.applicationContext
    private val db: AppDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { AppDatabase.getDatabase(appContext) }
    private val txDao by lazy { db.transactionDao() }
    private val accountDao by lazy { db.financialAccountDao() }
    private val settingsDao by lazy { db.settingsDao() }
    private val categoryDao by lazy { db.categoryDao() }

    private var loadJob: Job? = null

    var hasPlayedPieAnimation: Boolean = false
    var hasPlayedBarAnimation: Boolean = false

    private val _filter = MutableLiveData(TimeFilter.MONTH)
    val filter: LiveData<TimeFilter> = _filter

    private val _categorySpending = MutableLiveData<List<CategorySpending>>()
    val categorySpending: LiveData<List<CategorySpending>> = _categorySpending

    private val _monthlyComparison = MutableLiveData<List<MonthlyComparison>>()
    val monthlyComparison: LiveData<List<MonthlyComparison>> = _monthlyComparison

    private val _totalExpense = MutableLiveData<Double>()
    val totalExpense: LiveData<Double> = _totalExpense

    private val _totalIncome = MutableLiveData<Double>()
    val totalIncome: LiveData<Double> = _totalIncome

    private val _currency = MutableLiveData<String>()
    val currency: LiveData<String> = _currency

    private val _weeklyTrend = MutableLiveData<List<Pair<String, Float>>>()
    val weeklyTrend: LiveData<List<Pair<String, Float>>> = _weeklyTrend

    init { loadData() }

    fun setFilter(f: TimeFilter) {
        _filter.value = f
        loadData()
    }

    fun loadData() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            val settings = settingsDao.getSettingsByUser(userId)
            val targetCurrency = settings?.currency ?: "VND"
            val accounts = accountDao.getAllAccountsIncludingArchivedSync(userId)
            val accountCurrencyMap = accounts.associate { it.id to it.currency }

            loadCategorySpending(targetCurrency, accountCurrencyMap)
            loadWeeklySpendingTrend(targetCurrency, accountCurrencyMap)
            loadMonthlyComparison(targetCurrency, accountCurrencyMap)
        }
    }

    private suspend fun loadWeeklySpendingTrend(
        targetCurrency: String,
        accountCurrencyMap: Map<Long, String>
    ) {
        val tz = TimeZone.getDefault()
        val nowMs = System.currentTimeMillis()
        val weeklyRange = DateFormatter.rollingDaysRange(7, nowMs, tz)
        val txs = txDao.getTransactionsInRangeSync(
            userId,
            weeklyRange.startInclusiveMs,
            weeklyRange.endExclusiveMs
        )
        val scale = MoneyValidator.scaleForCurrency(targetCurrency)
        val trend = (0..6).map { i ->
            val cal = Calendar.getInstance(tz).apply {
                timeInMillis = weeklyRange.startInclusiveMs
                add(Calendar.DAY_OF_YEAR, i)
            }
            val dayRange = DateFormatter.dayRangeFromTimestamp(cal.timeInMillis, tz)
            val label = DateFormatter.formatDay(cal.time, tz).take(3)
            var sumBd = BigDecimal.ZERO
            for (tx in txs) {
                if (tx.type == "EXPENSE" && dayRange.contains(tx.dateMs)) {
                    val accCur = accountCurrencyMap[tx.accountId] ?: "VND"
                    sumBd = sumBd.add(MoneyValidator.convertExact(tx.amount, accCur, targetCurrency))
                }
            }
            label to sumBd.setScale(scale, RoundingMode.HALF_UP).toDouble().toFloat()
        }
        withContext(Dispatchers.Main) {
            _weeklyTrend.value = trend
        }
    }

    private suspend fun loadCategorySpending(
        targetCurrency: String,
        accountCurrencyMap: Map<Long, String>
    ) {
        val currentFilter = _filter.value ?: TimeFilter.MONTH
        val range = resolveFilterRange(currentFilter)

        CategoryCatalog.ensureDefaultsForUser(categoryDao, userId, appContext)
        val categories = categoryDao.getCategoriesForUserSync(userId)
        val categoriesById = categories.associateBy { it.id }
        val categoriesByKey = CategoryCatalog.indexByTypeAndCode(categories)

        val txList = txDao.getTransactionsInRangeSync(userId, range.startInclusiveMs, range.endExclusiveMs)

        val scale = MoneyValidator.scaleForCurrency(targetCurrency)
        var totalExpenseBd = BigDecimal.ZERO
        var totalIncomeBd = BigDecimal.ZERO

        data class CatBucket(
            val code: String,
            val categoryId: Long?,
            val displayName: String,
            val colorHex: String,
            var total: BigDecimal
        )
        val buckets = linkedMapOf<String, CatBucket>()

        for (tx in txList) {
            val accCurrency = accountCurrencyMap[tx.accountId] ?: "VND"
            val converted = MoneyValidator.convertExact(tx.amount, accCurrency, targetCurrency)
            if (tx.type == "INCOME") {
                totalIncomeBd = totalIncomeBd.add(converted)
            } else if (tx.type == "EXPENSE") {
                totalExpenseBd = totalExpenseBd.add(converted)
                val resolvedEntity = tx.categoryId?.let { categoriesById[it] }
                    ?: categoriesByKey["EXPENSE|${tx.category.lowercase()}"]
                val bucketKey = resolvedEntity?.let { "id:${it.id}" } ?: "code:${tx.category.lowercase()}"
                val appearance = CategoryCatalog.resolveAppearance(
                    context = appContext,
                    categoryId = resolvedEntity?.id ?: tx.categoryId,
                    code = resolvedEntity?.code ?: tx.category,
                    type = "EXPENSE",
                    categoriesById = categoriesById,
                    categoriesByTypeAndCode = categoriesByKey
                )
                val existing = buckets[bucketKey]
                if (existing != null) {
                    existing.total = existing.total.add(converted)
                } else {
                    buckets[bucketKey] = CatBucket(
                        code = resolvedEntity?.code ?: tx.category,
                        categoryId = resolvedEntity?.id ?: tx.categoryId,
                        displayName = appearance.displayName,
                        colorHex = appearance.colorHex,
                        total = converted
                    )
                }
            }
        }

        val totalExpense = totalExpenseBd.setScale(scale, RoundingMode.HALF_UP).toDouble()
        val totalIncome = totalIncomeBd.setScale(scale, RoundingMode.HALF_UP).toDouble()
        val spending = buckets.values
            .map { bucket ->
                val amount = bucket.total.setScale(scale, RoundingMode.HALF_UP).toDouble()
                CategorySpending(
                    category = bucket.code,
                    displayName = bucket.displayName,
                    colorHex = bucket.colorHex,
                    amount = amount,
                    percentage = 0f,
                    categoryId = bucket.categoryId
                )
            }
            .filter { it.amount > 0.0 }

        val withPercentage = spending.map {
            it.copy(percentage = if (totalExpense > 0.0) (it.amount / totalExpense * 100).toFloat() else 0f)
        }.sortedByDescending { it.amount }

        withContext(Dispatchers.Main) {
            _currency.value = targetCurrency
            _categorySpending.value = withPercentage
            _totalExpense.value = totalExpense
            _totalIncome.value = totalIncome
        }
    }

    private suspend fun loadMonthlyComparison(
        targetCurrency: String,
        accountCurrencyMap: Map<Long, String>
    ) {
        val monthNames = listOf("T1", "T2", "T3", "T4", "T5", "T6", "T7", "T8", "T9", "T10", "T11", "T12")
        val scale = MoneyValidator.scaleForCurrency(targetCurrency)

        val tz = TimeZone.getDefault()
        val monthBuckets = (0..5).map { i ->
            val cal = Calendar.getInstance(tz).apply {
                set(Calendar.DAY_OF_MONTH, 1)
                add(Calendar.MONTH, -5 + i)
            }
            val month = cal.get(Calendar.MONTH) + 1
            val yearInt = cal.get(Calendar.YEAR)
            Triple(monthNames[month - 1], DateFormatter.monthRange(month, yearInt, tz), Pair(BigDecimal.ZERO, BigDecimal.ZERO))
        }

        val combinedStart = monthBuckets.first().second.startInclusiveMs
        val combinedEnd = monthBuckets.last().second.endExclusiveMs
        val allRangeTxs = txDao.getTransactionsInRangeSync(userId, combinedStart, combinedEnd)

        val incomeTotals = Array(monthBuckets.size) { BigDecimal.ZERO }
        val expenseTotals = Array(monthBuckets.size) { BigDecimal.ZERO }
        for (tx in allRangeTxs) {
            val accCurrency = accountCurrencyMap[tx.accountId] ?: "VND"
            val converted = MoneyValidator.convertExact(tx.amount, accCurrency, targetCurrency)
            val idx = monthBuckets.indexOfFirst { it.second.contains(tx.dateMs) }
            if (idx >= 0) {
                if (tx.type == "INCOME") {
                    incomeTotals[idx] = incomeTotals[idx].add(converted)
                } else if (tx.type == "EXPENSE") {
                    expenseTotals[idx] = expenseTotals[idx].add(converted)
                }
            }
        }

        val finalResult = monthBuckets.mapIndexed { idx, bucket ->
            MonthlyComparison(
                label = bucket.first,
                income = incomeTotals[idx].setScale(scale, RoundingMode.HALF_UP).toDouble(),
                expense = expenseTotals[idx].setScale(scale, RoundingMode.HALF_UP).toDouble()
            )
        }

        withContext(Dispatchers.Main) {
            _monthlyComparison.value = finalResult
        }
    }

    companion object {
        internal fun resolveFilterRange(
            filter: TimeFilter,
            nowMs: Long = System.currentTimeMillis(),
            timeZone: TimeZone = TimeZone.getDefault()
        ): HalfOpenDateRange {
            val (month, year) = DateFormatter.monthYearFromTimestamp(nowMs, timeZone)
            return when (filter) {
                TimeFilter.DAY -> DateFormatter.dayRangeFromTimestamp(nowMs, timeZone)
                TimeFilter.WEEK -> DateFormatter.rollingDaysRange(7, nowMs, timeZone)
                TimeFilter.MONTH -> DateFormatter.monthRange(month, year, timeZone)
                TimeFilter.YEAR -> DateFormatter.yearRange(year, timeZone)
            }
        }
    }

    class Factory(private val ctx: Context, private val userId: Long) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            @Suppress("UNCHECKED_CAST")
            return ReportsViewModel(ctx, userId) as T
        }
    }
}

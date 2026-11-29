package com.financier.app.data.repository

import android.content.Context
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.DateFormatter
import com.financier.app.common.HalfOpenDateRange
import com.financier.app.data.local.entity.CategoryEntity
import com.financier.app.data.local.entity.TransactionEntity
import java.util.Locale
import java.util.TimeZone

enum class TransactionPeriod {
    ALL,
    SELECTED_DAY,
    LAST_7_DAYS,
    MONTH,
    LAST_30_DAYS,
    YEAR
}

data class TransactionFilterCriteria(
    val query: String = "",
    val type: String = "ALL",
    val accountId: Long = -1L,
    val categoryId: Long? = null,
    val categoryCode: String? = null,
    val categoryType: String? = null,
    val period: TransactionPeriod = TransactionPeriod.ALL,
    val selectedDay: Triple<Int, Int, Int>? = null, // year, month (1-12), dayOfMonth
    val anchorNowMs: Long = System.currentTimeMillis(),
    val timeZone: TimeZone = TimeZone.getDefault()
)

/**
 * Unified filter and category-matching engine shared by transaction history, calendar browsing,
 * search, budgets, and reports so boundary semantics ([start, endExclusive)) stay identical.
 */
object TransactionFilter {

    fun resolveRange(criteria: TransactionFilterCriteria): HalfOpenDateRange? {
        return when (criteria.period) {
            TransactionPeriod.ALL -> null
            TransactionPeriod.SELECTED_DAY -> {
                val day = criteria.selectedDay
                if (day != null) {
                    DateFormatter.dayRange(day.first, day.second, day.third, criteria.timeZone)
                } else {
                    DateFormatter.dayRangeFromTimestamp(criteria.anchorNowMs, criteria.timeZone)
                }
            }
            TransactionPeriod.LAST_7_DAYS -> DateFormatter.rollingDaysRange(7, criteria.anchorNowMs, criteria.timeZone)
            TransactionPeriod.MONTH -> {
                val (m, y) = DateFormatter.monthYearFromTimestamp(criteria.anchorNowMs, criteria.timeZone)
                DateFormatter.monthRange(m, y, criteria.timeZone)
            }
            TransactionPeriod.LAST_30_DAYS -> DateFormatter.rollingDaysRange(30, criteria.anchorNowMs, criteria.timeZone)
            TransactionPeriod.YEAR -> {
                val (_, y) = DateFormatter.monthYearFromTimestamp(criteria.anchorNowMs, criteria.timeZone)
                DateFormatter.yearRange(y, criteria.timeZone)
            }
        }
    }

    fun matchesCategory(
        tx: TransactionEntity,
        targetCategoryId: Long?,
        targetCategoryCode: String?,
        targetCategoryType: String? = null
    ): Boolean {
        if (targetCategoryId == null && targetCategoryCode.isNullOrBlank()) return true
        if (targetCategoryType != null && !tx.type.equals(targetCategoryType, ignoreCase = true)) {
            return false
        }
        if (targetCategoryId != null && tx.categoryId != null) {
            return tx.categoryId == targetCategoryId
        }
        if (targetCategoryId != null && tx.categoryId == null && !targetCategoryCode.isNullOrBlank()) {
            return tx.category.equals(targetCategoryCode, ignoreCase = true)
        }
        return !targetCategoryCode.isNullOrBlank() && tx.category.equals(targetCategoryCode, ignoreCase = true)
    }

    fun filter(
        transactions: List<TransactionEntity>,
        criteria: TransactionFilterCriteria,
        categoriesById: Map<Long, CategoryEntity> = emptyMap(),
        categoriesByTypeAndCode: Map<String, CategoryEntity> = emptyMap(),
        context: Context? = null
    ): List<TransactionEntity> {
        val range = resolveRange(criteria)
        val trimmedQuery = criteria.query.trim().lowercase(Locale.getDefault())

        return transactions.filter predicate@{ tx ->
            val typeOk = criteria.type == "ALL" || tx.type.equals(criteria.type, ignoreCase = true)
            if (!typeOk) return@predicate false

            val accountOk = criteria.accountId == -1L || tx.accountId == criteria.accountId
            if (!accountOk) return@predicate false

            val rangeOk = range == null || range.contains(tx.dateMs)
            if (!rangeOk) return@predicate false

            val categoryOk = matchesCategory(
                tx = tx,
                targetCategoryId = criteria.categoryId,
                targetCategoryCode = criteria.categoryCode,
                targetCategoryType = criteria.categoryType
            )
            if (!categoryOk) return@predicate false

            if (trimmedQuery.isNotEmpty()) {
                val noteMatch = tx.note.lowercase(Locale.getDefault()).contains(trimmedQuery)
                val codeMatch = tx.category.lowercase(Locale.getDefault()).contains(trimmedQuery)
                val catName = resolveCategoryDisplayName(
                    tx = tx,
                    categoriesById = categoriesById,
                    categoriesByTypeAndCode = categoriesByTypeAndCode,
                    context = context
                )
                val nameMatch = catName.lowercase(Locale.getDefault()).contains(trimmedQuery)
                if (!noteMatch && !codeMatch && !nameMatch) return@predicate false
            }
            true
        }
    }

    fun resolveCategoryDisplayName(
        tx: TransactionEntity,
        categoriesById: Map<Long, CategoryEntity>,
        categoriesByTypeAndCode: Map<String, CategoryEntity>,
        context: Context?
    ): String {
        val byId = tx.categoryId?.let { categoriesById[it] }
        if (byId != null) return byId.name
        val byKey = categoriesByTypeAndCode["${tx.type.uppercase(Locale.US)}|${tx.category.lowercase(Locale.US)}"]
        if (byKey != null) return byKey.name
        return if (context != null) {
            CategoryCatalog.resolveAppearance(context, tx.categoryId, tx.category, tx.type, categoriesById, categoriesByTypeAndCode).displayName
        } else {
            tx.category
        }
    }
}

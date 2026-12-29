package com.financier.app.data.repository

import android.content.Context
import androidx.sqlite.db.SimpleSQLiteQuery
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

    fun matches(
        tx: TransactionEntity,
        criteria: TransactionFilterCriteria,
        categoriesById: Map<Long, CategoryEntity> = emptyMap(),
        categoriesByTypeAndCode: Map<String, CategoryEntity> = emptyMap(),
        context: Context? = null,
        resolvedRange: HalfOpenDateRange? = resolveRange(criteria),
        normalizedQuery: String = criteria.query.trim().lowercase(Locale.getDefault())
    ): Boolean {
        val typeOk = criteria.type == "ALL" || tx.type.equals(criteria.type, ignoreCase = true)
        if (!typeOk) return false

        val accountOk = criteria.accountId == -1L || tx.accountId == criteria.accountId
        if (!accountOk) return false

        val rangeOk = resolvedRange == null || resolvedRange.contains(tx.dateMs)
        if (!rangeOk) return false

        val categoryOk = matchesCategory(
            tx = tx,
            targetCategoryId = criteria.categoryId,
            targetCategoryCode = criteria.categoryCode,
            targetCategoryType = criteria.categoryType
        )
        if (!categoryOk) return false

        if (normalizedQuery.isNotEmpty()) {
            val noteMatch = tx.note.lowercase(Locale.getDefault()).contains(normalizedQuery)
            val codeMatch = tx.category.lowercase(Locale.getDefault()).contains(normalizedQuery)
            val catName = resolveCategoryDisplayName(
                tx = tx,
                categoriesById = categoriesById,
                categoriesByTypeAndCode = categoriesByTypeAndCode,
                context = context
            )
            val nameMatch = catName.lowercase(Locale.getDefault()).contains(normalizedQuery)
            if (!noteMatch && !codeMatch && !nameMatch) return false
        }
        return true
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
        return transactions.filter { tx ->
            matches(
                tx = tx,
                criteria = criteria,
                categoriesById = categoriesById,
                categoriesByTypeAndCode = categoriesByTypeAndCode,
                context = context,
                resolvedRange = range,
                normalizedQuery = trimmedQuery
            )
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

    /**
     * Returns true when [criteria] requires Kotlin Unicode evaluation beyond what SQLite
     * ASCII-only `LOWER()` / `LIKE` can evaluate cleanly (non-blank text search or category codes
     * with too many non-ASCII characters to enumerate safely in a SQL `IN (...)` list).
     */
    fun requiresInMemoryFilter(criteria: TransactionFilterCriteria): Boolean {
        if (criteria.query.isNotBlank()) return true
        val code = criteria.categoryCode
        return !code.isNullOrBlank() && buildSqliteLowerVariants(code) == null
    }

    /**
     * SQLite's built-in `LOWER()` only folds ASCII `A-Z`, leaving non-ASCII letters (e.g. Vietnamese
     * `Ă`, `Đ`, `Ô`) untouched. Enumerating case variants for non-ASCII characters keeps SQL
     * matching consistent with Kotlin's Unicode `equals(ignoreCase = true)` when bounded.
     */
    private fun buildSqliteLowerVariants(code: String, maxVariants: Int = 64): List<String>? {
        var variants = mutableListOf(StringBuilder())
        for (ch in code) {
            if (ch.code <= 127) {
                val lowerAscii = ch.lowercaseChar()
                for (sb in variants) sb.append(lowerAscii)
            } else {
                val forms = linkedSetOf(ch.lowercaseChar(), ch.uppercaseChar(), ch.titlecaseChar())
                if (variants.size * forms.size > maxVariants) {
                    return null
                }
                val next = ArrayList<StringBuilder>(variants.size * forms.size)
                for (sb in variants) {
                    for (form in forms) {
                        next.add(StringBuilder(sb).append(form))
                    }
                }
                variants = next
            }
        }
        return variants.map { it.toString() }.distinct()
    }

    /**
     * Builds a parameterized SQL query matching SQL-pushable filter criteria ([type], [accountId],
     * half-open [period]/[selectedDay] timestamp bounds, and [categoryId]/[categoryCode]),
     * ordered deterministically by `date_ms DESC, id DESC` with optional [limit]/[offset] windowing.
     */
    fun buildFilteredSqlQuery(
        userId: Long,
        criteria: TransactionFilterCriteria,
        limit: Int? = null,
        offset: Int = 0
    ): SimpleSQLiteQuery {
        val sql = StringBuilder("SELECT * FROM transactions WHERE user_id = ?")
        val args = ArrayList<Any>(12)
        args.add(userId)

        if (criteria.type != "ALL") {
            sql.append(" AND UPPER(type) = ?")
            args.add(criteria.type.uppercase(Locale.US))
        }

        if (criteria.accountId != -1L) {
            sql.append(" AND account_id = ?")
            args.add(criteria.accountId)
        }

        val range = resolveRange(criteria)
        if (range != null) {
            sql.append(" AND date_ms >= ? AND date_ms < ?")
            args.add(range.startInclusiveMs)
            args.add(range.endExclusiveMs)
        }

        val hasCatId = criteria.categoryId != null
        val hasCatCode = !criteria.categoryCode.isNullOrBlank()
        if (hasCatId || hasCatCode) {
            if (criteria.categoryType != null) {
                sql.append(" AND UPPER(type) = ?")
                args.add(criteria.categoryType.uppercase(Locale.US))
            }
            val codeVariants = if (hasCatCode) buildSqliteLowerVariants(criteria.categoryCode!!) else null
            if (hasCatId && hasCatCode) {
                if (codeVariants != null) {
                    val placeholders = codeVariants.joinToString(",") { "?" }
                    sql.append(" AND (category_id = ? OR (category_id IS NULL AND LOWER(category) IN (")
                    sql.append(placeholders).append(")))")
                    args.add(criteria.categoryId!!)
                    args.addAll(codeVariants)
                } else {
                    // Long non-ASCII category code: include legacy null category_id rows for Kotlin filter.
                    sql.append(" AND (category_id = ? OR category_id IS NULL)")
                    args.add(criteria.categoryId!!)
                }
            } else if (hasCatId) {
                sql.append(" AND category_id = ?")
                args.add(criteria.categoryId!!)
            } else if (hasCatCode && codeVariants != null) {
                if (codeVariants.size == 1) {
                    sql.append(" AND LOWER(category) = ?")
                    args.add(codeVariants[0])
                } else {
                    sql.append(" AND LOWER(category) IN (")
                    sql.append(codeVariants.joinToString(",") { "?" }).append(")")
                    args.addAll(codeVariants)
                }
            }
        }

        sql.append(" ORDER BY date_ms DESC, id DESC")
        if (limit != null) {
            require(limit > 0) { "limit must be positive" }
            require(offset >= 0) { "offset must be non-negative" }
            sql.append(" LIMIT ? OFFSET ?")
            args.add(limit)
            args.add(offset)
        }
        return SimpleSQLiteQuery(sql.toString(), args.toTypedArray())
    }
}

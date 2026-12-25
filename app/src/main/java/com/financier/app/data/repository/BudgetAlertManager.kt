package com.financier.app.data.repository

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.financier.app.R
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.DateFormatter
import com.financier.app.common.MoneyValidator
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.BudgetAlertEventEntity
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.TimeZone

/**
 * Evaluates monthly budgets in exact BigDecimal decimals prior to percentage rounding,
 * persists 80%/100% alert events atomically inside Room transactions, and guarantees each threshold
 * notifies at most once per (user, budget, period).
 */
object BudgetAlertManager {

    const val THRESHOLD_EARLY = 80
    const val THRESHOLD_LIMIT = 100
    private const val CHANNEL_ID = "budget_alerts_channel"

    private val FACTOR_80 = BigDecimal("0.80")

    data class PendingBudgetAlert(
        val alertId: Long,
        val userId: Long,
        val budgetId: Long,
        val periodKey: String,
        val categoryCode: String,
        val categoryId: Long?,
        val thresholdPercent: Int,
        val spentAmount: Double,
        val limitAmount: Double,
        val overageAmount: Double,
        val currency: String
    ) {
        fun stableNotificationId(): Int {
            return ("budget_${userId}_${budgetId}_${periodKey}_$thresholdPercent".hashCode()) and 0x7FFFFFFF
        }
    }

    /**
     * Evaluates budgets for every affected `(month, year)` pair inside the caller's active transaction.
     * If a single expense crosses both 80% and 100%, both events are recorded as passed, while only
     * the highest newly crossed level (100%) is returned for system notification dispatch.
     */
    suspend fun evaluateInTransaction(
        db: AppDatabase,
        userId: Long,
        affectedTimestamps: Collection<Long>,
        explicitPeriods: Collection<Pair<Int, Int>> = emptyList(),
        timeZone: TimeZone = TimeZone.getDefault(),
        nowMs: Long = System.currentTimeMillis()
    ): List<PendingBudgetAlert> {
        if (userId <= 0L) return emptyList()

        val periods = linkedSetOf<Pair<Int, Int>>()
        affectedTimestamps.forEach { ts ->
            periods.add(DateFormatter.monthYearFromTimestamp(ts, timeZone))
        }
        periods.addAll(explicitPeriods)
        if (periods.isEmpty()) return emptyList()

        val settings = db.settingsDao().getSettingsByUser(userId)
        val targetCurrency = settings?.currency ?: "VND"
        val scale = MoneyValidator.scaleForCurrency(targetCurrency)
        val accounts = db.financialAccountDao().getAllAccountsIncludingArchivedSync(userId)
        val accountCurrencyMap = accounts.associate { it.id to it.currency }

        val pendingToNotify = mutableListOf<PendingBudgetAlert>()

        for ((month, year) in periods) {
            val budgets = db.budgetDao().getBudgetsByMonthSync(userId, month, year)
            if (budgets.isEmpty()) continue

            val periodRange = DateFormatter.monthRange(month, year, timeZone)
            val periodKey = DateFormatter.monthPeriodKey(month, year)
            val monthTxs = db.transactionDao().getTransactionsInRangeSync(
                userId = userId,
                fromMs = periodRange.startInclusiveMs,
                toMs = periodRange.endExclusiveMs
            )

            for (budget in budgets) {
                if (!budget.limitAmount.isFinite() || budget.limitAmount <= 0.0) continue

                val limitBd = MoneyValidator.convertExact(budget.limitAmount, budget.currency, targetCurrency)
                    .setScale(scale, RoundingMode.HALF_UP)
                if (limitBd <= BigDecimal.ZERO) continue

                var spentBd = BigDecimal.ZERO
                for (tx in monthTxs) {
                    if (!tx.type.equals("EXPENSE", ignoreCase = true) || !tx.amount.isFinite()) continue
                    if (!TransactionFilter.matchesCategory(
                            tx = tx,
                            targetCategoryId = budget.categoryId,
                            targetCategoryCode = budget.category,
                            targetCategoryType = "EXPENSE"
                        )
                    ) {
                        continue
                    }
                    val accCur = accountCurrencyMap[tx.accountId] ?: "VND"
                    spentBd = spentBd.add(MoneyValidator.convertExact(tx.amount, accCur, targetCurrency))
                }
                val scaledSpentBd = spentBd.setScale(scale, RoundingMode.HALF_UP)
                val overageBd = scaledSpentBd.subtract(limitBd).max(BigDecimal.ZERO).setScale(scale, RoundingMode.HALF_UP)

                // Compare exact decimal amounts BEFORE integer percentage rounding.
                val eightyLimit = limitBd.multiply(FACTOR_80)
                val crossed100 = scaledSpentBd >= limitBd
                val crossed80 = scaledSpentBd >= eightyLimit
                if (!crossed80 && !crossed100) continue

                val existingEvents = db.budgetAlertDao()
                    .getAlertsForBudgetPeriodSync(userId, budget.id, periodKey)
                    .map { it.thresholdPercent }
                    .toSet()

                var highestNewThreshold = -1
                var highestAlertId = -1L

                if (crossed80 && THRESHOLD_EARLY !in existingEvents) {
                    val inserted80Id = db.budgetAlertDao().insertAlertIgnore(
                        BudgetAlertEventEntity(
                            userId = userId,
                            budgetId = budget.id,
                            periodKey = periodKey,
                            thresholdPercent = THRESHOLD_EARLY,
                            spentAmount = scaledSpentBd.toDouble(),
                            limitAmount = limitBd.toDouble(),
                            overageAmount = overageBd.toDouble(),
                            notified = false,
                            createdAt = nowMs
                        )
                    )
                    if (inserted80Id > 0L) {
                        highestNewThreshold = THRESHOLD_EARLY
                        highestAlertId = inserted80Id
                    }
                }

                if (crossed100 && THRESHOLD_LIMIT !in existingEvents) {
                    val inserted100Id = db.budgetAlertDao().insertAlertIgnore(
                        BudgetAlertEventEntity(
                            userId = userId,
                            budgetId = budget.id,
                            periodKey = periodKey,
                            thresholdPercent = THRESHOLD_LIMIT,
                            spentAmount = scaledSpentBd.toDouble(),
                            limitAmount = limitBd.toDouble(),
                            overageAmount = overageBd.toDouble(),
                            notified = false,
                            createdAt = nowMs
                        )
                    )
                    if (inserted100Id > 0L) {
                        highestNewThreshold = THRESHOLD_LIMIT
                        highestAlertId = inserted100Id
                    }
                }

                if (highestNewThreshold > 0 && highestAlertId > 0L) {
                    pendingToNotify.add(
                        PendingBudgetAlert(
                            alertId = highestAlertId,
                            userId = userId,
                            budgetId = budget.id,
                            periodKey = periodKey,
                            categoryCode = budget.category,
                            categoryId = budget.categoryId,
                            thresholdPercent = highestNewThreshold,
                            spentAmount = scaledSpentBd.toDouble(),
                            limitAmount = limitBd.toDouble(),
                            overageAmount = overageBd.toDouble(),
                            currency = targetCurrency
                        )
                    )
                }
            }
        }

        return pendingToNotify
    }

    internal fun canPostNotifications(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    /**
     * Dispatches Android system notifications ONLY after the transaction has committed,
     * only if notifications are enabled in profile settings, the session is unlocked for the same user,
     * and POST_NOTIFICATIONS permission is granted on API 33+.
     */
    suspend fun dispatchPostCommitNotifications(
        context: Context,
        db: AppDatabase,
        userId: Long,
        alerts: List<PendingBudgetAlert>
    ) {
        if (alerts.isEmpty()) return
        val appContext = context.applicationContext
        if (!SessionManager.isSessionUnlocked(appContext) || SessionManager.getUserId(appContext) != userId) {
            return
        }
        val settings = db.settingsDao().getSettingsByUser(userId)
        if (settings != null && !settings.notificationsOn) return
        if (!canPostNotifications(appContext)) return

        val notificationManager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                appContext.getString(R.string.budget_alert_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT
            )
            notificationManager.createNotificationChannel(channel)
        }

        val categories = db.categoryDao().getCategoriesForUserSync(userId)
        val categoriesById = categories.associateBy { it.id }
        val categoriesByKey = CategoryCatalog.indexByTypeAndCode(categories)

        for (alert in alerts) {
            val categoryName = CategoryCatalog.resolveAppearance(
                context = appContext,
                categoryId = alert.categoryId,
                code = alert.categoryCode,
                type = "EXPENSE",
                categoriesById = categoriesById,
                categoriesByTypeAndCode = categoriesByKey
            ).displayName

            val title = if (alert.thresholdPercent >= THRESHOLD_LIMIT) {
                appContext.getString(R.string.budget_alert_limit_title, categoryName)
            } else {
                appContext.getString(R.string.budget_alert_early_title, categoryName)
            }
            val spentText = CurrencyFormatter.formatShort(alert.spentAmount, alert.currency)
            val limitText = CurrencyFormatter.formatShort(alert.limitAmount, alert.currency)
            val body = if (alert.overageAmount > 0.0) {
                val overText = CurrencyFormatter.formatShort(alert.overageAmount, alert.currency)
                appContext.getString(R.string.budget_alert_over_body, spentText, limitText, overText)
            } else if (alert.thresholdPercent >= THRESHOLD_LIMIT) {
                appContext.getString(R.string.budget_alert_reached_body, spentText, limitText)
            } else {
                appContext.getString(R.string.budget_alert_early_body, spentText, limitText)
            }

            val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_sakura)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .build()

            notificationManager.notify(alert.stableNotificationId(), notification)
            db.budgetAlertDao().markNotified(alert.alertId, userId)
        }
    }
}

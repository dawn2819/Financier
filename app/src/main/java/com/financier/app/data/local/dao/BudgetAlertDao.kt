package com.financier.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.financier.app.data.local.entity.BudgetAlertEventEntity

@Dao
interface BudgetAlertDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAlertIgnore(alert: BudgetAlertEventEntity): Long

    @Query(
        "SELECT * FROM budget_alert_events " +
            "WHERE user_id = :userId AND budget_id = :budgetId AND period_key = :periodKey " +
            "ORDER BY threshold_percent ASC"
    )
    suspend fun getAlertsForBudgetPeriodSync(
        userId: Long,
        budgetId: Long,
        periodKey: String
    ): List<BudgetAlertEventEntity>

    @Query(
        "SELECT * FROM budget_alert_events " +
            "WHERE user_id = :userId AND period_key = :periodKey " +
            "ORDER BY created_at DESC"
    )
    suspend fun getAlertsForPeriodSync(userId: Long, periodKey: String): List<BudgetAlertEventEntity>

    @Query("SELECT * FROM budget_alert_events WHERE user_id = :userId ORDER BY created_at ASC")
    suspend fun getAllAlertsForUserSync(userId: Long): List<BudgetAlertEventEntity>

    @Query("UPDATE budget_alert_events SET notified = 1 WHERE id = :alertId AND user_id = :userId")
    suspend fun markNotified(alertId: Long, userId: Long)
}

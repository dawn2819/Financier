package com.financier.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "budget_alert_events",
    foreignKeys = [
        ForeignKey(
            entity = UserEntity::class,
            parentColumns = ["id"],
            childColumns = ["user_id"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = BudgetEntity::class,
            parentColumns = ["id"],
            childColumns = ["budget_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index("user_id"),
        Index("budget_id"),
        Index(value = ["user_id", "budget_id", "period_key", "threshold_percent"], unique = true)
    ]
)
data class BudgetAlertEventEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    @ColumnInfo(name = "user_id")
    val userId: Long,

    @ColumnInfo(name = "budget_id")
    val budgetId: Long,

    @ColumnInfo(name = "period_key")
    val periodKey: String, // "YYYY-MM"

    @ColumnInfo(name = "threshold_percent")
    val thresholdPercent: Int, // 80 or 100

    @ColumnInfo(name = "spent_amount")
    val spentAmount: Double,

    @ColumnInfo(name = "limit_amount")
    val limitAmount: Double,

    @ColumnInfo(name = "overage_amount")
    val overageAmount: Double,

    @ColumnInfo(name = "notified")
    val notified: Boolean = false,

    @ColumnInfo(name = "created_at")
    val createdAt: Long = System.currentTimeMillis()
)

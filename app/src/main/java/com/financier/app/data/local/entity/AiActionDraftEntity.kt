package com.financier.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "ai_action_drafts",
    foreignKeys = [
        ForeignKey(
            entity = UserEntity::class,
            parentColumns = ["id"],
            childColumns = ["user_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index("user_id"),
        Index(value = ["user_id", "status"])
    ]
)
data class AiActionDraftEntity(
    @PrimaryKey
    @ColumnInfo(name = "draft_id")
    val draftId: String,

    @ColumnInfo(name = "user_id")
    val userId: Long,

    @ColumnInfo(name = "session_token_hash")
    val sessionTokenHash: String,

    @ColumnInfo(name = "action_type")
    val actionType: String, // "ADD_MANUAL_TRANSACTION" | "ADJUST_BUDGET"

    @ColumnInfo(name = "status")
    val status: String = "PENDING", // "PENDING" | "CONSUMED" | "CANCELLED" | "EXPIRED" | "INVALIDATED"

    @ColumnInfo(name = "tx_type")
    val txType: String? = null, // "EXPENSE" | "INCOME"

    @ColumnInfo(name = "account_id")
    val accountId: Long? = null,

    @ColumnInfo(name = "account_name")
    val accountName: String? = null,

    @ColumnInfo(name = "currency")
    val currency: String = "VND",

    @ColumnInfo(name = "category_id")
    val categoryId: Long? = null,

    @ColumnInfo(name = "category_code")
    val categoryCode: String,

    @ColumnInfo(name = "category_name")
    val categoryName: String,

    @ColumnInfo(name = "amount")
    val amount: Double,

    @ColumnInfo(name = "old_limit_amount")
    val oldLimitAmount: Double? = null,

    @ColumnInfo(name = "note")
    val note: String = "",

    @ColumnInfo(name = "date_ms")
    val dateMs: Long = 0L,

    @ColumnInfo(name = "budget_id")
    val budgetId: Long? = null,

    @ColumnInfo(name = "budget_month")
    val budgetMonth: Int? = null,

    @ColumnInfo(name = "budget_year")
    val budgetYear: Int? = null,

    @ColumnInfo(name = "target_version")
    val targetVersion: Int = 0,

    @ColumnInfo(name = "created_at")
    val createdAt: Long = System.currentTimeMillis(),

    @ColumnInfo(name = "expires_at")
    val expiresAt: Long,

    @ColumnInfo(name = "consumed_at")
    val consumedAt: Long? = null
)

package com.financier.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "transactions",
    foreignKeys = [
        ForeignKey(
            entity = UserEntity::class,
            parentColumns = ["id"],
            childColumns = ["user_id"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = FinancialAccountEntity::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index("user_id"), 
        Index("account_id"),
        Index(value = ["user_id", "date_ms"]),
        Index(value = ["user_id", "type", "date_ms"]),
        Index(value = ["user_id", "category_id"])
    ]
)
data class TransactionEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    @ColumnInfo(name = "user_id")
    val userId: Long,

    @ColumnInfo(name = "account_id")
    val accountId: Long,

    @ColumnInfo(name = "amount")
    val amount: Double,

    @ColumnInfo(name = "type")
    val type: String, // "INCOME" | "EXPENSE"

    @ColumnInfo(name = "category")
    val category: String, // "food", "transport", "shopping", ...

    @ColumnInfo(name = "category_id")
    val categoryId: Long? = null,

    @ColumnInfo(name = "note")
    val note: String = "",

    @ColumnInfo(name = "date_ms")
    val dateMs: Long = System.currentTimeMillis(),

    @ColumnInfo(name = "is_sms_synced")
    val isSmsSynced: Boolean = false,

    @ColumnInfo(name = "link_type")
    val linkType: String? = null,

    @ColumnInfo(name = "link_id")
    val linkId: String? = null,

    @ColumnInfo(name = "version", defaultValue = "1")
    val version: Int = 1,

    @ColumnInfo(name = "created_at")
    val createdAt: Long = System.currentTimeMillis()
)

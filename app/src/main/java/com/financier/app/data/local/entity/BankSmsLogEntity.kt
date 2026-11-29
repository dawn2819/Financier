package com.financier.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "bank_sms_logs",
    indices = [
        Index(value = ["user_id", "dedup_key"], unique = true),
        Index(value = ["user_id", "timestamp"])
    ]
)
data class BankSmsLogEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    @ColumnInfo(name = "user_id")
    val userId: Long,

    @ColumnInfo(name = "sms_body")
    val smsBody: String,

    @ColumnInfo(name = "sender")
    val sender: String,

    @ColumnInfo(name = "timestamp")
    val timestamp: Long,

    @ColumnInfo(name = "transaction_id")
    val transactionId: Long,

    @ColumnInfo(name = "dedup_key")
    val dedupKey: String,

    @ColumnInfo(name = "created_at")
    val createdAt: Long = System.currentTimeMillis()
)

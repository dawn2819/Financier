package com.financier.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "p2p_transfers",
    foreignKeys = [
        ForeignKey(
            entity = UserEntity::class,
            parentColumns = ["id"],
            childColumns = ["sender_user_id"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = UserEntity::class,
            parentColumns = ["id"],
            childColumns = ["recipient_user_id"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = FinancialAccountEntity::class,
            parentColumns = ["id"],
            childColumns = ["sender_account_id"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = FinancialAccountEntity::class,
            parentColumns = ["id"],
            childColumns = ["recipient_account_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["client_request_id"], unique = true),
        Index("sender_user_id"),
        Index("recipient_user_id"),
        Index("sender_account_id"),
        Index("recipient_account_id")
    ]
)
data class P2pTransferEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    @ColumnInfo(name = "client_request_id")
    val clientRequestId: String,

    @ColumnInfo(name = "sender_user_id")
    val senderUserId: Long,

    @ColumnInfo(name = "recipient_user_id")
    val recipientUserId: Long,

    @ColumnInfo(name = "sender_account_id")
    val senderAccountId: Long,

    @ColumnInfo(name = "recipient_account_id")
    val recipientAccountId: Long,

    @ColumnInfo(name = "currency")
    val currency: String,

    @ColumnInfo(name = "amount")
    val amount: Double,

    @ColumnInfo(name = "note")
    val note: String,

    @ColumnInfo(name = "tx_code")
    val txCode: String,

    @ColumnInfo(name = "status")
    val status: String = "COMPLETED",

    @ColumnInfo(name = "sender_tx_id")
    val senderTxId: Long,

    @ColumnInfo(name = "recipient_tx_id")
    val recipientTxId: Long,

    @ColumnInfo(name = "created_at")
    val createdAt: Long = System.currentTimeMillis()
)

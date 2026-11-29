package com.financier.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Privacy-safe audit record for AI action proposals.
 * Intentionally stores ONLY action type, internal IDs, timestamp, and outcome
 * (never prompt text, notes, PINs, card digits, or API keys).
 */
@Entity(
    tableName = "ai_action_audit_logs",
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
        Index(value = ["user_id", "timestamp_ms"])
    ]
)
data class AiActionAuditEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    @ColumnInfo(name = "user_id")
    val userId: Long,

    @ColumnInfo(name = "action_type")
    val actionType: String,

    @ColumnInfo(name = "draft_id")
    val draftId: String,

    @ColumnInfo(name = "target_internal_id")
    val targetInternalId: Long? = null,

    @ColumnInfo(name = "timestamp_ms")
    val timestampMs: Long = System.currentTimeMillis(),

    @ColumnInfo(name = "outcome")
    val outcome: String // "EXECUTED" | "CANCELLED" | "EXPIRED" | "VERSION_CONFLICT" | "SESSION_INVALIDATED" | "REJECTED"
)

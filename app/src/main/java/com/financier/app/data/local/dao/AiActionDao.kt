package com.financier.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.financier.app.data.local.entity.AiActionAuditEntity
import com.financier.app.data.local.entity.AiActionDraftEntity

@Dao
interface AiActionDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertDraft(draft: AiActionDraftEntity)

    @Query("SELECT * FROM ai_action_drafts WHERE draft_id = :draftId AND user_id = :userId LIMIT 1")
    suspend fun getDraftByIdForUser(draftId: String, userId: Long): AiActionDraftEntity?

    @Query(
        "UPDATE ai_action_drafts SET status = 'CONSUMED', consumed_at = :consumedAt " +
            "WHERE draft_id = :draftId AND user_id = :userId AND status = 'PENDING'"
    )
    suspend fun markDraftConsumedIfPending(draftId: String, userId: Long, consumedAt: Long): Int

    @Query(
        "UPDATE ai_action_drafts SET status = :newStatus " +
            "WHERE draft_id = :draftId AND user_id = :userId AND status = 'PENDING'"
    )
    suspend fun updatePendingDraftStatus(draftId: String, userId: Long, newStatus: String): Int

    @Query("UPDATE ai_action_drafts SET status = 'INVALIDATED' WHERE user_id = :userId AND status = 'PENDING'")
    suspend fun invalidateAllPendingForUser(userId: Long): Int

    @Query("SELECT * FROM ai_action_drafts WHERE user_id = :userId AND status = 'PENDING' ORDER BY created_at DESC")
    suspend fun getPendingDraftsForUserSync(userId: Long): List<AiActionDraftEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAuditLog(log: AiActionAuditEntity): Long

    @Query("SELECT * FROM ai_action_audit_logs WHERE user_id = :userId ORDER BY timestamp_ms DESC")
    suspend fun getAuditLogsForUserSync(userId: Long): List<AiActionAuditEntity>
}

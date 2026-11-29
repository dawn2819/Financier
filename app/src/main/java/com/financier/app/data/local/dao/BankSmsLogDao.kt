package com.financier.app.data.local.dao

import androidx.room.*
import com.financier.app.data.local.entity.BankSmsLogEntity

@Dao
interface BankSmsLogDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertLog(log: BankSmsLogEntity): Long

    @Query(
        """
        SELECT COUNT(*) FROM bank_sms_logs
        WHERE user_id = :userId
          AND sms_body = :smsBody
          AND timestamp >= :minTs AND timestamp <= :maxTs
        """
    )
    suspend fun countRecentDuplicate(userId: Long, smsBody: String, minTs: Long, maxTs: Long): Int

    @Query("SELECT COUNT(*) FROM bank_sms_logs WHERE user_id = :userId AND dedup_key = :dedupKey")
    suspend fun countByDedupKey(userId: Long, dedupKey: String): Int

    @Query("SELECT * FROM bank_sms_logs WHERE user_id = :userId ORDER BY timestamp DESC")
    suspend fun getLogsByUserSync(userId: Long): List<BankSmsLogEntity>
}

package com.financier.app.data.local.dao

import androidx.lifecycle.LiveData
import androidx.room.*
import com.financier.app.data.local.entity.FinancialAccountEntity

@Dao
interface FinancialAccountDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAccount(account: FinancialAccountEntity): Long

    @Update
    suspend fun updateAccount(account: FinancialAccountEntity)

    @Delete
    suspend fun deleteAccount(account: FinancialAccountEntity)

    @Query("SELECT * FROM financial_accounts WHERE user_id = :userId AND is_active = 1 ORDER BY created_at ASC")
    fun getAccountsByUser(userId: Long): LiveData<List<FinancialAccountEntity>>

    @Query("SELECT * FROM financial_accounts WHERE user_id = :userId AND is_active = 1 ORDER BY created_at ASC")
    suspend fun getAccountsByUserSync(userId: Long): List<FinancialAccountEntity>

    @Query("SELECT * FROM financial_accounts WHERE user_id = :userId ORDER BY created_at ASC")
    suspend fun getAllAccountsIncludingArchivedSync(userId: Long): List<FinancialAccountEntity>

    @Query("UPDATE financial_accounts SET is_active = 0, is_linked = 0 WHERE id = :accountId AND user_id = :userId")
    suspend fun archiveAccountByIdForUser(accountId: Long, userId: Long): Int

    @Query("SELECT * FROM financial_accounts WHERE id = :accountId LIMIT 1")
    suspend fun getAccountById(accountId: Long): FinancialAccountEntity?

    @Query("SELECT * FROM financial_accounts WHERE id = :accountId AND user_id = :userId LIMIT 1")
    suspend fun getAccountByIdForUser(accountId: Long, userId: Long): FinancialAccountEntity?

    @Query("SELECT * FROM financial_accounts WHERE user_id = :userId AND is_active = 1 AND account_type = 'BANK' AND is_linked = 1 ORDER BY created_at ASC")
    suspend fun getLinkedBankAccountsSync(userId: Long): List<FinancialAccountEntity>

    @Query("DELETE FROM financial_accounts WHERE id = :accountId AND user_id = :userId")
    suspend fun deleteAccountByIdForUser(accountId: Long, userId: Long): Int

    @Query("SELECT COUNT(*) FROM financial_accounts WHERE user_id = :userId")
    suspend fun getAccountCount(userId: Long): Int
}

package com.financier.app.data.local.dao

import androidx.lifecycle.LiveData
import androidx.paging.PagingSource
import androidx.room.*
import androidx.sqlite.db.SupportSQLiteQuery
import com.financier.app.data.local.entity.TransactionEntity

@Dao
interface TransactionDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTransaction(transaction: TransactionEntity): Long

    @Update
    suspend fun updateTransaction(transaction: TransactionEntity)

    @Delete
    suspend fun deleteTransaction(transaction: TransactionEntity)

    @Query("DELETE FROM transactions WHERE id = :transactionId AND user_id = :userId")
    suspend fun deleteByIdForUser(transactionId: Long, userId: Long): Int

    @Query("SELECT * FROM transactions WHERE id = :transactionId AND user_id = :userId LIMIT 1")
    suspend fun getTransactionByIdForUser(transactionId: Long, userId: Long): TransactionEntity?

    @Query("SELECT * FROM transactions WHERE user_id = :userId AND account_id = :accountId ORDER BY date_ms DESC")
    suspend fun getTransactionsForAccountSync(userId: Long, accountId: Long): List<TransactionEntity>

    @Query("SELECT COUNT(*) FROM transactions WHERE user_id = :userId AND account_id = :accountId")
    suspend fun countTransactionsForAccount(userId: Long, accountId: Long): Int

    // Lấy tất cả giao dịch của user, sắp xếp theo ngày mới nhất
    @Query("SELECT * FROM transactions WHERE user_id = :userId ORDER BY date_ms DESC")
    fun getAllTransactions(userId: Long): LiveData<List<TransactionEntity>>

    // 5 giao dịch gần nhất cho Dashboard
    @Query("SELECT * FROM transactions WHERE user_id = :userId ORDER BY date_ms DESC LIMIT 5")
    fun getRecentTransactions(userId: Long): LiveData<List<TransactionEntity>>

    @Query("SELECT * FROM transactions WHERE user_id = :userId AND account_id = :accountId ORDER BY date_ms DESC LIMIT 5")
    fun getRecentTransactionsByAccount(userId: Long, accountId: Long): LiveData<List<TransactionEntity>>

    // Giao dịch theo khoảng thời gian nửa mở [fromMs, toMs) theo múi giờ chuẩn hóa
    @Query("SELECT * FROM transactions WHERE user_id = :userId AND date_ms >= :fromMs AND date_ms < :toMs ORDER BY date_ms DESC")
    fun getTransactionsInRange(userId: Long, fromMs: Long, toMs: Long): LiveData<List<TransactionEntity>>

    // Chi tiêu theo ngày/khoảng [fromMs, toMs)
    @Query("""
        SELECT COALESCE(SUM(amount), 0) FROM transactions 
        WHERE user_id = :userId 
        AND type = 'EXPENSE'
        AND date_ms >= :fromMs AND date_ms < :toMs
    """)
    suspend fun getExpenseBetween(userId: Long, fromMs: Long, toMs: Long): Double

    // Giao dịch theo account (ràng buộc chủ sở hữu)
    @Query("SELECT * FROM transactions WHERE user_id = :userId AND account_id = :accountId ORDER BY date_ms DESC")
    fun getTransactionsByAccount(userId: Long, accountId: Long): LiveData<List<TransactionEntity>>

    // Search theo note hoặc category
    @Query("""
        SELECT * FROM transactions 
        WHERE user_id = :userId 
        AND (note LIKE '%' || :query || '%' OR category LIKE '%' || :query || '%')
        ORDER BY date_ms DESC
    """)
    fun searchTransactions(userId: Long, query: String): LiveData<List<TransactionEntity>>

    // Chi tiêu theo category trong khoảng thời gian [fromMs, toMs)
    @Query("""
        SELECT COALESCE(SUM(amount), 0) FROM transactions 
        WHERE user_id = :userId 
        AND type = 'EXPENSE'
        AND category = :category
        AND date_ms >= :fromMs AND date_ms < :toMs
    """)
    suspend fun getExpenseBetweenByCategory(userId: Long, fromMs: Long, toMs: Long, category: String): Double

    // Thu nhập trong khoảng thời gian [fromMs, toMs)
    @Query("""
        SELECT COALESCE(SUM(amount), 0) FROM transactions 
        WHERE user_id = :userId 
        AND type = 'INCOME'
        AND date_ms >= :fromMs AND date_ms < :toMs
    """)
    suspend fun getIncomeBetween(userId: Long, fromMs: Long, toMs: Long): Double

    @Query("""
        SELECT COALESCE(SUM(amount), 0) FROM transactions 
        WHERE user_id = :userId 
        AND type = 'INCOME'
        AND date_ms >= :fromMs AND date_ms < :toMs
    """)
    suspend fun getTotalIncomeRange(userId: Long, fromMs: Long, toMs: Long): Double

    @Query("""
        SELECT COALESCE(SUM(amount), 0) FROM transactions 
        WHERE user_id = :userId 
        AND type = 'EXPENSE'
        AND date_ms >= :fromMs AND date_ms < :toMs
    """)
    suspend fun getTotalExpenseRange(userId: Long, fromMs: Long, toMs: Long): Double

    @Query("""
        SELECT category, COALESCE(SUM(amount), 0) AS amount FROM transactions 
        WHERE user_id = :userId 
        AND type = 'EXPENSE'
        AND date_ms >= :fromMs AND date_ms < :toMs
        GROUP BY category
    """)
    suspend fun getExpenseByCategoryRange(userId: Long, fromMs: Long, toMs: Long): List<CategorySum>

    @Query("""
        SELECT account_id AS accountId, type AS type, COALESCE(SUM(CAST(ROUND(amount * 100.0) AS INTEGER)), 0) AS totalCents
        FROM transactions
        WHERE user_id = :userId
        GROUP BY account_id, type
    """)
    suspend fun getAccountBalanceSums(userId: Long): List<AccountTypeSum>

    @Query("SELECT * FROM transactions WHERE user_id = :userId AND date_ms >= :fromMs AND date_ms < :toMs ORDER BY date_ms DESC")
    suspend fun getTransactionsInRangeSync(userId: Long, fromMs: Long, toMs: Long): List<TransactionEntity>

    @Query("SELECT * FROM transactions WHERE user_id = :userId ORDER BY date_ms DESC")
    suspend fun getAllTransactionsSync(userId: Long): List<TransactionEntity>

    @RawQuery(observedEntities = [TransactionEntity::class])
    fun getPagedTransactions(query: SupportSQLiteQuery): PagingSource<Int, TransactionEntity>

    /**
     * Executes a parameterized [SupportSQLiteQuery] (including bounded `LIMIT ? OFFSET ?` windows
     * built by [com.financier.app.data.repository.TransactionFilter.buildFilteredSqlQuery]).
     */
    @RawQuery
    suspend fun getFilteredTransactionsSync(query: SupportSQLiteQuery): List<TransactionEntity>
}

data class AccountTypeSum(
    val accountId: Long,
    val type: String,
    val totalCents: Long
)

data class CategorySum(
    val category: String,
    val amount: Double
)

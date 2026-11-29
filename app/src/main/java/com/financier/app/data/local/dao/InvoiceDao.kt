package com.financier.app.data.local.dao

import androidx.lifecycle.LiveData
import androidx.room.*
import com.financier.app.data.local.entity.InvoiceEntity

@Dao
interface InvoiceDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertInvoice(invoice: InvoiceEntity): Long

    @Update
    suspend fun updateInvoice(invoice: InvoiceEntity)

    @Delete
    suspend fun deleteInvoice(invoice: InvoiceEntity)

    @Query(
        """
        SELECT * FROM invoices
        WHERE LOWER(bill_code) = LOWER(:billCode)
          AND (LOWER(target_username) = LOWER(:username) OR UPPER(target_username) = 'ALL')
        LIMIT 1
        """
    )
    suspend fun getPayableInvoiceByCode(billCode: String, username: String): InvoiceEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM invoices WHERE LOWER(bill_code) = LOWER(:billCode))")
    suspend fun invoiceCodeExists(billCode: String): Boolean

    @Query("SELECT * FROM invoices WHERE LOWER(target_username) = LOWER(:username) OR UPPER(target_username) = 'ALL' ORDER BY due_date_ms ASC")
    fun getInvoicesForUser(username: String): LiveData<List<InvoiceEntity>>

    @Query("SELECT * FROM invoices WHERE (LOWER(target_username) = LOWER(:username) OR UPPER(target_username) = 'ALL') AND status = 'UNPAID' ORDER BY due_date_ms ASC")
    suspend fun getUnpaidInvoicesForUserSync(username: String): List<InvoiceEntity>

    @Query(
        """
        SELECT * FROM invoices
        WHERE LOWER(target_username) = LOWER(:username)
           OR UPPER(target_username) = 'ALL'
           OR creator_id = :userId
        ORDER BY created_at DESC
        """
    )
    suspend fun getVisibleInvoicesForUserSync(username: String, userId: Long): List<InvoiceEntity>

    @Query(
        """
        UPDATE invoices
        SET status = 'PAID', paid_at_ms = :paidAtMs, paid_by_user_id = :paidByUserId
        WHERE id = :invoiceId
          AND status = 'UNPAID'
          AND (LOWER(target_username) = LOWER(:username) OR UPPER(target_username) = 'ALL')
        """
    )
    suspend fun markInvoicePaidIfAllowed(
        invoiceId: Long,
        username: String,
        paidByUserId: Long,
        paidAtMs: Long
    ): Int

    @Query("SELECT * FROM invoices WHERE creator_id = :creatorId ORDER BY created_at DESC")
    suspend fun getInvoicesByCreatorSync(creatorId: Long): List<InvoiceEntity>

    @Query("SELECT * FROM invoices WHERE creator_id = :creatorId ORDER BY created_at DESC")
    fun getInvoicesByCreator(creatorId: Long): LiveData<List<InvoiceEntity>>

    @Query("SELECT * FROM invoices WHERE creator_id = :userId OR paid_by_user_id = :userId ORDER BY created_at DESC")
    suspend fun getOwnedOrPaidInvoicesSync(userId: Long): List<InvoiceEntity>

    @Query("SELECT COUNT(*) FROM invoices")
    suspend fun getInvoiceCount(): Int
}

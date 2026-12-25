package com.financier.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.financier.app.data.local.entity.P2pTransferEntity

@Dao
interface P2pTransferDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertTransfer(transfer: P2pTransferEntity): Long

    @Query("SELECT * FROM p2p_transfers WHERE client_request_id = :requestId LIMIT 1")
    suspend fun findByRequestId(requestId: String): P2pTransferEntity?

    @Query("SELECT * FROM p2p_transfers WHERE sender_user_id = :userId ORDER BY created_at DESC")
    suspend fun getTransfersBySenderSync(userId: Long): List<P2pTransferEntity>

    @Query("SELECT * FROM p2p_transfers WHERE sender_user_id = :userId OR recipient_user_id = :userId ORDER BY created_at DESC")
    suspend fun getTransfersForUserSync(userId: Long): List<P2pTransferEntity>

    @Query("SELECT * FROM p2p_transfers WHERE sender_tx_id = :txId OR recipient_tx_id = :txId LIMIT 1")
    suspend fun findByTransactionId(txId: Long): P2pTransferEntity?

    @Query("UPDATE p2p_transfers SET status = :status WHERE id = :transferId")
    suspend fun updateTransferStatus(transferId: Long, status: String)

    @Query("SELECT COUNT(*) FROM p2p_transfers WHERE sender_account_id = :accountId OR recipient_account_id = :accountId")
    suspend fun countTransfersForAccount(accountId: Long): Int
}

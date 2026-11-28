package com.example.streetpay.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface TransactionDao {
    @Query("SELECT * FROM transactions ORDER BY timestamp DESC")
    fun getAllTransactions(): Flow<List<TransactionEntity>>

    @Query("SELECT * FROM transactions WHERE transactionType = :type ORDER BY timestamp DESC")
    fun getTransactionsByType(type: String): Flow<List<TransactionEntity>>

    @Query("SELECT * FROM transactions WHERE timestamp >= :start AND timestamp <= :end ORDER BY timestamp DESC")
    fun getTransactionsByDateRange(start: Long, end: Long): Flow<List<TransactionEntity>>

    @Query("SELECT * FROM transactions ORDER BY timestamp DESC")
    suspend fun getAllOnce(): List<TransactionEntity>

    @Query("SELECT * FROM transactions WHERE timestamp >= :start AND timestamp <= :end ORDER BY timestamp DESC")
    suspend fun getByDateRangeOnce(start: Long, end: Long): List<TransactionEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(transaction: TransactionEntity): Long

    @Update
    suspend fun update(transaction: TransactionEntity)

    @Query("DELETE FROM transactions")
    suspend fun deleteAll()

    /** Newest balance reported by a genuine (not suspicious) payment SMS, any date. */
    @Query("SELECT * FROM transactions WHERE suspicious = 0 AND balance IS NOT NULL ORDER BY timestamp DESC LIMIT 1")
    fun latestWithBalance(): Flow<TransactionEntity?>

    @Query("SELECT * FROM transactions WHERE transactionId = :transactionId LIMIT 1")
    suspend fun findByTransactionId(transactionId: String): TransactionEntity?

    /** Atomic seen/unseen change, so quick repeated gestures can't overwrite each other. */
    @Query("UPDATE transactions SET isSeen = :seen, seenAt = :seenAt, updatedAt = :updatedAt WHERE id = :id")
    suspend fun setSeen(id: Long, seen: Boolean, seenAt: Long?, updatedAt: Long)

    @Query("DELETE FROM transactions WHERE origin = :origin")
    suspend fun deleteByOrigin(origin: String)

    @Query("SELECT EXISTS(SELECT 1 FROM transactions WHERE transactionId = :transactionId LIMIT 1)")
    suspend fun exists(transactionId: String): Boolean

    @Query("SELECT * FROM transactions WHERE name = :name AND amount = :amount AND timestamp = :timestamp LIMIT 1")
    suspend fun findSimilar(name: String, amount: Double, timestamp: Long): TransactionEntity?

    @Delete
    suspend fun delete(transaction: TransactionEntity)
}

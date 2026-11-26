package com.example.streetpay.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query

/**
 * Ordered change log used by Server mode to bring the paired Standard phone up to date.
 * [seq] only ever grows, so the Standard phone can ask for "everything after N".
 */
@Entity(tableName = "sync_events", indices = [Index(value = ["txKey"])])
data class SyncEventEntity(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    /** UPSERT (transaction added or changed) or CLEAR (all transactions deleted). */
    val type: String,
    /** network + ":" + transactionId, empty for CLEAR. */
    val txKey: String,
    /** JSON snapshot of the transaction at the time of the change. */
    val payload: String,
    @ColumnInfo(defaultValue = "0") val createdAt: Long
) {
    companion object {
        const val TYPE_UPSERT = "UPSERT"
        const val TYPE_CLEAR = "CLEAR"
    }
}

@Dao
interface SyncEventDao {
    @Insert
    suspend fun insert(event: SyncEventEntity): Long

    @Query("SELECT * FROM sync_events WHERE seq > :afterSeq ORDER BY seq ASC LIMIT :limit")
    suspend fun after(afterSeq: Long, limit: Int): List<SyncEventEntity>

    @Query("SELECT MIN(seq) FROM sync_events")
    suspend fun minSeq(): Long?

    @Query("SELECT MAX(seq) FROM sync_events")
    suspend fun maxSeq(): Long?

    /** Removes old events the paired phone already has. */
    @Query("DELETE FROM sync_events WHERE createdAt < :olderThan AND seq <= :ackedUpTo")
    suspend fun prune(olderThan: Long, ackedUpTo: Long): Int
}

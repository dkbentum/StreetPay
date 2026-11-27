package com.example.streetpay.safety

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * Someone the user trusts to be told about risky activity. Trustees are only informed; they
 * cannot approve or stop anything.
 */
@Entity(tableName = "trustees", indices = [Index(value = ["phone"], unique = true)])
data class TrusteeEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    /** Normalised local format, e.g. 0241234567. */
    val phone: String,
    val relationship: String? = null,
    @ColumnInfo(defaultValue = "1") val notifyOnOverLimit: Boolean = true,
    /** For the Back Box fraud list (Phase 7). */
    @ColumnInfo(defaultValue = "1") val notifyOnBackBoxMatch: Boolean = true,
    @ColumnInfo(defaultValue = "1") val active: Boolean = true,
    @ColumnInfo(defaultValue = "0") val createdAt: Long = 0,
    @ColumnInfo(defaultValue = "0") val updatedAt: Long = 0
)

enum class AlertEvent { OVER_LIMIT, BACKBOX_MATCH }

/**
 * PENDING: waiting to be sent. SENDING: handed to the phone's SMS service.
 * SENT / DELIVERED: confirmed by the network. FAILED: couldn't be sent (may be retried).
 * PREPARED: put in the SMS app for the person to send; delivery can't be confirmed.
 */
enum class AlertStatus { PENDING, SENDING, SENT, DELIVERED, FAILED, PREPARED }

@Entity(
    tableName = "trustee_alerts",
    indices = [
        Index(value = ["runId"]),
        // One alert per trustee, per run, per event: retries never create duplicates.
        Index(value = ["trusteeId", "runId", "eventType"], unique = true)
    ]
)
data class TrusteeAlertEntity(
    @PrimaryKey val id: String,
    val trusteeId: Long,
    val runId: String?,
    val eventType: String,
    /** Phone number the alert goes to (kept even if the trustee is later removed). */
    val phone: String,
    val message: String,
    val channel: String,
    val status: String,
    @ColumnInfo(defaultValue = "0") val attempts: Int = 0,
    /** Short, non-technical reason for a failure. */
    val lastError: String? = null,
    @ColumnInfo(defaultValue = "0") val createdAt: Long = 0,
    @ColumnInfo(defaultValue = "0") val updatedAt: Long = 0
) {
    val alertStatus: AlertStatus get() = runCatching { AlertStatus.valueOf(status) }.getOrDefault(AlertStatus.FAILED)
}

/** Who changed which safety setting, and when. */
@Entity(tableName = "safety_audit")
data class SafetyAuditEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(defaultValue = "0") val at: Long,
    val change: String,
    val confirmedBy: String
)

@Dao
interface TrusteeDao {
    @Query("SELECT * FROM trustees ORDER BY name COLLATE NOCASE")
    fun all(): Flow<List<TrusteeEntity>>

    @Query("SELECT * FROM trustees")
    suspend fun allOnce(): List<TrusteeEntity>

    @Query("SELECT * FROM trustees WHERE phone = :phone LIMIT 1")
    suspend fun findByPhone(phone: String): TrusteeEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(trustee: TrusteeEntity): Long

    @Update
    suspend fun update(trustee: TrusteeEntity)

    @Query("DELETE FROM trustees WHERE id = :id")
    suspend fun delete(id: Long)
}

@Dao
interface TrusteeAlertDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(alert: TrusteeAlertEntity): Long

    @Query("SELECT * FROM trustee_alerts WHERE id = :id")
    suspend fun get(id: String): TrusteeAlertEntity?

    @Query("SELECT * FROM trustee_alerts WHERE runId = :runId ORDER BY createdAt")
    fun forRun(runId: String): Flow<List<TrusteeAlertEntity>>

    @Query("SELECT * FROM trustee_alerts WHERE runId = :runId ORDER BY createdAt")
    suspend fun forRunOnce(runId: String): List<TrusteeAlertEntity>

    @Query("SELECT * FROM trustee_alerts")
    fun all(): Flow<List<TrusteeAlertEntity>>

    @Query("UPDATE trustee_alerts SET status = :status, attempts = :attempts, lastError = :error, updatedAt = :at WHERE id = :id")
    suspend fun setStatus(id: String, status: String, attempts: Int, error: String?, at: Long)
}

@Dao
interface SafetyAuditDao {
    @Insert
    suspend fun insert(entry: SafetyAuditEntity)

    @Query("SELECT * FROM safety_audit ORDER BY at DESC LIMIT 100")
    fun recent(): Flow<List<SafetyAuditEntity>>
}

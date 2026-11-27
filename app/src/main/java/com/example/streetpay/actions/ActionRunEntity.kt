package com.example.streetpay.actions

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * Life of one action attempt. SUCCEEDED is only ever set after the outcome has been verified
 * (by the USSD step in Phase 5), never assumed.
 */
enum class RunStatus {
    DRAFT, AWAITING_AUTHORIZATION, AUTHORIZED, REJECTED, EXPIRED, READY, RUNNING, SUCCEEDED, FAILED, CANCELLED;

    val isFinal: Boolean get() = this in setOf(REJECTED, EXPIRED, SUCCEEDED, FAILED, CANCELLED)
}

@Entity(tableName = "action_runs")
data class ActionRunEntity(
    @PrimaryKey val id: String,
    val actionId: String,
    val contactId: Long?,
    val name: String,
    val phone: String,
    val network: String,
    /** Amount in pesewas (GHS x 100) to avoid rounding errors. */
    val amountPesewas: Long,
    val reference: String?,
    /** Extra field for agent ID etc. */
    val agentCode: String?,
    /** AppMode the run was started in. */
    val mode: String,
    val status: String,
    val statusReason: String?,
    @ColumnInfo(defaultValue = "0") val createdAt: Long,
    @ColumnInfo(defaultValue = "0") val updatedAt: Long
) {
    val runStatus: RunStatus get() = runCatching { RunStatus.valueOf(status) }.getOrDefault(RunStatus.FAILED)
}

@Dao
interface ActionRunDao {
    @Insert
    suspend fun insert(run: ActionRunEntity)

    @Query("UPDATE action_runs SET status = :status, statusReason = :reason, updatedAt = :at WHERE id = :id")
    suspend fun setStatus(id: String, status: String, reason: String?, at: Long)

    @Query("SELECT * FROM action_runs WHERE id = :id")
    suspend fun get(id: String): ActionRunEntity?

    @Query("SELECT * FROM action_runs WHERE id = :id")
    fun observe(id: String): Flow<ActionRunEntity?>

    @Query("SELECT * FROM action_runs ORDER BY createdAt DESC LIMIT 200")
    fun recent(): Flow<List<ActionRunEntity>>
}

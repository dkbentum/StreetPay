package com.example.streetpay.auth

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query

enum class AuthChannel { LOCAL, PAIRED_DEVICE }

enum class AuthDecision { PENDING, APPROVED, REJECTED, EXPIRED }

/** One single-use approval request for one checkpoint of one action run. */
@Entity(tableName = "authorizations", indices = [Index(value = ["runId"])])
data class AuthorizationEntity(
    @PrimaryKey val id: String,
    val runId: String,
    val checkpoint: String,
    /** Random value the approving side must echo back, so an answer can't be reused. */
    val nonce: String,
    val channel: String,
    val decision: String,
    @ColumnInfo(defaultValue = "0") val createdAt: Long,
    @ColumnInfo(defaultValue = "0") val expiresAt: Long,
    val decidedAt: Long? = null,
    /** Who answered: "this phone", "admin PIN", "paired phone", "timeout"... */
    val decidedBy: String? = null,
    val reason: String? = null
) {
    val authDecision: AuthDecision get() = runCatching { AuthDecision.valueOf(decision) }.getOrDefault(AuthDecision.REJECTED)
}

@Dao
interface AuthorizationDao {
    @Insert
    suspend fun insert(auth: AuthorizationEntity)

    @Query("SELECT * FROM authorizations WHERE id = :id")
    suspend fun get(id: String): AuthorizationEntity?

    /** Only moves a request out of PENDING, so a decision can never be overwritten. */
    @Query(
        "UPDATE authorizations SET decision = :decision, decidedAt = :at, decidedBy = :by, reason = :reason " +
            "WHERE id = :id AND decision = 'PENDING'"
    )
    suspend fun decideIfPending(id: String, decision: String, at: Long, by: String, reason: String?): Int
}

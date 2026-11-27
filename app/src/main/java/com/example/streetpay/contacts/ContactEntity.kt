package com.example.streetpay.contacts

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/** Saved recipients (Send Cash) and trusted agents (Cash Out) are separate kinds. */
enum class ContactKind { RECIPIENT, AGENT }

@Entity(
    tableName = "contacts",
    indices = [Index(value = ["kind", "phone"], unique = true)]
)
data class ContactEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** [ContactKind] name. A recipient is never turned into an agent automatically. */
    val kind: String,
    val name: String,
    /** Normalised local format, e.g. 0241234567. */
    val phone: String,
    val network: String,
    /** Agent ID / merchant number shown by the agent, if any. */
    val agentCode: String? = null,
    val notes: String? = null,
    @ColumnInfo(defaultValue = "0") val createdAt: Long = 0,
    @ColumnInfo(defaultValue = "0") val updatedAt: Long = 0,
    val lastUsedAt: Long? = null
)

@Dao
interface ContactDao {
    @Query("SELECT * FROM contacts WHERE kind = :kind ORDER BY COALESCE(lastUsedAt, 0) DESC, name COLLATE NOCASE ASC")
    fun byKind(kind: String): Flow<List<ContactEntity>>

    @Query("SELECT * FROM contacts WHERE kind = :kind ORDER BY COALESCE(lastUsedAt, 0) DESC, name COLLATE NOCASE ASC")
    suspend fun byKindOnce(kind: String): List<ContactEntity>

    @Query("SELECT * FROM contacts WHERE id = :id")
    suspend fun get(id: Long): ContactEntity?

    @Query("SELECT * FROM contacts WHERE kind = :kind AND phone = :phone LIMIT 1")
    suspend fun findByPhone(kind: String, phone: String): ContactEntity?

    /** Fails (returns -1) when the same phone is already saved for this kind. */
    @Insert(onConflict = androidx.room.OnConflictStrategy.IGNORE)
    suspend fun insert(contact: ContactEntity): Long

    @Update
    suspend fun update(contact: ContactEntity)

    @Delete
    suspend fun delete(contact: ContactEntity)

    @Query("UPDATE contacts SET lastUsedAt = :at WHERE id = :id")
    suspend fun markUsed(id: Long, at: Long)
}

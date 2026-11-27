package com.example.streetpay.learnwarn

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/** A published warning downloaded from the cloud, kept for reading offline. */
@Entity(tableName = "community_posts")
data class CommunityPostEntity(
    @PrimaryKey val id: String,
    val text: String,
    val firstName: String?,
    val area: String?,
    @ColumnInfo(defaultValue = "0") val hasAudio: Boolean,
    @ColumnInfo(defaultValue = "0") val audioDurationSec: Int,
    @ColumnInfo(defaultValue = "0") val publishedAt: Long,
    @ColumnInfo(defaultValue = "0") val cachedAt: Long,
    /** This phone already reported it. */
    @ColumnInfo(defaultValue = "0") val reported: Boolean = false
)

/** A warning written on this phone: queued until sent, then followed through review. */
@Entity(tableName = "my_posts")
data class MyPostEntity(
    /** Also the cloud document ID. */
    @PrimaryKey val id: String,
    val text: String,
    val firstName: String?,
    val area: String?,
    /** Local recording file, if any. */
    val audioPath: String?,
    @ColumnInfo(defaultValue = "0") val audioDurationSec: Int,
    /** [LearnWarnRules.SendState] name. */
    val sendState: String,
    /** pending / published / rejected / unpublished, once sent. */
    val remoteStatus: String?,
    val rejectReason: String?,
    val lastError: String?,
    @ColumnInfo(defaultValue = "0") val createdAt: Long,
    @ColumnInfo(defaultValue = "0") val updatedAt: Long
) {
    val state: LearnWarnRules.SendState
        get() = runCatching { LearnWarnRules.SendState.valueOf(sendState) }.getOrDefault(LearnWarnRules.SendState.FAILED)
}

@Dao
interface LearnWarnDao {
    @Query("SELECT * FROM community_posts ORDER BY publishedAt DESC")
    fun published(): Flow<List<CommunityPostEntity>>

    @Query("SELECT id FROM community_posts WHERE reported = 1")
    suspend fun reportedIds(): List<String>

    @Query("DELETE FROM community_posts")
    suspend fun clearPublished()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPublished(posts: List<CommunityPostEntity>)

    /** Replaces the cache with the current published set (unpublished posts disappear). */
    @Transaction
    suspend fun replacePublished(posts: List<CommunityPostEntity>) {
        val reported = reportedIds().toSet()
        clearPublished()
        insertPublished(posts.map { if (it.id in reported) it.copy(reported = true) else it })
    }

    @Query("UPDATE community_posts SET reported = 1 WHERE id = :id")
    suspend fun markReported(id: String)

    @Query("SELECT * FROM my_posts ORDER BY createdAt DESC")
    fun mine(): Flow<List<MyPostEntity>>

    @Query("SELECT * FROM my_posts WHERE sendState IN ('QUEUED', 'SENDING') ORDER BY createdAt")
    suspend fun toSend(): List<MyPostEntity>

    @Query("SELECT * FROM my_posts WHERE id = :id")
    suspend fun myPost(id: String): MyPostEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMine(post: MyPostEntity)

    @Query("UPDATE my_posts SET sendState = :state, lastError = :error, updatedAt = :at WHERE id = :id")
    suspend fun setSendState(id: String, state: String, error: String?, at: Long)

    @Query("UPDATE my_posts SET remoteStatus = :status, rejectReason = :reason, updatedAt = :at WHERE id = :id")
    suspend fun setRemoteStatus(id: String, status: String, reason: String?, at: Long)

    @Query("DELETE FROM my_posts WHERE id = :id")
    suspend fun deleteMine(id: String)
}

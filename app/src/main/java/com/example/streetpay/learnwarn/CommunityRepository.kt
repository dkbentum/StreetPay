package com.example.streetpay.learnwarn

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.streetpay.backend.CloudConnection
import com.example.streetpay.data.AppDatabase
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.Timestamp
import com.google.firebase.firestore.Blob
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.Source
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Cloud side of Learn & Warn (Firestore). Posts are written as "pending"; only admins publish
 * them. All checks are repeated by the Firestore security rules, so a modified app can't skip them.
 */
object CommunityRepository {
    private const val TAG = "CommunityRepository"
    private const val POSTS = "posts"
    private const val AUDIO = "postAudio"
    private const val QUOTA = "userQuota"
    private const val REPORTS = "reports"
    private const val DAY_MS = 24L * 60 * 60 * 1000

    private fun db() = FirebaseFirestore.getInstance()

    fun newPostId(): String = UUID.randomUUID().toString().replace("-", "")

    // ---------------- Sending (from the queue) ----------------

    suspend fun submit(context: Context, post: MyPostEntity): LearnWarnRules.SubmitResult {
        if (!CloudConnection.isConfigured(context)) return LearnWarnRules.SubmitResult.NOT_SET_UP
        val uid = CloudConnection.ensureSignedIn() ?: return LearnWarnRules.SubmitResult.NO_INTERNET
        val audioBytes = post.audioPath?.let { path -> File(path).takeIf { it.exists() }?.readBytes() }
        val firestore = db()
        val postRef = firestore.collection(POSTS).document(post.id)
        val quotaRef = firestore.collection(QUOTA).document(uid)

        return try {
            // Already sent earlier (e.g. the app was closed before it noted success)? Then done.
            val existing = runCatching { postRef.get(Source.SERVER).awaitTask() }.getOrNull()
            if (existing?.exists() == true) return LearnWarnRules.SubmitResult.SUCCESS

            firestore.runTransaction { tx ->
                val quota = tx.get(quotaRef)
                val windowStart = quota.getTimestamp("windowStart")
                val count = quota.getLong("count") ?: 0
                val stillInWindow = windowStart != null &&
                    System.currentTimeMillis() - windowStart.toDate().time < DAY_MS
                if (stillInWindow && count >= LearnWarnRules.MAX_POSTS_PER_DAY) {
                    throw QuotaReached()
                }
                val data = hashMapOf<String, Any>(
                    "authorUid" to uid,
                    "status" to "pending",
                    "text" to post.text,
                    "hasAudio" to (audioBytes != null),
                    "audioDurationSec" to (if (audioBytes != null) post.audioDurationSec else 0),
                    "createdAt" to FieldValue.serverTimestamp()
                )
                post.firstName?.let { data["firstName"] = it }
                post.area?.let { data["area"] = it }
                tx.set(postRef, data)
                if (audioBytes != null) {
                    tx.set(firestore.collection(AUDIO).document(post.id), mapOf("authorUid" to uid, "audio" to Blob.fromBytes(audioBytes)))
                }
                tx.set(
                    quotaRef,
                    mapOf(
                        "windowStart" to (if (stillInWindow) windowStart!! else FieldValue.serverTimestamp()),
                        "count" to (if (stillInWindow) count + 1 else 1L),
                        "lastPostId" to post.id
                    )
                )
                null
            }.awaitTask()
            LearnWarnRules.SubmitResult.SUCCESS
        } catch (e: Exception) {
            classify(e)
        }
    }

    private class QuotaReached : RuntimeException()

    private fun classify(e: Throwable): LearnWarnRules.SubmitResult {
        var t: Throwable? = e
        while (t != null) {
            if (t is QuotaReached) return LearnWarnRules.SubmitResult.QUOTA_REACHED
            if (t is FirebaseNetworkException) return LearnWarnRules.SubmitResult.NO_INTERNET
            if (t is FirebaseFirestoreException) {
                Log.w(TAG, "Send failed: ${t.code}")
                return when (t.code) {
                    FirebaseFirestoreException.Code.UNAVAILABLE,
                    FirebaseFirestoreException.Code.DEADLINE_EXCEEDED,
                    FirebaseFirestoreException.Code.ABORTED -> LearnWarnRules.SubmitResult.NO_INTERNET
                    // The rules refuse a 4th post in 24 h (e.g. clocks disagree near the boundary).
                    FirebaseFirestoreException.Code.PERMISSION_DENIED -> LearnWarnRules.SubmitResult.REFUSED
                    else -> LearnWarnRules.SubmitResult.REFUSED
                }
            }
            t = t.cause
        }
        Log.w(TAG, "Send failed: ${e.javaClass.simpleName}")
        return LearnWarnRules.SubmitResult.NO_INTERNET
    }

    // ---------------- Reading ----------------

    /** Downloads the published warnings and replaces the offline copy. False if offline/not set up. */
    suspend fun refreshPublished(context: Context): Boolean {
        if (!CloudConnection.isConfigured(context)) return false
        CloudConnection.ensureSignedIn() ?: return false
        return try {
            val snap = db().collection(POSTS)
                .whereEqualTo("status", "published")
                .orderBy("reviewedAt", Query.Direction.DESCENDING)
                .limit(200)
                .get(Source.SERVER).awaitTask()
            val now = System.currentTimeMillis()
            val posts = snap.documents.map { d ->
                CommunityPostEntity(
                    id = d.id,
                    text = d.getString("text").orEmpty(),
                    firstName = d.getString("firstName"),
                    area = d.getString("area"),
                    hasAudio = d.getBoolean("hasAudio") ?: false,
                    audioDurationSec = (d.getLong("audioDurationSec") ?: 0).toInt(),
                    publishedAt = (d.getTimestamp("reviewedAt") ?: d.getTimestamp("createdAt") ?: Timestamp.now()).toDate().time,
                    cachedAt = now
                )
            }
            AppDatabase.getDatabase(context).learnWarnDao().replacePublished(posts)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Refresh failed: ${e.javaClass.simpleName}")
            false
        }
    }

    /** Updates review status of this phone's own posts. */
    suspend fun refreshMine(context: Context) {
        if (!CloudConnection.isConfigured(context)) return
        val uid = CloudConnection.ensureSignedIn() ?: return
        val dao = AppDatabase.getDatabase(context).learnWarnDao()
        runCatching {
            val snap = db().collection(POSTS).whereEqualTo("authorUid", uid).get(Source.SERVER).awaitTask()
            val now = System.currentTimeMillis()
            snap.documents.forEach { d ->
                dao.setRemoteStatus(d.id, d.getString("status") ?: "pending", d.getString("rejectReason"), now)
            }
        }.onFailure { Log.w(TAG, "Status refresh failed: ${it.javaClass.simpleName}") }
    }

    /** Downloads a published post's recording into the cache folder. */
    suspend fun audioFile(context: Context, postId: String): File? {
        val file = File(context.cacheDir, "warn_audio/$postId.m4a")
        if (file.exists()) return file
        CloudConnection.ensureSignedIn() ?: return null
        return runCatching {
            val d = db().collection(AUDIO).document(postId).get(Source.SERVER).awaitTask()
            val bytes = d.getBlob("audio")?.toBytes() ?: return null
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
            file
        }.getOrNull()
    }

    /** One report per phone per post. */
    suspend fun report(context: Context, postId: String, reason: String): Boolean {
        val uid = CloudConnection.ensureSignedIn() ?: return false
        return runCatching {
            db().collection(REPORTS).document("${postId}_$uid").set(
                mapOf(
                    "postId" to postId,
                    "reporterUid" to uid,
                    "reason" to reason.take(200),
                    "createdAt" to FieldValue.serverTimestamp()
                )
            ).awaitTask()
            AppDatabase.getDatabase(context).learnWarnDao().markReported(postId)
            true
        }.getOrDefault(false)
    }

    // ---------------- Queue ----------------

    /** Queues sending (needs internet; retried with backoff). */
    fun scheduleSend(context: Context) {
        val request = OneTimeWorkRequestBuilder<PostSendWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("learnwarn-send", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /** Sends every queued post once. Returns true if any needs another try later. */
    suspend fun sendQueued(context: Context): Boolean {
        val dao = AppDatabase.getDatabase(context).learnWarnDao()
        var retry = false
        for (post in dao.toSend()) {
            dao.setSendState(post.id, LearnWarnRules.SendState.SENDING.name, null, System.currentTimeMillis())
            val next = LearnWarnRules.afterSubmit(submit(context, post))
            dao.setSendState(post.id, next.state.name, next.error, System.currentTimeMillis())
            if (next.state == LearnWarnRules.SendState.SENT) {
                dao.setRemoteStatus(post.id, "pending", null, System.currentTimeMillis())
            }
            retry = retry || next.retry
        }
        return retry
    }
}

class PostSendWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        if (CommunityRepository.sendQueued(applicationContext)) Result.retry() else Result.success()
}

/** Awaits a Play Services Task. */
internal suspend fun <T> com.google.android.gms.tasks.Task<T>.awaitTask(): T =
    kotlinx.coroutines.suspendCancellableCoroutine { cont ->
        addOnCompleteListener { task ->
            val error = task.exception
            when {
                error != null -> cont.resumeWith(kotlin.Result.failure(error))
                task.isCanceled -> cont.resumeWith(kotlin.Result.failure(IllegalStateException("cancelled")))
                else -> cont.resumeWith(kotlin.Result.success(task.result))
            }
        }
    }

package com.example.streetpay.auth

import com.example.streetpay.sync.SyncProtocol
import java.util.UUID

/** Storage for authorization requests; Room in the app, in-memory in tests. */
interface AuthStore {
    suspend fun insert(auth: AuthorizationEntity)
    suspend fun get(id: String): AuthorizationEntity?
    /** Moves a PENDING request to a final decision. Returns false if it wasn't pending any more. */
    suspend fun decideIfPending(id: String, decision: AuthDecision, at: Long, by: String, reason: String?): Boolean
}

object ApprovalRules {
    /**
     * An approval from the paired phone only counts if, when this request needs the Server
     * phone's admin PIN, the PIN that came with it was correct. Otherwise it is a rejection.
     */
    fun effectiveApproval(approved: Boolean, pinRequired: Boolean, pinValid: Boolean): Boolean =
        approved && (!pinRequired || pinValid)
}

/** Outcome of trying to answer a request. Only APPROVED lets an action continue. */
enum class DecideResult { APPROVED, REJECTED, EXPIRED, UNKNOWN_REQUEST, MISMATCH, ALREADY_DECIDED }

/**
 * Rules for approvals, independent of Android:
 *  - each request has its own ID and random nonce and belongs to exactly one run;
 *  - an answer must name the same request, run and nonce, or it is refused;
 *  - a request can be answered once; later answers (replays) are refused;
 *  - an answer after the expiry time counts as EXPIRED, never as approval.
 */
class AuthorizationCore(
    private val store: AuthStore,
    private val clock: () -> Long
) {
    suspend fun create(runId: String, checkpoint: String, channel: AuthChannel, ttlMs: Long): AuthorizationEntity {
        val now = clock()
        val auth = AuthorizationEntity(
            id = UUID.randomUUID().toString(),
            runId = runId,
            checkpoint = checkpoint,
            nonce = SyncProtocol.hex(SyncProtocol.randomBytes(16)),
            channel = channel.name,
            decision = AuthDecision.PENDING.name,
            createdAt = now,
            expiresAt = now + ttlMs
        )
        store.insert(auth)
        return auth
    }

    suspend fun decide(
        requestId: String,
        runId: String,
        nonce: String,
        approve: Boolean,
        by: String
    ): DecideResult {
        val auth = store.get(requestId) ?: return DecideResult.UNKNOWN_REQUEST
        if (auth.runId != runId || auth.nonce != nonce) return DecideResult.MISMATCH
        if (auth.authDecision != AuthDecision.PENDING) return DecideResult.ALREADY_DECIDED

        val now = clock()
        if (now >= auth.expiresAt) {
            store.decideIfPending(requestId, AuthDecision.EXPIRED, now, "timeout", "Not answered in time")
            return DecideResult.EXPIRED
        }
        val decision = if (approve) AuthDecision.APPROVED else AuthDecision.REJECTED
        if (!store.decideIfPending(requestId, decision, now, by, null)) return DecideResult.ALREADY_DECIDED
        return if (approve) DecideResult.APPROVED else DecideResult.REJECTED
    }

    /** Marks a still-pending request as expired (timeout). */
    suspend fun expire(requestId: String): Boolean =
        store.decideIfPending(requestId, AuthDecision.EXPIRED, clock(), "timeout", "Not answered in time")

    /** Refuses a still-pending request, e.g. "Paired phone not connected". */
    suspend fun reject(requestId: String, reason: String, by: String = "system"): Boolean =
        store.decideIfPending(requestId, AuthDecision.REJECTED, clock(), by, reason)

    suspend fun get(requestId: String) = store.get(requestId)
}

package com.example.streetpay.auth

import android.content.Context
import android.util.Log
import com.example.streetpay.actions.ActionDefinition
import com.example.streetpay.actions.ActionRunEntity
import com.example.streetpay.actions.Validation
import com.example.streetpay.data.AppDatabase
import com.example.streetpay.data.AppMode
import com.example.streetpay.security.AdminPinStore
import com.example.streetpay.sync.SyncProtocol
import com.example.streetpay.sync.client.StandardSyncManager
import com.example.streetpay.sync.server.ServerSyncHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Human approval for actions.
 *  - Standard: confirmation on this phone (screen lock if the phone has one, otherwise Approve).
 *  - Kiosk: confirmation on this phone with the admin PIN.
 *  - Server: the request goes to the paired Standard phone over the secure sync channel; that
 *    phone confirms with its screen lock or admin PIN. Not connected = rejected straight away.
 * A timeout, a dropped connection or any mismatched answer is never treated as approval.
 */
object AuthorizationManager {
    private const val TAG = "AuthorizationManager"
    const val CHECKPOINT_BEFORE_START = "BEFORE_START"
    const val TTL_MS = 90_000L
    const val REASON_NOT_CONNECTED = "Paired phone not connected"
    const val REASON_DISCONNECTED = "Paired phone disconnected before answering"

    const val CHECKPOINT_OVER_LIMIT = "OVER_LIMIT"
    const val REASON_WRONG_PIN = "Wrong admin PIN"

    /**
     * What the approving person must do to approve.
     * SERVER_ADMIN_PIN: on the paired phone, the Server phone's admin PIN is typed in and checked
     * by the Server phone (used for over-limit actions started in Server mode).
     */
    enum class Requirement { APPROVE_OR_SCREEN_LOCK, ADMIN_PIN, SCREEN_LOCK_OR_ADMIN_PIN, SERVER_ADMIN_PIN }

    /** Extra conditions for one approval (over-limit steps). */
    data class Options(
        val requireAdminPin: Boolean = false,
        /** Server mode: ask for the Server phone's admin PIN on the paired phone with this approval. */
        val serverPinOnPairedPhone: Boolean = false,
        /** Warning shown above the details, e.g. "Over your limit of GHS 200.00". */
        val warning: String? = null,
        /** The person must tick "I understand" before Approve works. */
        val requireAcknowledgement: Boolean = false
    )

    data class Summary(
        val actionTitle: String,
        val name: String,
        val phone: String,
        val network: String,
        val amountPesewas: Long,
        val extra: String?
    ) {
        val amountText: String get() = Validation.formatAmount(amountPesewas)
    }

    data class Prompt(
        val requestId: String,
        val runId: String,
        val nonce: String,
        val summary: Summary,
        /** On this phone's clock. */
        val expiresAt: Long,
        val requirement: Requirement,
        /** True on the Standard phone when the Server phone is asking. */
        val remote: Boolean,
        val warning: String? = null,
        val requireAcknowledgement: Boolean = false
    )

    data class Outcome(val result: DecideResult, val reason: String?)

    private val _prompt = MutableStateFlow<Prompt?>(null)
    val prompt: StateFlow<Prompt?> = _prompt.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val waiters = ConcurrentHashMap<String, CompletableDeferred<Outcome>>()
    private val pairedRequests = ConcurrentHashMap.newKeySet<String>()
    /** Paired-phone requests whose approval must carry this phone's admin PIN. */
    private val needsServerPin = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var core: AuthorizationCore? = null

    private fun core(context: Context): AuthorizationCore = core ?: synchronized(this) {
        core ?: AuthorizationCore(RoomAuthStore(context.applicationContext), System::currentTimeMillis).also { core = it }
    }

    fun summaryFor(action: ActionDefinition, run: ActionRunEntity) = Summary(
        actionTitle = action.title,
        name = run.name,
        phone = run.phone,
        network = run.network,
        amountPesewas = run.amountPesewas,
        extra = run.reference?.let { "Reference: $it" } ?: run.agentCode?.let { "Agent ID: $it" }
    )

    /** Asks for approval of [run] and waits for the answer (or the 90-second expiry). */
    suspend fun authorize(
        context: Context,
        action: ActionDefinition,
        run: ActionRunEntity,
        checkpoint: String = CHECKPOINT_BEFORE_START,
        options: Options = Options()
    ): Outcome {
        val mode = AppMode.fromName(run.mode)
        val channel = if (mode == AppMode.SERVER) AuthChannel.PAIRED_DEVICE else AuthChannel.LOCAL
        val core = core(context)
        val auth = core.create(run.id, checkpoint, channel, TTL_MS)
        val waiter = CompletableDeferred<Outcome>()
        waiters[auth.id] = waiter
        val summary = summaryFor(action, run)

        try {
            if (channel == AuthChannel.PAIRED_DEVICE) {
                pairedRequests += auth.id
                if (options.serverPinOnPairedPhone) needsServerPin += auth.id
                val sent = ServerSyncHost.sendToPairedDevice(approvalRequestMessage(auth, summary, options))
                if (!sent) {
                    core.reject(auth.id, REASON_NOT_CONNECTED)
                    return Outcome(DecideResult.REJECTED, REASON_NOT_CONNECTED)
                }
            } else {
                _prompt.value = Prompt(
                    requestId = auth.id,
                    runId = run.id,
                    nonce = auth.nonce,
                    summary = summary,
                    expiresAt = auth.expiresAt,
                    requirement = if (mode == AppMode.KIOSK || options.requireAdminPin) Requirement.ADMIN_PIN
                    else Requirement.APPROVE_OR_SCREEN_LOCK,
                    remote = false,
                    warning = options.warning,
                    requireAcknowledgement = options.requireAcknowledgement
                )
            }

            return withTimeoutOrNull(TTL_MS) { waiter.await() } ?: run {
                core.expire(auth.id)
                Outcome(DecideResult.EXPIRED, "Not approved within ${TTL_MS / 1000} seconds")
            }
        } finally {
            waiters.remove(auth.id)
            pairedRequests.remove(auth.id)
            needsServerPin.remove(auth.id)
            if (_prompt.value?.requestId == auth.id) _prompt.value = null
        }
    }

    // ---- answers on this phone (Standard / Kiosk) ----

    fun answerLocal(context: Context, prompt: Prompt, approved: Boolean, by: String, serverPin: String? = null) {
        if (prompt.remote) {
            answerRemote(context, prompt, approved, serverPin)
            return
        }
        _prompt.value = null
        scope.launch {
            val result = core(context).decide(prompt.requestId, prompt.runId, prompt.nonce, approved, by)
            waiters[prompt.requestId]?.complete(Outcome(result, if (approved) null else "Rejected on this phone"))
        }
    }

    // ---- Server phone: answer received from the paired phone ----

    fun onPairedResponse(context: Context, requestId: String, runId: String, nonce: String, approved: Boolean, pin: String? = null) {
        if (requestId !in pairedRequests) {
            Log.w(TAG, "Ignored an approval answer for an unknown or finished request")
            return
        }
        scope.launch {
            val pinNeeded = requestId in needsServerPin
            val pinOk = !pinNeeded || (pin != null && AdminPinStore.isValidFormat(pin) &&
                AdminPinStore.verify(context, AdminPinStore.Kind.ADMIN, pin))
            val effective = ApprovalRules.effectiveApproval(approved, pinNeeded, pinOk)
            val by = if (approved && !effective) "paired phone (wrong admin PIN)" else "paired phone"
            when (val result = core(context).decide(requestId, runId, nonce, effective, by)) {
                DecideResult.APPROVED, DecideResult.REJECTED, DecideResult.EXPIRED ->
                    waiters[requestId]?.complete(
                        Outcome(
                            result,
                            when {
                                result != DecideResult.REJECTED -> null
                                approved && !effective -> REASON_WRONG_PIN
                                else -> "Rejected on the paired phone"
                            }
                        )
                    )
                // A mismatched or repeated answer changes nothing; the request keeps waiting or expires.
                else -> Log.w(TAG, "Refused an approval answer: $result")
            }
        }
    }

    fun onPairedDisconnected(context: Context) {
        for (id in pairedRequests.toList()) {
            scope.launch {
                if (core(context).reject(id, REASON_DISCONNECTED)) {
                    waiters[id]?.complete(Outcome(DecideResult.REJECTED, REASON_DISCONNECTED))
                }
            }
        }
    }

    // ---- Standard phone: request received from the Server phone ----

    fun onRemoteRequest(request: JSONObject) {
        val requestId = request.optString("requestId")
        val runId = request.optString("runId")
        val nonce = request.optString("nonce")
        if (requestId.isBlank() || runId.isBlank() || nonce.isBlank()) return
        val ttl = request.optLong("ttlMs", TTL_MS).coerceIn(5_000, TTL_MS)
        val needsPin = request.optBoolean("needsServerPin", false)
        _prompt.value = Prompt(
            requestId = requestId,
            runId = runId,
            nonce = nonce,
            summary = Summary(
                actionTitle = request.optString("action", "Action"),
                name = request.optString("name"),
                phone = request.optString("phone"),
                network = request.optString("network"),
                amountPesewas = request.optLong("amountPesewas"),
                extra = request.optString("extra").takeIf { it.isNotBlank() }
            ),
            expiresAt = System.currentTimeMillis() + ttl,
            requirement = if (needsPin) Requirement.SERVER_ADMIN_PIN else Requirement.SCREEN_LOCK_OR_ADMIN_PIN,
            remote = true,
            warning = request.optString("warning").takeIf { it.isNotBlank() },
            requireAcknowledgement = request.optBoolean("requireAck", false)
        )
    }

    private fun answerRemote(context: Context, prompt: Prompt, approved: Boolean, serverPin: String?) {
        _prompt.value = null
        StandardSyncManager.sendApprovalResponse(prompt.requestId, prompt.runId, prompt.nonce, approved, serverPin)
    }

    /** The prompt's time ran out on screen without an answer. */
    fun dismissExpired(prompt: Prompt) {
        if (_prompt.value?.requestId == prompt.requestId) _prompt.value = null
    }

    private fun approvalRequestMessage(auth: AuthorizationEntity, summary: Summary, options: Options) =
        SyncProtocol.message(SyncProtocol.APPROVAL_REQUEST) {
            put("requestId", auth.id)
            put("runId", auth.runId)
            put("nonce", auth.nonce)
            put("checkpoint", auth.checkpoint)
            put("ttlMs", auth.expiresAt - auth.createdAt)
            put("action", summary.actionTitle)
            put("name", summary.name)
            put("phone", summary.phone)
            put("network", summary.network)
            put("amountPesewas", summary.amountPesewas)
            summary.extra?.let { put("extra", it) }
            options.warning?.let { put("warning", it) }
            put("requireAck", options.requireAcknowledgement)
            put("needsServerPin", options.serverPinOnPairedPhone)
        }

    private class RoomAuthStore(context: Context) : AuthStore {
        private val dao = AppDatabase.getDatabase(context).authorizationDao()
        override suspend fun insert(auth: AuthorizationEntity) = dao.insert(auth)
        override suspend fun get(id: String) = dao.get(id)
        override suspend fun decideIfPending(id: String, decision: AuthDecision, at: Long, by: String, reason: String?) =
            dao.decideIfPending(id, decision.name, at, by, reason) > 0
    }
}

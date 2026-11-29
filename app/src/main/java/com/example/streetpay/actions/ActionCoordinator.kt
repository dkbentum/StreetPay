package com.example.streetpay.actions

import android.content.Context
import android.util.Log
import com.example.streetpay.auth.AuthorizationManager
import com.example.streetpay.auth.DecideResult
import com.example.streetpay.contacts.ContactEntity
import com.example.streetpay.data.AppDatabase
import com.example.streetpay.data.AppPrefs
import com.example.streetpay.safety.AlertEvent
import com.example.streetpay.safety.AlertRules
import com.example.streetpay.safety.LimitDecision
import com.example.streetpay.safety.LimitRules
import com.example.streetpay.safety.SafetySettings
import com.example.streetpay.safety.TrusteeAlerts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Runs an action from the form to the point where the phone would dial USSD:
 *   DRAFT -> safety checks -> [over-limit step] -> AWAITING_AUTHORIZATION -> AUTHORIZED
 *         -> limit re-check -> READY (or RUNNING in Phase 5)
 * Any failed check, rejection or expiry ends the run; nothing is ever dialled without approval.
 */
object ActionCoordinator {
    private const val TAG = "ActionCoordinator"

    /** Checks run before approval is requested. Phase 6 and 7 fill these in. */
    val preflightChecks: List<PreflightCheck> = listOf(LimitCheck, BackBoxCheck)

    /** Phase 5 replaces this with the real USSD executor. */
    var executor: UssdExecutor = MtnUssdExecutor

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Creates the run and processes it in the background (approval can take up to 90 s).
     * Returns the run ID so the screen can follow it.
     */
    suspend fun start(
        context: Context,
        action: ActionDefinition,
        valid: ValidAction,
        contactId: Long?,
        saveContact: Boolean
    ): String {
        val app = context.applicationContext
        val db = AppDatabase.getDatabase(app)
        val now = System.currentTimeMillis()
        val savedContactId = rememberContact(app, action, valid, contactId, saveContact, now)
        val run = ActionRunEntity(
            id = UUID.randomUUID().toString(),
            actionId = action.id,
            contactId = savedContactId,
            name = valid.name,
            phone = valid.phone,
            network = valid.network,
            amountPesewas = valid.amountPesewas,
            reference = valid.reference,
            agentCode = valid.agentCode,
            mode = AppPrefs.appMode(app).name,
            status = RunStatus.DRAFT.name,
            statusReason = null,
            createdAt = now,
            updatedAt = now
        )
        db.actionRunDao().insert(run)
        scope.launch { process(app, action, run) }
        return run.id
    }

    private suspend fun process(context: Context, action: ActionDefinition, run: ActionRunEntity) {
        val dao = AppDatabase.getDatabase(context).actionRunDao()
        suspend fun set(status: RunStatus, reason: String? = null) =
            dao.setStatus(run.id, status.name, reason, System.currentTimeMillis())

        try {
            // 1. Safety checks. Over-limit actions always alert trustees, whatever the policy.
            var overLimit: LimitDecision.OverLimit? = null
            for (check in preflightChecks) {
                when (val result = check.check(context, run)) {
                    PreflightResult.Pass -> Unit
                    is PreflightResult.Block -> { set(RunStatus.REJECTED, result.reason); return }
                    is PreflightResult.Escalate -> overLimit = result.decision
                }
            }
            overLimit?.let { alertTrustees(context, action, run, it) }

            // 2. Approval, with the extra over-limit step the policy asks for.
            val reason = overLimit?.let { LimitRules.overLimitReason(it.limitPesewas) }
            when (overLimit) {
                is LimitDecision.OverLimit.Blocked -> { set(RunStatus.REJECTED, reason); return }
                is LimitDecision.OverLimit.NeedsAdminPin -> if (!overLimit.onPairedPhone) {
                    set(RunStatus.AWAITING_AUTHORIZATION, "$reason. Admin PIN needed.")
                    val pinStep = AuthorizationManager.authorize(
                        context, action, run, AuthorizationManager.CHECKPOINT_OVER_LIMIT,
                        AuthorizationManager.Options(requireAdminPin = true, warning = "$reason. Enter the admin PIN to continue.")
                    )
                    if (!finishIfNotApproved(dao, run, pinStep)) return
                }
                else -> Unit
            }

            set(RunStatus.AWAITING_AUTHORIZATION, reason)
            val options = when (overLimit) {
                is LimitDecision.OverLimit.NeedsAdminPin -> AuthorizationManager.Options(
                    serverPinOnPairedPhone = overLimit.onPairedPhone,
                    warning = reason + if (overLimit.onPairedPhone) ". Enter the server phone's admin PIN to approve." else ""
                )
                is LimitDecision.OverLimit.NeedsAcknowledgement -> AuthorizationManager.Options(
                    warning = "$reason. Trustees have been told.",
                    requireAcknowledgement = true
                )
                else -> AuthorizationManager.Options()
            }
            val outcome = AuthorizationManager.authorize(context, action, run, AuthorizationManager.CHECKPOINT_BEFORE_START, options)
            if (!finishIfNotApproved(dao, run, outcome)) return
            set(RunStatus.AUTHORIZED, reason)

            // 3. Re-check right before execution: a stricter limit set meanwhile still applies.
            when (val recheck = LimitCheck.check(context, run)) {
                is PreflightResult.Block -> { set(RunStatus.REJECTED, recheck.reason); return }
                is PreflightResult.Escalate -> {
                    val now = recheck.decision
                    if (now is LimitDecision.OverLimit.Blocked || overLimit == null) {
                        set(RunStatus.REJECTED, "${LimitRules.overLimitReason(now.limitPesewas)}. The limit changed; start again.")
                        return
                    }
                }
                PreflightResult.Pass -> Unit
            }

            // 4. Execution (Phase 5).
            val key = action.procedureKey(run.network)
            if (!executor.isConfigured(key)) {
                // Approved, but there are no real USSD steps for this yet: stop here, honestly.
                set(RunStatus.READY, executor.notConfiguredMessage(action, run.network))
                return
            }
            // Real steps exist: wait for "Send now" + fingerprint on the run screen (the PIN can
            // only be unlocked in the foreground). MtnUssdExecutor takes it from here.
            set(RunStatus.READY, MtnUssdExecutor.READY_MESSAGE)
        } catch (e: Exception) {
            Log.e(TAG, "Action run failed", e)
            set(RunStatus.FAILED, "Something went wrong. Nothing was sent.")
        }
    }

    /** Ends the run unless the approval came back APPROVED. Returns true to continue. */
    private suspend fun finishIfNotApproved(dao: ActionRunDao, run: ActionRunEntity, outcome: AuthorizationManager.Outcome): Boolean {
        if (dao.get(run.id)?.runStatus == RunStatus.CANCELLED) return false
        val now = System.currentTimeMillis()
        return when (outcome.result) {
            DecideResult.APPROVED -> true
            DecideResult.EXPIRED -> { dao.setStatus(run.id, RunStatus.EXPIRED.name, outcome.reason ?: "Not approved in time", now); false }
            else -> { dao.setStatus(run.id, RunStatus.REJECTED.name, outcome.reason ?: "Not approved", now); false }
        }
    }

    private suspend fun alertTrustees(context: Context, action: ActionDefinition, run: ActionRunEntity, over: LimitDecision.OverLimit) {
        val settings = SafetySettings.state.value
        val message = AlertRules.overLimitMessage(
            senderName = settings.alertName,
            actionTitle = action.title,
            amountPesewas = run.amountPesewas,
            destinationPhone = run.phone,
            limitPesewas = over.limitPesewas,
            at = System.currentTimeMillis()
        )
        runCatching { TrusteeAlerts.notify(context, AlertEvent.OVER_LIMIT, run.id, message) }
            .onFailure { Log.e(TAG, "Could not record trustee alerts", it) }
    }

    /** Cancel before it runs. Final runs can't be cancelled. */
    fun cancel(context: Context, runId: String) {
        scope.launch {
            val dao = AppDatabase.getDatabase(context).actionRunDao()
            val run = dao.get(runId) ?: return@launch
            if (!run.runStatus.isFinal && run.runStatus != RunStatus.RUNNING) {
                dao.setStatus(runId, RunStatus.CANCELLED.name, "Cancelled", System.currentTimeMillis())
            }
        }
    }

    /**
     * Uses a picked contact (marks it used) or, if asked, saves the new details. A recipient is
     * only ever saved as a recipient and an agent as an agent.
     */
    private suspend fun rememberContact(
        context: Context,
        action: ActionDefinition,
        valid: ValidAction,
        contactId: Long?,
        save: Boolean,
        now: Long
    ): Long? {
        val dao = AppDatabase.getDatabase(context).contactDao()
        if (contactId != null) {
            val contact = dao.get(contactId)
            if (contact != null && contact.kind == action.contactKind.name && contact.phone == valid.phone) {
                dao.markUsed(contactId, now)
                return contactId
            }
        }
        if (!save) return null
        val existing = dao.findByPhone(action.contactKind.name, valid.phone)
        if (existing != null) {
            dao.update(existing.copy(name = valid.name, network = valid.network, agentCode = valid.agentCode ?: existing.agentCode, updatedAt = now, lastUsedAt = now))
            return existing.id
        }
        val id = dao.insert(
            ContactEntity(
                kind = action.contactKind.name,
                name = valid.name,
                phone = valid.phone,
                network = valid.network,
                agentCode = valid.agentCode,
                createdAt = now,
                updatedAt = now,
                lastUsedAt = now
            )
        )
        return id.takeIf { it > 0 }
    }
}

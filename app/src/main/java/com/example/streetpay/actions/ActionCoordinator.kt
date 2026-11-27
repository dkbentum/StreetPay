package com.example.streetpay.actions

import android.content.Context
import android.util.Log
import com.example.streetpay.auth.AuthorizationManager
import com.example.streetpay.auth.DecideResult
import com.example.streetpay.contacts.ContactEntity
import com.example.streetpay.data.AppDatabase
import com.example.streetpay.data.AppPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Runs an action from the form to the point where the phone would dial USSD:
 *   DRAFT -> safety checks -> AWAITING_AUTHORIZATION -> AUTHORIZED -> READY (or RUNNING in Phase 5)
 * Any failed check, rejection or expiry ends the run; nothing is ever dialled without approval.
 */
object ActionCoordinator {
    private const val TAG = "ActionCoordinator"

    /** Checks run before approval is requested. Phase 6 and 7 fill these in. */
    val preflightChecks: List<PreflightCheck> = listOf(LimitCheck, BackBoxCheck)

    /** Phase 5 replaces this with the real USSD executor. */
    var executor: UssdExecutor = NotConfiguredUssdExecutor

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
            for (check in preflightChecks) {
                val result = check.check(run)
                if (result is PreflightResult.Block) {
                    set(RunStatus.REJECTED, result.reason)
                    return
                }
            }

            set(RunStatus.AWAITING_AUTHORIZATION)
            val outcome = AuthorizationManager.authorize(context, action, run)
            if (dao.get(run.id)?.runStatus == RunStatus.CANCELLED) return

            when (outcome.result) {
                DecideResult.APPROVED -> set(RunStatus.AUTHORIZED)
                DecideResult.EXPIRED -> { set(RunStatus.EXPIRED, outcome.reason ?: "Not approved in time"); return }
                else -> { set(RunStatus.REJECTED, outcome.reason ?: "Not approved"); return }
            }

            val key = action.procedureKey(run.network)
            if (!executor.isConfigured(key)) {
                // Approved, but there are no real USSD steps for this yet: stop here, honestly.
                set(RunStatus.READY, executor.notConfiguredMessage(action, run.network))
                return
            }
            // TODO(Phase 5): set RUNNING, execute the USSD procedure, verify the outcome, then
            // SUCCEEDED or FAILED. Until then this point is never reached.
        } catch (e: Exception) {
            Log.e(TAG, "Action run failed", e)
            set(RunStatus.FAILED, "Something went wrong. Nothing was sent.")
        }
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

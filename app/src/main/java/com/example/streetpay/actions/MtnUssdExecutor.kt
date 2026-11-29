package com.example.streetpay.actions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.example.streetpay.data.AppDatabase
import com.example.streetpay.ussd.BalanceCheck
import com.example.streetpay.ussd.MoMoPinVault
import com.example.streetpay.ussd.MtnProcedures
import com.example.streetpay.ussd.UssdRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The real USSD steps that exist today: Send Cash from this phone's MTN MoMo to an MTN number.
 * An approved run waits as READY until the person taps "Send now" and confirms with their
 * fingerprint (that unlocks the saved MoMo PIN); then MTN's screens are followed, the recipient's
 * name from MTN is confirmed by the person, and the run ends SUCCEEDED only when MTN says
 * "You have sent ...".
 */
object MtnUssdExecutor : UssdExecutor {
    private const val TAG = "MtnUssdExecutor"
    private val CONFIGURED = setOf("${SendCashAction.id}:MTN")

    /** An approval is only good for a short while: after that, start again. */
    const val APPROVAL_VALID_MS = 3 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun isConfigured(procedureKey: String) = procedureKey in CONFIGURED

    override fun notConfiguredMessage(action: ActionDefinition, network: String): String = when {
        action.id == SendCashAction.id && network != "MTN" ->
            "Sending from MTN to $network numbers isn't set up yet (TransPay needs MTN's screens after \"Other Networks\"). Nothing has been sent."
        else -> "USSD automation for ${action.title} on $network isn't set up yet. Nothing has been sent."
    }

    const val READY_MESSAGE = "Approved. Tap Send now and confirm with your fingerprint within 3 minutes."

    /** Why this phone can't send right now, or null. */
    fun problem(context: Context): String? {
        if (UssdRunner.isActive) return "Another MTN session is running. Wait for it to finish."
        when (MoMoPinVault.status(context)) {
            MoMoPinVault.Status.READY -> Unit
            MoMoPinVault.Status.NOT_SAVED -> return "Save your MoMo PIN in Settings > Security first (it's locked with your fingerprint)."
            MoMoPinVault.Status.NEEDS_RESAVE -> return "Save your MoMo PIN again in Settings > Security."
            MoMoPinVault.Status.NO_LOCK_SET_UP -> return "Set up a fingerprint or screen lock on this phone first."
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            return "Allow TransPay to make calls (Analytics > refresh balance asks for it)."
        }
        if (!UssdRunner.isServiceEnabled(context)) return "Switch on TransPay USSD in Accessibility settings."
        return null
    }

    /**
     * "Send now": re-checks the run, unlocks the PIN with the fingerprint, then dials. [onError]
     * gets a sentence if it can't start (the run stays READY unless it expired).
     */
    fun sendNow(activity: FragmentActivity, runId: String, onError: (String) -> Unit) {
        val app = activity.applicationContext
        val dao = AppDatabase.getDatabase(app).actionRunDao()
        scope.launch {
            val run = dao.get(runId)
            val now = System.currentTimeMillis()
            val stop: String? = when {
                run == null -> "This action no longer exists."
                run.runStatus != RunStatus.READY -> "This action can't be sent any more."
                run.actionId != SendCashAction.id || !isConfigured("${run.actionId}:${run.network}") -> "This action can't be sent automatically yet."
                GhanaNetworks.detect(run.phone) != "MTN" -> "That number isn't an MTN number. Nothing has been sent."
                now - run.updatedAt > APPROVAL_VALID_MS -> {
                    dao.setStatus(runId, RunStatus.EXPIRED.name, "The approval is older than 3 minutes. Start again. Nothing was sent.", now)
                    "The approval expired. Start again."
                }
                else -> problem(app)
            }
            if (stop != null || run == null) { withContext(Dispatchers.Main) { onError(stop ?: "Couldn't send.") }; return@launch }

            withContext(Dispatchers.Main) {
                MoMoPinVault.unlock(activity, "Send ${Validation.formatAmount(run.amountPesewas)}", "To ${run.phone}. Confirm it's you to use your MoMo PIN") { pin, reason ->
                    if (pin == null) { onError(reason ?: "Not confirmed. Nothing was sent."); return@unlock }
                    scope.launch {
                        // Still READY? (cancelled or expired while the fingerprint box was open)
                        val fresh = dao.get(runId)
                        if (fresh?.runStatus != RunStatus.READY || System.currentTimeMillis() - fresh.updatedAt > APPROVAL_VALID_MS) {
                            pin.fill('0')
                            withContext(Dispatchers.Main) { onError("This action can't be sent any more. Start again.") }
                            return@launch
                        }
                        dao.setStatus(runId, RunStatus.RUNNING.name, "Following MTN's screens. Don't touch the phone until it finishes.", System.currentTimeMillis())
                        withContext(Dispatchers.Main) { dial(app, fresh, pin) }
                    }
                }
            }
        }
    }

    private fun dial(app: Context, run: ActionRunEntity, pin: CharArray) {
        val procedure = MtnProcedures.sendCash(run.phone, run.amountPesewas, run.reference)
        val started = UssdRunner.start(app, procedure, BalanceCheck.chosenSimHandle(app), UssdRunner.PinSource.InMemory(pin)) { result ->
            scope.launch { record(app, run, result) }
        }
        if (!started && !UssdRunner.isActive) return // dial failed: record() already got the failure
        if (!started) scope.launch {
            AppDatabase.getDatabase(app).actionRunDao().setStatus(run.id, RunStatus.FAILED.name,
                "Another MTN session was running. Nothing was sent.", System.currentTimeMillis())
        }
    }

    private suspend fun record(app: Context, run: ActionRunEntity, result: UssdRunner.State) {
        val dao = AppDatabase.getDatabase(app).actionRunDao()
        when (result) {
            is UssdRunner.State.Done -> {
                dao.setStatus(run.id, RunStatus.SUCCEEDED.name, SendCashResult.successText(run.amountPesewas, result.result), result.at)
                result.result[MtnProcedures.KEY_BALANCE]?.toLongOrNull()?.let { BalanceCheck.recordBalanceFromUssd(app, it, result.at) }
            }
            is UssdRunner.State.Failed -> dao.setStatus(run.id, RunStatus.FAILED.name, result.reason, result.at)
            else -> Unit
        }
        Log.i(TAG, "Send Cash run ended: ${result::class.simpleName}") // no amounts, numbers or names
    }
}

/** Wording of a finished Send Cash run (pure, unit tested). */
object SendCashResult {
    fun successText(requestedPesewas: Long, data: Map<String, String>): String {
        val sent = data[MtnProcedures.KEY_SENT_AMOUNT]?.toLongOrNull() ?: requestedPesewas
        val name = data[MtnProcedures.KEY_SENT_NAME] ?: data[MtnProcedures.KEY_CONFIRM_NAME]
        val id = data[MtnProcedures.KEY_TRANSACTION_ID]
        return buildString {
            append("MTN confirmed: sent ${Validation.formatAmount(sent)}")
            name?.let { append(" to $it") }
            append(".")
            if (id != null) append(" Transaction ID $id.")
            else append(" TransPay couldn't read the transaction ID; it's in the MTN SMS.")
            if (sent != requestedPesewas) append(" Note: you asked for ${Validation.formatAmount(requestedPesewas)}.")
        }
    }
}

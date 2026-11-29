package com.example.streetpay.actions

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.example.streetpay.data.AppDatabase
import com.example.streetpay.sync.client.StandardSyncManager
import com.example.streetpay.ussd.BalanceCheck
import com.example.streetpay.ussd.RemoteBalanceClient
import com.example.streetpay.ussd.UssdRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

/**
 * Paired Standard phone: sends an approved Send Cash to the Server phone, which dials MTN on its
 * SIM. This phone confirms MTN's recipient name and gives the PIN (fingerprint) when asked.
 */
object RemoteActionClient {
    /** No result by then: the person must check the server phone / MTN SMS before retrying. */
    private const val RESULT_TIMEOUT_MS = 5 * 60_000L

    data class ConfirmRequest(val requestId: String, val serverName: String, val data: Map<String, String>, val expiresAt: Long)

    private val _confirm = MutableStateFlow<ConfirmRequest?>(null)
    val confirm: StateFlow<ConfirmRequest?> = _confirm.asStateFlow()

    private val _pinRequest = MutableStateFlow<RemoteBalanceClient.PinRequest?>(null)
    val pinRequest: StateFlow<RemoteBalanceClient.PinRequest?> = _pinRequest.asStateFlow()

    /** requestId -> local run ID, for runs waiting on the Server phone. */
    private val pending = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var appContext: Context? = null

    fun canUse(context: Context) = RemoteBalanceClient.canUse(context)

    /**
     * Sends the READY run [runId] to the Server phone. [onError] gets a sentence if it can't
     * (the run stays READY unless it expired).
     */
    fun send(context: Context, runId: String, onError: (String) -> Unit) {
        val app = context.applicationContext
        appContext = app
        val dao = AppDatabase.getDatabase(app).actionRunDao()
        scope.launch {
            val run = dao.get(runId)
            val now = System.currentTimeMillis()
            val stop = when {
                run == null -> "This action no longer exists."
                run.runStatus != RunStatus.READY -> "This action can't be sent any more."
                run.actionId != SendCashAction.id -> "Only Send Cash can be sent through the server phone."
                GhanaNetworks.detect(run.phone) != "MTN" -> "That number isn't an MTN number. Nothing has been sent."
                now - run.updatedAt > MtnUssdExecutor.APPROVAL_VALID_MS -> {
                    dao.setStatus(runId, RunStatus.EXPIRED.name, "The approval is older than 3 minutes. Start again. Nothing was sent.", now)
                    "The approval expired. Start again."
                }
                !canUse(app) -> "Not connected to the server phone."
                pending.isNotEmpty() -> "Another payment is still running on the server phone."
                else -> null
            }
            if (stop != null || run == null) { handler.post { onError(stop ?: "Couldn't send.") }; return@launch }

            val requestId = UUID.randomUUID().toString()
            val message = RemoteActionProtocol.request(RemoteActionProtocol.Request(
                requestId, run.actionId, run.name, run.phone, run.network, run.amountPesewas, run.reference
            ))
            dao.setStatus(runId, RunStatus.RUNNING.name, "Sent to the server phone. Waiting for MTN…", System.currentTimeMillis())
            pending[requestId] = runId
            if (!StandardSyncManager.sendMessage(message)) {
                pending.remove(requestId)
                dao.setStatus(runId, RunStatus.FAILED.name, "Couldn't reach the server phone. Nothing was sent.", System.currentTimeMillis())
                return@launch
            }
            handler.postDelayed({
                val stillWaiting = pending.remove(requestId) ?: return@postDelayed
                clearPrompts(requestId)
                scope.launch {
                    dao.setStatus(stillWaiting, RunStatus.FAILED.name,
                        "No answer from the server phone. Check the server phone and the MTN SMS before trying again.", System.currentTimeMillis())
                }
            }, RESULT_TIMEOUT_MS)
        }
    }

    fun onStatus(message: JSONObject) {
        val requestId = message.optString("requestId")
        val runId = pending[requestId] ?: return
        val step = message.optString("step").take(80).ifBlank { return }
        val app = appContext ?: return
        scope.launch { AppDatabase.getDatabase(app).actionRunDao().setStatus(runId, RunStatus.RUNNING.name, "$step…", System.currentTimeMillis()) }
    }

    fun onConfirmRequest(message: JSONObject, serverName: String) {
        val requestId = message.optString("requestId")
        if (!pending.containsKey(requestId)) return // only for a payment this phone started
        val data = buildMap {
            message.keys().forEach { k -> if (k != "t" && k != "v" && k != "requestId") put(k, message.optString(k)) }
        }
        _confirm.value = ConfirmRequest(requestId, serverName, data, System.currentTimeMillis() + UssdRunner.CONFIRM_WAIT_MS - 5_000)
    }

    fun answerConfirm(request: ConfirmRequest, approved: Boolean) {
        _confirm.value = null
        StandardSyncManager.sendMessage(RemoteActionProtocol.confirmResponse(request.requestId, approved))
    }

    /** Returns true if this PIN request belongs to a payment this phone started. */
    fun onPinRequest(request: JSONObject, serverName: String): Boolean {
        val id = request.optString("requestId")
        if (!pending.containsKey(id)) return false
        val ttl = request.optLong("ttlMs", UssdRunner.PIN_WAIT_MS).coerceIn(5_000, UssdRunner.PIN_WAIT_MS)
        _pinRequest.value = RemoteBalanceClient.PinRequest(id, request.optString("nonce"), request.optLong("feePesewas"), serverName,
            System.currentTimeMillis() + ttl)
        return true
    }

    /** Sends the PIN sealed for this request (or a refusal). Wipes [pin]. */
    fun answerPin(context: Context, request: RemoteBalanceClient.PinRequest, pin: CharArray?) {
        _pinRequest.value = null
        val sealed = pin?.let { StandardSyncManager.sealPin(context, request.requestId, request.nonce, it) }
        pin?.fill('0')
        StandardSyncManager.sendMessage(com.example.streetpay.sync.SyncProtocol.message(com.example.streetpay.sync.SyncProtocol.PIN_RESPONSE) {
            put("requestId", request.requestId)
            put("nonce", request.nonce)
            put("decision", if (sealed != null) "APPROVED" else "REJECTED")
            sealed?.let { put("pin", it) }
        })
    }

    fun onResult(context: Context, message: JSONObject) {
        val r = RemoteActionProtocol.parseResult(message) ?: return
        val runId = pending.remove(r.requestId) ?: return
        clearPrompts(r.requestId)
        val app = context.applicationContext
        scope.launch {
            AppDatabase.getDatabase(app).actionRunDao()
                .setStatus(runId, (if (r.ok) RunStatus.SUCCEEDED else RunStatus.FAILED).name, r.reason, System.currentTimeMillis())
            r.balancePesewas?.let { BalanceCheck.saveFromServer(app, it, null, r.at) }
        }
    }

    private fun clearPrompts(requestId: String) {
        if (_confirm.value?.requestId == requestId) _confirm.value = null
        if (_pinRequest.value?.requestId == requestId) _pinRequest.value = null
    }
}

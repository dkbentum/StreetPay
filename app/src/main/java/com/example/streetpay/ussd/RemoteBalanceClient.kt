package com.example.streetpay.ussd

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.example.streetpay.sync.SyncProtocol
import com.example.streetpay.sync.client.StandardSyncManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.UUID

/**
 * Paired Standard phone: starts a balance check on the Server phone and, when the Server phone
 * reaches the MTN PIN screen, gives the PIN (unlocked with this phone's fingerprint, or typed).
 */
object RemoteBalanceClient {
    private const val RESULT_TIMEOUT_MS = 120_000L

    data class PinRequest(val requestId: String, val nonce: String, val feePesewas: Long, val serverName: String, val expiresAt: Long)

    private val _pinRequest = MutableStateFlow<PinRequest?>(null)
    val pinRequest: StateFlow<PinRequest?> = _pinRequest.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    @Volatile private var currentRequestId: String? = null
    private val handler = Handler(Looper.getMainLooper())

    fun canUse(context: Context) = StandardSyncManager.isPaired(context) && StandardSyncManager.isConnected

    /** Returns false if not connected to the Server phone. */
    fun start(context: Context): Boolean {
        if (_running.value) return true
        val id = UUID.randomUUID().toString()
        if (!StandardSyncManager.sendMessage(SyncProtocol.message(SyncProtocol.BALANCE_REQUEST) { put("requestId", id) })) return false
        currentRequestId = id
        _running.value = true
        BalanceCheck.clearError()
        handler.postDelayed({
            if (currentRequestId == id) finishWithError(context, "No answer from the server phone.")
        }, RESULT_TIMEOUT_MS)
        return true
    }

    fun onPinRequest(request: JSONObject, serverName: String) {
        val id = request.optString("requestId")
        if (id.isBlank() || id != currentRequestId) return // only for a check this phone started
        val ttl = request.optLong("ttlMs", UssdRunner.PIN_WAIT_MS).coerceIn(5_000, UssdRunner.PIN_WAIT_MS)
        _pinRequest.value = PinRequest(id, request.optString("nonce"), request.optLong("feePesewas"), serverName,
            System.currentTimeMillis() + ttl)
    }

    /** Sends the PIN sealed for this request (or a refusal). Wipes [pin]. */
    fun answer(context: Context, request: PinRequest, pin: CharArray?) {
        _pinRequest.value = null
        val sealed = pin?.let { StandardSyncManager.sealPin(context, request.requestId, request.nonce, it) }
        pin?.fill('0')
        StandardSyncManager.sendMessage(SyncProtocol.message(SyncProtocol.PIN_RESPONSE) {
            put("requestId", request.requestId)
            put("nonce", request.nonce)
            put("decision", if (sealed != null) "APPROVED" else "REJECTED")
            sealed?.let { put("pin", it) }
        })
    }

    fun onResult(context: Context, result: JSONObject) {
        val id = result.optString("requestId")
        if (id != currentRequestId) return
        currentRequestId = null
        _running.value = false
        _pinRequest.value = null
        handler.removeCallbacksAndMessages(null)
        if (result.optBoolean("ok")) {
            val current = result.optLong("currentPesewas", -1)
            if (current >= 0) {
                val available = if (result.has("availablePesewas")) result.optLong("availablePesewas") else null
                BalanceCheck.saveFromServer(context, current, available, result.optLong("at", System.currentTimeMillis()))
            }
        } else {
            BalanceCheck.setError(result.optString("reason", "The server phone couldn't check the balance."))
        }
    }

    private fun finishWithError(context: Context, reason: String) {
        currentRequestId = null
        _running.value = false
        _pinRequest.value = null
        BalanceCheck.setError(reason)
    }
}

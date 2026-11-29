package com.example.streetpay.ussd

import android.content.Context
import android.util.Log
import com.example.streetpay.sync.SyncProtocol
import com.example.streetpay.sync.server.ServerSyncHost
import org.json.JSONObject

/**
 * Server phone: runs a balance check asked for by the paired phone. The PIN comes from the
 * paired phone at the PIN screen (sealed for that one request), is typed once and wiped.
 */
object ServerBalanceCheck {
    private const val TAG = "ServerBalanceCheck"
    private val broker = RemotePinBroker(clock = System::currentTimeMillis)

    private val peers = java.util.concurrent.ConcurrentHashMap<String, com.example.streetpay.actions.RemotePeer>()

    fun onRequest(context: Context, requestId: String, peer: com.example.streetpay.actions.RemotePeer = com.example.streetpay.actions.PairedPhonePeer) {
        val app = context.applicationContext
        val problem = when {
            UssdRunner.isActive -> "The server phone is busy with another check. Try again in a minute."
            androidx.core.content.ContextCompat.checkSelfPermission(app, android.Manifest.permission.CALL_PHONE) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED -> "On the server phone, allow TransPay to make calls (tap refresh there once)."
            !UssdRunner.isServiceEnabled(app) -> "On the server phone, switch on TransPay USSD in Accessibility settings."
            else -> null
        }
        if (problem != null) { sendResult(peer, requestId, ok = false, reason = problem); return }
        peers[requestId] = peer

        val source = UssdRunner.PinSource.Remote { fee, deliver ->
            val nonce = broker.open(requestId, deliver)
            val sent = peer.send(SyncProtocol.message(SyncProtocol.PIN_REQUEST) {
                put("requestId", requestId)
                put("nonce", nonce)
                put("feePesewas", fee)
                put("ttlMs", UssdRunner.PIN_WAIT_MS)
            })
            if (!sent) broker.fail(requestId, "Couldn't reach ${peer.label}.")
        }
        val started = UssdRunner.start(app, MtnProcedures.checkBalance, BalanceCheck.chosenSimHandle(app), source) { result ->
            peers.remove(requestId)
            when (result) {
                is UssdRunner.State.Done -> {
                    BalanceCheck.recordResult(app, result)
                    sendResult(peer, requestId, ok = true, current = result.result[MtnProcedures.KEY_CURRENT]?.toLongOrNull(),
                        available = result.result[MtnProcedures.KEY_AVAILABLE]?.toLongOrNull(), at = result.at)
                }
                is UssdRunner.State.Failed -> {
                    BalanceCheck.recordResult(app, result)
                    sendResult(peer, requestId, ok = false, reason = result.reason)
                }
                else -> Unit
            }
        }
        if (!started) { peers.remove(requestId); sendResult(peer, requestId, ok = false, reason = "The server phone couldn't dial *170#.") }
    }

    fun onPinResponse(requestId: String, nonce: String, approved: Boolean, sealedPin: String?, secret: ByteArray) {
        if (!broker.isPending(requestId)) return
        val answer = broker.answer(requestId, nonce, approved, sealedPin, secret)
        if (answer != RemotePinBroker.Answer.Accepted) Log.w(TAG, "PIN answer refused: ${answer::class.simpleName}")
    }

    fun onPairedDisconnected() {
        peers.filterValues { it.id == com.example.streetpay.actions.PairedPhonePeer.id }.keys
            .forEach { broker.fail(it, "The paired phone disconnected.") }
    }

    private fun sendResult(peer: com.example.streetpay.actions.RemotePeer, requestId: String, ok: Boolean, current: Long? = null, available: Long? = null, at: Long = System.currentTimeMillis(), reason: String? = null) {
        peer.send(SyncProtocol.message(SyncProtocol.BALANCE_RESULT) {
            put("requestId", requestId)
            put("ok", ok)
            put("at", at)
            current?.let { put("currentPesewas", it) }
            available?.let { put("availablePesewas", it) }
            reason?.let { put("reason", it) }
        })
    }

    /** For tests. */
    internal fun resultJson(ok: Boolean, current: Long?, reason: String?): JSONObject =
        JSONObject().put("ok", ok).put("currentPesewas", current ?: JSONObject.NULL).put("reason", reason ?: JSONObject.NULL)
}

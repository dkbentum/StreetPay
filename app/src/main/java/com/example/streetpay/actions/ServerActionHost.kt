package com.example.streetpay.actions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.streetpay.data.AppDatabase
import com.example.streetpay.data.AppMode
import com.example.streetpay.sync.SyncProtocol
import com.example.streetpay.sync.server.ServerSyncHost
import com.example.streetpay.ussd.BalanceCheck
import com.example.streetpay.ussd.MtnProcedures
import com.example.streetpay.ussd.RemotePinBroker
import com.example.streetpay.ussd.UssdRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Server phone: runs Send Cash asked for by the paired phone, on this phone's MoMo SIM.
 * The paired phone confirms MTN's recipient name and gives the PIN (sealed for that one
 * request); nothing is stored but the run's history entry. Limits of this phone still apply.
 */
object ServerActionHost {
    private const val TAG = "ServerActionHost"
    private val broker = RemotePinBroker(clock = System::currentTimeMillis)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())

    /** requestId -> waiting name confirmation. Touched on the main thread only. */
    private val confirms = mutableMapOf<String, (Boolean) -> Unit>()
    /** requestId -> who asked (paired phone or a linked browser); answers must come from them. */
    private val peers = java.util.concurrent.ConcurrentHashMap<String, RemotePeer>()

    fun onRequest(context: Context, message: JSONObject, peer: RemotePeer = PairedPhonePeer) {
        val app = context.applicationContext
        val req = RemoteActionProtocol.parseRequest(message)
        if (req == null) {
            message.optString("requestId").takeIf { it.isNotBlank() }?.let { reject(peer, it, "The server phone didn't understand the request. Nothing was sent.") }
            return
        }
        scope.launch {
            val valid = when (val v = RemoteActionProtocol.validate(req)) {
                is ValidationResult.Valid -> v.action
                is ValidationResult.Invalid -> { reject(peer, req.requestId, "The details aren't valid (${v.errors.values.first()}). Nothing was sent."); return@launch }
            }
            val problem = when {
                UssdRunner.isActive -> "The server phone is busy with another MTN session. Try again in a minute."
                valid.network != "MTN" || GhanaNetworks.detect(valid.phone) != "MTN" ->
                    MtnUssdExecutor.notConfiguredMessage(SendCashAction, valid.network)
                ContextCompat.checkSelfPermission(app, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED ->
                    "On the server phone, allow TransPay to make calls."
                !UssdRunner.isServiceEnabled(app) -> "On the server phone, switch on TransPay USSD in Accessibility settings."
                else -> null
            }
            if (problem != null) { reject(peer, req.requestId, problem.removeSuffix(".") + ". Nothing was sent."); return@launch }

            // Keep a history entry on this phone, and apply this phone's limits.
            val now = System.currentTimeMillis()
            val run = ActionRunEntity(
                id = "remote-" + req.requestId,
                actionId = SendCashAction.id,
                contactId = null,
                name = valid.name,
                phone = valid.phone,
                network = valid.network,
                amountPesewas = valid.amountPesewas,
                reference = valid.reference,
                agentCode = null,
                mode = AppMode.SERVER.name,
                status = RunStatus.RUNNING.name,
                statusReason = "Requested from ${peer.label}",
                createdAt = now,
                updatedAt = now
            )
            val dao = AppDatabase.getDatabase(app).actionRunDao()
            if (dao.get(run.id) != null) return@launch // same request twice: ignore the repeat
            dao.insert(run)
            when (val limit = LimitCheck.check(app, run)) {
                PreflightResult.Pass -> Unit
                is PreflightResult.Block -> { finishRun(app, run, false, limit.reason); reject(peer, req.requestId, limit.reason); return@launch }
                is PreflightResult.Escalate -> {
                    val reason = com.example.streetpay.safety.LimitRules.overLimitReason(limit.decision.limitPesewas) +
                        ". Over-limit sends must be done on the server phone itself. Nothing was sent."
                    finishRun(app, run, false, reason); reject(peer, req.requestId, reason); return@launch
                }
            }
            peers[req.requestId] = peer
            withContext(Dispatchers.Main) { start(app, req, run, peer) }
        }
    }

    private fun start(app: Context, req: RemoteActionProtocol.Request, run: ActionRunEntity, peer: RemotePeer) {
        val pin = UssdRunner.PinSource.Remote { fee, deliver ->
            val nonce = broker.open(req.requestId, deliver)
            val sent = peer.send(SyncProtocol.message(SyncProtocol.PIN_REQUEST) {
                put("requestId", req.requestId)
                put("nonce", nonce)
                put("feePesewas", fee)
                put("purpose", "send_cash")
                put("ttlMs", UssdRunner.PIN_WAIT_MS)
            })
            if (!sent) broker.fail(req.requestId, "Couldn't reach ${peer.label}.")
        }
        val confirmer: com.example.streetpay.ussd.Confirmer = { data, decide ->
            confirms[req.requestId] = decide
            // Status first: a status arriving after the question must never cover it up.
            status(peer, req.requestId, "Confirm the name MTN shows")
            if (!peer.send(RemoteActionProtocol.confirmRequest(req.requestId, data))) {
                confirms.remove(req.requestId)
                decide(false)
            }
        }
        val procedure = MtnProcedures.sendCash(run.phone, run.amountPesewas, run.reference)
        val started = UssdRunner.start(app, procedure, BalanceCheck.chosenSimHandle(app), pin, confirmer) { result ->
            main.post { confirms.remove(req.requestId) }
            scope.launch { onFinished(app, req, run, result, peer); peers.remove(req.requestId) }
        }
        if (!started && UssdRunner.isActive) scope.launch {
            finishRun(app, run, false, "The server phone was busy. Nothing was sent.")
            reject(peer, req.requestId, "The server phone was busy. Nothing was sent.")
            peers.remove(req.requestId)
        } else status(peer, req.requestId, "Server phone is following MTN's screens")
    }

    private suspend fun onFinished(app: Context, req: RemoteActionProtocol.Request, run: ActionRunEntity, result: UssdRunner.State, peer: RemotePeer) {
        when (result) {
            is UssdRunner.State.Done -> {
                val text = SendCashResult.successText(run.amountPesewas, result.result)
                finishRun(app, run, true, text)
                val balance = result.result[MtnProcedures.KEY_BALANCE]?.toLongOrNull()
                balance?.let { BalanceCheck.recordBalanceFromUssd(app, it, result.at) }
                send(peer, RemoteActionProtocol.Result(
                    req.requestId, ok = true, uncertain = false, reason = text,
                    transactionId = result.result[MtnProcedures.KEY_TRANSACTION_ID],
                    sentName = result.result[MtnProcedures.KEY_SENT_NAME] ?: result.result[MtnProcedures.KEY_CONFIRM_NAME],
                    balancePesewas = balance, at = result.at
                ))
            }
            is UssdRunner.State.Failed -> {
                finishRun(app, run, false, result.reason)
                send(peer, RemoteActionProtocol.Result(req.requestId, false, result.uncertain, result.reason, null, null, null, result.at))
            }
            else -> Unit
        }
        Log.i(TAG, "Remote Send Cash ended: ${result::class.simpleName}") // no amounts, numbers or names
    }

    /** Only the one who asked may answer ([peerId]). */
    fun onConfirmResponse(requestId: String, approved: Boolean, peerId: String = PairedPhonePeer.id) {
        if (peers[requestId]?.id != peerId) return
        main.post { confirms.remove(requestId)?.invoke(approved) }
    }

    fun onPinResponse(requestId: String, nonce: String, approved: Boolean, sealedPin: String?, secret: ByteArray) {
        if (!broker.isPending(requestId)) return
        broker.answer(requestId, nonce, approved, sealedPin, secret)
    }

    fun onPairedDisconnected() {
        val ids = peers.filterValues { it.id == PairedPhonePeer.id }.keys
        ids.forEach { broker.fail(it, "The paired phone disconnected.") }
        main.post { ids.forEach { confirms.remove(it)?.invoke(false) } }
    }

    private suspend fun finishRun(app: Context, run: ActionRunEntity, ok: Boolean, reason: String) {
        AppDatabase.getDatabase(app).actionRunDao()
            .setStatus(run.id, (if (ok) RunStatus.SUCCEEDED else RunStatus.FAILED).name, reason, System.currentTimeMillis())
    }

    private fun status(peer: RemotePeer, requestId: String, step: String) {
        peer.send(RemoteActionProtocol.status(requestId, step))
    }

    private fun reject(peer: RemotePeer, requestId: String, reason: String) =
        send(peer, RemoteActionProtocol.Result(requestId, false, false, reason, null, null, null, System.currentTimeMillis()))

    private fun send(peer: RemotePeer, r: RemoteActionProtocol.Result) {
        if (!peer.send(RemoteActionProtocol.result(r))) {
            Log.w(TAG, "Couldn't deliver the result to the paired phone") // its own timeout tells the person to check
        }
    }
}

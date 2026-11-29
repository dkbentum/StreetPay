package com.example.streetpay.sync.server

import android.util.Log
import com.example.streetpay.data.SyncEventEntity
import com.example.streetpay.data.TransactionEntity
import com.example.streetpay.sync.PairingCodes
import com.example.streetpay.sync.SyncProtocol
import com.example.streetpay.sync.SyncRules
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import javax.net.ssl.SSLServerSocketFactory

/** The one Standard phone allowed to receive this server's transactions. */
data class PairedDevice(
    val deviceId: String,
    val name: String,
    /** Shared secret (hex) used for the connection handshake. */
    val secretHex: String,
    val pairedAt: Long,
    val lastSeenAt: Long = 0,
    val ackedSeq: Long = 0
)

/** Everything the sync server needs from the app; an in-memory version is used in tests. */
interface SyncServerBackend {
    val serverId: String
    val serverName: String
    fun pairedDevice(): PairedDevice?
    fun savePairedDevice(device: PairedDevice)
    fun removePairedDevice()
    fun recordDeviceActivity(at: Long, ackedSeq: Long?)
    suspend fun eventsAfter(seq: Long, limit: Int): List<SyncEventEntity>
    suspend fun minSeq(): Long?
    suspend fun maxSeq(): Long?
    suspend fun snapshot(): List<TransactionEntity>
    /** Applies a seen/unseen change from the Standard phone (last write wins). */
    suspend fun applySeen(txKey: String, seen: Boolean, at: Long): Boolean
    /** Bumped whenever a new sync event is stored, so live connections wake up. */
    val changes: StateFlow<Long>
    /** The paired phone answered an approval request (still to be verified by the caller). */
    fun onApprovalResponse(requestId: String, runId: String, nonce: String, approved: Boolean, pin: String?) {}
    /** The paired phone's connection ended (pending approvals must not wait for it). */
    fun onPairedDeviceDisconnected() {}
    /** The paired phone asks this phone to check the MoMo balance. */
    fun onBalanceRequest(requestId: String) {}
    /** The paired phone answered a PIN request (sealed PIN, never logged or stored). */
    fun onPinResponse(requestId: String, nonce: String, approved: Boolean, sealedPin: String?) {}
    /** The paired phone asks this phone to run an action (raw message, validated by the receiver). */
    fun onActionRequest(request: JSONObject) {}
    /** The paired phone answered a recipient-name confirmation. */
    fun onConfirmResponse(requestId: String, approved: Boolean) {}
}

/** Asks the person holding the Server phone to allow a pairing (admin PIN on the phone). */
fun interface PairingApprover {
    suspend fun approve(deviceName: String): Boolean
}

/**
 * Sync endpoint for the paired Standard phone. Separate from the browser dashboard and served
 * over TLS with the server's own certificate (the Standard phone pins its fingerprint).
 *
 *   POST /pair  JSON {code, deviceId, deviceName, secret} -> 200 {serverId, serverName}
 *   GET  /sync  WebSocket: challenge/response handshake, then catch-up and live events
 */
class SyncServer(
    port: Int,
    private val backend: SyncServerBackend,
    private val approver: PairingApprover,
    val pairingCodes: PairingCodes,
    sslServerSocketFactory: SSLServerSocketFactory?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val approvalTimeoutMs: Long = 120_000L
) : NanoWSD(port) {

    data class Status(val deviceOnline: Boolean = false, val lastSeenAt: Long = 0)

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var active: Connection? = null

    init {
        if (sslServerSocketFactory != null) makeSecure(sslServerSocketFactory, null)
    }

    /** Socket read timeout is above the client's ping interval, so dead links are noticed. */
    fun startServer() = start(READ_TIMEOUT_MS, false)

    fun stopServer() {
        active?.closeWith(SyncProtocol.REASON_REVOKED, notify = false)
        stop()
        scope.cancel()
    }

    /** True while the paired phone is connected and authenticated. */
    val isPairedDeviceConnected: Boolean get() = active?.isAuthenticated == true

    /** Sends a message to the paired phone. Returns false if it isn't connected. */
    fun sendToPairedDevice(text: String): Boolean {
        val connection = active ?: return false
        if (!connection.isAuthenticated) return false
        return connection.sendText(text)
    }

    /** Called after the device was unpaired on this phone: tell it and drop the connection. */
    fun disconnectPairedDevice() {
        active?.closeWith(SyncProtocol.REASON_REVOKED, notify = true)
    }

    // ---- Pairing over HTTPS ----

    override fun serveHttp(session: IHTTPSession): Response {
        if (session.uri != "/pair") return text(Response.Status.NOT_FOUND, "Not found")
        if (session.method != Method.POST) return text(Response.Status.METHOD_NOT_ALLOWED, "Method not allowed")

        val body = HashMap<String, String>()
        runCatching { session.parseBody(body) }
        val json = body["postData"]?.takeIf { it.length < 4_096 }?.let(SyncProtocol::parse)
            ?: return error(Response.Status.BAD_REQUEST, "bad_request")

        val code = json.optString("code")
        val deviceId = json.optString("deviceId")
        val deviceName = json.optString("deviceName").take(60).ifBlank { "Android phone" }
        val secret = json.optString("secret")
        if (deviceId.length !in 8..64 || SyncProtocol.unhex(secret)?.size != 32) {
            return error(Response.Status.BAD_REQUEST, "bad_request")
        }

        // One paired phone only: the existing one must be unpaired first.
        if (backend.pairedDevice() != null) return error(Response.Status.CONFLICT, "already_paired")

        when (pairingCodes.consume(code)) {
            PairingCodes.Check.OK -> Unit
            PairingCodes.Check.EXPIRED -> return error(Response.Status.FORBIDDEN, "code_expired")
            PairingCodes.Check.WRONG -> return error(Response.Status.FORBIDDEN, "wrong_code")
            PairingCodes.Check.LOCKED -> return error(TOO_MANY_REQUESTS, "too_many_attempts")
        }

        val approved = runBlocking {
            withTimeoutOrNull(approvalTimeoutMs) { approver.approve(deviceName) } ?: false
        }
        if (!approved) return error(Response.Status.FORBIDDEN, "declined")
        if (backend.pairedDevice() != null) return error(Response.Status.CONFLICT, "already_paired")

        backend.savePairedDevice(PairedDevice(deviceId, deviceName, secret.lowercase(), pairedAt = clock()))
        Log.i(TAG, "Paired a Standard phone")
        return json(
            Response.Status.OK,
            JSONObject().put("serverId", backend.serverId).put("serverName", backend.serverName)
        )
    }

    // ---- Sync over WebSocket ----

    override fun openWebSocket(handshake: IHTTPSession): WebSocket = Connection(handshake)

    private inner class Connection(handshake: IHTTPSession) : WebSocket(handshake) {
        private val nonce = SyncProtocol.hex(SyncProtocol.randomBytes(16))
        private val inbox = Channel<JSONObject>(Channel.UNLIMITED)
        private val sendLock = Any()
        private var deviceId: String? = null
        private var helloReceived = false
        private val openedAt = clock()

        override fun onOpen() {
            sendText(SyncProtocol.message(SyncProtocol.CHALLENGE) {
                put("nonce", nonce)
                put("serverId", backend.serverId)
            })
            scope.launch {
                for (msg in inbox) handle(msg)
            }
        }

        override fun onMessage(message: WebSocketFrame) {
            val json = SyncProtocol.parse(message.textPayload ?: return) ?: return
            inbox.trySend(json)
        }

        val isAuthenticated: Boolean get() = deviceId != null && isOpen

        override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
            inbox.close()
            if (active === this) {
                active = null
                _status.value = _status.value.copy(deviceOnline = false)
                backend.onPairedDeviceDisconnected()
            }
        }

        override fun onPong(pong: WebSocketFrame?) = Unit

        override fun onException(exception: IOException?) {
            Log.w(TAG, "Sync connection error: ${exception?.javaClass?.simpleName}")
        }

        private suspend fun handle(msg: JSONObject) {
            val type = msg.optString("t")
            if (deviceId == null) {
                if (type == SyncProtocol.AUTH) authenticate(msg) else closeWith(SyncProtocol.REASON_UNKNOWN_DEVICE, true)
                return
            }
            when (type) {
                SyncProtocol.HELLO -> if (!helloReceived) {
                    helloReceived = true
                    val lastSeq = msg.optLong("lastSeq", 0)
                    scope.launch { streamEvents(lastSeq) }
                }
                SyncProtocol.ACK -> {
                    val seq = msg.optLong("seq", -1)
                    if (seq >= 0) touch(seq)
                }
                SyncProtocol.SEEN -> {
                    val txKey = msg.optString("txKey")
                    val at = msg.optLong("at", 0)
                    if (txKey.isNotBlank() && at > 0) {
                        backend.applySeen(txKey, msg.optBoolean("seen"), at)
                        sendText(SyncProtocol.message(SyncProtocol.SEEN_ACK) { put("txKey", txKey); put("at", at) })
                    }
                }
                SyncProtocol.APPROVAL_RESPONSE -> backend.onApprovalResponse(
                    requestId = msg.optString("requestId"),
                    runId = msg.optString("runId"),
                    nonce = msg.optString("nonce"),
                    approved = msg.optString("decision") == "APPROVED",
                    pin = msg.optString("pin").takeIf { it.isNotBlank() }
                )
                SyncProtocol.BALANCE_REQUEST -> msg.optString("requestId").takeIf { it.isNotBlank() }
                    ?.let { backend.onBalanceRequest(it) }
                SyncProtocol.PIN_RESPONSE -> backend.onPinResponse(
                    requestId = msg.optString("requestId"),
                    nonce = msg.optString("nonce"),
                    approved = msg.optString("decision") == "APPROVED",
                    sealedPin = msg.optString("pin").takeIf { it.isNotBlank() }
                )
                SyncProtocol.ACTION_REQUEST -> backend.onActionRequest(msg)
                SyncProtocol.CONFIRM_RESPONSE -> backend.onConfirmResponse(
                    requestId = msg.optString("requestId"),
                    approved = msg.optString("decision") == "APPROVED"
                )
                SyncProtocol.UNPAIR -> {
                    backend.removePairedDevice()
                    closeWith(SyncProtocol.REASON_REVOKED, notify = false)
                }
            }
        }

        private fun authenticate(msg: JSONObject) {
            if (msg.optInt("v", 0) != SyncProtocol.VERSION) {
                closeWith(SyncProtocol.REASON_VERSION, true); return
            }
            val device = backend.pairedDevice()
            val presentedId = msg.optString("deviceId")
            val secret = device?.secretHex?.let(SyncProtocol::unhex)
            if (device == null || secret == null || device.deviceId != presentedId) {
                closeWith(SyncProtocol.REASON_UNKNOWN_DEVICE, true); return
            }
            if (!SyncProtocol.verifyHandshake(secret, nonce, presentedId, msg.optString("mac"))) {
                closeWith(SyncProtocol.REASON_BAD_SIGNATURE, true); return
            }
            deviceId = presentedId
            // Only one live connection: a newer one replaces an older (e.g. half-dead) one.
            active?.takeIf { it !== this }?.closeWith(SyncProtocol.REASON_REVOKED, notify = false)
            active = this
            touch(null)
            _status.value = Status(deviceOnline = true, lastSeenAt = clock())
            sendText(SyncProtocol.message(SyncProtocol.AUTH_OK) {
                put("serverId", backend.serverId)
                put("serverName", backend.serverName)
            })
        }

        private fun touch(ackedSeq: Long?) {
            val now = clock()
            backend.recordDeviceActivity(now, ackedSeq)
            _status.value = _status.value.copy(lastSeenAt = now)
        }

        /** Catch-up (missed events or a full snapshot), then live events as they happen. */
        private suspend fun streamEvents(clientLastSeq: Long) {
            var lastSent = clientLastSeq
            val startVersion = backend.changes.value
            if (SyncRules.needsFullResync(clientLastSeq, backend.minSeq(), backend.maxSeq())) {
                val upTo = backend.maxSeq() ?: 0
                sendText(SyncProtocol.message(SyncProtocol.SNAPSHOT_BEGIN) { put("upToSeq", upTo) })
                backend.snapshot().forEach { tx ->
                    sendText(SyncProtocol.message(SyncProtocol.SNAPSHOT_ITEM) { put("tx", SyncProtocol.txToJson(tx)) })
                }
                sendText(SyncProtocol.message(SyncProtocol.SNAPSHOT_END) { put("seq", upTo) })
                lastSent = upTo
            }

            var seenVersion = startVersion
            while (scope.isActive && isOpen && active === this) {
                val batch = backend.eventsAfter(lastSent, BATCH)
                if (batch.isEmpty()) {
                    // Wait for a new event (or wake up every so often to re-check).
                    val v = seenVersion
                    withTimeoutOrNull(IDLE_RECHECK_MS) { backend.changes.first { it != v } }
                    seenVersion = backend.changes.value
                    continue
                }
                for (event in batch) {
                    sendText(SyncProtocol.message(SyncProtocol.EVENT) {
                        put("seq", event.seq)
                        put("type", event.type)
                        put("txKey", event.txKey)
                        val payload = SyncProtocol.parse(event.payload) ?: JSONObject()
                        put("tx", payload)
                        // Only new payments that arrived while connected are announced on the other
                        // phone; catch-up after a disconnect and bulk imports stay quiet.
                        put("live", event.createdAt >= openedAt && !payload.optBoolean("quiet"))
                    })
                    lastSent = event.seq
                }
            }
        }

        fun sendText(text: String): Boolean {
            synchronized(sendLock) {
                return try {
                    if (isOpen) { send(text); true } else false
                } catch (e: IOException) {
                    Log.w(TAG, "Send failed: ${e.javaClass.simpleName}")
                    false
                }
            }
        }

        fun closeWith(reason: String, notify: Boolean) {
            if (notify) sendText(SyncProtocol.message(SyncProtocol.AUTH_FAIL) { put("reason", reason) })
            runCatching { close(WebSocketFrame.CloseCode.PolicyViolation, reason, false) }
        }
    }

    // ---- helpers ----

    private fun text(status: Response.IStatus, body: String) =
        NanoHTTPD.newFixedLengthResponse(status, "text/plain", body)

    private fun json(status: Response.IStatus, body: JSONObject) =
        NanoHTTPD.newFixedLengthResponse(status, "application/json; charset=utf-8", body.toString())

    private fun error(status: Response.IStatus, code: String) = json(status, JSONObject().put("error", code))

    companion object {
        private const val TAG = "SyncServer"
        const val READ_TIMEOUT_MS = 60_000
        private const val BATCH = 200
        private const val IDLE_RECHECK_MS = 15_000L

        private val TOO_MANY_REQUESTS = object : Response.IStatus {
            override fun getDescription() = "429 Too Many Requests"
            override fun getRequestStatus() = 429
        }
    }
}

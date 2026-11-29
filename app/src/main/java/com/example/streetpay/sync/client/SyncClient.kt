package com.example.streetpay.sync.client

import android.util.Log
import com.example.streetpay.data.TransactionEntity
import com.example.streetpay.sync.SyncProtocol
import com.example.streetpay.sync.SyncRules
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** A seen/unseen change made on the Standard phone, waiting for the server to confirm it. */
data class SeenChange(val txKey: String, val seen: Boolean, val at: Long)

/** What the sync client needs from the app; an in-memory version is used in tests. */
interface SyncClientBackend {
    val deviceId: String
    val secret: ByteArray
    fun lastSeq(): Long
    /** Must only be called after the change it covers has been written. */
    fun setLastSeq(seq: Long)
    /** Stores a transaction from the server. Returns true when it was new on this phone. */
    suspend fun applyRemote(tx: TransactionEntity, announce: Boolean): Boolean
    suspend fun clearSynced()
    fun pendingSeen(): List<SeenChange>
    fun confirmSeen(txKey: String, at: Long)
    fun onConnected(serverName: String) {}
    fun onRevoked() {}
    /** The Server phone asks this phone to approve an action (the raw request message). */
    fun onApprovalRequest(request: JSONObject) {}
    /** The Server phone reached the MTN PIN screen and asks for the PIN (requestId, nonce, fee). */
    fun onPinRequest(request: JSONObject) {}
    /** Result of a balance check run on the Server phone. */
    fun onBalanceResult(result: JSONObject) {}
    /** The Server phone shows MTN's recipient name for an action this phone started. */
    fun onConfirmRequest(request: JSONObject) {}
    /** Progress / final result of an action this phone started on the Server phone. */
    fun onActionStatus(status: JSONObject) {}
    fun onActionResult(result: JSONObject) {}
}

enum class SyncState { IDLE, CONNECTING, CONNECTED, OFFLINE, REVOKED }

/**
 * Keeps one WebSocket to the Server phone open: handshake, catch-up, live events, acks and
 * seen changes. Reconnects with exponential backoff (1 s doubling up to 60 s) until stopped
 * or the pairing is revoked.
 */
class SyncClient(
    private val url: String,
    private val http: OkHttpClient,
    private val backend: SyncClientBackend,
    private val minBackoffMs: Long = 1_000L,
    private val maxBackoffMs: Long = 60_000L
) {
    private val _state = MutableStateFlow(SyncState.IDLE)
    val state: StateFlow<SyncState> = _state.asStateFlow()

    private val _lastSyncAt = MutableStateFlow(0L)
    val lastSyncAt: StateFlow<Long> = _lastSyncAt.asStateFlow()

    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "streetpay-sync-reconnect").apply { isDaemon = true }
    }

    @Volatile private var socket: WebSocket? = null
    @Volatile private var running = false
    @Volatile private var authenticated = false
    private var backoffMs = minBackoffMs
    private var pendingReconnect: ScheduledFuture<*>? = null

    @Synchronized
    fun start() {
        if (running) return
        running = true
        connect()
    }

    @Synchronized
    fun stop() {
        running = false
        pendingReconnect?.cancel(false)
        socket?.close(1000, "stopped")
        socket = null
        if (_state.value != SyncState.REVOKED) _state.value = SyncState.IDLE
    }

    fun shutdown() {
        stop()
        scheduler.shutdownNow()
    }

    /** Network came back: try straight away instead of waiting for the backoff. */
    @Synchronized
    fun reconnectNow() {
        if (!running || _state.value == SyncState.CONNECTED || _state.value == SyncState.REVOKED) return
        pendingReconnect?.cancel(false)
        backoffMs = minBackoffMs
        connect()
    }

    /** Sends a seen change now if connected; otherwise it waits in the backend's queue. */
    fun sendSeen(change: SeenChange) {
        if (authenticated) socket?.send(seenMessage(change))
    }

    /** Answers an approval request from the Server phone. Returns false if not connected. */
    fun sendApprovalResponse(requestId: String, runId: String, nonce: String, approved: Boolean, serverPin: String? = null): Boolean {
        if (!authenticated) return false
        return socket?.send(SyncProtocol.message(SyncProtocol.APPROVAL_RESPONSE) {
            put("requestId", requestId)
            put("runId", runId)
            put("nonce", nonce)
            put("decision", if (approved) "APPROVED" else "REJECTED")
            // Only for over-limit actions in Server mode; checked by the Server phone, never stored.
            if (approved && serverPin != null) put("pin", serverPin)
        }) == true
    }

    /** Sends a raw protocol message (balance request, PIN response). False if not connected. */
    fun sendMessage(text: String): Boolean = authenticated && socket?.send(text) == true

    /** Tells the server to forget this phone. Best effort: returns false if not connected. */
    fun sendUnpair(): Boolean {
        val ws = socket ?: return false
        if (!authenticated) return false
        return ws.send(SyncProtocol.message(SyncProtocol.UNPAIR))
    }

    @Synchronized
    private fun connect() {
        if (!running) return
        authenticated = false
        _state.value = SyncState.CONNECTING
        socket?.cancel()
        socket = http.newWebSocket(Request.Builder().url(url).build(), Listener())
    }

    @Synchronized
    private fun scheduleReconnect() {
        if (!running || _state.value == SyncState.REVOKED) return
        _state.value = SyncState.OFFLINE
        pendingReconnect?.cancel(false)
        val delay = backoffMs
        backoffMs = (backoffMs * 2).coerceAtMost(maxBackoffMs)
        pendingReconnect = scheduler.schedule({ connect() }, delay, TimeUnit.MILLISECONDS)
    }

    private fun seenMessage(change: SeenChange) = SyncProtocol.message(SyncProtocol.SEEN) {
        put("txKey", change.txKey)
        put("seen", change.seen)
        put("at", change.at)
    }

    private inner class Listener : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== socket) return
            val msg = SyncProtocol.parse(text) ?: return
            try {
                handle(webSocket, msg)
            } catch (e: Exception) {
                Log.w(TAG, "Could not handle sync message: ${e.javaClass.simpleName}")
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket === socket) {
                authenticated = false
                scheduleReconnect()
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (webSocket === socket) {
                Log.w(TAG, "Sync connection failed: ${t.javaClass.simpleName}")
                authenticated = false
                scheduleReconnect()
            }
        }
    }

    private fun handle(ws: WebSocket, msg: JSONObject) {
        when (msg.optString("t")) {
            SyncProtocol.CHALLENGE -> {
                val nonce = msg.optString("nonce")
                ws.send(SyncProtocol.message(SyncProtocol.AUTH) {
                    put("deviceId", backend.deviceId)
                    put("mac", SyncProtocol.handshakeMac(backend.secret, nonce, backend.deviceId))
                })
            }

            SyncProtocol.AUTH_OK -> {
                authenticated = true
                synchronized(this) { backoffMs = minBackoffMs }
                _state.value = SyncState.CONNECTED
                _lastSyncAt.value = System.currentTimeMillis()
                backend.onConnected(msg.optString("serverName", "Server phone"))
                ws.send(SyncProtocol.message(SyncProtocol.HELLO) { put("lastSeq", backend.lastSeq()) })
                backend.pendingSeen().forEach { ws.send(seenMessage(it)) }
            }

            SyncProtocol.AUTH_FAIL -> {
                val reason = msg.optString("reason")
                if (reason == SyncProtocol.REASON_UNKNOWN_DEVICE ||
                    reason == SyncProtocol.REASON_REVOKED ||
                    reason == SyncProtocol.REASON_BAD_SIGNATURE
                ) {
                    synchronized(this) {
                        running = false
                        pendingReconnect?.cancel(false)
                    }
                    _state.value = SyncState.REVOKED
                    backend.onRevoked()
                    ws.close(1000, null)
                }
            }

            SyncProtocol.SNAPSHOT_ITEM -> {
                val tx = SyncProtocol.txFromJson(msg.optJSONObject("tx") ?: return, SyncRules.ORIGIN_SYNCED) ?: return
                runBlocking { backend.applyRemote(tx, announce = false) }
            }

            SyncProtocol.SNAPSHOT_END -> {
                val seq = msg.optLong("seq", 0)
                backend.setLastSeq(seq)
                _lastSyncAt.value = System.currentTimeMillis()
                ws.send(SyncProtocol.message(SyncProtocol.ACK) { put("seq", seq) })
            }

            SyncProtocol.EVENT -> {
                val seq = msg.optLong("seq", -1)
                if (seq <= backend.lastSeq()) return // already applied (replayed twice)
                when (msg.optString("type")) {
                    "UPSERT" -> {
                        val tx = SyncProtocol.txFromJson(msg.optJSONObject("tx") ?: JSONObject(), SyncRules.ORIGIN_SYNCED)
                        if (tx != null) runBlocking { backend.applyRemote(tx, announce = msg.optBoolean("live")) }
                    }
                    "CLEAR" -> runBlocking { backend.clearSynced() }
                }
                backend.setLastSeq(seq)
                _lastSyncAt.value = System.currentTimeMillis()
                ws.send(SyncProtocol.message(SyncProtocol.ACK) { put("seq", seq) })
            }

            SyncProtocol.SEEN_ACK -> backend.confirmSeen(msg.optString("txKey"), msg.optLong("at"))

            SyncProtocol.APPROVAL_REQUEST -> if (authenticated) backend.onApprovalRequest(msg)
            SyncProtocol.PIN_REQUEST -> if (authenticated) backend.onPinRequest(msg)
            SyncProtocol.BALANCE_RESULT -> if (authenticated) backend.onBalanceResult(msg)
            SyncProtocol.CONFIRM_REQUEST -> if (authenticated) backend.onConfirmRequest(msg)
            SyncProtocol.ACTION_STATUS -> if (authenticated) backend.onActionStatus(msg)
            SyncProtocol.ACTION_RESULT -> if (authenticated) backend.onActionResult(msg)
        }
    }

    companion object {
        private const val TAG = "SyncClient"
    }
}

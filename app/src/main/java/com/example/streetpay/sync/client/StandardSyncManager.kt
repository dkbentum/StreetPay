package com.example.streetpay.sync.client

import android.content.Context
import android.os.Build
import android.util.Log
import com.example.streetpay.alerts.NewPaymentAlerts
import com.example.streetpay.auth.AuthorizationManager
import com.example.streetpay.data.AppDatabase
import com.example.streetpay.data.AppPrefs
import com.example.streetpay.data.TransactionEntity
import com.example.streetpay.security.SecurePrefs
import com.example.streetpay.sync.PairingPayload
import com.example.streetpay.sync.SyncProtocol
import com.example.streetpay.sync.SyncRules
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Standard-mode side of pairing: stores the pairing (encrypted), owns the [SyncClient] while
 * StandardSyncService runs, and queues seen changes made while offline.
 */
object StandardSyncManager {
    private const val TAG = "StandardSyncManager"
    private const val PREFS = "streetpay_sync_client"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_SECRET = "secret"
    private const val KEY_HOST = "host"
    private const val KEY_PORT = "port"
    private const val KEY_FINGERPRINT = "fingerprint"
    private const val KEY_SERVER_ID = "server_id"
    private const val KEY_SERVER_NAME = "server_name"
    private const val KEY_REVOKED = "revoked"
    private const val KEY_LAST_SEQ = "sync_last_seq"
    private const val KEY_LAST_SYNC = "sync_last_at"
    private const val KEY_PENDING_SEEN = "sync_pending_seen"

    data class Status(
        val paired: Boolean = false,
        val serverName: String? = null,
        val state: SyncState = SyncState.IDLE,
        val lastSyncAt: Long = 0
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var client: SyncClient? = null
    private var clientWatch: Job? = null

    private fun secure(context: Context) = SecurePrefs.get(context, PREFS)
    private fun plain(context: Context) = AppPrefs.prefs(context)

    fun isPaired(context: Context) = secure(context).contains(KEY_SECRET)

    fun refresh(context: Context) {
        val p = secure(context)
        val paired = p.contains(KEY_SECRET)
        _status.value = _status.value.copy(
            paired = paired,
            serverName = p.getString(KEY_SERVER_NAME, null),
            state = when {
                !paired -> SyncState.IDLE
                p.getBoolean(KEY_REVOKED, false) -> SyncState.REVOKED
                client == null -> SyncState.OFFLINE
                else -> _status.value.state
            },
            lastSyncAt = plain(context).getLong(KEY_LAST_SYNC, 0)
        )
    }

    // ---- pairing ----

    /** Runs the pairing request. Blocks (on IO) until the server phone's owner answers. */
    suspend fun pair(context: Context, payload: PairingPayload): PairingClient.Result = withContext(Dispatchers.IO) {
        if (isPaired(context)) return@withContext PairingClient.Result.Failed("This phone is already paired. Unpair it first.")
        val deviceId = deviceId(context)
        val secret = SyncProtocol.randomBytes(32)
        val http = PinnedTls.client(payload.certFingerprint, readTimeoutSeconds = 150)
        val result = PairingClient.pair(payload, deviceId, deviceName(), secret, http)
        if (result is PairingClient.Result.Paired) {
            secure(context).edit()
                .putString(KEY_SECRET, SyncProtocol.hex(secret))
                .putString(KEY_HOST, payload.host)
                .putInt(KEY_PORT, payload.syncPort)
                .putString(KEY_FINGERPRINT, payload.certFingerprint)
                .putString(KEY_SERVER_ID, result.serverId)
                .putString(KEY_SERVER_NAME, result.serverName)
                .putBoolean(KEY_REVOKED, false)
                .commit()
            plain(context).edit().putLong(KEY_LAST_SEQ, 0).remove(KEY_PENDING_SEEN).commit()
            refresh(context)
            StandardSyncService.startIfNeeded(context)
        }
        result
    }

    /** Unpair from this phone. Tells the server if it's reachable; keeps already-received transactions. */
    fun unpair(context: Context) {
        client?.sendUnpair()
        StandardSyncService.stop(context)
        stopClient()
        secure(context).edit()
            .remove(KEY_SECRET).remove(KEY_HOST).remove(KEY_PORT).remove(KEY_FINGERPRINT)
            .remove(KEY_SERVER_ID).remove(KEY_SERVER_NAME).remove(KEY_REVOKED)
            .apply()
        plain(context).edit().remove(KEY_LAST_SEQ).remove(KEY_LAST_SYNC).remove(KEY_PENDING_SEEN).apply()
        refresh(context)
    }

    // ---- client lifecycle (StandardSyncService) ----

    @Synchronized
    fun startClient(context: Context) {
        val app = context.applicationContext
        if (client != null) return
        val p = secure(app)
        if (!p.contains(KEY_SECRET) || p.getBoolean(KEY_REVOKED, false)) return
        val host = p.getString(KEY_HOST, null) ?: return
        val port = p.getInt(KEY_PORT, 0)
        val fingerprint = p.getString(KEY_FINGERPRINT, null) ?: return
        val c = SyncClient("wss://$host:$port/sync", PinnedTls.client(fingerprint), Backend(app))
        client = c
        clientWatch = scope.launch {
            combine(c.state, c.lastSyncAt) { s, at -> s to at }.collect { (s, at) ->
                if (at > 0) plain(app).edit().putLong(KEY_LAST_SYNC, at).apply()
                _status.value = _status.value.copy(state = s, lastSyncAt = if (at > 0) at else _status.value.lastSyncAt)
            }
        }
        c.start()
        refresh(app)
    }

    @Synchronized
    fun stopClient() {
        clientWatch?.cancel()
        clientWatch = null
        client?.shutdown()
        client = null
        if (_status.value.state != SyncState.REVOKED) _status.value = _status.value.copy(state = SyncState.OFFLINE)
    }

    fun reconnectNow() = client?.reconnectNow()

    val isConnected: Boolean get() = _status.value.state == SyncState.CONNECTED

    fun sendMessage(text: String): Boolean = client?.sendMessage(text) == true

    /** Seals the PIN for one Server-phone request with this pairing's secret (see RemotePinCrypto). */
    fun sealPin(context: Context, requestId: String, nonce: String, pin: CharArray): String? {
        val secret = secure(context).getString(KEY_SECRET, null)?.let(SyncProtocol::unhex) ?: return null
        return com.example.streetpay.ussd.RemotePinCrypto.seal(secret, requestId, nonce, pin)
    }

    /** Answer to the Server phone's approval request. False if not connected (it then expires there). */
    fun sendApprovalResponse(requestId: String, runId: String, nonce: String, approved: Boolean, serverPin: String? = null): Boolean =
        client?.sendApprovalResponse(requestId, runId, nonce, approved, serverPin) == true

    // ---- local changes that must reach the server ----

    fun onLocalSeenChange(context: Context, txKey: String, seen: Boolean, at: Long) {
        if (!isPaired(context)) return
        val change = SeenChange(txKey, seen, at)
        savePending(context, loadPending(context).filterNot { it.txKey == txKey } + change)
        client?.sendSeen(change)
    }

    /** After "Clear & refresh" on this phone, fetch everything from the server again. */
    fun onLocalClear(context: Context) {
        if (!isPaired(context)) return
        plain(context).edit().putLong(KEY_LAST_SEQ, 0).commit()
        stopClient()
        startClient(context)
    }

    // ---- helpers ----

    private fun deviceId(context: Context): String {
        val p = secure(context)
        return p.getString(KEY_DEVICE_ID, null) ?: UUID.randomUUID().toString().also {
            p.edit().putString(KEY_DEVICE_ID, it).commit()
        }
    }

    private fun deviceName() = listOf(Build.MANUFACTURER, Build.MODEL)
        .filter { !it.isNullOrBlank() }.joinToString(" ").ifBlank { "Android phone" }

    @Synchronized
    private fun loadPending(context: Context): List<SeenChange> = runCatching {
        val arr = JSONArray(plain(context).getString(KEY_PENDING_SEEN, "[]"))
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            SeenChange(o.getString("k"), o.getBoolean("s"), o.getLong("a"))
        }
    }.getOrDefault(emptyList())

    @Synchronized
    private fun savePending(context: Context, list: List<SeenChange>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("k", it.txKey).put("s", it.seen).put("a", it.at)) }
        plain(context).edit().putString(KEY_PENDING_SEEN, arr.toString()).apply()
    }

    private class Backend(private val context: Context) : SyncClientBackend {
        private val dao = AppDatabase.getDatabase(context).transactionDao()
        override val deviceId: String = deviceId(context)
        override val secret: ByteArray =
            secure(context).getString(KEY_SECRET, null)?.let(SyncProtocol::unhex) ?: ByteArray(0)

        override fun lastSeq() = plain(context).getLong(KEY_LAST_SEQ, 0)
        override fun setLastSeq(seq: Long) {
            plain(context).edit().putLong(KEY_LAST_SEQ, seq).commit()
        }

        override suspend fun applyRemote(tx: TransactionEntity, announce: Boolean): Boolean {
            val local = dao.findByTransactionId(tx.transactionId)
            val merged = SyncRules.mergeRemote(local, tx) ?: return false
            return if (local == null) {
                val id = dao.insert(merged)
                if (id > 0 && announce) {
                    NewPaymentAlerts.onNewTransaction(context, merged.copy(id = id), wakeScreen = true, announce = true)
                }
                id > 0
            } else {
                dao.update(merged)
                false
            }
        }

        override suspend fun clearSynced() = dao.deleteByOrigin(SyncRules.ORIGIN_SYNCED)
        override fun pendingSeen() = loadPending(context)

        override fun confirmSeen(txKey: String, at: Long) {
            savePending(context, loadPending(context).filterNot { it.txKey == txKey && it.at <= at })
        }

        override fun onConnected(serverName: String) {
            secure(context).edit().putString(KEY_SERVER_NAME, serverName).apply()
            _status.value = _status.value.copy(serverName = serverName)
        }

        override fun onPinRequest(request: JSONObject) {
            val server = _status.value.serverName ?: "the server phone"
            // Each client only takes PIN requests for things it started.
            if (!com.example.streetpay.actions.RemoteActionClient.onPinRequest(request, server)) {
                com.example.streetpay.ussd.RemoteBalanceClient.onPinRequest(request, server)
            }
        }

        override fun onConfirmRequest(request: JSONObject) =
            com.example.streetpay.actions.RemoteActionClient.onConfirmRequest(request, _status.value.serverName ?: "the server phone")

        override fun onActionStatus(status: JSONObject) =
            com.example.streetpay.actions.RemoteActionClient.onStatus(status)

        override fun onActionResult(result: JSONObject) =
            com.example.streetpay.actions.RemoteActionClient.onResult(context, result)

        override fun onBalanceResult(result: JSONObject) =
            com.example.streetpay.ussd.RemoteBalanceClient.onResult(context, result)

        override fun onApprovalRequest(request: JSONObject) {
            AuthorizationManager.onRemoteRequest(request)
            notifyApprovalRequest(context, request.optString("action", "An action"))
        }

        override fun onRevoked() {
            Log.i(TAG, "Server revoked this pairing")
            secure(context).edit().putBoolean(KEY_REVOKED, true).apply()
            _status.value = _status.value.copy(state = SyncState.REVOKED)
            StandardSyncService.stop(context)
        }
    }

    private const val APPROVAL_CHANNEL = "approval_requests"
    private const val APPROVAL_NOTIFICATION = 3002

    /** Brings the approval screen to the person if TransPay isn't open on this phone. */
    private fun notifyApprovalRequest(context: Context, actionTitle: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                android.app.NotificationChannel(APPROVAL_CHANNEL, "Approval requests", android.app.NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val open = android.app.PendingIntent.getActivity(
            context, 3,
            android.content.Intent(context, com.example.streetpay.MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )
        nm.notify(
            APPROVAL_NOTIFICATION,
            androidx.core.app.NotificationCompat.Builder(context, APPROVAL_CHANNEL)
                .setSmallIcon(com.example.streetpay.R.drawable.streetpay_mark)
                .setContentTitle("Approval needed")
                .setContentText("$actionTitle is waiting for your approval. Open TransPay within 90 seconds.")
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                .setCategory(androidx.core.app.NotificationCompat.CATEGORY_CALL)
                .setTimeoutAfter(AuthorizationManager.TTL_MS)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build()
        )
    }
}

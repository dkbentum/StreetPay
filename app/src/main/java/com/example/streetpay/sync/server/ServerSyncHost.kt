package com.example.streetpay.sync.server

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.streetpay.MainActivity
import com.example.streetpay.R
import com.example.streetpay.auth.AuthorizationManager
import com.example.streetpay.data.AppDatabase
import com.example.streetpay.data.TransactionEntity
import com.example.streetpay.security.SecurePrefs
import com.example.streetpay.server.NetworkUtils
import com.example.streetpay.sync.PairingCodes
import com.example.streetpay.sync.PairingPayload
import com.example.streetpay.sync.SyncEvents
import com.example.streetpay.sync.SyncProtocol
import com.example.streetpay.sync.SyncRules
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Server-mode side of pairing and sync, owned by StreetPayServerService.
 * Holds the paired device (encrypted), runs the TLS sync endpoint and asks the person holding
 * this phone to approve pairing requests.
 */
object ServerSyncHost {
    private const val TAG = "ServerSyncHost"
    private const val PREFS = "streetpay_sync_server"
    private const val KEY_SERVER_ID = "server_id"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_DEVICE_NAME = "device_name"
    private const val KEY_DEVICE_SECRET = "device_secret"
    private const val KEY_PAIRED_AT = "paired_at"
    private const val KEY_LAST_SEEN = "last_seen"
    private const val KEY_ACKED = "acked_seq"
    private const val EVENT_RETENTION_MS = 30L * 24 * 60 * 60 * 1000
    private const val APPROVAL_CHANNEL = "pairing_requests"
    private const val APPROVAL_NOTIFICATION = 3001

    /** A pairing request waiting for the admin PIN on this phone. */
    data class PendingApproval(val deviceName: String, internal val answer: CompletableDeferred<Boolean>)

    data class PairedInfo(val name: String, val pairedAt: Long, val lastSeenAt: Long)

    private val _pending = MutableStateFlow<PendingApproval?>(null)
    val pendingApproval: StateFlow<PendingApproval?> = _pending.asStateFlow()

    private val _paired = MutableStateFlow<PairedInfo?>(null)
    val paired: StateFlow<PairedInfo?> = _paired.asStateFlow()

    private val _online = MutableStateFlow(false)
    val online: StateFlow<Boolean> = _online.asStateFlow()

    private val codes = PairingCodes(clock = System::currentTimeMillis)
    private var server: SyncServer? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun syncPort(dashboardPort: Int) = if (dashboardPort < 65535) dashboardPort + 1 else dashboardPort - 1

    fun refresh(context: Context) {
        val p = prefs(context)
        _paired.value = p.getString(KEY_DEVICE_ID, null)?.let {
            PairedInfo(
                name = p.getString(KEY_DEVICE_NAME, "Paired phone") ?: "Paired phone",
                pairedAt = p.getLong(KEY_PAIRED_AT, 0),
                lastSeenAt = p.getLong(KEY_LAST_SEEN, 0)
            )
        }
    }

    // ---- lifecycle (called by StreetPayServerService) ----

    @Synchronized
    fun start(context: Context, dashboardPort: Int) {
        val app = context.applicationContext
        refresh(app)
        com.example.streetpay.cloudlink.CloudLinkHost.start(app) // linked web devices over the internet
        val port = syncPort(dashboardPort)
        if (server?.listeningPort == port && server?.isAlive == true) return
        stop()
        try {
            val s = SyncServer(port, Backend(app), Approver(app), codes, ServerTls.serverSocketFactory())
            s.startServer()
            server = s
            scope.launch { s.status.collect { _online.value = it.deviceOnline; refresh(app) } }
            scope.launch { prune(app) }
            Log.i(TAG, "Sync endpoint listening on $port")
        } catch (e: Exception) {
            Log.e(TAG, "Could not start the sync endpoint", e)
        }
    }

    @Synchronized
    fun stop() {
        com.example.streetpay.cloudlink.CloudLinkHost.stop()
        server?.stopServer()
        server = null
        _online.value = false
        codes.cancel()
    }

    // ---- pairing ----

    /** A fresh single-use pairing code for the QR on screen; null if the server isn't running or has no Wi-Fi address. */
    fun newPairingPayload(context: Context, dashboardPort: Int): Pair<PairingPayload, Long>? {
        if (server == null) start(context, dashboardPort)
        if (server == null) return null
        val host = NetworkUtils.wifiIpAddress(context) ?: return null
        val code = codes.issue()
        val payload = PairingPayload(
            host = host,
            syncPort = syncPort(dashboardPort),
            certFingerprint = ServerTls.fingerprint(),
            serverId = serverId(context),
            serverName = serverName(),
            pairingCode = code.value
        )
        return payload to code.expiresAt
    }

    fun cancelPairingCode() = codes.cancel()

    /** Sends a message (e.g. an approval request) to the paired phone. False if it isn't connected. */
    fun sendToPairedDevice(text: String): Boolean = server?.sendToPairedDevice(text) == true

    /** Answer from the approval dialog (only after the admin PIN was entered). */
    fun answerPending(approved: Boolean) {
        _pending.value?.answer?.complete(approved)
    }

    /** Unpair from this phone: forget the device and drop its connection. */
    fun unpair(context: Context) {
        clearDevice(context)
        server?.disconnectPairedDevice()
    }

    // ---- storage ----

    private fun prefs(context: Context) = SecurePrefs.get(context, PREFS)

    private fun serverId(context: Context): String {
        val p = prefs(context)
        return p.getString(KEY_SERVER_ID, null) ?: UUID.randomUUID().toString().also {
            p.edit().putString(KEY_SERVER_ID, it).apply()
        }
    }

    private fun serverName() = listOf(Build.MANUFACTURER, Build.MODEL)
        .filter { !it.isNullOrBlank() }.joinToString(" ").ifBlank { "TransPay Server" }

    private fun clearDevice(context: Context) {
        prefs(context).edit()
            .remove(KEY_DEVICE_ID).remove(KEY_DEVICE_NAME).remove(KEY_DEVICE_SECRET)
            .remove(KEY_PAIRED_AT).remove(KEY_LAST_SEEN).remove(KEY_ACKED)
            .apply()
        _paired.value = null
    }

    private suspend fun prune(context: Context) {
        val acked = prefs(context).getLong(KEY_ACKED, 0)
        val cutoff = System.currentTimeMillis() - EVENT_RETENTION_MS
        // With no paired phone, nobody needs old events.
        val upTo = if (_paired.value == null) Long.MAX_VALUE else acked
        runCatching { AppDatabase.getDatabase(context).syncEventDao().prune(cutoff, upTo) }
    }

    private class Backend(private val context: Context) : SyncServerBackend {
        private val db = AppDatabase.getDatabase(context)
        override val serverId: String get() = serverId(context)
        override val serverName: String get() = serverName()
        override val changes: StateFlow<Long> = SyncEvents.changes

        override fun pairedDevice(): PairedDevice? {
            val p = prefs(context)
            val id = p.getString(KEY_DEVICE_ID, null) ?: return null
            return PairedDevice(
                deviceId = id,
                name = p.getString(KEY_DEVICE_NAME, "Paired phone") ?: "Paired phone",
                secretHex = p.getString(KEY_DEVICE_SECRET, null) ?: return null,
                pairedAt = p.getLong(KEY_PAIRED_AT, 0),
                lastSeenAt = p.getLong(KEY_LAST_SEEN, 0),
                ackedSeq = p.getLong(KEY_ACKED, 0)
            )
        }

        override fun savePairedDevice(device: PairedDevice) {
            prefs(context).edit()
                .putString(KEY_DEVICE_ID, device.deviceId)
                .putString(KEY_DEVICE_NAME, device.name)
                .putString(KEY_DEVICE_SECRET, device.secretHex)
                .putLong(KEY_PAIRED_AT, device.pairedAt)
                .putLong(KEY_ACKED, 0)
                .commit()
            refresh(context)
        }

        override fun removePairedDevice() = clearDevice(context)

        override fun recordDeviceActivity(at: Long, ackedSeq: Long?) {
            val edit = prefs(context).edit().putLong(KEY_LAST_SEEN, at)
            if (ackedSeq != null) edit.putLong(KEY_ACKED, ackedSeq)
            edit.apply()
        }

        override suspend fun eventsAfter(seq: Long, limit: Int) = db.syncEventDao().after(seq, limit)
        override suspend fun minSeq() = db.syncEventDao().minSeq()
        override suspend fun maxSeq() = db.syncEventDao().maxSeq()
        override suspend fun snapshot(): List<TransactionEntity> =
            db.transactionDao().getAllOnce().filter { it.origin == TransactionEntity.ORIGIN_LOCAL }

        override fun onApprovalResponse(requestId: String, runId: String, nonce: String, approved: Boolean, pin: String?) =
            AuthorizationManager.onPairedResponse(context, requestId, runId, nonce, approved, pin)

        override fun onPairedDeviceDisconnected() {
            AuthorizationManager.onPairedDisconnected(context)
            com.example.streetpay.ussd.ServerBalanceCheck.onPairedDisconnected()
            com.example.streetpay.actions.ServerActionHost.onPairedDisconnected()
        }

        override fun onActionRequest(request: org.json.JSONObject) =
            com.example.streetpay.actions.ServerActionHost.onRequest(context, request)

        override fun onConfirmResponse(requestId: String, approved: Boolean) =
            com.example.streetpay.actions.ServerActionHost.onConfirmResponse(requestId, approved)

        override fun onBalanceRequest(requestId: String) =
            com.example.streetpay.ussd.ServerBalanceCheck.onRequest(context, requestId)

        override fun onPinResponse(requestId: String, nonce: String, approved: Boolean, sealedPin: String?) {
            val secret = pairedDevice()?.secretHex?.let(SyncProtocol::unhex) ?: return
            // Only the one that opened this requestId accepts it; the other ignores it.
            com.example.streetpay.ussd.ServerBalanceCheck.onPinResponse(requestId, nonce, approved, sealedPin, secret)
            com.example.streetpay.actions.ServerActionHost.onPinResponse(requestId, nonce, approved, sealedPin, secret)
        }

        override suspend fun applySeen(txKey: String, seen: Boolean, at: Long): Boolean {
            val dao = db.transactionDao()
            val row = dao.findByTransactionId(SyncProtocol.transactionIdFromKey(txKey)) ?: return false
            if (!SyncRules.shouldApplySeen(row.updatedAt, at)) return false
            dao.setSeen(row.id, seen, if (seen) at else null, at)
            dao.findByTransactionId(row.transactionId)?.let { SyncEvents.recordUpsert(db, it) }
            return true
        }
    }

    private class Approver(private val context: Context) : PairingApprover {
        override suspend fun approve(deviceName: String): Boolean {
            val answer = CompletableDeferred<Boolean>()
            _pending.value = PendingApproval(deviceName, answer)
            notifyApprovalNeeded(context, deviceName)
            return try {
                answer.await()
            } finally {
                _pending.value = null
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                    .cancel(APPROVAL_NOTIFICATION)
            }
        }
    }

    private fun notifyApprovalNeeded(context: Context, deviceName: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(APPROVAL_CHANNEL, "Pairing requests", NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val open = PendingIntent.getActivity(
            context, 1,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        nm.notify(
            APPROVAL_NOTIFICATION,
            NotificationCompat.Builder(context, APPROVAL_CHANNEL)
                .setSmallIcon(R.drawable.streetpay_mark)
                .setContentTitle("Pairing request")
                .setContentText("$deviceName wants to receive transactions. Open TransPay to allow it.")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build()
        )
    }
}

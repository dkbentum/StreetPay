package com.example.streetpay.cloudlink

import android.content.Context
import android.util.Log
import com.example.streetpay.backend.CloudConnection
import com.example.streetpay.data.AppDatabase
import com.example.streetpay.data.TransactionEntity
import com.example.streetpay.security.AdminPinStore
import com.example.streetpay.security.SecurePrefs
import com.example.streetpay.sync.SyncEvents
import com.example.streetpay.sync.SyncProtocol
import com.google.android.gms.tasks.Task
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Server phone side of linked web devices (iPhone, laptop, any browser), through Firebase:
 *  - "Link a web device" shows a QR link carrying a one-time link key K (Firebase never sees it)
 *  - the browser asks to link, proving it holds K; a person approves here with the admin PIN
 *  - the browser gets the data key D wrapped with its K; transactions are uploaded encrypted with D
 *  - seen/unseen changes made in the browser come back and are applied here
 * Removing a device rotates D, so it can't read anything new even with an old copy of the key.
 */
object CloudLinkHost {
    private const val TAG = "CloudLinkHost"
    private const val PREFS = "transpay_cloud_link"
    const val WEB_APP_URL = "https://transpaybackend.web.app/app/"
    const val MAX_DEVICES = 5
    private const val LINK_CODE_MS = 10 * 60_000L
    private const val BACKFILL = 200
    private const val SERVER = "server"

    data class Device(val uid: String, val name: String, val linkKey: ByteArray, val approvedAt: Long)
    data class LinkCode(val url: String, val expiresAt: Long)
    data class Request(val uid: String, val name: String)

    private val _devices = MutableStateFlow<List<Device>>(emptyList())
    val devices: StateFlow<List<Device>> = _devices.asStateFlow()
    private val _linkCode = MutableStateFlow<LinkCode?>(null)
    val linkCode: StateFlow<LinkCode?> = _linkCode.asStateFlow()
    private val _request = MutableStateFlow<Request?>(null)
    val request: StateFlow<Request?> = _request.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    @Volatile private var appContext: Context? = null
    @Volatile private var pendingKey: ByteArray? = null
    @Volatile private var pendingUntil = 0L
    private var requestsListener: ListenerRegistration? = null
    private var txListener: ListenerRegistration? = null
    private var cmdListener: ListenerRegistration? = null
    private const val CMD_MAX_AGE_MS = 2 * 60_000L

    private fun db() = FirebaseFirestore.getInstance()
    private fun prefs(context: Context) = SecurePrefs.get(context, PREFS)
    private fun sid(context: Context): String =
        prefs(context).getString("sid", null) ?: CloudLinkCrypto.newId().also { prefs(context).edit().putString("sid", it).apply() }
    private fun dataKey(context: Context): ByteArray =
        prefs(context).getString("dataKey", null)?.let(CloudLinkCrypto::unb64)
            ?: CloudLinkCrypto.newKey().also { prefs(context).edit().putString("dataKey", CloudLinkCrypto.b64(it)).apply() }
    private fun keyVersion(context: Context) = prefs(context).getInt("keyVersion", 1)

    // ---------------- lifecycle (Server mode) ----------------

    /** Called when Server mode starts. Does nothing without Firebase in this build. */
    fun start(context: Context) {
        val app = context.applicationContext
        if (!CloudConnection.isConfigured(app)) return
        appContext = app
        _devices.value = loadDevices(app)
        scope.launch {
            if (CloudConnection.ensureSignedIn() == null) { Log.w(TAG, "Not signed in"); _error.value = "No internet: web devices can't connect right now."; return@launch }
            Log.i(TAG, "Web devices linked: ${_devices.value.size}")
            ensureLinkDoc(app)
            listenRequests(app)
            if (_devices.value.isNotEmpty()) { listenSeen(app); listenCommands(app) }
        }
    }

    fun stop() {
        requestsListener?.remove(); requestsListener = null
        txListener?.remove(); txListener = null
        cmdListener?.remove(); cmdListener = null
    }

    private suspend fun ensureLinkDoc(app: Context) {
        if (prefs(app).getBoolean("linkDocCreated", false)) return
        val uid = CloudConnection.ensureSignedIn() ?: return
        db().collection("links").document(sid(app))
            .set(mapOf("ownerUid" to uid, "createdAt" to com.google.firebase.firestore.FieldValue.serverTimestamp())).await()
        prefs(app).edit().putBoolean("linkDocCreated", true).apply()
    }

    // ---------------- linking ----------------

    /** A fresh QR link (valid 10 minutes), or null with [error] set. */
    fun newLinkCode(context: Context): LinkCode? {
        val app = context.applicationContext
        if (!CloudConnection.isConfigured(app)) { _error.value = "This build has no Firebase settings."; return null }
        if (_devices.value.size >= MAX_DEVICES) { _error.value = "Up to $MAX_DEVICES web devices can be linked. Remove one first."; return null }
        val k = CloudLinkCrypto.newKey()
        pendingKey = k
        pendingUntil = System.currentTimeMillis() + LINK_CODE_MS
        val code = LinkCode(WEB_APP_URL + "#link=" + CloudLinkCrypto.linkFragment(sid(app), k), pendingUntil)
        _linkCode.value = code
        _error.value = null
        start(app) // makes sure the request listener is on
        return code
    }

    fun cancelLinkCode() {
        pendingKey?.fill(0); pendingKey = null
        _linkCode.value = null
        _request.value = null
    }

    private fun listenRequests(app: Context) {
        if (requestsListener != null) return
        requestsListener = db().collection("links").document(sid(app)).collection("requests")
            .addSnapshotListener { snap, e ->
                if (e != null || snap == null) return@addSnapshotListener
                for (change in snap.documentChanges) {
                    if (change.type == DocumentChange.Type.REMOVED) continue
                    val uid = change.document.id
                    val name = change.document.getString("name").orEmpty().take(40)
                    val proof = change.document.getString("proof").orEmpty()
                    val k = pendingKey
                    val valid = k != null && System.currentTimeMillis() < pendingUntil && CloudLinkCrypto.verifyProof(k, sid(app), uid, proof)
                    if (valid) _request.value = Request(uid, name.ifBlank { "Web device" })
                    else change.document.reference.delete() // not from the QR on screen: ignore
                }
            }
    }

    /** Approves the browser on screen. Returns a problem sentence, or null when linked. */
    suspend fun approve(context: Context, adminPin: String): String? = mutex.withLock {
        val app = context.applicationContext
        val req = _request.value ?: return "Nothing to approve."
        val k = pendingKey ?: return "The link code expired. Show a new one."
        if (!AdminPinStore.verify(app, AdminPinStore.Kind.ADMIN, adminPin)) return "Wrong admin PIN."
        return try {
            val linkRef = db().collection("links").document(sid(app))
            val version = keyVersion(app)
            linkRef.collection("devices").document(req.uid).set(mapOf(
                "name" to req.name,
                "status" to "approved",
                "wrappedKey" to CloudLinkCrypto.wrapDataKey(k, dataKey(app), version),
                "keyVersion" to version,
                "approvedAt" to System.currentTimeMillis()
            )).await()
            linkRef.collection("requests").document(req.uid).delete().await()
            saveDevices(app, _devices.value.filterNot { it.uid == req.uid } + Device(req.uid, req.name, k.copyOf(), System.currentTimeMillis()))
            cancelLinkCode()
            listenSeen(app)
            listenCommands(app)
            backfill(app)
            null
        } catch (e: Exception) {
            Log.w(TAG, "Approve failed: ${e.javaClass.simpleName}")
            "Couldn't reach the cloud. Check the internet and try again."
        }
    }

    fun reject(context: Context) {
        val req = _request.value ?: return
        _request.value = null
        val app = context.applicationContext
        scope.launch { runCatching { db().collection("links").document(sid(app)).collection("requests").document(req.uid).delete().await() } }
    }

    /** Unlinks a device and rotates the data key so it can't read anything new. */
    suspend fun remove(context: Context, uid: String): String? = mutex.withLock {
        val app = context.applicationContext
        return try {
            val linkRef = db().collection("links").document(sid(app))
            linkRef.collection("devices").document(uid).delete().await()
            val remaining = _devices.value.filterNot { it.uid == uid }
            saveDevices(app, remaining)
            rotateKey(app, remaining)
            null
        } catch (e: Exception) {
            Log.w(TAG, "Remove failed: ${e.javaClass.simpleName}")
            "Couldn't reach the cloud. Check the internet and try again."
        }
    }

    private suspend fun rotateKey(app: Context, remaining: List<Device>) {
        val linkRef = db().collection("links").document(sid(app))
        // Old feed goes: it was encrypted with the old key.
        val old = linkRef.collection("tx").get().await()
        old.documents.chunked(400).forEach { chunk ->
            val batch = db().batch()
            chunk.forEach { batch.delete(it.reference) }
            batch.commit().await()
        }
        val newKey = CloudLinkCrypto.newKey()
        val version = keyVersion(app) + 1
        prefs(app).edit().putString("dataKey", CloudLinkCrypto.b64(newKey)).putInt("keyVersion", version).apply()
        remaining.forEach { d ->
            linkRef.collection("devices").document(d.uid)
                .update(mapOf("wrappedKey" to CloudLinkCrypto.wrapDataKey(d.linkKey, newKey, version), "keyVersion" to version)).await()
        }
        if (remaining.isEmpty()) {
            txListener?.remove(); txListener = null
            cmdListener?.remove(); cmdListener = null
        } else backfill(app)
    }

    // ---------------- transaction feed ----------------

    /** A transaction was added or changed on this phone (SyncEvents hook). */
    fun onLocalChange(tx: TransactionEntity) {
        val app = appContext ?: return
        if (_devices.value.isEmpty() || tx.origin != TransactionEntity.ORIGIN_LOCAL) return
        scope.launch { runCatching { upload(app, listOf(tx)) }.onFailure { Log.w(TAG, "Upload failed: ${it.javaClass.simpleName}") } }
    }

    private suspend fun backfill(app: Context) {
        val recent = AppDatabase.getDatabase(app).transactionDao().getAllOnce()
            .filter { it.origin == TransactionEntity.ORIGIN_LOCAL }
            .sortedByDescending { it.timestamp }
            .take(BACKFILL)
        runCatching { upload(app, recent) }.onFailure { Log.w(TAG, "Backfill failed: ${it.javaClass.simpleName}") }
    }

    private suspend fun upload(app: Context, txs: List<TransactionEntity>) {
        val key = dataKey(app)
        val version = keyVersion(app)
        val col = db().collection("links").document(sid(app)).collection("tx")
        txs.chunked(400).forEach { chunk ->
            val batch = db().batch()
            chunk.forEach { tx -> batch.set(col.document(docId(key, tx)), docFor(key, version, tx), SetOptions.merge()) }
            batch.commit().await()
        }
    }

    internal fun docId(key: ByteArray, tx: TransactionEntity) = CloudLinkCrypto.txDocId(key, SyncProtocol.txKey(tx.network, tx.transactionId))

    /** The Firestore document: only time and seen in the clear; everything else encrypted. */
    internal fun docFor(key: ByteArray, version: Int, tx: TransactionEntity): Map<String, Any> {
        val payload = SyncProtocol.txToJson(tx)
            .put("suspicious", tx.suspicious)
            .put("suspiciousReason", tx.suspiciousReason ?: JSONObject.NULL)
            .toString().toByteArray(Charsets.UTF_8)
        return mapOf(
            "at" to tx.timestamp,
            "seen" to tx.isSeen,
            "seenAt" to (tx.seenAt ?: 0L),
            "seenBy" to SERVER,
            "c" to CloudLinkCrypto.encrypt(key, payload, "tx|v$version"),
            "v" to version
        )
    }

    /** Seen/unseen changes made in a browser. */
    private fun listenSeen(app: Context) {
        if (txListener != null) return
        txListener = db().collection("links").document(sid(app)).collection("tx")
            .orderBy("at", Query.Direction.DESCENDING).limit(BACKFILL.toLong())
            .addSnapshotListener { snap, e ->
                if (e != null || snap == null) return@addSnapshotListener
                for (change in snap.documentChanges) {
                    if (change.type != DocumentChange.Type.MODIFIED) continue
                    val d = change.document
                    val by = d.getString("seenBy") ?: continue
                    if (by == SERVER || _devices.value.none { it.uid == by }) continue
                    val seen = d.getBoolean("seen") ?: continue
                    val at = d.getLong("seenAt") ?: System.currentTimeMillis()
                    val sealed = d.getString("c") ?: continue
                    val version = d.getLong("v")?.toInt() ?: continue
                    scope.launch { applySeen(app, sealed, version, seen, at) }
                }
            }
    }

    private suspend fun applySeen(app: Context, sealed: String, version: Int, seen: Boolean, at: Long) {
        if (version != keyVersion(app)) return
        val json = CloudLinkCrypto.decrypt(dataKey(app), sealed, "tx|v$version")?.let { JSONObject(String(it, Charsets.UTF_8)) } ?: return
        val db = AppDatabase.getDatabase(app)
        val dao = db.transactionDao()
        val row = dao.findByTransactionId(json.optString("transactionId")) ?: return
        if (row.isSeen == seen) return
        dao.setSeen(row.id, seen, if (seen) at else null, System.currentTimeMillis())
        dao.findByTransactionId(row.transactionId)?.let { SyncEvents.recordUpsert(db, it) } // re-uploads with seenBy = server
    }

    // ---------------- commands from browsers (balance, Send Cash) ----------------

    /** A linked browser: replies go to its own inbox, encrypted with its link key. */
    private class WebPeer(private val app: Context, val device: Device) : com.example.streetpay.actions.RemotePeer {
        override val id = "web:" + device.uid
        override val label = device.name
        override fun send(text: String): Boolean {
            if (_devices.value.none { it.uid == device.uid }) return false
            val ref = db().collection("links").document(sid(app)).collection("devices").document(device.uid)
                .collection("inbox").document()
            ref.set(mapOf(
                "c" to CloudLinkCrypto.encrypt(device.linkKey, text.toByteArray(Charsets.UTF_8), "msg|" + ref.id),
                "createdAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
            )).addOnFailureListener { Log.w(TAG, "Reply to browser failed: ${it.javaClass.simpleName}") }
            return true
        }
    }

    private fun listenCommands(app: Context) {
        if (cmdListener != null) return
        Log.i(TAG, "Listening for browser commands")
        cmdListener = db().collection("links").document(sid(app)).collection("cmds")
            .addSnapshotListener { snap, e ->
                if (e != null) { Log.w(TAG, "Command listener stopped: ${(e as? com.google.firebase.firestore.FirebaseFirestoreException)?.code ?: e.javaClass.simpleName}"); cmdListener = null; return@addSnapshotListener }
                if (snap == null) return@addSnapshotListener
                for (change in snap.documentChanges) {
                    if (change.type != DocumentChange.Type.ADDED) continue
                    val d = change.document
                    d.reference.delete() // each command is handled once
                    val device = _devices.value.firstOrNull { it.uid == d.getString("by") }
                    if (device == null) { Log.w(TAG, "Command from an unknown device ignored"); continue }
                    val created = d.getTimestamp("createdAt")?.toDate()?.time ?: continue
                    if (System.currentTimeMillis() - created > CMD_MAX_AGE_MS) { Log.i(TAG, "Stale command ignored"); continue } // never act on old ones
                    val text = CloudLinkCrypto.decrypt(device.linkKey, d.getString("c") ?: continue, "cmd|" + d.id)
                        ?.let { String(it, Charsets.UTF_8) } ?: continue
                    val msg = runCatching { JSONObject(text) }.getOrNull() ?: continue
                    Log.i(TAG, "Browser command: ${msg.optString("t")}") // type only
                    handleCommand(app, msg, WebPeer(app, device))
                }
            }
    }

    /** Same messages as the paired phone sends over Wi-Fi. */
    private fun handleCommand(app: Context, msg: JSONObject, peer: WebPeer) {
        val requestId = msg.optString("requestId")
        when (msg.optString("t")) {
            SyncProtocol.BALANCE_REQUEST -> if (requestId.isNotBlank()) {
                main.post { com.example.streetpay.ussd.ServerBalanceCheck.onRequest(app, requestId, peer) }
            }
            SyncProtocol.ACTION_REQUEST -> com.example.streetpay.actions.ServerActionHost.onRequest(app, msg, peer)
            SyncProtocol.CONFIRM_RESPONSE ->
                com.example.streetpay.actions.ServerActionHost.onConfirmResponse(requestId, msg.optString("decision") == "APPROVED", peer.id)
            SyncProtocol.PIN_RESPONSE -> {
                val approved = msg.optString("decision") == "APPROVED"
                val nonce = msg.optString("nonce")
                val sealed = msg.optString("pin").takeIf { it.isNotBlank() }
                // Sealed with this browser's own key: another device's answer can't open.
                main.post {
                    com.example.streetpay.ussd.ServerBalanceCheck.onPinResponse(requestId, nonce, approved, sealed, peer.device.linkKey)
                    com.example.streetpay.actions.ServerActionHost.onPinResponse(requestId, nonce, approved, sealed, peer.device.linkKey)
                }
            }
        }
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    // ---------------- local storage ----------------

    private fun loadDevices(context: Context): List<Device> = runCatching {
        val arr = JSONArray(prefs(context).getString("devices", "[]"))
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Device(o.getString("uid"), o.getString("name"), CloudLinkCrypto.unb64(o.getString("k")), o.optLong("at"))
        }
    }.getOrDefault(emptyList())

    private fun saveDevices(context: Context, list: List<Device>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("uid", it.uid).put("name", it.name).put("k", CloudLinkCrypto.b64(it.linkKey)).put("at", it.approvedAt)) }
        prefs(context).edit().putString("devices", arr.toString()).apply()
        _devices.value = list
    }

    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { cont.resume(it) }
        addOnFailureListener { cont.resumeWithException(it) }
        addOnCanceledListener { cont.cancel() }
    }
}

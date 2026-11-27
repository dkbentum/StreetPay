package com.example.streetpay

import com.example.streetpay.data.SyncEventEntity
import com.example.streetpay.data.TransactionEntity
import com.example.streetpay.sync.PairingCodes
import com.example.streetpay.sync.PairingPayload
import com.example.streetpay.sync.SyncProtocol
import com.example.streetpay.sync.SyncRules
import com.example.streetpay.sync.client.PairingClient
import com.example.streetpay.sync.client.SeenChange
import com.example.streetpay.sync.client.SyncClient
import com.example.streetpay.sync.client.SyncClientBackend
import com.example.streetpay.sync.client.SyncState
import com.example.streetpay.sync.server.PairedDevice
import com.example.streetpay.sync.server.SyncServer
import com.example.streetpay.sync.server.SyncServerBackend
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

class SyncTest {

    // ===================== Pure logic =====================

    @Test
    fun pairingPayload_roundTrips() {
        val p = PairingPayload("192.168.43.1", 8081, "ab".repeat(32), "server-1", "Shop phone", "a1b2c3d4e5f6")
        assertEquals(p, PairingPayload.decode(p.encode()))
    }

    @Test
    fun pairingPayload_rejectsJunk() {
        assertNull(PairingPayload.decode("hello"))
        assertNull(PairingPayload.decode("streetpay-pair:!!!"))
        val badFingerprint = PairingPayload("h", 1, "xyz", "s", "n", "c").encode()
        assertNull(PairingPayload.decode(badFingerprint))
    }

    @Test
    fun pairingCode_isSingleUseAndExpires() {
        var now = 0L
        val codes = PairingCodes(clock = { now }, validityMs = 1_000)
        val code = codes.issue()
        assertEquals(PairingCodes.Check.OK, codes.consume(code.value))
        assertEquals(PairingCodes.Check.WRONG, codes.consume(code.value)) // already used

        val second = codes.issue()
        now = 1_500
        assertEquals(PairingCodes.Check.EXPIRED, codes.consume(second.value))
    }

    @Test
    fun pairingCode_locksAfterRepeatedWrongCodes() {
        var now = 0L
        val codes = PairingCodes(clock = { now }, maxFailures = 3, lockoutMs = 10_000)
        val good = codes.issue()
        repeat(3) { codes.consume("nope") }
        assertEquals(PairingCodes.Check.LOCKED, codes.consume(good.value))
        now = 11_000
        val fresh = codes.issue()
        assertEquals(PairingCodes.Check.OK, codes.consume(fresh.value))
    }

    @Test
    fun handshake_acceptsRightSecretOnly() {
        val secret = SyncProtocol.randomBytes(32)
        val mac = SyncProtocol.handshakeMac(secret, "nonce1", "device-123")
        assertTrue(SyncProtocol.verifyHandshake(secret, "nonce1", "device-123", mac))
        assertFalse(SyncProtocol.verifyHandshake(SyncProtocol.randomBytes(32), "nonce1", "device-123", mac))
        assertFalse(SyncProtocol.verifyHandshake(secret, "nonce2", "device-123", mac)) // replayed answer
        assertFalse(SyncProtocol.verifyHandshake(secret, "nonce1", "device-999", mac))
    }

    @Test
    fun fullResync_whenFirstSyncOrGapOrServerReset() {
        assertTrue(SyncRules.needsFullResync(0, 1, 10))        // first sync
        assertFalse(SyncRules.needsFullResync(5, 1, 10))       // normal catch-up
        assertFalse(SyncRules.needsFullResync(10, 1, 10))      // up to date
        assertTrue(SyncRules.needsFullResync(3, 20, 30))       // events 4..19 were pruned
        assertFalse(SyncRules.needsFullResync(19, 20, 30))     // next needed event still kept
        assertTrue(SyncRules.needsFullResync(50, 1, 10))       // server log restarted
        assertTrue(SyncRules.needsFullResync(5, null, null))   // server log empty
    }

    @Test
    fun seen_lastWriteWins() {
        assertTrue(SyncRules.shouldApplySeen(currentUpdatedAt = 100, changeAt = 200))
        assertFalse(SyncRules.shouldApplySeen(currentUpdatedAt = 200, changeAt = 100))
        assertFalse(SyncRules.shouldApplySeen(currentUpdatedAt = 200, changeAt = 200))
    }

    @Test
    fun mergeRemote_insertsUpdatesAndKeepsLocalSmsDetails() {
        val remote = tx("T1", name = "KOFI", updatedAt = 10)
        val inserted = SyncRules.mergeRemote(null, remote)!!
        assertEquals(SyncRules.ORIGIN_SYNCED, inserted.origin)

        // Same data again: nothing to write (idempotent replay)
        assertNull(SyncRules.mergeRemote(inserted.copy(id = 7), remote))

        // Newer seen state from the server wins
        val seenRemote = remote.copy(isSeen = true, seenAt = 20, updatedAt = 20)
        val merged = SyncRules.mergeRemote(inserted.copy(id = 7), seenRemote)!!
        assertTrue(merged.isSeen)
        assertEquals(7L, merged.id)

        // Older server state does not undo a newer local change
        val localNewer = inserted.copy(id = 7, isSeen = true, updatedAt = 30)
        assertNull(SyncRules.mergeRemote(localNewer, remote.copy(updatedAt = 20)))

        // A row this phone read from its own SMS keeps its own details
        val local = tx("T1", name = "KOFI MENSAH", updatedAt = 5).copy(origin = "LOCAL", id = 3)
        val m = SyncRules.mergeRemote(local, remote.copy(name = "OTHER", isSeen = true, updatedAt = 50))!!
        assertEquals("KOFI MENSAH", m.name)
        assertEquals("LOCAL", m.origin)
        assertTrue(m.isSeen)
    }

    @Test
    fun txJson_roundTripsWithoutSmsText() {
        val t = tx("T9", suspicious = true).copy(reference = null, balance = 12.5, smsBody = "secret sms text")
        val back = SyncProtocol.txFromJson(SyncProtocol.txToJson(t), "SYNCED")!!
        assertEquals(t.transactionId, back.transactionId)
        assertEquals(true, back.suspicious)
        assertEquals(12.5, back.balance!!, 0.0)
        assertNull(back.reference)
        assertEquals("", back.smsBody)
        assertFalse(SyncProtocol.txToJson(t).toString().contains("secret sms text"))
    }

    // ===================== Real sockets: server + client on this machine =====================

    private var server: SyncServer? = null
    private val clients = mutableListOf<SyncClient>()

    @After
    fun tearDown() {
        clients.forEach { it.shutdown() }
        server?.stopServer()
    }

    @Test
    fun loopback_pairDeliverDisconnectAndReplay() {
        val serverBackend = MemoryServer()
        serverBackend.add(tx("A1", updatedAt = 1))
        val port = freePort()
        var approveAnswer = true
        server = SyncServer(port, serverBackend, { approveAnswer }, PairingCodes({ System.currentTimeMillis() }), null)
            .also { it.startServer() }
        val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).pingInterval(1, TimeUnit.SECONDS).build()

        // --- Pairing: wrong code is refused, right code + approval pairs ---
        val code = server!!.pairingCodes.issue()
        val payload = PairingPayload("127.0.0.1", port, "00".repeat(32), serverBackend.serverId, serverBackend.serverName, code.value)
        val secret = SyncProtocol.randomBytes(32)
        val wrong = PairingClient.pair(payload.copy(pairingCode = "bad"), "device-0001", "Test phone", secret, http, scheme = "http")
        assertTrue(wrong is PairingClient.Result.Failed)
        val ok = PairingClient.pair(payload, "device-0001", "Test phone", secret, http, scheme = "http")
        assertTrue("pairing should succeed: $ok", ok is PairingClient.Result.Paired)
        assertEquals("device-0001", serverBackend.pairedDevice()?.deviceId)

        // --- One-device rule ---
        val other = PairingClient.pair(payload.copy(pairingCode = server!!.pairingCodes.issue().value), "device-0002", "Other", SyncProtocol.randomBytes(32), http, scheme = "http")
        assertTrue(other is PairingClient.Result.Failed)
        assertEquals("device-0001", serverBackend.pairedDevice()?.deviceId)

        // --- Connect: snapshot delivers the existing transaction ---
        val clientBackend = MemoryClient("device-0001", secret)
        val client = SyncClient("ws://127.0.0.1:$port/sync", http, clientBackend, minBackoffMs = 200, maxBackoffMs = 500)
        clients += client
        client.start()
        waitUntil { client.state.value == SyncState.CONNECTED && clientBackend.rows.containsKey("A1") }
        assertEquals(0, clientBackend.announced.size) // snapshot is never announced

        // --- Live event ---
        serverBackend.add(tx("A2", updatedAt = 2))
        waitUntil { clientBackend.rows.containsKey("A2") }
        waitUntil { clientBackend.announced.contains("A2") }
        val seqAfterA2 = clientBackend.lastSeq()
        assertTrue(seqAfterA2 > 0)

        // --- Disconnect, miss events, reconnect: missed ones replayed in order, once ---
        client.stop()
        serverBackend.add(tx("A3", updatedAt = 3))
        serverBackend.add(tx("A4", updatedAt = 4))
        client.start()
        waitUntil { clientBackend.rows.containsKey("A3") && clientBackend.rows.containsKey("A4") }
        assertEquals(listOf("A1", "A2", "A3", "A4"), clientBackend.applyOrder.distinct())
        assertEquals(4, clientBackend.rows.size)

        // --- Seen on the Standard phone reaches the server (last write wins) ---
        val change = SeenChange(SyncProtocol.txKey("MTN", "A3"), seen = true, at = 1_000)
        clientBackend.pending += change
        client.sendSeen(change)
        waitUntil { serverBackend.rows["A3"]?.isSeen == true }
        waitUntil { clientBackend.pending.isEmpty() }
        // An older change is ignored
        client.sendSeen(SeenChange(change.txKey, seen = false, at = 500))
        Thread.sleep(300)
        assertTrue(serverBackend.rows["A3"]!!.isSeen)

        // --- Unknown device is rejected ---
        val intruder = MemoryClient("device-0001", SyncProtocol.randomBytes(32)) // wrong secret
        val badClient = SyncClient("ws://127.0.0.1:$port/sync", http, intruder, minBackoffMs = 200)
        clients += badClient
        badClient.start()
        waitUntil { badClient.state.value == SyncState.REVOKED }
        assertTrue(intruder.rows.isEmpty())

        // --- Unpair on the server: the paired phone is told and stops reconnecting ---
        waitUntil { client.state.value == SyncState.CONNECTED }
        serverBackend.removePairedDevice()
        server!!.disconnectPairedDevice()
        waitUntil { client.state.value == SyncState.REVOKED }
        assertTrue(clientBackend.revoked)
    }

    @Test
    fun loopback_approvalRequestAndTamperedAnswer() = kotlinx.coroutines.runBlocking {
        val serverBackend = MemoryServer()
        val port = freePort()
        server = SyncServer(port, serverBackend, { true }, PairingCodes({ System.currentTimeMillis() }), null)
            .also { it.startServer() }
        val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()

        // Not paired / not connected: the request can't be delivered (caller must reject).
        assertFalse(server!!.sendToPairedDevice("{}"))

        val secret = SyncProtocol.randomBytes(32)
        serverBackend.savePairedDevice(PairedDevice("device-0001", "Phone B", SyncProtocol.hex(secret), pairedAt = 1))
        val clientBackend = MemoryClient("device-0001", secret)
        val client = SyncClient("ws://127.0.0.1:$port/sync", http, clientBackend, minBackoffMs = 200)
        clients += client
        client.start()
        waitUntil { client.state.value == SyncState.CONNECTED && server!!.isPairedDeviceConnected }

        // Server side: one real authorization request through the core rules.
        val store = object : com.example.streetpay.auth.AuthStore {
            val rows = java.util.concurrent.ConcurrentHashMap<String, com.example.streetpay.auth.AuthorizationEntity>()
            override suspend fun insert(auth: com.example.streetpay.auth.AuthorizationEntity) { rows[auth.id] = auth }
            override suspend fun get(id: String) = rows[id]
            override suspend fun decideIfPending(id: String, decision: com.example.streetpay.auth.AuthDecision, at: Long, by: String, reason: String?): Boolean {
                val r = rows[id] ?: return false
                if (r.authDecision != com.example.streetpay.auth.AuthDecision.PENDING) return false
                rows[id] = r.copy(decision = decision.name, decidedAt = at, decidedBy = by); return true
            }
        }
        val core = com.example.streetpay.auth.AuthorizationCore(store) { System.currentTimeMillis() }
        val auth = core.create("run-42", "BEFORE_START", com.example.streetpay.auth.AuthChannel.PAIRED_DEVICE, 90_000)
        val sent = server!!.sendToPairedDevice(SyncProtocol.message(SyncProtocol.APPROVAL_REQUEST) {
            put("requestId", auth.id); put("runId", auth.runId); put("nonce", auth.nonce)
            put("ttlMs", 90_000); put("action", "Send Cash"); put("amountPesewas", 2000)
        })
        assertTrue(sent)
        waitUntil { clientBackend.approvalRequests.isNotEmpty() }
        val req = clientBackend.approvalRequests.first()
        assertEquals(auth.id, req.getString("requestId"))

        // A tampered answer (wrong nonce) reaches the server but is refused by the rules.
        assertTrue(client.sendApprovalResponse(req.getString("requestId"), req.getString("runId"), "f".repeat(32), approved = true))
        waitUntil { serverBackend.approvalAnswers.size == 1 }
        val tampered = serverBackend.approvalAnswers[0]
        assertEquals(com.example.streetpay.auth.DecideResult.MISMATCH,
            core.decide(tampered[0] as String, tampered[1] as String, tampered[2] as String, tampered[3] as Boolean, "paired phone"))
        assertEquals(com.example.streetpay.auth.AuthDecision.PENDING, store.rows[auth.id]!!.authDecision)

        // The genuine answer is accepted once; replaying it is refused.
        client.sendApprovalResponse(req.getString("requestId"), req.getString("runId"), req.getString("nonce"), approved = true)
        waitUntil { serverBackend.approvalAnswers.size == 2 }
        val genuine = serverBackend.approvalAnswers[1]
        assertEquals(com.example.streetpay.auth.DecideResult.APPROVED,
            core.decide(genuine[0] as String, genuine[1] as String, genuine[2] as String, genuine[3] as Boolean, "paired phone"))
        assertEquals(com.example.streetpay.auth.DecideResult.ALREADY_DECIDED,
            core.decide(genuine[0] as String, genuine[1] as String, genuine[2] as String, genuine[3] as Boolean, "paired phone"))
    }

    // ===================== helpers =====================

    private fun tx(id: String, name: String = "KOFI", updatedAt: Long = 0, suspicious: Boolean = false) =
        TransactionEntity(
            transactionId = id, name = name, amount = 10.0, reference = "r", transactionType = "CASH_IN",
            network = "MTN", balance = null, smsBody = "", timestamp = 1_000, updatedAt = updatedAt,
            suspicious = suspicious
        )

    private fun freePort() = ServerSocket(0).use { it.localPort }

    private fun waitUntil(timeoutMs: Long = 8_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (condition()) return
            Thread.sleep(25)
        }
        assertTrue("condition not met in time", condition())
    }

    private class MemoryServer : SyncServerBackend {
        override val serverId = "server-1"
        override val serverName = "Shop phone"
        val rows = linkedMapOf<String, TransactionEntity>()
        private val events = mutableListOf<SyncEventEntity>()
        private var device: PairedDevice? = null
        private val version = MutableStateFlow(0L)
        override val changes: StateFlow<Long> = version

        @Synchronized
        fun add(t: TransactionEntity) {
            rows[t.transactionId] = t
            record(t)
        }

        @Synchronized
        private fun record(t: TransactionEntity) {
            events += SyncEventEntity(
                seq = events.size + 1L, type = SyncEventEntity.TYPE_UPSERT,
                txKey = SyncProtocol.txKey(t.network, t.transactionId),
                payload = SyncProtocol.txToJson(t).toString(), createdAt = System.currentTimeMillis()
            )
            version.value++
        }

        val approvalAnswers = java.util.concurrent.CopyOnWriteArrayList<List<Any>>()
        override fun onApprovalResponse(requestId: String, runId: String, nonce: String, approved: Boolean, pin: String?) {
            approvalAnswers += listOf(requestId, runId, nonce, approved)
        }

        override fun pairedDevice() = device
        override fun savePairedDevice(device: PairedDevice) { this.device = device }
        override fun removePairedDevice() { device = null }
        override fun recordDeviceActivity(at: Long, ackedSeq: Long?) {}
        override suspend fun eventsAfter(seq: Long, limit: Int) = synchronized(this) { events.filter { it.seq > seq }.take(limit) }
        override suspend fun minSeq() = synchronized(this) { events.firstOrNull()?.seq }
        override suspend fun maxSeq() = synchronized(this) { events.lastOrNull()?.seq }
        override suspend fun snapshot() = synchronized(this) { rows.values.toList() }
        override suspend fun applySeen(txKey: String, seen: Boolean, at: Long): Boolean = synchronized(this) {
            val id = SyncProtocol.transactionIdFromKey(txKey)
            val row = rows[id] ?: return@synchronized false
            if (!SyncRules.shouldApplySeen(row.updatedAt, at)) return@synchronized false
            val updated = row.copy(isSeen = seen, seenAt = if (seen) at else null, updatedAt = at)
            rows[id] = updated
            record(updated)
            true
        }
    }

    private class MemoryClient(override val deviceId: String, override val secret: ByteArray) : SyncClientBackend {
        val rows = java.util.concurrent.ConcurrentHashMap<String, TransactionEntity>()
        val applyOrder = java.util.Collections.synchronizedList(mutableListOf<String>())
        val announced = java.util.Collections.synchronizedList(mutableListOf<String>())
        val pending = java.util.concurrent.CopyOnWriteArrayList<SeenChange>()
        @Volatile var seq = 0L
        @Volatile var revoked = false

        override fun lastSeq() = seq
        override fun setLastSeq(seq: Long) { this.seq = seq }
        override suspend fun applyRemote(tx: TransactionEntity, announce: Boolean): Boolean {
            val local = rows[tx.transactionId]
            val merged = SyncRules.mergeRemote(local, tx) ?: return false
            rows[tx.transactionId] = merged
            applyOrder += tx.transactionId
            if (local == null && announce) announced += tx.transactionId
            return local == null
        }
        override suspend fun clearSynced() { rows.clear() }
        override fun pendingSeen() = pending.toList()
        override fun confirmSeen(txKey: String, at: Long) { pending.removeAll { it.txKey == txKey && it.at <= at } }
        override fun onRevoked() { revoked = true }
        val approvalRequests = java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
        override fun onApprovalRequest(request: org.json.JSONObject) { approvalRequests += request }
    }
}

package com.example.streetpay.sync

import com.example.streetpay.data.TransactionEntity
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Wire format between the Server phone and its one paired Standard phone. Every message is a
 * JSON object with "t" (type) and "v" (protocol version).
 *
 * Server -> Standard: challenge, authOk, authFail, snapshotBegin, snapshotItem, snapshotEnd,
 *                     event, seenAck, approvalRequest
 * Standard -> Server: auth, hello, ack, seen, unpair, approvalResponse
 */
object SyncProtocol {
    const val VERSION = 1

    // Message types
    const val CHALLENGE = "challenge"
    const val AUTH = "auth"
    const val AUTH_OK = "authOk"
    const val AUTH_FAIL = "authFail"
    const val HELLO = "hello"
    const val SNAPSHOT_BEGIN = "snapshotBegin"
    const val SNAPSHOT_ITEM = "snapshotItem"
    const val SNAPSHOT_END = "snapshotEnd"
    const val EVENT = "event"
    const val ACK = "ack"
    const val SEEN = "seen"
    const val SEEN_ACK = "seenAck"
    const val UNPAIR = "unpair"
    /** Server mode asks the paired phone to approve an action; the paired phone answers. */
    const val APPROVAL_REQUEST = "approvalRequest"
    const val APPROVAL_RESPONSE = "approvalResponse"
    /** Balance check run on the Server phone, started from the paired phone (which gives the PIN). */
    const val BALANCE_REQUEST = "balanceRequest"
    const val PIN_REQUEST = "pinRequest"
    const val PIN_RESPONSE = "pinResponse"
    const val BALANCE_RESULT = "balanceResult"
    /**
     * An action (Send Cash) started on the paired phone and run on the Server phone's MoMo SIM.
     * The Server phone asks the paired phone to confirm MTN's recipient name and for the PIN.
     */
    const val ACTION_REQUEST = "actionRequest"
    const val CONFIRM_REQUEST = "confirmRequest"
    const val CONFIRM_RESPONSE = "confirmResponse"
    const val ACTION_STATUS = "actionStatus"
    const val ACTION_RESULT = "actionResult"

    // authFail reasons
    const val REASON_UNKNOWN_DEVICE = "unknown_device"
    const val REASON_BAD_SIGNATURE = "bad_signature"
    const val REASON_REVOKED = "revoked"
    const val REASON_VERSION = "unsupported_version"

    fun message(type: String, build: JSONObject.() -> Unit = {}): String =
        JSONObject().put("t", type).put("v", VERSION).apply(build).toString()

    fun parse(text: String): JSONObject? = runCatching { JSONObject(text) }.getOrNull()

    // ---- Identity and handshake ----

    /** Stable key for a transaction across both phones. */
    fun txKey(network: String, transactionId: String) = "$network:$transactionId"

    fun transactionIdFromKey(txKey: String): String = txKey.substringAfter(':')

    private val random = SecureRandom()

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also { random.nextBytes(it) }

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun unhex(text: String): ByteArray? = runCatching {
        require(text.length % 2 == 0)
        ByteArray(text.length / 2) { i -> text.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }.getOrNull()

    /** HMAC-SHA256(secret, nonce|deviceId) as hex. Proves the phone holds the pairing secret. */
    fun handshakeMac(secret: ByteArray, nonce: String, deviceId: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return hex(mac.doFinal("$nonce|$deviceId".toByteArray(Charsets.UTF_8)))
    }

    fun verifyHandshake(secret: ByteArray, nonce: String, deviceId: String, presentedMac: String): Boolean {
        val expected = handshakeMac(secret, nonce, deviceId).toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(expected, presentedMac.lowercase().toByteArray(Charsets.UTF_8))
    }

    // ---- Transactions on the wire (no raw SMS text is sent) ----

    fun txToJson(tx: TransactionEntity): JSONObject = JSONObject()
        .put("transactionId", tx.transactionId)
        .put("name", tx.name)
        .put("amount", tx.amount)
        .put("reference", tx.reference ?: JSONObject.NULL)
        .put("transactionType", tx.transactionType)
        .put("network", tx.network)
        .put("balance", tx.balance ?: JSONObject.NULL)
        .put("timestamp", tx.timestamp)
        .put("isSeen", tx.isSeen)
        .put("seenAt", tx.seenAt ?: JSONObject.NULL)
        .put("updatedAt", tx.updatedAt)
        .put("suspicious", tx.suspicious)
        .put("suspiciousReason", tx.suspiciousReason ?: JSONObject.NULL)

    /** Returns null when required fields are missing or malformed. */
    fun txFromJson(json: JSONObject, origin: String): TransactionEntity? = runCatching {
        val transactionId = json.getString("transactionId")
        val amount = json.getDouble("amount")
        require(transactionId.isNotBlank() && amount.isFinite() && amount > 0)
        TransactionEntity(
            transactionId = transactionId,
            name = json.optString("name", "Unknown"),
            amount = amount,
            reference = json.optStringOrNull("reference"),
            transactionType = json.optString("transactionType", "CASH_IN"),
            network = json.getString("network"),
            balance = if (json.isNull("balance")) null else json.optDouble("balance"),
            smsBody = "",
            timestamp = json.getLong("timestamp"),
            isSeen = json.optBoolean("isSeen", false),
            seenAt = if (json.isNull("seenAt")) null else json.optLong("seenAt"),
            updatedAt = json.optLong("updatedAt", 0),
            suspicious = json.optBoolean("suspicious", false),
            suspiciousReason = json.optStringOrNull("suspiciousReason"),
            origin = origin
        )
    }.getOrNull()

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key)
}

/** Pure sync rules, kept separate so they can be unit tested. */
object SyncRules {

    /**
     * Whether the Standard phone must be sent everything again instead of just the missed events:
     * first sync, the server's log restarted (e.g. reinstalled), or the events it needs were pruned.
     */
    fun needsFullResync(clientLastSeq: Long, serverMinSeq: Long?, serverMaxSeq: Long?): Boolean {
        if (clientLastSeq <= 0) return true
        val max = serverMaxSeq ?: 0
        if (clientLastSeq > max) return true
        if (serverMinSeq != null && clientLastSeq < serverMinSeq - 1) return true
        return false
    }

    /** Last-write-wins for seen/unseen: apply only if the change is newer than what's stored. */
    fun shouldApplySeen(currentUpdatedAt: Long, changeAt: Long): Boolean = changeAt > currentUpdatedAt

    /**
     * How a transaction received from the Server is merged into the Standard phone's table.
     * Returns the row to write, or null when nothing needs to change.
     *  - New: stored as SYNCED.
     *  - Already synced: details follow the server; seen state is last-write-wins.
     *  - Already read from this phone's own SMS (LOCAL): keep its details, only merge seen state.
     */
    fun mergeRemote(local: TransactionEntity?, remote: TransactionEntity): TransactionEntity? {
        if (local == null) return remote.copy(id = 0, origin = ORIGIN_SYNCED)

        val remoteSeenWins = remote.updatedAt > local.updatedAt
        val base = if (local.origin == ORIGIN_SYNCED) {
            local.copy(
                name = remote.name,
                amount = remote.amount,
                reference = remote.reference,
                transactionType = remote.transactionType,
                network = remote.network,
                balance = remote.balance,
                timestamp = remote.timestamp,
                suspicious = remote.suspicious,
                suspiciousReason = remote.suspiciousReason
            )
        } else local

        val merged = if (remoteSeenWins) {
            base.copy(isSeen = remote.isSeen, seenAt = remote.seenAt, updatedAt = remote.updatedAt)
        } else base

        return merged.takeIf { it != local }
    }

    const val ORIGIN_SYNCED = "SYNCED"
}

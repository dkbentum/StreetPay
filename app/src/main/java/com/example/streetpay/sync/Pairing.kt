package com.example.streetpay.sync

import org.json.JSONObject
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * What the Server phone shows as a QR code (and as copyable text) for pairing.
 * The certificate fingerprint lets the Standard phone verify it is talking to *this* server,
 * even on a shared Wi-Fi network.
 */
@OptIn(ExperimentalEncodingApi::class)
data class PairingPayload(
    val host: String,
    val syncPort: Int,
    /** SHA-256 of the server's TLS certificate, lowercase hex. */
    val certFingerprint: String,
    val serverId: String,
    val serverName: String,
    val pairingCode: String,
    val version: Int = SyncProtocol.VERSION
) {
    fun encode(): String {
        val json = JSONObject()
            .put("v", version)
            .put("h", host)
            .put("p", syncPort)
            .put("fp", certFingerprint)
            .put("sid", serverId)
            .put("n", serverName)
            .put("c", pairingCode)
        return PREFIX + URL_SAFE.encode(json.toString().toByteArray(Charsets.UTF_8))
    }

    companion object {
        const val PREFIX = "streetpay-pair:"

        // Kotlin's Base64 works on every Android version (java.util.Base64 needs API 26).
        @OptIn(ExperimentalEncodingApi::class)
        private val URL_SAFE = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

        /** Returns null for anything that isn't a valid StreetPay pairing code. */
        fun decode(text: String): PairingPayload? = runCatching {
            val trimmed = text.trim()
            require(trimmed.startsWith(PREFIX))
            val raw = String(URL_SAFE.decode(trimmed.removePrefix(PREFIX)), Charsets.UTF_8)
            val json = JSONObject(raw)
            val payload = PairingPayload(
                host = json.getString("h"),
                syncPort = json.getInt("p"),
                certFingerprint = json.getString("fp").lowercase(),
                serverId = json.getString("sid"),
                serverName = json.optString("n", "StreetPay Server"),
                pairingCode = json.getString("c"),
                version = json.getInt("v")
            )
            require(payload.version == SyncProtocol.VERSION)
            require(payload.syncPort in 1..65535)
            require(payload.certFingerprint.length == 64 && payload.certFingerprint.all { it in "0123456789abcdef" })
            require(payload.host.isNotBlank() && payload.pairingCode.isNotBlank())
            payload
        }.getOrNull()
    }
}

/**
 * Pairing codes on the Server phone: one active code at a time, valid for [validityMs],
 * usable once. Wrong codes count towards a short lockout. Clock is injected for tests.
 */
class PairingCodes(
    private val clock: () -> Long,
    private val validityMs: Long = 5 * 60_000L,
    private val maxFailures: Int = 5,
    private val lockoutMs: Long = 5 * 60_000L
) {
    data class Code(val value: String, val expiresAt: Long)

    enum class Check { OK, WRONG, EXPIRED, LOCKED }

    private var current: Code? = null
    private var failures = 0
    private var lockedUntil = 0L

    @Synchronized
    fun issue(): Code {
        val value = SyncProtocol.hex(SyncProtocol.randomBytes(6)) // 12 hex chars
        return Code(value, clock() + validityMs).also { current = it }
    }

    @Synchronized
    fun active(): Code? = current?.takeIf { clock() < it.expiresAt }

    @Synchronized
    fun cancel() {
        current = null
    }

    /** Checks and, when correct, consumes the code so it can't be used twice. */
    @Synchronized
    fun consume(presented: String): Check {
        val now = clock()
        if (now < lockedUntil) return Check.LOCKED
        val code = current
        if (code == null || presented != code.value) {
            failures++
            if (failures >= maxFailures) {
                lockedUntil = now + lockoutMs
                failures = 0
                current = null
            }
            return Check.WRONG
        }
        current = null
        if (now >= code.expiresAt) return Check.EXPIRED
        failures = 0
        return Check.OK
    }
}

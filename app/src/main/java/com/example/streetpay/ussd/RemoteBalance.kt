package com.example.streetpay.ussd

import com.example.streetpay.sync.SyncProtocol
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Extra protection for the PIN on its way from the paired phone to the Server phone. The sync
 * link is already TLS with a pinned certificate; on top of that the PIN is sealed with a key that
 * exists only for this one request: HMAC-SHA256(pairing secret, "pin|requestId|nonce").
 */
object RemotePinCrypto {
    private fun key(secret: ByteArray, requestId: String, nonce: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal("pin|$requestId|$nonce".toByteArray(Charsets.UTF_8))
    }

    fun seal(secret: ByteArray, requestId: String, nonce: String, pin: CharArray): String {
        val iv = SyncProtocol.randomBytes(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key(secret, requestId, nonce), "AES"), GCMParameterSpec(128, iv))
        // The request ID is bound in as extra data, so a sealed PIN can't be moved to another request.
        cipher.updateAAD(requestId.toByteArray(Charsets.UTF_8))
        val plain = String(pin).toByteArray(Charsets.UTF_8)
        val ct = cipher.doFinal(plain)
        plain.fill(0)
        return PinSeal.encode(iv, ct)
    }

    /** Returns the PIN, or null if it was sealed for another request/nonce/pairing or tampered with. */
    fun open(secret: ByteArray, requestId: String, nonce: String, sealed: String): CharArray? = runCatching {
        val (iv, ct) = PinSeal.decode(sealed) ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key(secret, requestId, nonce), "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(requestId.toByteArray(Charsets.UTF_8))
        val plain = cipher.doFinal(ct)
        val chars = String(plain, Charsets.UTF_8).toCharArray()
        plain.fill(0)
        chars
    }.getOrNull()
}

/**
 * Server side: PIN requests sent to the paired phone. Each has its own nonce, works once and
 * expires. Nothing here is persisted.
 */
class RemotePinBroker(private val clock: () -> Long, private val ttlMs: Long = UssdRunner.PIN_WAIT_MS) {
    private data class Pending(val nonce: String, val expiresAt: Long, val deliver: (CharArray?, String?) -> Unit)

    private val pending = HashMap<String, Pending>()

    sealed class Answer {
        object Accepted : Answer()
        object UnknownOrUsed : Answer()
        object Expired : Answer()
        object Mismatch : Answer()
    }

    @Synchronized
    fun open(requestId: String, deliver: (CharArray?, String?) -> Unit): String {
        val nonce = SyncProtocol.hex(SyncProtocol.randomBytes(16))
        pending[requestId] = Pending(nonce, clock() + ttlMs, deliver)
        return nonce
    }

    /**
     * The paired phone answered. [approved] with a [sealed] PIN goes to the waiting run; anything
     * wrong (unknown, used, expired, wrong nonce, can't open) fails it. Never approves by default.
     */
    @Synchronized
    fun answer(requestId: String, nonce: String, approved: Boolean, sealed: String?, secret: ByteArray): Answer {
        val p = pending[requestId] ?: return Answer.UnknownOrUsed
        if (!MessageDigest.isEqual(p.nonce.toByteArray(), nonce.toByteArray())) return Answer.Mismatch
        pending.remove(requestId)
        if (clock() > p.expiresAt) {
            p.deliver(null, "The paired phone answered too late. Nothing was paid.")
            return Answer.Expired
        }
        if (!approved || sealed == null) {
            p.deliver(null, "Not approved on the paired phone.")
            return Answer.Accepted
        }
        val pin = RemotePinCrypto.open(secret, requestId, nonce, sealed)
        if (pin == null) {
            p.deliver(null, "The PIN from the paired phone couldn't be verified.")
            return Answer.Mismatch
        }
        p.deliver(pin, null)
        return Answer.Accepted
    }

    /** Connection lost or run ended: fail everything still waiting. */
    @Synchronized
    fun failAll(reason: String) {
        val all = pending.values.toList()
        pending.clear()
        all.forEach { it.deliver(null, reason) }
    }

    @Synchronized
    fun isPending(requestId: String) = pending.containsKey(requestId)

    /** Fails one waiting request (its asker went away). */
    @Synchronized
    fun fail(requestId: String, reason: String) {
        pending.remove(requestId)?.deliver?.invoke(null, reason)
    }
}

/** How Analytics shows the balance: newest source wins; a newer USSD result that differs is flagged. */
object BalanceView {
    data class Reading(val pesewas: Long, val at: Long)

    data class Display(
        val mainPesewas: Long?,
        val mainSource: String?,
        val mismatchNote: String?
    )

    fun compute(sms: Reading?, ussd: Reading?): Display {
        val newest = listOfNotNull(sms?.let { it to "last SMS" }, ussd?.let { it to "USSD check" })
            .maxByOrNull { it.first.at }
        val note = if (sms != null && ussd != null && ussd.at >= sms.at && ussd.pesewas != sms.pesewas) {
            val d = kotlin.math.abs(ussd.pesewas - sms.pesewas)
            "Balance differs from the last SMS by GHS %d.%02d. A payment message may have been missed.".format(d / 100, d % 100)
        } else null
        return Display(newest?.first?.pesewas, newest?.second, note)
    }

    /** Balance in pesewas from the SMS amount (Double, GHS). */
    fun pesewas(ghs: Double): Long = Math.round(ghs * 100)
}

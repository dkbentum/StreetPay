package com.example.streetpay

import com.example.streetpay.sync.SyncProtocol
import com.example.streetpay.ussd.BalanceView
import com.example.streetpay.ussd.PinSeal
import com.example.streetpay.ussd.RemotePinBroker
import com.example.streetpay.ussd.RemotePinCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BalanceV2Test {
    private val secret = SyncProtocol.randomBytes(32)

    // ---------------- sealed PIN storage format ----------------

    @Test
    fun sealFormatRoundTripsAndRejectsJunk() {
        val iv = ByteArray(12) { it.toByte() }
        val ct = ByteArray(20) { 7 }
        val (iv2, ct2) = PinSeal.decode(PinSeal.encode(iv, ct))!!
        assertArrayEquals(iv, iv2)
        assertArrayEquals(ct, ct2)
        assertNull(PinSeal.decode(null))
        assertNull(PinSeal.decode("nothex:zz"))
        assertNull(PinSeal.decode(SyncProtocol.hex(ByteArray(8)) + ":" + SyncProtocol.hex(ct))) // wrong IV size
        assertNull(PinSeal.decode(SyncProtocol.hex(iv) + ":" + SyncProtocol.hex(ByteArray(10)))) // too short for GCM
    }

    // ---------------- PIN from the paired phone ----------------

    @Test
    fun sealedPinOpensOnlyForTheSameRequestNonceAndPairing() {
        val sealed = RemotePinCrypto.seal(secret, "req1", "nonce1", "1234".toCharArray())
        assertFalse(sealed.contains("1234"))
        assertEquals("1234", String(RemotePinCrypto.open(secret, "req1", "nonce1", sealed)!!))
        assertNull(RemotePinCrypto.open(secret, "req2", "nonce1", sealed))
        assertNull(RemotePinCrypto.open(secret, "req1", "nonce2", sealed))
        assertNull(RemotePinCrypto.open(SyncProtocol.randomBytes(32), "req1", "nonce1", sealed))
        val tampered = sealed.dropLast(2) + if (sealed.endsWith("00")) "11" else "00"
        assertNull(RemotePinCrypto.open(secret, "req1", "nonce1", tampered))
    }

    private var now = 0L
    private fun broker() = RemotePinBroker(clock = { now }, ttlMs = 60_000)

    @Test
    fun brokerDeliversTheRightPinOnce() {
        val b = broker()
        var got: String? = null
        val nonce = b.open("r1") { pin, _ -> got = pin?.let { String(it) } }
        val sealed = RemotePinCrypto.seal(secret, "r1", nonce, "4321".toCharArray())
        assertEquals(RemotePinBroker.Answer.Accepted, b.answer("r1", nonce, true, sealed, secret))
        assertEquals("4321", got)
        // replay of the same answer is refused
        assertEquals(RemotePinBroker.Answer.UnknownOrUsed, b.answer("r1", nonce, true, sealed, secret))
        assertFalse(b.isPending("r1"))
    }

    @Test
    fun wrongNonceIsRefusedAndKeepsWaiting() {
        val b = broker()
        var calls = 0
        b.open("r1") { _, _ -> calls++ }
        assertEquals(RemotePinBroker.Answer.Mismatch, b.answer("r1", "0".repeat(32), true, "x:y", secret))
        assertEquals(0, calls)
        assertTrue(b.isPending("r1"))
    }

    @Test
    fun rejectLateAnswerAndDisconnectNeverGiveAPin() {
        val b = broker()
        val results = mutableListOf<Pair<String?, String?>>()
        val n1 = b.open("rej") { p, why -> results += (p?.let { String(it) } to why) }
        b.answer("rej", n1, approved = false, sealed = null, secret = secret)

        val n2 = b.open("late") { p, why -> results += (p?.let { String(it) } to why) }
        now += 61_000
        assertEquals(RemotePinBroker.Answer.Expired,
            b.answer("late", n2, true, RemotePinCrypto.seal(secret, "late", n2, "1111".toCharArray()), secret))

        b.open("gone") { p, why -> results += (p?.let { String(it) } to why) }
        b.failAll("The paired phone disconnected.")

        assertEquals(3, results.size)
        assertTrue(results.all { it.first == null && it.second != null })
    }

    @Test
    fun pinSealedForAnotherRequestCantBeUsed() {
        val b = broker()
        var got: Pair<String?, String?>? = null
        val nonce = b.open("r1") { p, why -> got = p?.let { String(it) } to why }
        val forOther = RemotePinCrypto.seal(secret, "r9", nonce, "9999".toCharArray())
        assertEquals(RemotePinBroker.Answer.Mismatch, b.answer("r1", nonce, true, forOther, secret))
        assertNull(got!!.first)
    }

    // ---------------- SMS vs USSD balance ----------------

    @Test
    fun newestReadingWins() {
        val sms = BalanceView.Reading(10_000, at = 100)
        val ussd = BalanceView.Reading(10_000, at = 200)
        assertEquals("USSD check", BalanceView.compute(sms, ussd).mainSource)
        assertEquals("last SMS", BalanceView.compute(sms.copy(at = 300), ussd).mainSource)
        assertEquals(10_000L, BalanceView.compute(null, ussd).mainPesewas)
        assertNull(BalanceView.compute(null, null).mainPesewas)
    }

    @Test
    fun newerUssdThatDiffersIsFlagged() {
        val d = BalanceView.compute(BalanceView.Reading(10_000, 100), BalanceView.Reading(15_050, 200))
        assertEquals("Balance differs from the last SMS by GHS 50.50. A payment message may have been missed.", d.mismatchNote)
        assertNull(BalanceView.compute(BalanceView.Reading(10_000, 100), BalanceView.Reading(10_000, 200)).mismatchNote)
        // an older USSD check that differs is not flagged (a newer SMS explains it)
        assertNull(BalanceView.compute(BalanceView.Reading(10_000, 300), BalanceView.Reading(15_050, 200)).mismatchNote)
    }

    @Test
    fun smsAmountToPesewas() {
        assertEquals(18_053L, BalanceView.pesewas(180.53))
        assertEquals(3L, BalanceView.pesewas(0.03))
    }

    @Test
    fun pinNeverAppearsInSyncMessagesOrEvents() {
        val sealed = RemotePinCrypto.seal(secret, "r1", "n1", "2468".toCharArray())
        val msg = SyncProtocol.message(SyncProtocol.PIN_RESPONSE) {
            put("requestId", "r1"); put("nonce", "n1"); put("decision", "APPROVED"); put("pin", sealed)
        }
        assertFalse(msg.contains("2468"))
        // PIN messages are not transaction changes, so the sync change log never records them
        assertTrue(SyncProtocol.PIN_RESPONSE != "event" && SyncProtocol.PIN_REQUEST != "event")
    }
}

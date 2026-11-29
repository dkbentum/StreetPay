package com.example.streetpay

import com.example.streetpay.data.TransactionEntity
import com.example.streetpay.tts.AnnouncementText
import com.example.streetpay.tts.TapCounter
import com.example.streetpay.tts.TransactionAnnouncer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnouncementTest {

    private fun tx(
        amount: Double = 50.0,
        name: String = "KOFI MENSAH",
        network: String = "MTN",
        suspicious: Boolean = false
    ) = TransactionEntity(
        transactionId = "83782557326",
        name = name,
        amount = amount,
        reference = "Rent",
        transactionType = "CASH_IN",
        network = network,
        balance = 180.53,
        smsBody = "",
        timestamp = 0,
        suspicious = suspicious
    )

    // ---- Wording ----

    @Test
    fun genuinePayment_saysAmountNameAndNetwork() {
        assertEquals("Received 50 cedis from Kofi Mensah, MTN.", AnnouncementText.forTransaction(tx()))
    }

    @Test
    fun wording_hasNoIdBalanceOrReference() {
        val text = AnnouncementText.forTransaction(tx())
        assertFalse(text.contains("83782557326"))
        assertFalse(text.contains("180"))
        assertFalse(text.contains("Rent"))
    }

    @Test
    fun suspiciousPayment_startsWithWarning() {
        assertEquals(
            "Warning: suspicious message, not from MoMo. 50 cedis from Kofi Mensah.",
            AnnouncementText.forTransaction(tx(suspicious = true))
        )
    }

    @Test
    fun amounts_areSpokenInCedisAndPesewas() {
        assertEquals("1 cedi", AnnouncementText.spokenAmount(1.0))
        assertEquals("12 cedis 50 pesewas", AnnouncementText.spokenAmount(12.5))
        assertEquals("5 pesewas", AnnouncementText.spokenAmount(0.05))
        assertEquals("1 cedi 1 pesewa", AnnouncementText.spokenAmount(1.01))
        assertEquals("1000 cedis", AnnouncementText.spokenAmount(1000.0))
    }

    @Test
    fun names_areReadAsNames() {
        assertEquals("Priscilla Debrah Asare", AnnouncementText.spokenName("PRISCILLA  DEBRAH ASARE"))
        assertEquals("E.F Unique", AnnouncementText.spokenName("E.F UNIQUE"))
        assertEquals("an unknown sender", AnnouncementText.spokenName("Unknown"))
        assertEquals("an unknown sender", AnnouncementText.spokenName("  "))
    }

    @Test
    fun airtelTigo_isSpokenAsTwoWords() {
        assertTrue(AnnouncementText.forTransaction(tx(network = "AirtelTigo")).endsWith("Airtel Tigo."))
    }

    // ---- Pronunciation (what the voice actually receives) ----

    @Test
    fun mtnIsSpelledOutNotReadAsAWord() {
        val spoken = com.example.streetpay.tts.Pronunciation.forSpeech(AnnouncementText.forTransaction(tx()))
        assertEquals("Received 50 cedis from Kofi Mensah, M T N.", spoken)
        assertEquals("the M T N menu", com.example.streetpay.tts.Pronunciation.forSpeech("the MTN menu"))
    }

    @Test
    fun ghsIsNeverReadLiterally() {
        val p = com.example.streetpay.tts.Pronunciation
        assertEquals("Sent 12 cedis 50 pesewas.", p.forSpeech("Sent GHS 12.50."))
        assertEquals("1000 cedis today", p.forSpeech("GHS1,000 today"))
        assertEquals("amounts in cedis", p.forSpeech("amounts in GHS"))
    }

    @Test
    fun otherNamesReadWell() {
        val p = com.example.streetpay.tts.Pronunciation
        assertEquals("Airtel Tigo and Telecel", p.forSpeech("AirtelTigo and Telecel"))
        assertEquals("MoMo", p.forSpeech("MoMo"))
        assertEquals("MTNA", p.forSpeech("MTNA")) // only the whole word
    }

    // ---- Triple tap ----

    @Test
    fun threeQuickTaps_trigger() {
        val t = TapCounter()
        assertFalse(t.onTap(0))
        assertFalse(t.onTap(150))
        assertTrue(t.onTap(300))
    }

    @Test
    fun slowTaps_doNotTrigger() {
        val t = TapCounter(windowMs = 600)
        assertFalse(t.onTap(0))
        assertFalse(t.onTap(300))
        assertFalse(t.onTap(700)) // outside the window: counting restarts here
        assertFalse(t.onTap(800))
        assertTrue(t.onTap(900))
    }

    @Test
    fun singleAndDoubleTaps_doNothing() {
        val t = TapCounter()
        assertFalse(t.onTap(0))
        assertFalse(t.onTap(2_000))
        assertFalse(t.onTap(2_100))
    }

    @Test
    fun countResetsAfterTrigger() {
        val t = TapCounter()
        t.onTap(0); t.onTap(100)
        assertTrue(t.onTap(200))
        assertFalse(t.onTap(250))
    }

    // ---- No duplicate automatic announcements ----

    @Test
    fun sameTransaction_isAnnouncedOnceWithinWindow() {
        assertTrue(TransactionAnnouncer.claim("TX-tts-1", now = 0))
        assertFalse(TransactionAnnouncer.claim("TX-tts-1", now = 5_000))
        assertTrue(TransactionAnnouncer.claim("TX-tts-2", now = 5_000))
        assertTrue(TransactionAnnouncer.claim("TX-tts-1", now = 20_000))
    }
}

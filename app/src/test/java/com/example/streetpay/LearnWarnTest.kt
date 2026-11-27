package com.example.streetpay

import com.example.streetpay.data.AppMode
import com.example.streetpay.learnwarn.LearnWarnRules
import com.example.streetpay.learnwarn.LearnWarnRules.SendState
import com.example.streetpay.learnwarn.LearnWarnRules.SubmitResult
import com.example.streetpay.learnwarn.Lessons
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LearnWarnTest {

    // ---------- number masking ----------

    @Test
    fun phoneNumbersAreMasked() {
        assertEquals("Call 024****567 now", LearnWarnRules.maskPhoneNumbers("Call 0241234567 now"))
        assertEquals("He used 024****567.", LearnWarnRules.maskPhoneNumbers("He used +233 24 123 4567."))
        assertEquals("from 024****567", LearnWarnRules.maskPhoneNumbers("from 233241234567"))
        assertEquals("from 055****567", LearnWarnRules.maskPhoneNumbers("from 055-123-4567"))
        assertEquals("two: 024****567 and 020****321", LearnWarnRules.maskPhoneNumbers("two: 0241234567 and 0209876321"))
    }

    @Test
    fun amountsDatesAndShortNumbersAreLeftAlone() {
        val text = "He asked for GHS 500 on 12/11/2026 at 10:30, ref 4521."
        assertEquals(text, LearnWarnRules.maskPhoneNumbers(text))
        assertFalse(LearnWarnRules.containsPhoneNumber(text))
        assertTrue(LearnWarnRules.containsPhoneNumber("my number 0241234567"))
    }

    // ---------- limits ----------

    @Test
    fun needsTextOrVoice() {
        assertTrue(LearnWarnRules.validate("  ", null, null, null, null) is LearnWarnRules.Check.Problem)
        assertEquals(LearnWarnRules.Check.Ok, LearnWarnRules.validate("Fake agent", null, null, null, null))
        assertEquals(LearnWarnRules.Check.Ok, LearnWarnRules.validate("", 20, 60_000, null, null))
    }

    @Test
    fun lengthAndDurationLimits() {
        assertEquals(LearnWarnRules.Check.Ok, LearnWarnRules.validate("x".repeat(1000), null, null, null, null))
        assertTrue(LearnWarnRules.validate("x".repeat(1001), null, null, null, null) is LearnWarnRules.Check.Problem)
        assertEquals(LearnWarnRules.Check.Ok, LearnWarnRules.validate("", 60, 180_000, null, null))
        assertTrue(LearnWarnRules.validate("", 61, 180_000, null, null) is LearnWarnRules.Check.Problem)
        assertTrue(LearnWarnRules.validate("", 30, 300_001, null, null) is LearnWarnRules.Check.Problem)
        assertTrue(LearnWarnRules.validate("ok", null, null, "x".repeat(31), null) is LearnWarnRules.Check.Problem)
        assertTrue(LearnWarnRules.validate("ok", null, null, null, "x".repeat(41)) is LearnWarnRules.Check.Problem)
    }

    // ---------- status shown in "My warnings" ----------

    @Test
    fun statusLabels() {
        assertEquals("Waiting to send (needs internet)", LearnWarnRules.statusLabel(SendState.QUEUED, null, null, null))
        assertEquals("Waiting for review", LearnWarnRules.statusLabel(SendState.SENT, "pending", null, null))
        assertEquals("Published", LearnWarnRules.statusLabel(SendState.SENT, "published", null, null))
        assertEquals("Not published: Abusive or offensive",
            LearnWarnRules.statusLabel(SendState.SENT, "rejected", "Abusive or offensive", null))
        assertEquals("Removed after review", LearnWarnRules.statusLabel(SendState.SENT, "unpublished", null, null))
        assertTrue(LearnWarnRules.statusLabel(SendState.FAILED, null, null, "quota").startsWith("Not sent"))
    }

    // ---------- queue, then send ----------

    @Test
    fun offlineStaysQueuedAndRetries() {
        val n = LearnWarnRules.afterSubmit(SubmitResult.NO_INTERNET)
        assertEquals(SendState.QUEUED, n.state)
        assertTrue(n.retry)
    }

    @Test
    fun successIsSentAndNotRetried() {
        val n = LearnWarnRules.afterSubmit(SubmitResult.SUCCESS)
        assertEquals(SendState.SENT, n.state)
        assertFalse(n.retry)
    }

    @Test
    fun quotaAndRefusalStopWithAMessage() {
        val q = LearnWarnRules.afterSubmit(SubmitResult.QUOTA_REACHED)
        assertEquals(SendState.FAILED, q.state)
        assertFalse(q.retry)
        assertTrue(q.error!!.contains("3 warnings a day"))
        assertFalse(LearnWarnRules.afterSubmit(SubmitResult.REFUSED).retry)
    }

    // ---------- modes and content ----------

    @Test
    fun hiddenInServerMode() {
        assertTrue(LearnWarnRules.isAvailable(AppMode.STANDARD))
        assertTrue(LearnWarnRules.isAvailable(AppMode.KIOSK))
        assertFalse(LearnWarnRules.isAvailable(AppMode.SERVER))
    }

    @Test
    fun firstLessonIsHowToUseTransPay() {
        assertEquals("How to use TransPay", Lessons.all.first().title)
        assertTrue(Lessons.all.first().parts.size >= 6)
    }

    @Test
    fun authorIsAnonymousByDefault() {
        assertEquals("A TransPay user", LearnWarnRules.author(null, null))
        assertEquals("A TransPay user, Kumasi", LearnWarnRules.author("  ", "Kumasi"))
        assertEquals("Ama, Accra", LearnWarnRules.author("Ama", "Accra"))
    }
}

package com.example.streetpay

import com.example.streetpay.auth.ApprovalRules
import com.example.streetpay.data.AppMode
import com.example.streetpay.safety.AlertChannel
import com.example.streetpay.safety.AlertEvent
import com.example.streetpay.safety.AlertRules
import com.example.streetpay.safety.AlertStatus
import com.example.streetpay.safety.LimitDecision
import com.example.streetpay.safety.LimitRules
import com.example.streetpay.safety.LimitSettings
import com.example.streetpay.safety.OverLimitPolicy
import com.example.streetpay.safety.TrusteeAlertEntity
import com.example.streetpay.safety.TrusteeEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class SafetyTest {

    private val send = "send_cash"
    private val cashOut = "cash_out"

    // ---------------- Limit evaluation ----------------

    @Test
    fun underEqualOver() {
        val s = LimitSettings(generalLimit = 20_000)
        assertTrue(LimitRules.evaluate(s, send, 19_999, AppMode.STANDARD) is LimitDecision.WithinLimit)
        assertTrue(LimitRules.evaluate(s, send, 20_000, AppMode.STANDARD) is LimitDecision.WithinLimit) // equal is allowed
        assertTrue(LimitRules.evaluate(s, send, 20_001, AppMode.STANDARD) is LimitDecision.OverLimit)
    }

    @Test
    fun perActionLimit_overridesGeneral() {
        val s = LimitSettings(generalLimit = 20_000, perAction = mapOf(cashOut to 50_000))
        assertEquals(50_000L, LimitRules.effectiveLimit(s, cashOut))
        assertEquals(20_000L, LimitRules.effectiveLimit(s, send))
        assertTrue(LimitRules.evaluate(s, cashOut, 30_000, AppMode.STANDARD) is LimitDecision.WithinLimit)
        assertTrue(LimitRules.evaluate(s, send, 30_000, AppMode.STANDARD) is LimitDecision.OverLimit)
    }

    @Test
    fun noLimit_neverBlocks() {
        val s = LimitSettings(generalLimit = null)
        assertNull(LimitRules.effectiveLimit(s, send))
        assertTrue(LimitRules.evaluate(s, send, 999_999_999, AppMode.STANDARD) is LimitDecision.WithinLimit)
        // zero or negative stored values count as "no limit", not "block everything"
        assertNull(LimitRules.effectiveLimit(LimitSettings(generalLimit = 0, perAction = mapOf(send to -1)), send))
    }

    @Test
    fun perActionLimitOnly() {
        val s = LimitSettings(perAction = mapOf(send to 10_000))
        assertTrue(LimitRules.evaluate(s, send, 10_001, AppMode.STANDARD) is LimitDecision.OverLimit)
        assertTrue(LimitRules.evaluate(s, cashOut, 10_001, AppMode.STANDARD) is LimitDecision.WithinLimit)
    }

    // ---------------- Policies ----------------

    @Test
    fun policy_block() {
        val d = LimitRules.evaluate(LimitSettings(20_000, policy = OverLimitPolicy.BLOCK), send, 50_000, AppMode.STANDARD)
        assertTrue(d is LimitDecision.OverLimit.Blocked)
        assertEquals("Over your limit of GHS 200.00", LimitRules.overLimitReason((d as LimitDecision.OverLimit).limitPesewas))
    }

    @Test
    fun policy_adminPin_onThisPhoneOrPairedPhone() {
        val s = LimitSettings(20_000, policy = OverLimitPolicy.REQUIRE_ADMIN_PIN)
        val standard = LimitRules.evaluate(s, send, 50_000, AppMode.STANDARD) as LimitDecision.OverLimit.NeedsAdminPin
        val kiosk = LimitRules.evaluate(s, send, 50_000, AppMode.KIOSK) as LimitDecision.OverLimit.NeedsAdminPin
        val server = LimitRules.evaluate(s, send, 50_000, AppMode.SERVER) as LimitDecision.OverLimit.NeedsAdminPin
        assertFalse(standard.onPairedPhone)
        assertFalse(kiosk.onPairedPhone)
        assertTrue(server.onPairedPhone) // Server mode: PIN entered on the paired phone with the approval
    }

    @Test
    fun policy_warn() {
        val d = LimitRules.evaluate(LimitSettings(20_000, policy = OverLimitPolicy.WARN), send, 50_000, AppMode.STANDARD)
        assertTrue(d is LimitDecision.OverLimit.NeedsAcknowledgement)
    }

    @Test
    fun defaultPolicy_isAdminPin() {
        assertEquals(OverLimitPolicy.REQUIRE_ADMIN_PIN, OverLimitPolicy.DEFAULT)
        assertEquals(OverLimitPolicy.REQUIRE_ADMIN_PIN, OverLimitPolicy.parse(null))
    }

    @Test
    fun damagedPolicyValue_failsClosedToBlock() {
        assertEquals(OverLimitPolicy.BLOCK, OverLimitPolicy.parse("ALLOW_EVERYTHING"))
        assertEquals(OverLimitPolicy.BLOCK, OverLimitPolicy.parse(""))
        assertEquals(OverLimitPolicy.WARN, OverLimitPolicy.parse("WARN"))
    }

    @Test
    fun pairedPhoneApproval_needsCorrectServerPinWhenRequired() {
        assertTrue(ApprovalRules.effectiveApproval(approved = true, pinRequired = false, pinValid = false))
        assertTrue(ApprovalRules.effectiveApproval(approved = true, pinRequired = true, pinValid = true))
        assertFalse(ApprovalRules.effectiveApproval(approved = true, pinRequired = true, pinValid = false))
        assertFalse(ApprovalRules.effectiveApproval(approved = false, pinRequired = true, pinValid = true))
    }

    // ---------------- Trustees and alerts ----------------

    private fun trustee(id: Long, over: Boolean = true, backbox: Boolean = true, active: Boolean = true) =
        TrusteeEntity(id = id, name = "T$id", phone = "02412345%02d".format(id), notifyOnOverLimit = over,
            notifyOnBackBoxMatch = backbox, active = active)

    @Test
    fun trusteesSelectedByEvent() {
        val list = listOf(trustee(1), trustee(2, over = false), trustee(3, active = false), trustee(4, backbox = false))
        assertEquals(listOf(1L, 4L), AlertRules.recipientsFor(AlertEvent.OVER_LIMIT, list).map { it.id })
        assertEquals(listOf(1L, 2L), AlertRules.recipientsFor(AlertEvent.BACKBOX_MATCH, list).map { it.id })
    }

    @Test
    fun message_masksNumberAndHasNoSecrets() {
        val m = AlertRules.overLimitMessage("Ama", "Send Cash", 50_000, "0241234567", 20_000, at = 0, locale = Locale.US)
        assertTrue(m.startsWith("StreetPay alert: Ama started Send Cash of GHS 500.00 to 024****567, above the GHS 200.00 limit."))
        assertFalse(m.contains("0241234567"))
        assertEquals("024****567", AlertRules.maskPhone("0241234567"))
        val anon = AlertRules.overLimitMessage(null, "Cash Out", 100, "0551234567", 50, 0)
        assertTrue(anon.startsWith("StreetPay alert: This phone started Cash Out"))
    }

    @Test
    fun alertSending_neverResendsSentOrPrepared() {
        assertTrue(AlertRules.shouldSend(AlertStatus.PENDING, 0))
        assertTrue(AlertRules.shouldSend(AlertStatus.FAILED, 1))
        assertFalse(AlertRules.shouldSend(AlertStatus.FAILED, AlertRules.MAX_ATTEMPTS))
        assertFalse(AlertRules.shouldSend(AlertStatus.SENT, 1))
        assertFalse(AlertRules.shouldSend(AlertStatus.DELIVERED, 1))
        assertFalse(AlertRules.shouldSend(AlertStatus.SENDING, 1))
        assertFalse(AlertRules.shouldSend(AlertStatus.PREPARED, 0))
    }

    @Test
    fun alertStatusTransitions() {
        assertEquals(AlertStatus.SENT, AlertRules.afterSentReport(AlertStatus.SENDING, success = true))
        assertEquals(AlertStatus.FAILED, AlertRules.afterSentReport(AlertStatus.SENDING, success = false))
        assertEquals(AlertStatus.DELIVERED, AlertRules.afterSentReport(AlertStatus.DELIVERED, success = true))
        assertEquals(AlertStatus.DELIVERED, AlertRules.afterDeliveryReport(AlertStatus.SENT, delivered = true))
        assertEquals(AlertStatus.PREPARED, AlertRules.afterDeliveryReport(AlertStatus.PREPARED, delivered = true))
    }

    @Test
    fun retryBackoffGrows() {
        assertEquals(30_000L, AlertRules.retryDelayMs(1))
        assertEquals(60_000L, AlertRules.retryDelayMs(2))
        assertEquals(240_000L, AlertRules.retryDelayMs(4))
    }

    @Test
    fun withoutSmsPermission_alertsArePreparedForManualSending() {
        assertEquals(AlertChannel.SMS_MANUAL, AlertChannel.effective(AlertChannel.SMS_AUTOMATIC, smsPermissionGranted = false))
        assertEquals(AlertChannel.SMS_AUTOMATIC, AlertChannel.effective(AlertChannel.SMS_AUTOMATIC, smsPermissionGranted = true))
        assertEquals(AlertChannel.SMS_MANUAL, AlertChannel.effective(AlertChannel.SMS_MANUAL, smsPermissionGranted = true))
    }

    @Test
    fun summaryCountsByOutcome() {
        fun a(status: AlertStatus) = TrusteeAlertEntity("x$status${status.ordinal}", 1, "r", "OVER_LIMIT", "0241234567", "m", "SMS_AUTOMATIC", status.name)
        val list = listOf(a(AlertStatus.SENT), a(AlertStatus.DELIVERED).copy(id = "d"), a(AlertStatus.FAILED))
        assertEquals("Trustees alerted: 2 sent, 1 failed", AlertRules.summary(list))
        assertNull(AlertRules.summary(emptyList()))
    }
}

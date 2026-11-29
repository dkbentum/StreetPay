package com.example.streetpay

import com.example.streetpay.actions.GhanaNetworks
import com.example.streetpay.actions.MtnUssdExecutor
import com.example.streetpay.actions.SendCashAction
import com.example.streetpay.actions.SendCashResult
import com.example.streetpay.ussd.MtnProcedures
import com.example.streetpay.ussd.UssdDecision
import com.example.streetpay.ussd.UssdEngine
import com.example.streetpay.ussd.UssdRunner
import com.example.streetpay.ussd.UssdScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UssdSendCashTest {

    // The owner's screens, word for word.
    private val main = UssdScreen("Unlock more deals, try our new MoMo App\n1. Transfer Money\n2. MoMoPay&Pay Bill\n3. Airtime&Bundles\n4. Allow Cash Out\n5. Financial", true)
    private val transfer = UssdScreen("More offers await on the new MoMo App\n1) MoMo User\n2) Non MoMo User\n3) Send with Care\n4) Favorite\n5) Other Networks\n6) Bank Account\n7) # for next", true)
    private val number = UssdScreen("Enter mobile number", true)
    private val confirm = UssdScreen("Confirm Number", true)
    private val amount = UssdScreen("Enter amount", true)
    private val reference = UssdScreen("Enter reference", true)
    private val summary = UssdScreen("Transfer to ABIGAIL BENTUM GHUNNEY for GHS 0.01 with Reference: ref. Fee is GHS 0.00, Tax amount is GHS 0.00. Total Amount is GHS 0.01. # for next", true)
    private val pin = UssdScreen("Enter MM PIN or 2 to cancel", true)
    private val sent = UssdScreen("You have sent GHS 0.01 to SANDRA ESSANDOH BENTUM. Fee: GHS 0.00. Tax: GHS 0.00. Message test. Your Balance is GHS 0.03. Transaction ID # for next", true)
    private val idPage = UssdScreen("Transaction ID: 76543210987", false)

    private val proc = MtnProcedures.sendCash("0241234567", 1, "ref")

    private fun respond(step: Int, screen: UssdScreen) = UssdEngine.decide(proc, step, screen) as UssdDecision.Respond

    @Test
    fun walksTheOwnersStepsInOrder() {
        assertEquals("1", respond(0, main).text)
        assertEquals("1", respond(1, transfer).text)
        assertEquals("0241234567", respond(2, number).text)
        assertEquals("0241234567", respond(3, confirm).text)
        assertEquals("0.01", respond(4, amount).text)
        assertEquals("ref", respond(5, reference).text)

        val c = UssdEngine.decide(proc, 6, summary) as UssdDecision.Confirm
        assertEquals("#", c.answer)
        assertEquals("ABIGAIL BENTUM GHUNNEY", c.data[MtnProcedures.KEY_CONFIRM_NAME])
        assertEquals("0", c.data[MtnProcedures.KEY_FEE])
        assertEquals("1", c.data[MtnProcedures.KEY_TOTAL])

        val p = respond(8, pin)
        assertTrue(p.pin)
        assertFalse(p.commits)

        val s = respond(9, sent)
        assertEquals("#", s.text)
        assertTrue(s.commits)
        assertEquals("SANDRA ESSANDOH BENTUM", s.captured[MtnProcedures.KEY_SENT_NAME])
        assertEquals("1", s.captured[MtnProcedures.KEY_SENT_AMOUNT])
        assertEquals("3", s.captured[MtnProcedures.KEY_BALANCE])
        assertNull(s.captured[MtnProcedures.KEY_TRANSACTION_ID]) // "Transaction ID # for next" has no ID yet

        val f = UssdEngine.decide(proc, 10, idPage) as UssdDecision.Finish
        assertEquals("76543210987", f.result[MtnProcedures.KEY_TRANSACTION_ID])
    }

    @Test
    fun wholeAmountsAndOtherCurrencySignsAreRead() {
        val p = MtnProcedures.sendCash("0241234567", 100, "ref")
        for (text in listOf(
            "Transfer to KOFI MENSAH for GHS 1 with Reference: ref. Fee is GHS 0, Tax amount is GHS 0. Total Amount is GHS 1. # for next",
            "Transfer to KOFI MENSAH for GHS1.00 with Reference: ref. Fee is GHS0.00. Total Amount is GHS1.00",
            "Transfer to KOFI MENSAH for GH¢ 1.0 with Reference: ref. Fee is GH¢ 0.00. Total Amount is GH¢ 1.00"
        )) {
            val d = UssdEngine.decide(p, 6, UssdScreen(text, true))
            assertTrue(text, d is UssdDecision.Confirm)
            assertEquals("KOFI MENSAH", (d as UssdDecision.Confirm).data[MtnProcedures.KEY_CONFIRM_NAME])
        }
        assertEquals(150L, UssdEngine.amountAfter("for", "for GHS 1.5"))
        assertEquals(120000L, UssdEngine.amountAfter("is", "is GHS 1,200"))
    }

    @Test
    fun unreadableAmountShowsMtnText() {
        val d = UssdEngine.decide(proc, 6, UssdScreen("Transfer to KOFI for one cedi. Total Amount is due", true)) as UssdDecision.Fail
        assertTrue(d.reason.contains("MTN showed: \"Transfer to KOFI"))
    }

    @Test
    fun secondSummaryPageIsTurnedThenPin() {
        val page2 = UssdScreen("Tax amount is GHS 0.50. Total Amount is GHS 50.50. # for next", true)
        assertEquals("#", respond(7, page2).text)
        assertTrue(respond(7, pin).pin) // no second page: straight to the PIN
        assertEquals(UssdDecision.Wait, UssdEngine.decide(proc, 7, summary)) // summary still showing
    }

    @Test
    fun pinScreenAsTheTecnoReadsIt() {
        // Real text from the owner's TECNO: buttons first, and no "Enter".
        val tecno = UssdScreen("Cancel\nSend\nMM PIN or 2 to cancel.", true)
        assertTrue(respond(7, tecno).pin) // straight after the summary
        assertTrue(respond(8, tecno).pin)
    }

    @Test
    fun unknownScreenFailureQuotesMtn() {
        val d = UssdEngine.decide(proc, 7, UssdScreen("Choose 1) Confirm 2) Cancel", true)) as UssdDecision.Fail
        assertTrue(d.reason.contains("MTN showed: \"Choose 1) Confirm 2) Cancel\""))
    }

    @Test
    fun referenceScreenMayBeSkipped() {
        assertTrue(UssdEngine.decide(proc, 5, summary) is UssdDecision.Confirm)
    }

    @Test
    fun emptyReferenceUsesDefault() {
        val p = MtnProcedures.sendCash("0241234567", 5000, "  ")
        assertEquals(MtnProcedures.DEFAULT_REFERENCE, (UssdEngine.decide(p, 5, reference) as UssdDecision.Respond).text)
        assertEquals("50", (UssdEngine.decide(p, 4, amount) as UssdDecision.Respond).text)
    }

    @Test
    fun differentAmountOnSummaryStops() {
        val p = MtnProcedures.sendCash("0241234567", 5000, "ref")
        val d = UssdEngine.decide(p, 6, summary)
        assertTrue(d is UssdDecision.Fail)
        assertTrue((d as UssdDecision.Fail).reason.contains("different amount"))
    }

    @Test
    fun summaryWithoutNameStops() {
        val noName = UssdScreen("Transfer for GHS 0.01. Fee is GHS 0.00. Total Amount is GHS 0.01", true)
        assertTrue(UssdEngine.decide(proc, 6, noName) is UssdDecision.Fail)
    }

    @Test
    fun previousScreenStillShowingWaits() {
        assertEquals(UssdDecision.Wait, UssdEngine.decide(proc, 5, amount))
        assertEquals(UssdDecision.Wait, UssdEngine.decide(proc, 3, number))
    }

    @Test
    fun unknownScreenNeverGetsAGuess() {
        val d = UssdEngine.decide(proc, 4, UssdScreen("Choose wallet 1) Personal 2) Business", true))
        assertTrue(d is UssdDecision.Fail)
    }

    @Test
    fun wrongPinIsReported() {
        val d = UssdEngine.decide(proc, 9, UssdScreen("Wrong PIN. Try again", true)) as UssdDecision.Fail
        assertTrue(d.wrongPin)
    }

    @Test
    fun parsersHandleLineBreaks() {
        assertEquals("KOFI MENSAH", MtnProcedures.summaryName("Transfer to KOFI\nMENSAH for GHS 5.00 with"))
        assertEquals("AMA SERWAA", MtnProcedures.sentName("You have sent GHS 1,200.00 to AMA SERWAA. Fee: GHS 0.00."))
        assertEquals("123456789", MtnProcedures.transactionId("Transaction ID: 123456789"))
        assertNull(MtnProcedures.transactionId("Transaction ID # for next"))
        assertEquals("0.50", MtnProcedures.amountText(50))
        assertEquals("1200", MtnProcedures.amountText(120000))
    }

    // ---- outcome: once MTN says sent, it's a success; after the PIN it's never "nothing sent" ----

    private val failed = UssdRunner.State.Failed("send_cash:MTN", "MTN didn't answer in time.", false, 0)

    @Test
    fun afterCommitAFailureIsStillSuccess() {
        val o = UssdRunner.outcome(failed, committed = true, pinSent = true, movesMoney = true, captured = mapOf("sentName" to "X"))
        assertTrue(o is UssdRunner.State.Done)
        assertEquals("1", (o as UssdRunner.State.Done).result[UssdRunner.KEY_INCOMPLETE])
    }

    @Test
    fun afterPinBeforeCommitIsUncertain() {
        val o = UssdRunner.outcome(failed, committed = false, pinSent = true, movesMoney = true, captured = emptyMap()) as UssdRunner.State.Failed
        assertTrue(o.uncertain)
        assertTrue(o.reason.contains("Check the MTN SMS"))
        assertFalse(o.reason.contains("Nothing was sent"))
    }

    @Test
    fun beforePinSaysNothingSent() {
        val o = UssdRunner.outcome(failed, committed = false, pinSent = false, movesMoney = true, captured = emptyMap()) as UssdRunner.State.Failed
        assertFalse(o.uncertain)
        assertTrue(o.reason.endsWith("Nothing was sent."))
    }

    @Test
    fun balanceCheckFailuresUnchanged() {
        assertEquals(failed, UssdRunner.outcome(failed, committed = false, pinSent = true, movesMoney = false, captured = emptyMap()))
    }

    // ---- networks and executor ----

    @Test
    fun networkFromPrefix() {
        assertEquals("MTN", GhanaNetworks.detect("0244123456"))
        assertEquals("MTN", GhanaNetworks.detect("+233 59 123 4567"))
        assertEquals("Telecel", GhanaNetworks.detect("0201234567"))
        assertEquals("AirtelTigo", GhanaNetworks.detect("0571234567"))
        assertNull(GhanaNetworks.detect("0301234567"))
        assertNull(GhanaNetworks.detect("12"))
    }

    @Test
    fun onlyMtnToMtnSendCashIsConfigured() {
        assertTrue(MtnUssdExecutor.isConfigured(SendCashAction.procedureKey("MTN")))
        assertFalse(MtnUssdExecutor.isConfigured(SendCashAction.procedureKey("Telecel")))
        assertFalse(MtnUssdExecutor.isConfigured("cash_out:MTN"))
        assertTrue(MtnUssdExecutor.notConfiguredMessage(SendCashAction, "Telecel").contains("Nothing has been sent"))
    }

    @Test
    fun successWording() {
        val text = SendCashResult.successText(1, mapOf(
            MtnProcedures.KEY_SENT_AMOUNT to "1", MtnProcedures.KEY_SENT_NAME to "SANDRA ESSANDOH BENTUM", MtnProcedures.KEY_TRANSACTION_ID to "765"
        ))
        assertEquals("MTN confirmed: sent GHS 0.01 to SANDRA ESSANDOH BENTUM. Transaction ID 765.", text)
        assertTrue(SendCashResult.successText(1, emptyMap()).contains("couldn't read the transaction ID"))
    }

    @Test
    fun confirmBoxLines() {
        val lines = MtnProcedures.confirmLines(mapOf(MtnProcedures.KEY_CONFIRM_NAME to "ABIGAIL", MtnProcedures.KEY_CONFIRM_AMOUNT to "1", MtnProcedures.KEY_FEE to "0"))
        assertEquals(listOf("MTN name: ABIGAIL", "Amount: GHS 0.01", "Fee: GHS 0.00"), lines)
        assertTrue(MtnProcedures.confirmLines(mapOf(MtnProcedures.KEY_SUMMARY_TEXT to "Transfer to X")).single().startsWith("MTN says:"))
    }
}

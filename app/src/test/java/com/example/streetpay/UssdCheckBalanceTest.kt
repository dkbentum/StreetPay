package com.example.streetpay

import com.example.streetpay.ussd.MtnProcedures
import com.example.streetpay.ussd.UssdDecision
import com.example.streetpay.ussd.UssdEngine
import com.example.streetpay.ussd.UssdScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UssdCheckBalanceTest {
    private val p = MtnProcedures.checkBalance

    // Exact texts supplied by the owner (line breaks as they appear on the phone)
    private val mainMenu = "Unlock more deals, try our new MoMo\n\nApp\n\n1) Transfer Money\n\n2) MoMoPay&Pay Bill\n\n" +
        "3) Airtime&Bundles\n\n4) Allow Cash Out\n\n5) Financial\n\n# for next"
    private val wallet = "Download your statement on MoMo App now\n\n1) Check Balance\n\n2) Allow Cash Out\n\n" +
        "3) My Approvals\n\n4) Report Fraud\n\n5) Statements\n\n6) Change&\n\n# for next"
    private val pinScreen = "Fee is GHS 0.00. Enter MM PIN"
    private val result = "Current Balance: GHS 0.02, Available\n\nBalance: GHS 0.03\nRecents"

    private fun screen(t: String, input: Boolean = true) = UssdScreen(t, input)

    @Test
    fun fullHappyPath() {
        assertEquals(UssdDecision.Respond("6", pin = false, next = 1), UssdEngine.decide(p, 0, screen(mainMenu)))
        assertEquals(UssdDecision.Respond("1", pin = false, next = 2), UssdEngine.decide(p, 1, screen(wallet)))
        assertEquals(UssdDecision.Respond(null, pin = true, next = 3), UssdEngine.decide(p, 2, screen(pinScreen)))
        val done = UssdEngine.decide(p, 3, screen(result, input = false)) as UssdDecision.Finish
        assertEquals("2", done.result[MtnProcedures.KEY_CURRENT])
        assertEquals("3", done.result[MtnProcedures.KEY_AVAILABLE])
    }

    @Test
    fun toleratesCaseAndSpacingVariants() {
        val variant = "UNLOCK MORE DEALS 1)Transfer   Money 2) MoMoPay & Pay Bill 3) Airtime & Bundles 5) FINANCIAL #for next"
        assertTrue(UssdEngine.decide(p, 0, screen(variant)) is UssdDecision.Respond)
        assertTrue(UssdEngine.decide(p, 1, screen("1) CHECK BALANCE 5) statements")) is UssdDecision.Respond)
    }

    @Test
    fun unknownScreenStopsWithoutAnswering() {
        val d = UssdEngine.decide(p, 0, screen("1) Buy airtime 2) Bundles 3) Pay bills"))
        assertTrue(d is UssdDecision.Fail)
        // the wallet menu must not be accepted while we expect the main menu
        assertTrue(UssdEngine.decide(p, 0, screen(wallet)) is UssdDecision.Fail)
    }

    @Test
    fun loadingAndOwnPreviousScreenWait() {
        assertEquals(UssdDecision.Wait, UssdEngine.decide(p, 0, screen("USSD code running...", input = false)))
        assertEquals(UssdDecision.Wait, UssdEngine.decide(p, 1, screen(mainMenu))) // still showing after our "6"
        assertEquals(UssdDecision.Wait, UssdEngine.decide(p, 0, screen("", input = false)))
    }

    @Test
    fun menuWithoutInputBoxWaits() {
        assertEquals(UssdDecision.Wait, UssdEngine.decide(p, 0, screen(mainMenu, input = false)))
    }

    @Test
    fun feeMustBeZero() {
        val paid = UssdEngine.decide(p, 2, screen("Fee is GHS 0.50. Enter MM PIN")) as UssdDecision.Fail
        assertTrue(paid.reason.contains("GHS 0.50"))
        assertTrue(UssdEngine.decide(p, 2, screen("Fee is GHS 1,000.00. Enter MM PIN")) is UssdDecision.Fail)
        assertTrue(UssdEngine.decide(p, 2, screen("Enter MM PIN")) is UssdDecision.Fail) // fee unreadable -> stop
    }

    @Test
    fun wrongPinStopsAndIsNeverRetried() {
        val d = UssdEngine.decide(p, 3, screen("Wrong PIN. You have 2 attempts left.", input = false)) as UssdDecision.Fail
        assertTrue(d.wrongPin)
        assertTrue(d.reason.contains("Settings"))
        assertTrue((UssdEngine.decide(p, 3, screen("Incorrect PIN entered")) as UssdDecision.Fail).wrongPin)
    }

    @Test
    fun networkFailureTextStops() {
        val d = UssdEngine.decide(p, 0, screen("Connection problem or invalid MMI code.", input = false))
        assertTrue(d is UssdDecision.Fail)
        assertFalse((d as UssdDecision.Fail).wrongPin)
    }

    @Test
    fun balanceParsing() {
        assertEquals(123456L, UssdEngine.amountAfter("Current Balance", "Current Balance: GHS 1,234.56, Available Balance: GHS 1,000.00"))
        assertEquals(100000L, UssdEngine.amountAfter("Available Balance", "Current Balance: GHS 1,234.56, Available\n\nBalance: GHS 1,000.00"))
        assertEquals(2L, UssdEngine.amountAfter("Current Balance", "current balance:ghs 0.02"))
        assertNull(UssdEngine.amountAfter("Current Balance", "Current Balance: unavailable"))
        // result screen without a readable amount fails instead of saving something wrong
        assertTrue(UssdEngine.decide(p, 3, screen("Current Balance: please try later", input = false)) is UssdDecision.Fail)
    }

    @Test
    fun extraScreensAfterTheLastStepStop() {
        assertTrue(UssdEngine.decide(p, 4, screen("Anything")) is UssdDecision.Fail)
    }

    @Test
    fun pinIsNeverPartOfTheProcedureData() {
        // The PIN step only says "enter the stored PIN"; the PIN itself is fetched at that moment.
        val d = UssdEngine.decide(p, 2, screen(pinScreen)) as UssdDecision.Respond
        assertNull(d.text)
        assertTrue(d.pin)
    }
}

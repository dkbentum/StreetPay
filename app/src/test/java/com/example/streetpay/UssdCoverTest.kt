package com.example.streetpay

import com.example.streetpay.ussd.MtnProcedures
import com.example.streetpay.ussd.UssdCover
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UssdCoverTest {
    private val send = MtnProcedures.sendCash("0241234567", 5000, "rent")

    @Test
    fun showsAmountNumberAndStep() {
        val c = UssdCover.build(send, 2, pinSent = false, awaitingConfirm = false, awaitingPin = false, serverMode = false)
        assertEquals("Sending GHS 50.00 to 0241234567", c.title)
        assertEquals("Step 3 of ${send.steps.size}: Recipient number", c.detail)
        assertTrue(c.canCancel)
        assertFalse(c.simple)
    }

    @Test
    fun cancelIsOffAfterPin() {
        val c = UssdCover.build(send, 9, pinSent = true, awaitingConfirm = false, awaitingPin = false, serverMode = false)
        assertFalse(c.canCancel)
        assertEquals(UssdCover.AFTER_PIN, c.detail)
    }

    @Test
    fun confirmStepAsksToCheckName() {
        val c = UssdCover.build(send, 6, pinSent = false, awaitingConfirm = true, awaitingPin = false, serverMode = false)
        assertEquals("Check the name MTN shows", c.detail)
    }

    @Test
    fun serverModeIsSimple() {
        val c = UssdCover.build(send, 3, pinSent = false, awaitingConfirm = false, awaitingPin = false, serverMode = true)
        assertTrue(c.simple)
        assertEquals("Sending… please wait", c.title)
        assertEquals(UssdCover.DONT_TOUCH, c.detail)
        val b = UssdCover.build(MtnProcedures.checkBalance, 0, false, false, false, serverMode = true)
        assertEquals("Checking… please wait", b.title)
    }

    @Test
    fun balanceCheckTitle() {
        assertEquals("Checking your MTN balance", UssdCover.build(MtnProcedures.checkBalance, 0, false, false, false, false).title)
    }
}

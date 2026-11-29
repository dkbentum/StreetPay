package com.example.streetpay

import com.example.streetpay.sms.SmsParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class SmsParserTest {
    @Test
    fun testMtnCashOut() {
        val sms = "Payment made for GHS 25.00 to AISHITU ABDUL KARIM Current Balance: GHS 90.02 . Available Balance: GHS 90.02. Reference: Payment. Transaction ID: 94946630377. Fee charged: GHS0.00 Tax charged: 0. Download the MoMo App for a Faster & Easier Experience. Click here: https://mtnmymomo.onelink.me/XJOt/MoMo"
        val t = SmsParser.parse(sms, 123456789L, "MobileMoney")
        assertNotNull(t)
        assertEquals("CASH_OUT", t?.transactionType)
        assertEquals("94946630377", t?.transactionId)
        assertEquals(25.0, t?.amount ?: 0.0, 0.0) // stored positive; shown as GHS -25.00
        assertEquals("AISHITU ABDUL KARIM", t?.name)
        assertEquals("Payment", t?.reference)
        assertEquals(90.02, t?.balance ?: 0.0, 0.0)
        assertEquals("MTN", t?.network)
    }

    @Test
    fun cashOutIsNotSpokenAsReceived() {
        val sms = "Payment made for GHS 1,200.50 to KOFI MENSAH Current Balance: GHS 9.02 . Available Balance: GHS 9.02. Reference: Rent. Transaction ID: 94946630378. Fee charged: GHS0.00"
        val t = SmsParser.parse(sms, 0L, "MobileMoney")!!
        assertEquals(1200.5, t.amount, 0.0)
        assertEquals("Sent 1200 cedis 50 pesewas to Kofi Mensah, MTN.", com.example.streetpay.tts.AnnouncementText.forTransaction(t))
    }

    @Test
    fun testMtnNewFormatCashIn() {
        val sms = "Payment received for GHS 1.00 from MARTIN AFFUL  Current Balance: GHS 180.53 . Available Balance: GHS 180.53. Reference: A. Transaction ID: 83782557326. TRANSACTION FEE: 0.00"
        val transaction = SmsParser.parse(sms, 123456789L, "Momo")
        
        assertNotNull(transaction)
        assertEquals("83782557326", transaction?.transactionId)
        assertEquals(1.0, transaction?.amount ?: 0.0, 0.0)
        assertEquals("MARTIN AFFUL", transaction?.name)
        assertEquals("A", transaction?.reference)
        assertEquals(180.53, transaction?.balance ?: 0.0, 0.0)
        assertEquals("CASH_IN", transaction?.transactionType)
        assertEquals("MTN", transaction?.network)
    }

    @Test
    fun testMtnLegacyCashIn() {
        val sms = "Payment received for GHS 101.00 from PRISCILLA DEBRAH ASARE ABOAH. Reference: miniproiotgroup. Transaction ID: 83724298138."
        val transaction = SmsParser.parse(sms, 123456789L, "Momo")
        
        assertNotNull(transaction)
        assertEquals("83724298138", transaction?.transactionId)
        assertEquals(101.0, transaction?.amount ?: 0.0, 0.0)
        assertEquals("PRISCILLA DEBRAH ASARE ABOAH", transaction?.name)
        assertEquals("miniproiotgroup", transaction?.reference)
    }

    @Test
    fun testMtnNewFormatCashInWithRef() {
        val sms = "Payment received for GHS 0.05 from AISHITU ABDUL KARIM  Current Balance: GHS 71.13 . Available Balance: GHS 71.13. Reference: Funds. Transaction ID: 84018063076. TRANSACTION FEE: 0.00"
        val transaction = SmsParser.parse(sms, 123456789L, "MobileMoney")
        
        assertNotNull(transaction)
        assertEquals("84018063076", transaction?.transactionId)
        assertEquals(0.05, transaction?.amount ?: 0.0, 0.01)
        assertEquals("AISHITU ABDUL KARIM", transaction?.name)
        assertEquals("Funds", transaction?.reference)
        assertEquals(71.13, transaction?.balance ?: 0.0, 0.0)
    }

    @Test
    fun testTelecelCashInWithMultiLine() {
        val sms = """
            0000013444988342 Confirmed. You have received GHS1.00 from MTN MOBILE MONEY with transaction reference: Transfer From: 233596524221-DANDELON BENTUM  on 2026-06-21 at 11:20:28. Your Telecel Cash balance is GHS2.39.
            Ref: day.
            Stay alert. Never share your PIN or OTP with anyone or click unknown links. Protect your personal information.
        """.trimIndent()
        val transaction = SmsParser.parse(sms, 123456789L, "T-CASH")
        
        assertNotNull(transaction)
        assertEquals("0000013444988342", transaction?.transactionId)
        assertEquals(1.0, transaction?.amount ?: 0.0, 0.0)
        assertEquals("DANDELON BENTUM", transaction?.name)
        assertEquals("day", transaction?.reference)
    }
}

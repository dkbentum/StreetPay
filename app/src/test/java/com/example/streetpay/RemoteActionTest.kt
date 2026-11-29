package com.example.streetpay

import com.example.streetpay.actions.RemoteActionProtocol
import com.example.streetpay.actions.ValidationResult
import com.example.streetpay.sync.SyncProtocol
import com.example.streetpay.ussd.MtnProcedures
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteActionTest {
    private val req = RemoteActionProtocol.Request("req-1", "send_cash", "Kofi Mensah", "0241234567", "MTN", 2550, "Rent")

    private fun json(text: String) = JSONObject(text)

    @Test
    fun requestRoundTrip() {
        val m = json(RemoteActionProtocol.request(req))
        assertEquals(SyncProtocol.ACTION_REQUEST, m.getString("t"))
        assertEquals(req, RemoteActionProtocol.parseRequest(m))
    }

    @Test
    fun serverRevalidatesWithFormRules() {
        val v = RemoteActionProtocol.validate(req) as ValidationResult.Valid
        assertEquals(2550L, v.action.amountPesewas)
        assertEquals("0241234567", v.action.phone)
        assertTrue(RemoteActionProtocol.validate(req.copy(phone = "12")) is ValidationResult.Invalid)
        assertTrue(RemoteActionProtocol.validate(req.copy(reference = "bad<script>")) is ValidationResult.Invalid)
    }

    @Test
    fun onlySendCashWithAPositiveAmountIsAccepted() {
        assertNull(RemoteActionProtocol.parseRequest(json(RemoteActionProtocol.request(req.copy(actionId = "cash_out")))))
        assertNull(RemoteActionProtocol.parseRequest(json(RemoteActionProtocol.request(req.copy(amountPesewas = 0)))))
        assertNull(RemoteActionProtocol.parseRequest(json(RemoteActionProtocol.request(req.copy(requestId = "")))))
    }

    @Test
    fun noReferenceStaysNull() {
        val m = json(RemoteActionProtocol.request(req.copy(reference = null)))
        assertNull(RemoteActionProtocol.parseRequest(m)!!.reference)
    }

    @Test
    fun confirmRequestCarriesOnlyTheSummary() {
        val m = json(RemoteActionProtocol.confirmRequest("req-1", mapOf(
            MtnProcedures.KEY_CONFIRM_NAME to "ABIGAIL", MtnProcedures.KEY_TOTAL to "2550", "pin" to "1234"
        )))
        assertEquals("ABIGAIL", m.getString(MtnProcedures.KEY_CONFIRM_NAME))
        assertFalse(m.has("pin"))
    }

    @Test
    fun resultRoundTrip() {
        val r = RemoteActionProtocol.Result("req-1", true, false, "MTN confirmed", "765", "ABIGAIL", 300, 42)
        assertEquals(r, RemoteActionProtocol.parseResult(json(RemoteActionProtocol.result(r))))
        val failed = RemoteActionProtocol.Result("req-2", false, true, "Check the MTN SMS", null, null, null, 7)
        assertEquals(failed, RemoteActionProtocol.parseResult(json(RemoteActionProtocol.result(failed))))
    }

    @Test
    fun confirmResponse() {
        val m = json(RemoteActionProtocol.confirmResponse("req-1", true))
        assertEquals("APPROVED", m.getString("decision"))
        assertEquals("REJECTED", json(RemoteActionProtocol.confirmResponse("req-1", false)).getString("decision"))
    }
}

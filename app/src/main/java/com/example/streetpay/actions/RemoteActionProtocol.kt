package com.example.streetpay.actions

import com.example.streetpay.sync.SyncProtocol
import com.example.streetpay.ussd.MtnProcedures
import org.json.JSONObject

/**
 * Messages for running an action on the Server phone from the paired phone. Pure, so both
 * sides (and tests) agree on the format. The Server phone re-validates everything it receives.
 */
object RemoteActionProtocol {

    data class Request(
        val requestId: String,
        val actionId: String,
        val name: String,
        val phone: String,
        val network: String,
        val amountPesewas: Long,
        val reference: String?
    )

    data class Result(
        val requestId: String,
        val ok: Boolean,
        /** The PIN was typed but MTN's answer wasn't seen: the money may or may not have moved. */
        val uncertain: Boolean,
        val reason: String,
        val transactionId: String?,
        val sentName: String?,
        val balancePesewas: Long?,
        val at: Long
    )

    fun request(r: Request): String = SyncProtocol.message(SyncProtocol.ACTION_REQUEST) {
        put("requestId", r.requestId)
        put("actionId", r.actionId)
        put("name", r.name)
        put("phone", r.phone)
        put("network", r.network)
        put("amountPesewas", r.amountPesewas)
        r.reference?.let { put("reference", it) }
    }

    /** Null if anything is missing or the action isn't one the Server phone can run remotely. */
    fun parseRequest(m: JSONObject): Request? {
        val id = m.optString("requestId").takeIf { it.isNotBlank() && it.length <= 64 } ?: return null
        val actionId = m.optString("actionId").takeIf { it == SendCashAction.id } ?: return null
        val amount = m.optLong("amountPesewas", -1).takeIf { it > 0 } ?: return null
        return Request(
            requestId = id,
            actionId = actionId,
            name = m.optString("name"),
            phone = m.optString("phone"),
            network = m.optString("network"),
            amountPesewas = amount,
            reference = m.optString("reference").takeIf { m.has("reference") && it.isNotBlank() }
        )
    }

    /** Re-validates on the Server phone with the same rules as the form. */
    fun validate(r: Request): ValidationResult = SendCashAction.validate(
        ActionInput(
            name = r.name,
            phone = r.phone,
            network = r.network,
            values = buildMap {
                put(Fields.AMOUNT, "%d.%02d".format(r.amountPesewas / 100, r.amountPesewas % 100))
                r.reference?.let { put(Fields.REFERENCE, it) }
            }
        )
    )

    /** What the paired phone shows to confirm MTN's recipient name. */
    fun confirmRequest(requestId: String, data: Map<String, String>): String = SyncProtocol.message(SyncProtocol.CONFIRM_REQUEST) {
        put("requestId", requestId)
        listOf(
            MtnProcedures.KEY_CONFIRM_NAME, MtnProcedures.KEY_CONFIRM_AMOUNT, MtnProcedures.KEY_FEE,
            MtnProcedures.KEY_TAX, MtnProcedures.KEY_TOTAL, MtnProcedures.KEY_SUMMARY_TEXT
        ).forEach { k -> data[k]?.let { put(k, it) } }
    }

    fun confirmResponse(requestId: String, approved: Boolean): String = SyncProtocol.message(SyncProtocol.CONFIRM_RESPONSE) {
        put("requestId", requestId)
        put("decision", if (approved) "APPROVED" else "REJECTED")
    }

    fun status(requestId: String, step: String): String = SyncProtocol.message(SyncProtocol.ACTION_STATUS) {
        put("requestId", requestId)
        put("step", step)
    }

    fun result(r: Result): String = SyncProtocol.message(SyncProtocol.ACTION_RESULT) {
        put("requestId", r.requestId)
        put("ok", r.ok)
        put("uncertain", r.uncertain)
        put("reason", r.reason)
        put("at", r.at)
        r.transactionId?.let { put("transactionId", it) }
        r.sentName?.let { put("sentName", it) }
        r.balancePesewas?.let { put("balancePesewas", it) }
    }

    fun parseResult(m: JSONObject): Result? {
        val id = m.optString("requestId").takeIf { it.isNotBlank() } ?: return null
        return Result(
            requestId = id,
            ok = m.optBoolean("ok"),
            uncertain = m.optBoolean("uncertain"),
            reason = m.optString("reason").ifBlank { if (m.optBoolean("ok")) "Sent." else "The server phone couldn't send it." },
            transactionId = m.optString("transactionId").takeIf { m.has("transactionId") && it.isNotBlank() },
            sentName = m.optString("sentName").takeIf { m.has("sentName") && it.isNotBlank() },
            balancePesewas = if (m.has("balancePesewas")) m.optLong("balancePesewas") else null,
            at = m.optLong("at", System.currentTimeMillis())
        )
    }
}

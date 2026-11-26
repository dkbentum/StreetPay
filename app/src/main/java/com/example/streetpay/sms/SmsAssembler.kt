package com.example.streetpay.sms

/** One PDU/part of an incoming SMS broadcast. */
data class SmsPart(val address: String, val body: String, val timestamp: Long)

/** A complete message rebuilt from its parts. */
data class AssembledSms(val address: String, val body: String, val timestamp: Long)

object SmsAssembler {
    /**
     * Long SMS arrive as several parts in one broadcast. Joins the parts of each sender in the order
     * they arrived, so the parser sees the whole text. The earliest part's timestamp is kept.
     */
    fun join(parts: List<SmsPart>): List<AssembledSms> =
        parts.groupBy { it.address }
            .map { (address, group) ->
                AssembledSms(
                    address = address,
                    body = group.joinToString(separator = "") { it.body },
                    timestamp = group.minOf { it.timestamp }
                )
            }
}

package com.example.streetpay.safety

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Pure rules for trustee alerts (unit tested). */
object AlertRules {
    const val MAX_ATTEMPTS = 5

    /** Active trustees who asked to hear about [event]. */
    fun recipientsFor(event: AlertEvent, trustees: List<TrusteeEntity>): List<TrusteeEntity> =
        trustees.filter { t ->
            t.active && when (event) {
                AlertEvent.OVER_LIMIT -> t.notifyOnOverLimit
                AlertEvent.BACKBOX_MATCH -> t.notifyOnBackBoxMatch
            }
        }

    /** 0241234567 -> 024****567 so the alert never reveals the full destination number. */
    fun maskPhone(phone: String): String =
        if (phone.length < 7) "****" else phone.take(3) + "*".repeat(phone.length - 6) + phone.takeLast(3)

    fun overLimitMessage(
        senderName: String?,
        actionTitle: String,
        amountPesewas: Long,
        destinationPhone: String,
        limitPesewas: Long,
        at: Long,
        locale: Locale = Locale.getDefault()
    ): String {
        val who = senderName?.trim()?.takeIf { it.isNotEmpty() }?.take(30) ?: "This phone"
        val time = SimpleDateFormat("HH:mm", locale).format(Date(at))
        return "StreetPay alert: $who started $actionTitle of ${LimitRules.formatGhs(amountPesewas)} " +
            "to ${maskPhone(destinationPhone)}, above the ${LimitRules.formatGhs(limitPesewas)} limit. Time $time."
    }

    /** Whether the automatic sender should (re)try this alert. Sent or prepared alerts never resend. */
    fun shouldSend(status: AlertStatus, attempts: Int): Boolean = when (status) {
        AlertStatus.PENDING -> true
        AlertStatus.FAILED -> attempts < MAX_ATTEMPTS
        AlertStatus.SENDING, AlertStatus.SENT, AlertStatus.DELIVERED, AlertStatus.PREPARED -> false
    }

    /** Status after the phone's SMS service reports back. Delivered never goes back to sent. */
    fun afterSentReport(current: AlertStatus, success: Boolean): AlertStatus = when {
        current == AlertStatus.DELIVERED -> AlertStatus.DELIVERED
        success -> AlertStatus.SENT
        else -> AlertStatus.FAILED
    }

    fun afterDeliveryReport(current: AlertStatus, delivered: Boolean): AlertStatus =
        if (delivered && current != AlertStatus.PREPARED) AlertStatus.DELIVERED else current

    /** Backoff before retry number [attempts] (1-based): 30 s, 1 min, 2 min, 4 min... */
    fun retryDelayMs(attempts: Int): Long = 30_000L shl (attempts - 1).coerceIn(0, 6)

    /** "2 sent, 1 failed" style summary for the run screen and history. */
    fun summary(alerts: List<TrusteeAlertEntity>): String? {
        if (alerts.isEmpty()) return null
        val counts = alerts.groupingBy {
            when (it.alertStatus) {
                AlertStatus.SENT, AlertStatus.DELIVERED -> "sent"
                AlertStatus.FAILED -> "failed"
                AlertStatus.PREPARED -> "prepared"
                AlertStatus.PENDING, AlertStatus.SENDING -> "sending"
            }
        }.eachCount()
        return "Trustees alerted: " + listOf("sent", "prepared", "sending", "failed")
            .mapNotNull { k -> counts[k]?.let { "$it $k" } }
            .joinToString(", ")
    }
}

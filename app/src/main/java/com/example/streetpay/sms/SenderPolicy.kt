package com.example.streetpay.sms

import android.content.Context
import com.example.streetpay.data.AppPrefs

/**
 * Decides whether an SMS sender is an official mobile-money sender ID.
 *
 * Real MoMo alerts come from alphanumeric sender IDs that ordinary phones cannot use. A message
 * that reads like a payment but comes from any other sender (typically a phone number) is treated
 * as suspicious.
 */
object SenderPolicy {
    const val SUSPICIOUS_REASON = "Not from an official MoMo sender"

    /**
     * Defaults, limited to sender IDs evidenced in this codebase and its tests:
     * MTN "MobileMoney" / "MoMo", Telecel "T-CASH" / "T_CASH".
     * AirtelTigo is not listed because its sender ID has not been confirmed yet.
     */
    val DEFAULT_SENDERS: List<String> = listOf("MobileMoney", "MoMo", "T-CASH", "T_CASH")

    private const val KEY_ALLOWED_SENDERS = "allowed_senders"

    /** Uppercase, without spaces, dashes or underscores: "T-CASH", "t cash" and "TCASH" all match. */
    fun normalize(sender: String): String =
        sender.uppercase().filterNot { it == ' ' || it == '-' || it == '_' }

    fun isOfficial(address: String?, allowlist: Collection<String>): Boolean {
        if (address.isNullOrBlank()) return false
        val normalized = normalize(address)
        // Phone numbers (digits, optionally with +) are never official MoMo senders.
        if (normalized.all { it.isDigit() || it == '+' }) return false
        return allowlist.any { normalize(it) == normalized }
    }

    fun allowlist(context: Context): List<String> {
        val saved = AppPrefs.prefs(context).getStringSet(KEY_ALLOWED_SENDERS, null)
        return saved?.toList()?.takeIf { it.isNotEmpty() } ?: DEFAULT_SENDERS
    }

    fun saveAllowlist(context: Context, senders: Collection<String>) {
        val cleaned = senders.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        AppPrefs.prefs(context).edit().putStringSet(KEY_ALLOWED_SENDERS, cleaned).apply()
    }
}

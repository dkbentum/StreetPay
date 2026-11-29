package com.example.streetpay.actions

/**
 * Network from a Ghana mobile number's 3-digit prefix (owner-supplied list):
 *   MTN: 024, 025, 053, 054, 055, 059
 *   Telecel (formerly Vodafone): 020, 050
 *   AT (AirtelTigo): 026, 027, 056, 057
 */
object GhanaNetworks {
    private val PREFIXES = mapOf(
        "MTN" to setOf("024", "025", "053", "054", "055", "059"),
        "Telecel" to setOf("020", "050"),
        "AirtelTigo" to setOf("026", "027", "056", "057")
    )

    /** Network name used across the app ("MTN", "Telecel", "AirtelTigo"), or null if unknown. */
    fun detect(phone: String): String? {
        val local = Validation.normalizePhone(phone) ?: return null
        val prefix = local.take(3)
        return PREFIXES.entries.firstOrNull { prefix in it.value }?.key
    }
}

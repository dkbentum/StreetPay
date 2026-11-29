package com.example.streetpay.tts

/**
 * Fixes words the phone's voice reads badly, right before speaking. Applied to everything spoken
 * (payments, lessons, warnings). Pure so it can be unit tested.
 */
object Pronunciation {
    private val MTN = Regex("""\bMTN\b""", RegexOption.IGNORE_CASE)
    private val AIRTELTIGO = Regex("""\bAirtelTigo\b""", RegexOption.IGNORE_CASE)
    private val GHS_AMOUNT = Regex("""\bGHS\s?([\d,]+(?:\.\d{1,2})?)""", RegexOption.IGNORE_CASE)
    private val GHS = Regex("""\bGHS\b""", RegexOption.IGNORE_CASE)
    private val MM_PIN = Regex("""\bMM PIN\b""", RegexOption.IGNORE_CASE)

    fun forSpeech(text: String): String {
        var t = MTN.replace(text, "M T N")          // otherwise read as "mountain"
        t = AIRTELTIGO.replace(t, "Airtel Tigo")
        t = GHS_AMOUNT.replace(t) { m ->               // "GHS 12.50" -> "12 cedis 50 pesewas"
            val n = m.groupValues[1].replace(",", "").toDoubleOrNull()
            if (n != null) AnnouncementText.spokenAmount(n) else m.value
        }
        t = GHS.replace(t, "cedis")
        t = MM_PIN.replace(t, "MoMo PIN")
        return t
    }
}

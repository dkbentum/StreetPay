package com.example.streetpay.tts

import com.example.streetpay.data.TransactionEntity
import java.util.Locale
import kotlin.math.roundToLong

/** Builds what is spoken for a transaction. No IDs or balances: amount, name and network only. */
object AnnouncementText {

    fun forTransaction(tx: TransactionEntity): String {
        val amount = spokenAmount(tx.amount)
        val name = spokenName(tx.name)
        return if (tx.suspicious) {
            "Warning: suspicious message, not from MoMo. $amount from $name."
        } else {
            val verb = if (tx.transactionType == "CASH_IN") "Received" else "Sent"
            val preposition = if (tx.transactionType == "CASH_IN") "from" else "to"
            "$verb $amount $preposition $name, ${spokenNetwork(tx.network)}."
        }
    }

    /** 50.0 -> "50 cedis", 1.0 -> "1 cedi", 12.5 -> "12 cedis 50 pesewas", 0.05 -> "5 pesewas". */
    fun spokenAmount(amount: Double): String {
        val totalPesewas = (amount * 100).roundToLong().coerceAtLeast(0)
        val cedis = totalPesewas / 100
        val pesewas = totalPesewas % 100
        val cedisPart = if (cedis == 1L) "1 cedi" else "$cedis cedis"
        val pesewasPart = if (pesewas == 1L) "1 pesewa" else "$pesewas pesewas"
        return when {
            cedis == 0L && pesewas == 0L -> "0 cedis"
            cedis == 0L -> pesewasPart
            pesewas == 0L -> cedisPart
            else -> "$cedisPart $pesewasPart"
        }
    }

    /** "KOFI MENSAH" -> "Kofi Mensah" so the voice reads it as a name, not letter by letter. */
    fun spokenName(name: String): String {
        val trimmed = name.trim().ifEmpty { return "an unknown sender" }
        if (trimmed.equals("Unknown", ignoreCase = true)) return "an unknown sender"
        return trimmed.split(Regex("\\s+")).joinToString(" ") { word ->
            // Only plain upper-case words; initials like "E.F" are left for the voice to spell.
            if (word.length > 1 && word.all { it.isLetter() } && word == word.uppercase(Locale.ROOT)) {
                word.lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }
            } else word
        }
    }

    private fun spokenNetwork(network: String): String = when (network) {
        "MTN" -> "MTN"
        "Telecel" -> "Telecel"
        "AirtelTigo" -> "Airtel Tigo"
        else -> network
    }
}

/**
 * Detects three quick taps (within [windowMs] from the first). Pure logic for unit tests.
 * Taps that come too slowly simply start a new count.
 */
class TapCounter(private val taps: Int = 3, private val windowMs: Long = 600L) {
    private var firstTapAt = 0L
    private var count = 0

    /** Returns true on the tap that completes the triple tap. */
    fun onTap(now: Long): Boolean {
        if (count == 0 || now - firstTapAt > windowMs) {
            firstTapAt = now
            count = 1
        } else {
            count++
        }
        if (count >= taps) {
            count = 0
            return true
        }
        return false
    }
}

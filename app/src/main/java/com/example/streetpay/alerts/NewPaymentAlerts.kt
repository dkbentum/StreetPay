package com.example.streetpay.alerts

import android.content.Context
import android.os.SystemClock
import com.example.streetpay.data.AppPrefs
import com.example.streetpay.data.TransactionEntity
import com.example.streetpay.tts.TransactionAnnouncer
import com.example.streetpay.util.SoundManager
import com.example.streetpay.util.WakeLockManager

/**
 * What happens when a new transaction is stored: sound, screen wake-up and (optionally) a spoken
 * announcement, according to the user's settings. Both the SMS receiver and the in-app inbox observer can report the same
 * payment, so each transaction ID is handled only once per process.
 */
object NewPaymentAlerts {
    private const val DEDUPE_WINDOW_MS = 60_000L
    private val handled = LinkedHashMap<String, Long>()

    /** Returns false if this transaction was already alerted recently. */
    @Synchronized
    internal fun claim(transactionId: String, now: Long = SystemClock.elapsedRealtime()): Boolean {
        handled.entries.removeAll { now - it.value > DEDUPE_WINDOW_MS }
        if (handled.containsKey(transactionId)) return false
        handled[transactionId] = now
        return true
    }

    /**
     * [wakeScreen] is false when TransPay is already on screen (in-app inbox observer).
     * [announce] is false for bulk imports (startup scan, refresh), which should never talk.
     */
    fun onNewTransaction(
        context: Context,
        tx: TransactionEntity,
        wakeScreen: Boolean = true,
        announce: Boolean = true
    ) {
        if (!claim(tx.transactionId)) return
        // Cash-outs are the owner's own payments: shown as cards, but no voice, sound or wake-up.
        if (tx.transactionType == TransactionEntity.CASH_OUT) return
        val prefs = AppPrefs.prefs(context)

        // Spoken announcement (off by default). Suspicious ones are announced as a warning.
        if (announce) TransactionAnnouncer.announceNew(context, tx)

        // Suspicious messages never get the "payment received" sound or wake-up.
        if (tx.suspicious) return

        if (prefs.getBoolean("sound_enabled", true)) {
            SoundManager.playNotificationSound(context, prefs.getString("sound_uri", null))
        }
        if (wakeScreen && prefs.getBoolean("wake_up_enabled", true)) {
            WakeLockManager.wakeUpScreen(context)
        }
    }
}

package com.example.streetpay.alerts

import android.content.Context
import android.os.SystemClock
import com.example.streetpay.data.AppPrefs
import com.example.streetpay.data.TransactionEntity
import com.example.streetpay.util.SoundManager
import com.example.streetpay.util.WakeLockManager

/**
 * What happens when a new transaction is stored: sound and screen wake-up, according to the
 * user's settings. Both the SMS receiver and the in-app inbox observer can report the same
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

    /** [wakeScreen] is false when StreetPay is already on screen (in-app inbox observer). */
    fun onNewTransaction(context: Context, tx: TransactionEntity, wakeScreen: Boolean = true) {
        if (!claim(tx.transactionId)) return
        val prefs = AppPrefs.prefs(context)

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

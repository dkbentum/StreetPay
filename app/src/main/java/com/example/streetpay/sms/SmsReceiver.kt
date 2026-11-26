package com.example.streetpay.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log
import com.example.streetpay.alerts.NewPaymentAlerts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class SmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent).orEmpty().mapNotNull { sms ->
            val body = sms?.displayMessageBody ?: return@mapNotNull null
            SmsPart(sms.displayOriginatingAddress.orEmpty(), body, sms.timestampMillis)
        }
        if (parts.isEmpty()) return

        // Keep the process alive until the database write has finished.
        val pending = goAsync()
        val appContext = context.applicationContext
        scope.launch {
            try {
                for (message in SmsAssembler.join(parts)) {
                    val stored = TransactionIngestor.ingest(appContext, message.body, message.timestamp, message.address)
                    if (stored != null) {
                        Log.d(TAG, "Stored transaction ${stored.transactionId} (suspicious=${stored.suspicious})")
                        NewPaymentAlerts.onNewTransaction(appContext, stored)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to process incoming SMS", e)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "SmsReceiver"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

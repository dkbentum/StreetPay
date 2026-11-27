package com.example.streetpay.safety

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.telephony.SmsManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.streetpay.data.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Creates and delivers trustee alerts. Automatic SMS go through WorkManager (retried with backoff,
 * at most [AlertRules.MAX_ATTEMPTS] times, never resent once sent). Without the SMS permission,
 * or when the person chose "prepare", alerts wait for them to send from the SMS app.
 */
object TrusteeAlerts {
    private const val TAG = "TrusteeAlerts"
    const val ACTION_SENT = "com.example.streetpay.safety.ALERT_SENT"
    const val ACTION_DELIVERED = "com.example.streetpay.safety.ALERT_DELIVERED"
    const val EXTRA_ALERT_ID = "alertId"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun hasSmsPermission(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

    /** Records one alert per selected trustee for this run and starts sending. Returns how many. */
    suspend fun notify(context: Context, event: AlertEvent, runId: String?, message: String): Int {
        val app = context.applicationContext
        val db = AppDatabase.getDatabase(app)
        val recipients = AlertRules.recipientsFor(event, db.trusteeDao().allOnce())
        if (recipients.isEmpty()) return 0
        val settings = SafetySettings.state.value
        val channel = AlertChannel.effective(settings.channel, hasSmsPermission(app))
        val now = System.currentTimeMillis()
        var created = 0
        for (t in recipients) {
            val alert = TrusteeAlertEntity(
                id = UUID.randomUUID().toString(),
                trusteeId = t.id,
                runId = runId,
                eventType = event.name,
                phone = t.phone,
                message = message,
                channel = channel.name,
                status = AlertStatus.PENDING.name,
                lastError = if (channel != settings.channel) "SMS permission not allowed, so this needs sending by hand" else null,
                createdAt = now,
                updatedAt = now
            )
            if (db.trusteeAlertDao().insert(alert) > 0) {
                created++
                if (channel == AlertChannel.SMS_AUTOMATIC) enqueue(app, alert.id, delayMs = 0)
            }
        }
        return created
    }

    fun enqueue(context: Context, alertId: String, delayMs: Long) {
        val request = OneTimeWorkRequestBuilder<AlertSendWorker>()
            .setInputData(workDataOf(EXTRA_ALERT_ID to alertId))
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .build()
        // One job per alert: re-enqueueing replaces a waiting retry instead of adding a duplicate.
        WorkManager.getInstance(context).enqueueUniqueWork("trustee-alert-$alertId", ExistingWorkPolicy.REPLACE, request)
    }

    /**
     * Opens the SMS app with the alert text for all trustees of this run that still need it, and
     * marks those alerts PREPARED (the app can't confirm the person pressed send).
     */
    fun prepareManual(context: Context, runId: String) {
        scope.launch {
            val dao = AppDatabase.getDatabase(context).trusteeAlertDao()
            val waiting = dao.forRunOnce(runId).filter {
                it.alertStatus == AlertStatus.PENDING || it.alertStatus == AlertStatus.FAILED
            }
            if (waiting.isEmpty()) return@launch
            val numbers = waiting.joinToString(";") { it.phone }
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$numbers"))
                .putExtra("sms_body", waiting.first().message)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val opened = runCatching { context.startActivity(intent) }.isSuccess
            val now = System.currentTimeMillis()
            if (opened) {
                waiting.forEach { dao.setStatus(it.id, AlertStatus.PREPARED.name, it.attempts, null, now) }
            }
        }
    }

    /** Hands an alert to the phone's SMS service (called by the worker). */
    internal suspend fun send(context: Context, alertId: String) {
        val dao = AppDatabase.getDatabase(context).trusteeAlertDao()
        val alert = dao.get(alertId) ?: return
        if (!AlertRules.shouldSend(alert.alertStatus, alert.attempts)) return
        val now = System.currentTimeMillis()
        if (!hasSmsPermission(context)) {
            dao.setStatus(alertId, AlertStatus.FAILED.name, alert.attempts, "SMS permission not allowed. Send it by hand from the action screen.", now)
            return
        }
        val attempts = alert.attempts + 1
        dao.setStatus(alertId, AlertStatus.SENDING.name, attempts, null, now)
        try {
            val sms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION") SmsManager.getDefault()
            }
            val parts = sms.divideMessage(alert.message)
            val sent = ArrayList(parts.indices.map { pending(context, ACTION_SENT, alertId, it) })
            val delivered = ArrayList(parts.indices.map { pending(context, ACTION_DELIVERED, alertId, it) })
            sms.sendMultipartTextMessage(alert.phone, null, parts, sent, delivered)
        } catch (e: Exception) {
            Log.w(TAG, "Alert SMS could not be handed over: ${e.javaClass.simpleName}")
            onSentResult(context, alertId, success = false)
        }
    }

    private fun pending(context: Context, action: String, alertId: String, part: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            (alertId + action + part).hashCode(),
            Intent(context, AlertSmsReceiver::class.java).setAction(action).putExtra(EXTRA_ALERT_ID, alertId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    internal suspend fun onSentResult(context: Context, alertId: String, success: Boolean) {
        val dao = AppDatabase.getDatabase(context).trusteeAlertDao()
        val alert = dao.get(alertId) ?: return
        val next = AlertRules.afterSentReport(alert.alertStatus, success)
        val error = if (next == AlertStatus.FAILED) "Couldn't send. Check signal and airtime." else null
        dao.setStatus(alertId, next.name, alert.attempts, error, System.currentTimeMillis())
        if (next == AlertStatus.FAILED && AlertRules.shouldSend(next, alert.attempts)) {
            enqueue(context, alertId, AlertRules.retryDelayMs(alert.attempts))
        }
    }

    internal suspend fun onDeliveryResult(context: Context, alertId: String, delivered: Boolean) {
        val dao = AppDatabase.getDatabase(context).trusteeAlertDao()
        val alert = dao.get(alertId) ?: return
        val next = AlertRules.afterDeliveryReport(alert.alertStatus, delivered)
        if (next != alert.alertStatus) dao.setStatus(alertId, next.name, alert.attempts, null, System.currentTimeMillis())
    }
}

class AlertSendWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString(TrusteeAlerts.EXTRA_ALERT_ID) ?: return Result.failure()
        TrusteeAlerts.send(applicationContext, id)
        return Result.success()
    }
}

/** Sent / delivered reports from the phone's SMS service for trustee alerts. */
class AlertSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(TrusteeAlerts.EXTRA_ALERT_ID) ?: return
        val ok = resultCode == Activity.RESULT_OK
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (intent.action) {
                    TrusteeAlerts.ACTION_SENT -> TrusteeAlerts.onSentResult(context.applicationContext, id, ok)
                    TrusteeAlerts.ACTION_DELIVERED -> TrusteeAlerts.onDeliveryResult(context.applicationContext, id, ok)
                }
            } finally {
                pending.finish()
            }
        }
    }
}

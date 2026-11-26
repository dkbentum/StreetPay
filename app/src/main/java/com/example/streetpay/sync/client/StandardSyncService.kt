package com.example.streetpay.sync.client

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.streetpay.MainActivity
import com.example.streetpay.R
import com.example.streetpay.data.AppMode
import com.example.streetpay.data.AppPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the connection to the paired Server phone alive in Standard mode. Runs only while this
 * phone is paired; reconnects straight away when a network comes back.
 */
class StandardSyncService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var statusWatch: kotlinx.coroutines.Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground(buildNotification(StandardSyncManager.status.value))
        if (!shouldRun(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        StandardSyncManager.startClient(this)
        watchNetwork()
        if (statusWatch == null) statusWatch = scope.launch {
            StandardSyncManager.status.collect { status ->
                notificationManager().notify(NOTIFICATION_ID, buildNotification(status))
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        networkCallback?.let { runCatching { connectivity().unregisterNetworkCallback(it) } }
        networkCallback = null
        StandardSyncManager.stopClient()
        scope.cancel()
        super.onDestroy()
    }

    private fun watchNetwork() {
        if (networkCallback != null) return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                StandardSyncManager.reconnectNow()
            }
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        runCatching { connectivity().registerNetworkCallback(request, callback) }
            .onSuccess { networkCallback = callback }
    }

    private fun goForeground(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    private fun buildNotification(status: StandardSyncManager.Status): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager().createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Server connection", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val server = status.serverName ?: "the server phone"
        val text = when (status.state) {
            SyncState.CONNECTED -> "Connected to $server"
            SyncState.CONNECTING -> "Connecting to $server..."
            SyncState.REVOKED -> "Pairing with $server was removed"
            else -> "Waiting for $server"
        }
        val open = PendingIntent.getActivity(
            this, 2,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.streetpay_mark)
            .setContentTitle("StreetPay")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(open)
            .build()
    }

    private fun connectivity() = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private fun notificationManager() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    companion object {
        private const val CHANNEL_ID = "server_connection"
        private const val NOTIFICATION_ID = 2002

        fun shouldRun(context: Context): Boolean =
            AppPrefs.appMode(context) == AppMode.STANDARD &&
                StandardSyncManager.isPaired(context) &&
                StandardSyncManager.status.value.state != SyncState.REVOKED

        fun startIfNeeded(context: Context) {
            StandardSyncManager.refresh(context)
            if (shouldRun(context)) {
                ContextCompat.startForegroundService(context, Intent(context, StandardSyncService::class.java))
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, StandardSyncService::class.java))
        }
    }
}

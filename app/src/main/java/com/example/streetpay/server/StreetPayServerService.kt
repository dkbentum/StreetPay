package com.example.streetpay.server

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.streetpay.MainActivity
import com.example.streetpay.R
import com.example.streetpay.data.AppMode
import com.example.streetpay.data.AppPrefs
import com.example.streetpay.sync.server.ServerSyncHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Foreground service that keeps the LAN dashboard (StreetPayWebServer) alive in Server mode.
 * Holds a Wi-Fi lock and a partial wake lock so the phone keeps answering while the screen is off.
 */
class StreetPayServerService : Service() {

    data class State(
        val running: Boolean = false,
        val url: String? = null,
        val port: Int = AppPrefs.DEFAULT_SERVER_PORT,
        val error: String? = null
    )

    private var server: StreetPayWebServer? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP || AppPrefs.appMode(this) != AppMode.SERVER) {
            shutdown()
            return START_NOT_STICKY
        }

        val port = AppPrefs.serverPort(this)
        // Must call startForeground promptly after startForegroundService().
        goForeground(buildNotification(NetworkUtils.dashboardUrl(this, port), null))

        if (server?.port != port || server?.isAlive != true) {
            server?.stopServer()
            server = null
            try {
                server = StreetPayWebServer(this, port).also { it.startServer() }
                // Secure sync endpoint for the paired Standard phone (next port up).
                ServerSyncHost.start(this, port)
                acquireLocks()
                publish(State(running = true, url = NetworkUtils.dashboardUrl(this, port), port = port))
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start web server on port $port", e)
                val message = "Could not start on port $port: ${e.message ?: e.javaClass.simpleName}"
                publish(State(running = false, port = port, error = message))
            }
        } else {
            // Already running on the right port; refresh the URL (IP may have changed).
            publish(State(running = true, url = NetworkUtils.dashboardUrl(this, port), port = port))
        }

        val current = _state.value
        notificationManager().notify(NOTIFICATION_ID, buildNotification(current.url, current.error))
        return START_STICKY
    }

    override fun onDestroy() {
        ServerSyncHost.stop()
        server?.stopServer()
        server = null
        releaseLocks()
        publish(State(running = false, port = AppPrefs.serverPort(this)))
        super.onDestroy()
    }

    private fun shutdown() {
        ServerSyncHost.stop()
        server?.stopServer()
        server = null
        releaseLocks()
        publish(State(running = false, port = AppPrefs.serverPort(this)))
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun goForeground(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        if (wifiLock == null) {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifi.createWifiLock(mode, "StreetPay:Server").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StreetPay:Server").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        wifiLock?.takeIf { it.isHeld }?.release()
        wifiLock = null
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
    }

    private fun buildNotification(url: String?, error: String?): Notification {
        createChannel()
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = when {
            error != null -> error
            url != null -> "Dashboard: $url"
            else -> "Running. Connect the phone to Wi-Fi to get the dashboard address."
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.streetpay_mark)
            .setContentTitle("StreetPay server is running")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openApp)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Server status", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shows the web dashboard address while Server mode is on"
            }
            notificationManager().createNotificationChannel(channel)
        }
    }

    private fun notificationManager() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    companion object {
        private const val TAG = "StreetPayServerService"
        private const val CHANNEL_ID = "server_status"
        private const val NOTIFICATION_ID = 2001
        private const val ACTION_STOP = "com.example.streetpay.server.STOP"

        private val _state = MutableStateFlow(State())
        val state: StateFlow<State> = _state.asStateFlow()

        private fun publish(state: State) {
            _state.value = state
        }

        /** Starts the service, or restarts the web server if the port changed. */
        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, StreetPayServerService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, StreetPayServerService::class.java))
        }
    }
}

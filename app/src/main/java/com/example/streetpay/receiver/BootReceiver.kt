package com.example.streetpay.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.streetpay.MainActivity
import com.example.streetpay.data.AppMode
import com.example.streetpay.data.AppPrefs
import com.example.streetpay.mode.AppModeController

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != "android.intent.action.LOCKED_BOOT_COMPLETED"
        ) return

        val mode = AppPrefs.appMode(context)
        Log.d(TAG, "Boot completed. AppMode: $mode")

        // Starts the server service in Server mode; keeps the home alias in step with Kiosk mode.
        AppModeController.applyBackground(context, mode)

        if (mode == AppMode.KIOSK) {
            // StreetPay is the home app in Kiosk mode, so Android normally opens it by itself.
            // This launch is a fallback for older Android versions that still allow it.
            runCatching {
                context.startActivity(
                    Intent(context, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                )
            }.onFailure { Log.w(TAG, "Could not launch activity on boot", it) }
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}

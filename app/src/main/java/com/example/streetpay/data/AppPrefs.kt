package com.example.streetpay.data

import android.content.Context
import android.content.SharedPreferences

/** Keys and helpers for the plain (non-secret) app settings. */
object AppPrefs {
    const val NAME = "streetpay_settings"
    const val KEY_APP_MODE = "app_mode"
    const val KEY_SERVER_PORT = "server_port"
    const val DEFAULT_SERVER_PORT = 8080

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun appMode(context: Context): AppMode =
        AppMode.fromName(prefs(context).getString(KEY_APP_MODE, AppMode.STANDARD.name))

    fun serverPort(context: Context): Int =
        prefs(context).getInt(KEY_SERVER_PORT, DEFAULT_SERVER_PORT)

    /** Off (default): a TransPay screen covers the MTN dialog during USSD runs. On: show MTN's screens (for testing new steps). */
    const val KEY_SHOW_USSD = "show_ussd_screens"

    fun showUssdScreens(context: Context): Boolean = prefs(context).getBoolean(KEY_SHOW_USSD, false)

    fun setShowUssdScreens(context: Context, show: Boolean) = prefs(context).edit().putBoolean(KEY_SHOW_USSD, show).apply()

    fun isValidPort(port: Int): Boolean = port in 1024..65535
}

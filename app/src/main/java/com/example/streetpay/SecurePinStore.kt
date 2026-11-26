package com.example.streetpay

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

object SecurePinStore {
    private const val PREFS_NAME = "streetpay_secure_pin"
    private const val KEY_MOMO_PIN = "momo_pin"

    fun getPin(context: Context): String? =
        runCatching {
            prefs(context).getString(KEY_MOMO_PIN, null)?.takeIf { it.isNotBlank() }
        }.getOrNull()

    fun savePin(context: Context, pin: String) {
        require(pin.isNotBlank()) { "PIN cannot be blank." }
        prefs(context).edit()
            .putString(KEY_MOMO_PIN, pin)
            .apply()
    }

    fun clearPin(context: Context) {
        prefs(context).edit()
            .remove(KEY_MOMO_PIN)
            .apply()
    }

    private fun prefs(context: Context) =
        EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
}

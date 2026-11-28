package com.example.streetpay

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * The MoMo PIN, kept in EncryptedSharedPreferences (AES-256-GCM, key held by the Android Keystore,
 * not exportable). Excluded from backups. Never logged, shown, synced or stored anywhere else.
 */
object SecurePinStore {
    private const val PREFS_NAME = "streetpay_secure_pin"
    private const val KEY_MOMO_PIN = "momo_pin"

    fun getPin(context: Context): String? =
        runCatching {
            prefs(context).getString(KEY_MOMO_PIN, null)?.takeIf { it.isNotBlank() }
        }.getOrNull()

    /** MoMo PINs are 4 to 6 digits. */
    fun isValidFormat(pin: String) = pin.length in 4..6 && pin.all { it.isDigit() }

    fun savePin(context: Context, pin: String) {
        require(isValidFormat(pin)) { "PIN must be 4 to 6 digits." }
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

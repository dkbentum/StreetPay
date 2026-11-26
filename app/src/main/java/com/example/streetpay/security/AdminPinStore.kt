package com.example.streetpay.security

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Stores salted PBKDF2 hashes (never the PINs themselves) inside EncryptedSharedPreferences.
 *
 * - Admin PIN: protects leaving Kiosk/Server mode and opening admin options in Kiosk.
 * - Dashboard PIN: what people type into the web dashboard login page in Server mode.
 */
object AdminPinStore {
    private const val TAG = "AdminPinStore"
    private const val PREFS_NAME = "streetpay_admin_secure"
    private const val ITERATIONS = 20_000
    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16

    const val MIN_PIN_LENGTH = 4
    const val MAX_PIN_LENGTH = 8

    enum class Kind(val key: String) { ADMIN("admin_pin"), DASHBOARD("dashboard_pin") }

    fun isValidFormat(pin: String): Boolean =
        pin.length in MIN_PIN_LENGTH..MAX_PIN_LENGTH && pin.all { it.isDigit() }

    fun hasPin(context: Context, kind: Kind): Boolean =
        runCatching { prefs(context).contains(kind.key) }.getOrDefault(false)

    fun setPin(context: Context, kind: Kind, pin: String) {
        require(isValidFormat(pin)) { "PIN must be $MIN_PIN_LENGTH-$MAX_PIN_LENGTH digits." }
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val algorithm = bestAlgorithm()
        val hash = derive(pin, salt, algorithm)
        val encoded = listOf(algorithm, ITERATIONS.toString(), b64(salt), b64(hash)).joinToString("$")
        prefs(context).edit().putString(kind.key, encoded).apply()
    }

    fun verify(context: Context, kind: Kind, pin: String): Boolean {
        return try {
            val stored = prefs(context).getString(kind.key, null) ?: return false
            val parts = stored.split("$")
            if (parts.size != 4) return false
            val algorithm = parts[0]
            val iterations = parts[1].toInt()
            val salt = Base64.decode(parts[2], Base64.NO_WRAP)
            val expected = Base64.decode(parts[3], Base64.NO_WRAP)
            val actual = derive(pin, salt, algorithm, iterations)
            MessageDigest.isEqual(expected, actual)
        } catch (e: Exception) {
            Log.e(TAG, "PIN verification failed", e)
            false
        }
    }

    private fun derive(pin: String, salt: ByteArray, algorithm: String, iterations: Int = ITERATIONS): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance(algorithm).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    /** PBKDF2WithHmacSHA256 is available from API 26; older devices fall back to SHA1. */
    private fun bestAlgorithm(): String =
        runCatching { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256"); "PBKDF2WithHmacSHA256" }
            .getOrDefault("PBKDF2WithHmacSHA1")

    private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)

    @Volatile
    private var cached: SharedPreferences? = null

    private fun prefs(context: Context): SharedPreferences =
        cached ?: synchronized(this) {
            cached ?: EncryptedSharedPreferences.create(
                context.applicationContext,
                PREFS_NAME,
                MasterKey.Builder(context.applicationContext)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build(),
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            ).also { cached = it }
        }
}

package com.example.streetpay.ussd

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.example.streetpay.SecurePinStore
import com.example.streetpay.security.SecurePrefs
import com.example.streetpay.sync.SyncProtocol
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The MoMo PIN, encrypted with an Android Keystore AES-GCM key that only works right after a
 * fingerprint/face (or, on Android 11+, screen lock) check. Even TransPay can't read the PIN
 * without that check. The decrypted PIN lives only in memory for one balance check.
 */
object MoMoPinVault {
    private const val TAG = "MoMoPinVault"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "transpay_momo_pin_key"
    private const val PREFS = "streetpay_secure_pin"
    private const val KEY_PAYLOAD = "momo_pin_sealed"

    enum class Status { NOT_SAVED, READY, NEEDS_RESAVE, NO_LOCK_SET_UP }

    private val allowed: Int
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) BIOMETRIC_STRONG or DEVICE_CREDENTIAL else BIOMETRIC_STRONG

    fun canUseLock(context: Context): Boolean =
        BiometricManager.from(context).canAuthenticate(allowed) == BiometricManager.BIOMETRIC_SUCCESS

    fun status(context: Context): Status {
        if (!canUseLock(context)) return if (hasSaved(context)) Status.NEEDS_RESAVE else Status.NO_LOCK_SET_UP
        if (!hasSaved(context)) return Status.NOT_SAVED
        return try {
            decryptCipher(context) ?: return Status.NEEDS_RESAVE
            Status.READY
        } catch (e: KeyPermanentlyInvalidatedException) {
            Status.NEEDS_RESAVE
        } catch (e: Exception) {
            Status.READY // other init problems surface at unlock time
        }
    }

    fun hasSaved(context: Context) = prefs(context).contains(KEY_PAYLOAD)

    fun remove(context: Context) {
        prefs(context).edit().remove(KEY_PAYLOAD).apply()
        runCatching { keyStore().deleteEntry(ALIAS) }
        // Older build kept it unlocked in encrypted prefs; never leave that behind.
        SecurePinStore.clearPin(context)
    }

    /** Encrypts and saves [pin] after a fingerprint/screen-lock check. */
    fun save(activity: FragmentActivity, pin: CharArray, onResult: (ok: Boolean, message: String?) -> Unit) {
        if (!canUseLock(activity)) {
            onResult(false, "Set up a fingerprint or screen lock on this phone first.")
            return
        }
        val cipher = try {
            runCatching { keyStore().deleteEntry(ALIAS) }
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, createKey()) }
        } catch (e: Exception) {
            Log.w(TAG, "Key setup failed: ${e.javaClass.simpleName}")
            onResult(false, "This phone couldn't create a secure key.")
            return
        }
        prompt(activity, "Save MoMo PIN", "Confirm it's you to lock the PIN", cipher) { unlocked ->
            if (unlocked == null) { pin.fill('0'); onResult(false, null); return@prompt }
            try {
                val bytes = String(pin).toByteArray(Charsets.UTF_8)
                val sealed = PinSeal.encode(unlocked.iv, unlocked.doFinal(bytes))
                bytes.fill(0)
                prefs(activity).edit().putString(KEY_PAYLOAD, sealed).commit()
                SecurePinStore.clearPin(activity)
                onResult(true, null)
            } catch (e: Exception) {
                Log.w(TAG, "Encrypt failed: ${e.javaClass.simpleName}")
                onResult(false, "Couldn't save the PIN. Try again.")
            } finally {
                pin.fill('0')
            }
        }
    }

    /**
     * Fingerprint/screen-lock check, then hands the PIN to [use]. The caller must wipe the array
     * when done. [use] gets null if the person cancels or the PIN needs saving again.
     */
    fun unlock(activity: FragmentActivity, title: String, subtitle: String, use: (CharArray?, String?) -> Unit) {
        val cipher = try {
            decryptCipher(activity) ?: return use(null, "No MoMo PIN saved. Save it in Settings > Security.")
        } catch (e: KeyPermanentlyInvalidatedException) {
            return use(null, "Your fingerprints changed, so the saved MoMo PIN was locked away. Save it again in Settings > Security.")
        } catch (e: Exception) {
            Log.w(TAG, "Unlock setup failed: ${e.javaClass.simpleName}")
            return use(null, "Couldn't unlock the saved PIN. Save it again in Settings > Security.")
        }
        val sealed = PinSeal.decode(prefs(activity).getString(KEY_PAYLOAD, null)) ?: return use(null, "No MoMo PIN saved.")
        prompt(activity, title, subtitle, cipher) { unlocked ->
            if (unlocked == null) return@prompt use(null, null)
            try {
                val plain = unlocked.doFinal(sealed.second)
                val chars = String(plain, Charsets.UTF_8).toCharArray()
                plain.fill(0)
                use(chars, null)
            } catch (e: Exception) {
                Log.w(TAG, "Decrypt failed: ${e.javaClass.simpleName}")
                use(null, "Couldn't unlock the saved PIN. Save it again in Settings > Security.")
            }
        }
    }

    // ---------------- internals ----------------

    private fun prefs(context: Context) = SecurePrefs.get(context, PREFS)

    private fun keyStore() = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun createKey(): SecretKey {
        val builder = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Every use needs a fresh fingerprint/face or screen-lock check.
            builder.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(builder.build())
            generateKey()
        }
    }

    private fun decryptCipher(context: Context): Cipher? {
        val sealed = PinSeal.decode(prefs(context).getString(KEY_PAYLOAD, null)) ?: return null
        val key = keyStore().getKey(ALIAS, null) as? SecretKey ?: return null
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed.first))
        }
    }

    private fun prompt(activity: FragmentActivity, title: String, subtitle: String, cipher: Cipher, done: (Cipher?) -> Unit) {
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(allowed)
            .apply { if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) setNegativeButtonText("Cancel") }
            .build()
        val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                done(result.cryptoObject?.cipher)
            }
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = done(null)
        })
        prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
    }
}

/** Storage format for the sealed PIN: hex(iv) + ":" + hex(ciphertext). Pure, unit tested. */
object PinSeal {
    fun encode(iv: ByteArray, ciphertext: ByteArray) = SyncProtocol.hex(iv) + ":" + SyncProtocol.hex(ciphertext)

    fun decode(text: String?): Pair<ByteArray, ByteArray>? {
        val parts = text?.split(":") ?: return null
        if (parts.size != 2) return null
        val iv = SyncProtocol.unhex(parts[0]) ?: return null
        val ct = SyncProtocol.unhex(parts[1]) ?: return null
        if (iv.size != 12 || ct.size < 17) return null // GCM: 12-byte IV, at least 1 byte + 16-byte tag
        return iv to ct
    }
}

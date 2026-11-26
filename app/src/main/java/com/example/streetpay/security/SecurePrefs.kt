package com.example.streetpay.security

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.concurrent.ConcurrentHashMap

/** EncryptedSharedPreferences files, keys protected by the Android Keystore. Cached per file. */
object SecurePrefs {
    private val cache = ConcurrentHashMap<String, SharedPreferences>()

    fun get(context: Context, name: String): SharedPreferences =
        cache.getOrPut(name) {
            val app = context.applicationContext
            EncryptedSharedPreferences.create(
                app,
                name,
                MasterKey.Builder(app).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }
}

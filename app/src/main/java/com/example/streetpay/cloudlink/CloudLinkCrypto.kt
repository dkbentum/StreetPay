package com.example.streetpay.cloudlink

import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.io.encoding.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Crypto shared with the web app (WebCrypto): AES-256-GCM with a 12-byte IV and the 16-byte tag
 * appended, written as base64(iv || ciphertext+tag); HMAC-SHA256. Pure JVM so it's unit tested.
 *
 * Keys:
 *  - link key K (one per linked browser, from the QR code; Firebase never sees it)
 *  - data key D (one per Server phone; wrapped with each device's K; rotated when a device is removed)
 */
object CloudLinkCrypto {
    private val random = SecureRandom()
    // kotlin.io.encoding works on every Android version (java.util.Base64 needs API 26).
    private val std = Base64.Default
    private val url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

    fun newKey(): ByteArray = ByteArray(32).also { random.nextBytes(it) }

    fun newId(): String = hex(ByteArray(12).also { random.nextBytes(it) })

    fun encrypt(key: ByteArray, plain: ByteArray, aad: String? = null): String {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        aad?.let { cipher.updateAAD(it.toByteArray(Charsets.UTF_8)) }
        return std.encode(iv + cipher.doFinal(plain))
    }

    /** Null if the data was changed or the key is wrong. */
    fun decrypt(key: ByteArray, sealed: String, aad: String? = null): ByteArray? = try {
        val all = std.decode(sealed)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, all, 0, 12))
        aad?.let { cipher.updateAAD(it.toByteArray(Charsets.UTF_8)) }
        cipher.doFinal(all, 12, all.size - 12)
    } catch (e: Exception) {
        null
    }

    fun hmac(key: ByteArray, text: String): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(text.toByteArray(Charsets.UTF_8))

    /** What a browser proves it holds K with, bound to this link and its own Firebase user ID. */
    fun linkProof(linkKey: ByteArray, sid: String, uid: String): String = std.encode(hmac(linkKey, "link|$sid|$uid"))

    fun verifyProof(linkKey: ByteArray, sid: String, uid: String, proof: String): Boolean =
        MessageDigest.isEqual(linkProof(linkKey, sid, uid).toByteArray(), proof.toByteArray())

    /** Firestore document ID for a transaction: reveals nothing about it. */
    fun txDocId(dataKey: ByteArray, txKey: String): String = hex(hmac(dataKey, "tx|$txKey")).take(32)

    /** The data key wrapped for one device. */
    fun wrapDataKey(linkKey: ByteArray, dataKey: ByteArray, version: Int): String = encrypt(linkKey, dataKey, "datakey|$version")

    /** "SID.K" in the QR link (K base64url). */
    fun linkFragment(sid: String, linkKey: ByteArray): String = "$sid.${url.encode(linkKey)}"

    fun parseFragment(fragment: String): Pair<String, ByteArray>? {
        val (sid, k) = fragment.split('.').takeIf { it.size == 2 } ?: return null
        val key = runCatching { url.decode(k) }.getOrNull()?.takeIf { it.size == 32 } ?: return null
        return sid to key
    }

    fun b64(bytes: ByteArray): String = std.encode(bytes)
    fun unb64(text: String): ByteArray = std.decode(text)

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
}

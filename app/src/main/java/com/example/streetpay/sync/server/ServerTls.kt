package com.example.streetpay.sync.server

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.example.streetpay.sync.client.PinnedTls
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Calendar
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

/**
 * The Server phone's own TLS identity for the sync endpoint.
 *
 * An EC P-256 key pair is created once inside the Android Keystore (the private key never leaves
 * secure hardware/storage and can't be exported). The Keystore also issues a self-signed
 * certificate for it; its SHA-256 fingerprint goes into the pairing QR code so the Standard phone
 * can pin it.
 */
object ServerTls {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "streetpay_sync_tls"

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    @Synchronized
    fun certificate(): X509Certificate {
        val ks = keyStore()
        if (!ks.containsAlias(ALIAS)) generate()
        return keyStore().getCertificate(ALIAS) as X509Certificate
    }

    fun fingerprint(): String = PinnedTls.fingerprint(certificate())

    fun serverSocketFactory(): SSLServerSocketFactory {
        val cert = certificate()
        val key = keyStore().getKey(ALIAS, null) as PrivateKey
        val context = SSLContext.getInstance("TLS")
        context.init(arrayOf(SingleKeyManager(key, cert)), null, null)
        return context.serverSocketFactory
    }

    private fun generate() {
        val start = Date()
        val end = Calendar.getInstance().apply { add(Calendar.YEAR, 20) }.time
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(
                KeyProperties.DIGEST_NONE,
                KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384,
                KeyProperties.DIGEST_SHA512
            )
            .setCertificateSubject(X500Principal("CN=StreetPay Server"))
            .setCertificateSerialNumber(BigInteger.valueOf(System.currentTimeMillis()))
            .setCertificateNotBefore(start)
            .setCertificateNotAfter(end)
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE).apply {
            initialize(spec)
            generateKeyPair()
        }
    }

    /** Serves exactly one certificate/key, whatever the client asks for. */
    private class SingleKeyManager(
        private val key: PrivateKey,
        private val cert: X509Certificate
    ) : X509ExtendedKeyManager() {
        // Only offer the key for EC (ECDSA) handshakes, so the TLS stack picks matching cipher suites.
        private fun aliasFor(keyType: String?) = if (keyType == null || keyType.contains("EC")) ALIAS else null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = aliasFor(keyType)
        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = aliasFor(keyType)
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun getCertificateChain(alias: String?) = arrayOf(cert)
        override fun getPrivateKey(alias: String?) = key
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = null
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = null
    }
}

package com.example.streetpay.sync.client

import com.example.streetpay.sync.SyncProtocol
import okhttp3.OkHttpClient
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * TLS for talking to the paired Server phone. The server uses its own self-signed certificate,
 * so instead of the usual certificate authorities we trust exactly one certificate: the one whose
 * SHA-256 fingerprint was in the pairing QR code. Anything else is rejected, including on a
 * shared Wi-Fi where someone tries to impersonate the server.
 */
object PinnedTls {

    fun fingerprint(cert: X509Certificate): String =
        SyncProtocol.hex(MessageDigest.getInstance("SHA-256").digest(cert.encoded))

    class PinnedTrustManager(private val pinnedFingerprint: String) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("Client certificates are not used")
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: throw CertificateException("No server certificate")
            if (!fingerprint(leaf).equals(pinnedFingerprint, ignoreCase = true)) {
                throw CertificateException("Server certificate does not match the paired server")
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    /**
     * OkHttp client for the pinned server. The address is an IP that the self-signed certificate
     * can't name, so the hostname check instead re-confirms the pinned fingerprint.
     */
    fun client(pinnedFingerprint: String, readTimeoutSeconds: Long = 30): OkHttpClient {
        val trustManager = PinnedTrustManager(pinnedFingerprint)
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }
        return OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, trustManager)
            .hostnameVerifier { _, session ->
                val leaf = runCatching { session.peerCertificates.firstOrNull() as? X509Certificate }.getOrNull()
                leaf != null && fingerprint(leaf).equals(pinnedFingerprint, ignoreCase = true)
            }
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }
}

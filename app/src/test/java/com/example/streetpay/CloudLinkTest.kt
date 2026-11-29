package com.example.streetpay

import com.example.streetpay.cloudlink.CloudLinkCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudLinkTest {
    private val key = ByteArray(32) { 7 }

    // Vectors made by the browser's WebCrypto (Node), so the phone and the web app must agree.
    @Test
    fun decryptsWhatTheBrowserEncrypted() {
        val sealed = "AwMDAwMDAwMDAwMDXtzNYjdNfHhYCwwaonWCN6qUL2uAIR0PPP8L8/lQxA=="
        assertEquals("""{"name":"KOFI"}""", String(CloudLinkCrypto.decrypt(key, sealed, "tx|v1")!!))
        assertNull(CloudLinkCrypto.decrypt(key, sealed, "tx|v2"))          // wrong version label
        assertNull(CloudLinkCrypto.decrypt(ByteArray(32), sealed, "tx|v1")) // wrong key
    }

    @Test
    fun proofMatchesTheBrowser() {
        assertEquals("cCu2hz+ZItazm1lhqQcHqn9iZgjnp3anVVSndPRBmX0=", CloudLinkCrypto.linkProof(key, "abc123", "uid42"))
        assertTrue(CloudLinkCrypto.verifyProof(key, "abc123", "uid42", "cCu2hz+ZItazm1lhqQcHqn9iZgjnp3anVVSndPRBmX0="))
        assertFalse(CloudLinkCrypto.verifyProof(key, "abc123", "someoneElse", "cCu2hz+ZItazm1lhqQcHqn9iZgjnp3anVVSndPRBmX0="))
    }

    @Test
    fun qrFragmentRoundTrip() {
        val frag = CloudLinkCrypto.linkFragment("abc123", key)
        assertEquals("abc123.BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwc", frag) // base64url, no padding: what the web app parses
        val (sid, k) = CloudLinkCrypto.parseFragment(frag)!!
        assertEquals("abc123", sid)
        assertArrayEquals(key, k)
        assertNull(CloudLinkCrypto.parseFragment("abc123.short"))
    }

    @Test
    fun encryptRoundTripAndFreshIv() {
        val a = CloudLinkCrypto.encrypt(key, "x".toByteArray(), "datakey|1")
        val b = CloudLinkCrypto.encrypt(key, "x".toByteArray(), "datakey|1")
        assertNotEquals(a, b)
        assertEquals("x", String(CloudLinkCrypto.decrypt(key, a, "datakey|1")!!))
        assertNull(CloudLinkCrypto.decrypt(key, a.dropLast(4) + "AAA=", "datakey|1")) // tampered
    }

    @Test
    fun docIdsHideTheTransaction() {
        val id = CloudLinkCrypto.txDocId(key, "MTN:83782557326")
        assertEquals(32, id.length)
        assertFalse(id.contains("83782557326"))
        assertEquals(id, CloudLinkCrypto.txDocId(key, "MTN:83782557326"))
        assertNotEquals(id, CloudLinkCrypto.txDocId(ByteArray(32), "MTN:83782557326")) // changes with the key
    }
}

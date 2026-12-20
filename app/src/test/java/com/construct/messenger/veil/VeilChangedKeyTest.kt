package com.construct.messenger.veil

import android.app.Application
import com.construct.messenger.data.local.KeystoreManager
import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.protobuf.ByteString
import java.io.IOException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLHandshakeException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import shared.proto.services.v1.VeilServiceOuterClass.EntryPoint
import shared.proto.services.v1.VeilServiceOuterClass.IssueVeilCapabilityResponse

/**
 * A front whose operator changed its TLS key (todo 319): met on 2026-12-20, when a front rebuilt
 * after its server died came back with a new key and everyone who knew it refused that key, signed
 * or not. The canon: iOS `VeilChangedKeyTests`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class VeilChangedKeyTest {
    private val signer = Ed25519Sign(ByteArray(32) { 1 })
    private val key = VeilConfigLinkTest.TEST_KEY
    private val now = VeilConfigLinkTest.NOW
    private val capability = Base64.getDecoder().decode(
        VeilConfigLink.parseAndVerify(VeilConfigLink.blobOf(VeilConfigLinkTest.LINK)!!, key, now).capabilityB64,
    )
    private val address = "front.example:443"
    private val old = "ab".repeat(32)
    private val new = "cd".repeat(32)

    private var stored: String? = null
    private val keystore = mock<KeystoreManager>().also { k ->
        whenever(k.veilLearnedFronts()).doAnswer { stored }
        whenever(k.saveVeilLearnedFronts(any())).doAnswer { stored = it.getArgument(0); Unit }
    }
    private val fronts = VeilFrontStore(keystore)
    private val issue = VeilTicketIssue(mock(), fronts, keystore, mock(), mock(), mock())
    private val held get() = fronts.entry(address)!!

    @Before
    fun aFrontIsHeld() {
        fronts.save(address, "", old, nowMs = 7)
    }

    /** The answer to an ask by this front, naming it under [spki]. */
    private fun answer(spki: String, signed: Boolean = true, ticket: ByteArray = capability): IssueVeilCapabilityResponse {
        val exp = now + 3600
        val sni = "front.example"
        val tuple = VeilConfigLink.canonical(JSONObject().put("exp", exp).put("relay", address).put("sni", sni).put("spki", spki))!!
        return IssueVeilCapabilityResponse.newBuilder()
            .setRelayAddress(address).setSni(sni).setSpki(spki).setNotAfter(exp)
            .setSignature(if (signed) "ed25519:" + Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign(tuple.toByteArray())) else "")
            .setCapability(ByteString.copyFrom(ticket)).setCapabilityVersion(1)
            .build()
    }

    private fun keep(response: IssueVeilCapabilityResponse) = issue.keep(address, response, veilPk = null, keyHex = key, nowSeconds = now)

    /** Mutation: take every front as disputed — the server moves any of them by signing over it. */
    @Test
    fun `a signature alone does not move a front`() {
        assertEquals(emptyList<String>(), keep(answer(new)))
        assertEquals(old, held.spki)
        verify(keystore, never()).saveVeilCapability(any(), any(), any())
    }

    /** Mutations: never take it as disputed; pin it as learned now; do not save the new pin. */
    @Test
    fun `a front met under another key is learned again`() {
        fronts.met(held.relay, itsKey = false)
        assertEquals(listOf(address), keep(answer(new)))
        assertEquals(new, held.spki)
        assertEquals("an old front does not become the newest", 7, held.learnedAtMs)
        assertFalse(fronts.isDisputed(held))
        assertEquals("and the new pin stands like any other", emptyList<String>(), keep(answer(old)))
    }

    /** The same offer as one of the spare fronts that come with another front's answer. */
    @Test
    fun `it is learned from another front's answer too`() {
        fronts.save("other.example:443", "", "ef".repeat(32), nowMs = 9)
        fronts.met(held.relay, itsKey = false)
        val offer = answer(new)
        val response = IssueVeilCapabilityResponse.newBuilder()
            .setCapability(ByteString.copyFrom(capability)).setCapabilityVersion(1)
            .addAlternates(
                EntryPoint.newBuilder()
                    .setRelayAddress(address).setSni(offer.sni).setSpki(new).setNotAfter(offer.notAfter)
                    .setSignature(offer.signature).setCapability(offer.capability).setCapabilityVersion(1),
            ).build()
        val kept = issue.keep("other.example:443", response, veilPk = null, keyHex = key, nowSeconds = now)
        assertEquals(listOf(address, "other.example:443"), kept)
        assertEquals(new, held.spki)
    }

    @Test
    fun `an unsigned key or a forged ticket leaves the old pin`() {
        fronts.met(held.relay, itsKey = false)
        assertEquals(emptyList<String>(), keep(answer(new, signed = false)))
        assertEquals(emptyList<String>(), keep(answer(new, ticket = byteArrayOf(1, 2, 3))))
        assertEquals(old, held.spki)
        assertTrue(fronts.isDisputed(held))
    }

    /** The server repeating the held pin proves nothing about who answers at the address. */
    @Test
    fun `only a handshake settles the dispute`() {
        fronts.met(held.relay, itsKey = false)
        assertEquals(listOf(address), keep(answer(old)))
        assertTrue(fronts.isDisputed(held))
        fronts.met(held.relay, itsKey = true)
        assertFalse(fronts.isDisputed(held))
    }

    /** Mutation: keep only the address of a disputed front. */
    @Test
    fun `a dial begun with the old pin does not dispute the new one`() {
        val before = held.relay
        fronts.met(before, itsKey = false)
        keep(answer(new))
        fronts.met(before, itsKey = false)
        assertFalse(fronts.isDisputed(held))
    }

    /** Mutations: do not say what was met; throw a plain CertificateException. */
    @Test
    fun `the dial says which key it met`() {
        val leaf = mock<X509Certificate>()
        whenever(leaf.encoded).thenReturn(Base64.getDecoder().decode(CERTIFICATE))
        val met = mutableListOf<Boolean>()

        SpkiPinTrustManager(ITS_PIN.uppercase()) { met += it }.checkServerTrusted(arrayOf(leaf), "ECDSA")
        val refused = assertThrows(AnotherKeyException::class.java) {
            SpkiPinTrustManager(old) { met += it }.checkServerTrusted(arrayOf(leaf), "ECDSA")
        }

        assertEquals("$refused", true, ITS_PIN in refused.message!!)
        whenever(leaf.encoded).thenReturn(byteArrayOf(1, 2, 3))
        assertThrows(AnotherKeyException::class.java) {
            SpkiPinTrustManager(ITS_PIN) { met += it }.checkServerTrusted(arrayOf(leaf), "ECDSA")
        }

        assertEquals(listOf(true, false, false), met)
        // As Conscrypt hands it over.
        assertNotNull(AnotherKeyException.behind(SSLHandshakeException("handshake").apply { initCause(refused) }))
        assertNull(AnotherKeyException.behind(SSLHandshakeException("handshake").apply { initCause(IOException("reset")) }))
    }

    private companion object {
        /** `openssl req -x509` with a P-256 key, and `openssl x509 -pubkey | openssl pkey -pubin -outform der | shasum -a 256`. */
        const val CERTIFICATE = "MIIBYDCCAQagAwIBAgIUapTSxgO6HKFbEPjZgRtTNW6NcTcwCgYIKoZIzj0EAwIwFTETMBEGA1UEAwwKZnJvbnQudGVzdDAgFw0yNjEyMjAxMT" +
            "M0MzRaGA8yMTI2MTEyNjExMzQzNFowFTETMBEGA1UEAwwKZnJvbnQudGVzdDBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABHSosuHT1IUpUsc+" +
            "EUlmLF9TJew2rv+aEoZ1Gl6xhD7FvJG9m4kVoUMXOJfC2/eyhZFgsZHDZn/faPAIlb4kGtWjMjAwMB0GA1UdDgQWBBR6jIb6qwhLYgl8dE/ewB" +
            "0j/ZIvvTAPBgNVHRMBAf8EBTADAQH/MAoGCCqGSM49BAMCA0gAMEUCIEiExVWF3zihGB1LEJ3dNeXnITupAOLqa8+YVaBzessZAiEArzBMW74R" +
            "arOx/iyQyQ+9i+8IobJzorei+ZQlZK+k4j0="
        const val ITS_PIN = "d1d0396bee80b96599073d6dba618b1d9c8ba5563b17eee0165fb92e921a7a8c"
    }
}

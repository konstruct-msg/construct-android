package com.construct.messenger.stealth

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.local.FakeSessionBlobStore
import java.util.Base64
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import shared.proto.core.v1.EnvelopeOuterClass.SealedInner
import uniffi.construct_core.deriveDeviceId
import uniffi.construct_core.generateEphemeralKeypair

/**
 * What a sealed envelope pays with (construct-docs todo 378, B2): the core decides, this builds it.
 * **Canon:** iOS `StealthSenderService+Send`, construct-client `orchestrator_task::pay`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SealedInnerPaymentTest {

    private val crypto: CryptoManager = mock()
    private val serverKeys: ServerKeysProvider = mock()
    private val intake: IntakeCredentials = mock()
    private val blindTokens: BlindTokenService = mock()
    private val store = FakeSessionBlobStore()
    private val wallet = TokenWalletService(store) {
        val b64 = Base64.getEncoder()
        (1..3).joinToString(",", "[", "]") { n ->
            """{"n":"${b64.encodeToString(ByteArray(32) { n.toByte() })}","t":"${b64.encodeToString(ByteArray(32) { 7 })}"}"""
        }
    }
    private val service = StealthSenderService(
        context = ApplicationProvider.getApplicationContext(),
        grpcClient = mock(),
        cryptoManager = crypto,
        serverKeys = serverKeys,
        wallet = wallet,
        blindTokens = blindTokens,
        units = SpendUnits(),
        addressBook = mock(),
        intake = intake,
        peerDevices = mock(),
        authSession = mock(),
    )

    private val peer = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"

    private suspend fun build(afterRefusal: Boolean = false, unit: String? = null): SealedInner {
        whenever(crypto.deriveDeviceIdFromIdentity(any())).thenAnswer { deriveDeviceId(it.arguments[0] as ByteArray) }
        whenever(blindTokens.ensureTokenAvailable(any())).thenReturn(true)
        return SealedInner.parseFrom(
            service.buildSealedInner(
                recipientUserId = peer,
                recipientIdentityKey = ByteArray(32) { 3 },
                encryptedPayload = byteArrayOf(1),
                contentType = SealedEnvelopeType.GENERIC,
                afterPaymentRefusal = afterRefusal,
                sessionEnvelope = byteArrayOf(9),
                spendUnit = unit,
            ),
        )
    }

    /**
     * One token for the frames of one message, every frame naming the unit. Mutations that redden
     * it: the unit not marked paid; a covered frame paying again; the spend id left off.
     */
    @Test
    fun `the frames of a message pay one token`() = runTest {
        whenever(serverKeys.tokenEncryptionKey()).thenReturn(generateEphemeralKeypair().publicKey)

        val first = build(unit = "m1")
        val second = build(unit = "m1")

        assertFalse(first.tokenBytes.isEmpty)
        assertEquals(32, first.tokenSpendId.size())
        assertTrue("covered", second.tokenBytes.isEmpty && second.tokenNonce.isEmpty)
        assertEquals(first.tokenSpendId, second.tokenSpendId)
        assertEquals(2u, wallet.balance())
    }

    /**
     * No server key, no token: it is not sent in the clear, and the wallet keeps it. Mutation that
     * reddens it: the earlier plaintext fallback.
     */
    @Test
    fun `a token that cannot be sealed stays in the wallet`() = runTest {
        whenever(serverKeys.tokenEncryptionKey()).thenReturn(null)

        val inner = build()

        assertTrue(inner.tokenBytes.isEmpty && inner.tokenNonce.isEmpty)
        assertEquals(3u, wallet.balance())
    }

    /**
     * A credential pays alone; after a refusal the envelope pays a token and the credential is
     * suspended only if it was offered. Mutations that redden it: a token beside a credential;
     * the credential offered again; a refused token suspending a credential never offered.
     */
    @Test
    fun `a refused credential is suspended, a refused token suspends nothing`() = runTest {
        whenever(serverKeys.tokenEncryptionKey()).thenReturn(generateEphemeralKeypair().publicKey)
        whenever(intake.sealedTag(eq(peer), any())).thenReturn(ByteArray(48) { 1 })

        val vouched = build()
        assertFalse(vouched.intakeTagSealed.isEmpty)
        assertTrue(vouched.tokenBytes.isEmpty)

        val paid = build(afterRefusal = true)
        assertTrue(paid.intakeTagSealed.isEmpty)
        assertFalse(paid.tokenBytes.isEmpty)
        verify(intake).noteRejected(eq(peer), any())

        whenever(intake.sealedTag(eq(peer), any())).thenReturn(null)
        build(afterRefusal = true)
        verify(intake, org.mockito.kotlin.times(1)).noteRejected(eq(peer), any())
    }

    @Test
    fun `an envelope with no unit names none`() = runTest {
        whenever(serverKeys.tokenEncryptionKey()).thenReturn(generateEphemeralKeypair().publicKey)
        val inner = build()
        assertTrue(inner.tokenSpendId.isEmpty)
        assertFalse(inner.tokenBytes.isEmpty)
        verify(intake, never()).noteRejected(anyOrNull(), any())
    }
}

package com.construct.messenger.domain.usecase

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.crypto.KyberPrekeyService
import com.construct.messenger.crypto.ServerTrust
import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.security.CoreTestDevice
import com.construct.messenger.security.TestCertificateServer
import com.google.protobuf.ByteString
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import shared.proto.core.v1.EnvelopeOuterClass.SealedInner
import shared.proto.services.v1.KeyServiceGrpcKt.KeyServiceCoroutineStub
import shared.proto.services.v1.KeyServiceOuterClass.RotateSignedPreKeyRequest
import uniffi.construct_core.CfeIncomingEvent
import uniffi.construct_core.CryptoException
import uniffi.construct_core.EnvelopeFacts
import uniffi.construct_core.LocalStore
import uniffi.construct_core.OpenedSealed
import uniffi.construct_core.knstEncodeChunks

/**
 * A signed-prekey rotation the server did not take puts the old key back and touches nothing else.
 * It used to build a new core from the saved keys alone: no store, so every message that came was
 * put off until the app was started again; no sessions; no classic one-time keys. Any network
 * failure on the week's rotation did it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RefusedRotationKeepsTheCoreTest {
    private val server = TestCertificateServer()
    private val mine = CoreTestDevice.create()
    private val peer = CoreTestDevice.create()
    private val store = LocalStore.inMemory(ByteArray(32) { 1 })
    private val keystore: KeystoreManager = mock()
    private val keyStub: KeyServiceCoroutineStub = mock()

    /** As `MessagingRuntime.start` leaves it, with a session and one-time keys. */
    private val crypto = CryptoManager().apply {
        mine.openSessionFrom(peer, server)
        loadOrCreate(mine.core.exportPrivateKeys())
        setLocalUserId(CoreTestDevice.ACCOUNT)
        keepOpenedIn(store)
        importOrchestratorState(mine.core.exportOrchestratorState())
        importSessionBytes(peer.id, mine.core.exportSession(peer.id))
        generateOneTimePrekeys(3)
    }

    private suspend fun rotationTheServerDidNotTake(): RotateSignedPreKeyRequest {
        val saved = crypto.exportPrivateKeys()
        whenever(keystore.getDeviceId()).thenReturn(mine.id)
        whenever(keystore.getPrivateKeys()).thenReturn(saved)
        val grpc: GrpcClient = mock<GrpcClient>().also { whenever(it.key).thenReturn(keyStub) }
        whenever(keyStub.rotateSignedPreKey(any(), any())).thenThrow(io.grpc.Status.UNAVAILABLE.asRuntimeException())
        val kyber: KyberPrekeyService = mock<KyberPrekeyService>().also {
            whenever(it.isHybridIdentityPublished(any())).thenReturn(true)
            whenever(it.persist()).thenReturn(true)
        }
        RotateSignedPreKeyUseCase(ApplicationProvider.getApplicationContext(), crypto, grpc, keystore, kyber).rotateIfNeeded()
        val sent = argumentCaptor<RotateSignedPreKeyRequest>()
        verify(keyStub).rotateSignedPreKey(sent.capture(), any())
        return sent.firstValue
    }

    private fun deliver(id: String) {
        val frame = knstEncodeChunks("hi".toByteArray(), 1u, "8a1b2c3d-0000-4000-8000-000000000001")!!.single()
        crypto.handleEvent(
            CfeIncomingEvent.MessageReceived(
                messageId = id,
                from = peer.id,
                data = peer.core.encryptToWire(mine.id, frame),
                senderCertificate = server.certificate(peer),
                envelopeSession = null,
                envelope = EnvelopeFacts(accountId = CoreTestDevice.ACCOUNT, sentAt = 1, orderKey = "", ownCopy = false),
            ),
        )
    }

    /** Mutations: do not give the new core the store; do not carry the sessions; keep the new key. */
    @Test
    fun aMessageIsReadAfterIt() = runTest {
        val spk = crypto.currentSignedPrekeyPublic()
        rotationTheServerDidNotTake()

        assertArrayEquals("the key the server still serves", spk, crypto.currentSignedPrekeyPublic())
        assertEquals(listOf(peer.id), crypto.getAllSessionContactIds())
        deliver("env-1")
        assertTrue("read, and kept in the store", store.isProcessed("env-1"))
    }

    /**
     * What it cost on a phone, 2026-12-18: three envelopes named no pair the core knew, and each was
     * held once and then dropped. Mutation: carry neither the state nor the sessions (either
     * brings the pairs).
     */
    @Test
    fun aSealedEnvelopeOpensAfterIt() = runTest {
        rotationTheServerDidNotTake()
        val wire = peer.core.encryptToWire(mine.id, "hi".toByteArray())
        val sealed = SealedInner.newBuilder()
            .setSessionEnvelope(ByteString.copyFrom(peer.core.sealEnvelope(mine.id, wire)!!))
            .build().toByteArray()
        val opened = crypto.openSealed(sealed, ServerTrust(listOf(server.verifyingKey), emptyList()))
        assertEquals(peer.id, (opened as OpenedSealed.SessionEnvelope).writerDevice)
    }

    /** Mutation: do not carry the one-time keys. */
    @Test
    fun theOneTimeKeysAreStillHere() = runTest {
        // In no fixed order, after a header with a checksum.
        val before = crypto.exportOneTimePrekeys().drop(16).sorted()
        rotationTheServerDidNotTake()
        assertEquals(before, crypto.exportOneTimePrekeys().drop(16).sorted())
    }

    /** Pins, prekey epochs, the envelope book. Mutation: do not carry the state. */
    @Test
    fun whatTheCoreKnowsOfOthersIsStillHere() = runTest {
        val before = crypto.exportOrchestratorState().drop(16).sorted()
        rotationTheServerDidNotTake()
        assertEquals(before, crypto.exportOrchestratorState().drop(16).sorted())
    }

    /** Mutation: put the new core in place before it is whole. */
    @Test
    fun keysThatCannotBePutBackLeaveTheRunningCore() {
        assertThrows(CryptoException::class.java) { crypto.revertPrivateKeys(ByteArray(40)) }
        assertEquals(listOf(peer.id), crypto.getAllSessionContactIds())
        deliver("env-2")
        assertTrue(store.isProcessed("env-2"))
    }

    /** The pending Kyber key is what the next attempt sends again. Mutation: do not carry the Kyber store. */
    @Test
    fun thePendingKyberKeyIsKept() = runTest {
        val sent = rotationTheServerDidNotTake().newKyberSignedPreKey.publicKey.toByteArray()
        assertArrayEquals(sent, crypto.beginKyberSpkRotation().publicKey)
    }
}

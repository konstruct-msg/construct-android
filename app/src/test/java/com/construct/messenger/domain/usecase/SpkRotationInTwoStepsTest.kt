package com.construct.messenger.domain.usecase

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.crypto.KyberPrekeyService
import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.security.CoreTestDevice
import com.construct.messenger.security.TestCertificateServer
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import shared.proto.services.v1.KeyServiceGrpcKt.KeyServiceCoroutineStub
import shared.proto.services.v1.KeyServiceOuterClass.RotateSignedPreKeyRequest
import shared.proto.services.v1.KeyServiceOuterClass.RotateSignedPreKeyResponse
import uniffi.construct_core.CfeIncomingEvent
import uniffi.construct_core.EnvelopeFacts
import uniffi.construct_core.LocalStore
import uniffi.construct_core.OrchestratorCore
import uniffi.construct_core.createOrchestratorCoreFromKeys
import uniffi.construct_core.knstEncodeChunks

/**
 * The weekly change of both signed prekeys: saved, then sent, then confirmed, with nothing to undo
 * when the server did not answer (vault todo 449). Until 2026-12-22 a request that failed put the
 * saved keys back under the core; on a tester's phone nothing was read for five hours after one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SpkRotationInTwoStepsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val server = TestCertificateServer()
    private val mine = CoreTestDevice.create()
    private val peer = CoreTestDevice.create()
    private val store = LocalStore.inMemory(ByteArray(32) { 1 })

    /** What is on the disk, and what was there when each request left. */
    private var savedKeys: ByteArray? = null
    private var savedKyber: ByteArray? = null
    private var diskWorks = true
    private val sent = mutableListOf<Sent>()

    private class Sent(val request: RotateSignedPreKeyRequest, val keys: ByteArray?, val kyber: ByteArray?)

    private val keystore: KeystoreManager = mock<KeystoreManager>().also {
        whenever(it.getDeviceId()).thenReturn(mine.id)
        whenever(it.savePrivateKeys(any())).thenAnswer { call -> diskWorks.also { ok -> if (ok) savedKeys = call.getArgument(0) } }
        whenever(it.saveKyberPrekeys(any())).thenAnswer { call -> diskWorks.also { ok -> if (ok) savedKyber = call.getArgument(0) } }
    }

    /** What the server does with a request; the default takes it. */
    private var answer: () -> RotateSignedPreKeyResponse = { RotateSignedPreKeyResponse.newBuilder().setSuccess(true).build() }
    private val keyStub: KeyServiceCoroutineStub = mock {
        onBlocking { rotateSignedPreKey(any(), any()) } doSuspendableAnswer { call ->
            sent += Sent(call.getArgument(0), savedKeys, savedKyber)
            answer()
        }
    }

    /** As `MessagingRuntime.start` leaves it, with a session. */
    private val crypto = CryptoManager().apply {
        mine.openSessionFrom(peer, server)
        loadOrCreate(mine.core.exportPrivateKeys())
        setLocalUserId(CoreTestDevice.ACCOUNT, savedKyberPrekeys = mine.core.exportKyberPrekeys())
        keepOpenedIn(store)
        importOrchestratorState(mine.core.exportOrchestratorState())
        importSessionBytes(peer.id, mine.core.exportSession(peer.id))
    }
    private val grpc: GrpcClient = mock<GrpcClient>().also { whenever(it.key).thenReturn(keyStub) }
    private val kyber = KyberPrekeyService(context, crypto, keystore, grpc)
    private val useCase = RotateSignedPreKeyUseCase(context, crypto, grpc, keystore, kyber)

    @Before
    fun hybridIdentityIsPublished() = kyber.recordPublished(mine.id, 1u)

    private fun unanswered(): Nothing = throw io.grpc.Status.UNAVAILABLE.asRuntimeException()

    /** The device started again from what was on the disk when [sent] left. */
    private fun restarted(sent: Sent): OrchestratorCore =
        createOrchestratorCoreFromKeys(sent.keys!!, mine.id).apply { importKyberPrekeys(sent.kyber!!) }

    /** The bundle of a server that took [request]. */
    private fun served(request: RotateSignedPreKeyRequest) = mine.pqxdhBundle().copy(
        signedPrekeyPublic = request.newSignedPreKey.publicKey.toByteArray(),
        signature = request.newSignedPreKey.signature.toByteArray(),
        kyberPreKeyPublic = request.newKyberSignedPreKey.publicKey.toByteArray(),
        kyberPreKeyId = request.newKyberSignedPreKey.keyId.toUInt(),
        kyberPreKeyCreatedAt = request.newKyberSignedPreKey.createdAt.toULong(),
        kyberPreKeySignature = request.newKyberSignedPreKey.signature.toByteArray(),
        kyberPreKeyHybridSignature = request.kyberSignedPreKeyHybridSignature.toByteArray(),
    )

    /** The server took the keys, the answer was lost, and the app was closed. Mutation: send before saving. */
    @Test
    fun aFirstMessageOpensAfterALostAnswerAndARestart() = runTest {
        answer = ::unanswered
        useCase.rotateIfNeeded()

        val newcomer = CoreTestDevice.create()
        newcomer.core.reopenSession(mine.id, served(sent.single().request))
        val first = newcomer.core.encryptToWire(mine.id, "first".toByteArray())
        val core = restarted(sent.single())
        core.setTrustedServerKeys(listOf(server.verifyingKey))
        assertNotNull(core.initReceivingSessionFromWirePayload(server.certificate(newcomer), first))
        assertEquals(listOf(newcomer.id), core.getAllSessionContactIds())
    }

    /** No answer: the core goes on with its sessions, its store and the key the server still serves. */
    @Test
    fun messagesAreReadAfterALostAnswer() = runTest {
        val spk = crypto.currentSignedPrekeyPublic()
        answer = ::unanswered
        useCase.rotateIfNeeded()

        assertArrayEquals(spk, crypto.currentSignedPrekeyPublic())
        val frame = knstEncodeChunks("hi".toByteArray(), 1u, "8a1b2c3d-0000-4000-8000-000000000001")!!.single()
        crypto.handleEvent(
            CfeIncomingEvent.MessageReceived(
                messageId = "env-1",
                from = peer.id,
                data = peer.core.encryptToWire(mine.id, frame),
                senderCertificate = server.certificate(peer),
                envelopeSession = null,
                envelope = EnvelopeFacts(accountId = CoreTestDevice.ACCOUNT, sentAt = 1, orderKey = "", ownCopy = false),
            ),
        )
        assertTrue("read, and kept in the store", store.isProcessed("env-1"))
    }

    /** Mutations: record the rotation as done on a failure; roll the Kyber key back on any failure. */
    @Test
    fun theNextAttemptSendsTheSameKeysAndConfirmsThem() = runTest {
        answer = ::unanswered
        useCase.rotateIfNeeded()
        answer = { RotateSignedPreKeyResponse.newBuilder().setSuccess(true).build() }
        useCase.rotateIfNeeded()

        val (first, second) = sent.map { it.request }
        assertEquals(first.newSignedPreKey, second.newSignedPreKey)
        assertEquals(first.newKyberSignedPreKey.publicKey, second.newKyberSignedPreKey.publicKey)
        assertArrayEquals(first.newSignedPreKey.publicKey.toByteArray(), crypto.currentSignedPrekeyPublic())
        assertEquals(first.newKyberSignedPreKey.keyId.toUInt(), crypto.currentKyberSpkUpload()!!.keyId)
        // Both halves of what is on the disk now are confirmed.
        val core = createOrchestratorCoreFromKeys(savedKeys!!, mine.id).apply { importKyberPrekeys(savedKyber!!) }
        assertArrayEquals(crypto.currentSignedPrekeyPublic(), core.getRegistrationBundleFields().signedPrekeyPublic)
        assertEquals(crypto.currentKyberSpkUpload()!!.keyId, core.currentKyberSpkUpload()!!.keyId)

        useCase.rotateIfNeeded()
        assertEquals("done for the week", 2, sent.size)
    }

    /** Mutation: do not look at what the save answered. */
    @Test
    fun keysThatWereNotSavedAreNotSent() = runTest {
        diskWorks = false
        useCase.rotateIfNeeded()
        assertTrue(sent.isEmpty())
    }

    /** Confirmed but not saved is not done: the next attempt is due. Mutation: the same, after the answer. */
    @Test
    fun aRotationThatWasNotSavedIsNotDone() = runTest {
        answer = {
            diskWorks = false
            RotateSignedPreKeyResponse.newBuilder().setSuccess(true).build()
        }
        useCase.rotateIfNeeded()
        diskWorks = true
        useCase.rotateIfNeeded()
        assertEquals(2, sent.size)
    }

    /** The server refused the Kyber key itself: a new one next time, the classic one stays. */
    @Test
    fun aRefusedKyberKeyIsReplacedAlone() = runTest {
        answer = { throw io.grpc.Status.INTERNAL.withDescription("Kyber SPK rotation failed: too old").asRuntimeException() }
        useCase.rotateIfNeeded()
        useCase.rotateIfNeeded()

        val (first, second) = sent.map { it.request }
        assertEquals(first.newSignedPreKey, second.newSignedPreKey)
        assertFalse(first.newKyberSignedPreKey.publicKey == second.newKyberSignedPreKey.publicKey)
    }
}

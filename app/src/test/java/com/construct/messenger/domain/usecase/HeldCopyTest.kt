package com.construct.messenger.domain.usecase

import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.api.MessagingService
import com.construct.messenger.data.local.CoreHeldCopyStore
import com.construct.messenger.data.local.CoreServerMessageIdStore
import com.construct.messenger.data.local.FakeChatStore
import com.construct.messenger.data.local.FakeContactStore
import com.construct.messenger.data.local.FakeMessageStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.SessionStateStore
import com.construct.messenger.data.model.DeliveryStatus
import com.construct.messenger.service.OrchestratorGateway
import com.construct.messenger.service.OwedCopies
import com.construct.messenger.service.ServerMessageIds
import com.construct.messenger.service.SessionManager
import com.construct.messenger.stealth.SealedSend
import com.construct.messenger.stealth.StealthPolicy
import com.construct.messenger.stealth.StealthSenderService
import io.grpc.Status
import io.grpc.StatusException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.spy
import org.mockito.kotlin.whenever
import shared.proto.core.v1.EnvelopeOuterClass.SealedInner
import uniffi.construct_core.CfeAction
import uniffi.construct_core.CfeIncomingEvent
import uniffi.construct_core.CfeSecureStoreSlot
import uniffi.construct_core.DeliveryAudience
import uniffi.construct_core.DeliveryTarget
import uniffi.construct_core.LocalStore

/**
 * A copy whose answer was lost (vault todo 435). The server here keeps the real one's rule: a copy
 * is named by its delivery tag, and a tag it has stored is a repeat, answered with the same id.
 * The sealing, the store and the names are the core's; the ratchet is a stub that never writes the
 * same bytes twice, as the real one never does.
 */
class HeldCopyTest {
    private val myId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val peer = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    private val device = "11111111111111111111111111111111"

    private val core = LocalStore.inMemory(ByteArray(32) { 1 })
    private val messages = FakeMessageStore()
    private val ids = ServerMessageIds(CoreServerMessageIdStore(core))
    private val crypto: CryptoManager = mock()
    private val messaging: MessagingService = mock()
    private val orchestrator: OrchestratorGateway = mock()

    /** The mailbox: id → how many requests carried that copy. */
    private val mailbox = linkedMapOf<String, Int>()
    private var requests = 0

    /** Requests (from 1) the server takes and whose answer never comes. */
    private var answersLost: (Int) -> Boolean = { false }

    /** The server does not take these at all. */
    private var notTaken: (Int) -> Boolean = { false }
    private var encrypted = 0

    private val send by lazy {
        val keystore = mock<KeystoreManager> { on { getUserId() } doReturn myId }
        val stealth = spy(
            StealthSenderService(
                mock { on { getSharedPreferences(any(), any()) } doReturn mock() },
                mock(), mock(), crypto, mock(), mock(), mock(), mock(), mock(), mock(), mock(),
            ),
        )
        runBlocking { doReturn(byteArrayOf(5)).whenever(stealth).getSenderCertificate() }
        SendMessageUseCase(
            keystoreManager = keystore,
            sessionManager = sessions,
            orchestrator = orchestrator,
            cryptoManager = crypto,
            messagingService = messaging,
            stealthPolicy = mock { on { shouldUseSealedSender() } doReturn true },
            stealthSender = stealth,
            sealedSend = SealedSend(stealth, messaging, mock(), mock()),
            messages = messages,
            chats = FakeChatStore(),
            contacts = FakeContactStore(),
            sessionStateStore = saved,
            serverMessageIds = ids,
            heldCopies = CoreHeldCopyStore(core),
            mediaPreview = { "Photo" },
            owedCopies = OwedCopies.NONE,
            suspended = com.construct.messenger.data.repository.openAccount(),
        )
    }
    private val sessions: SessionManager = mock()
    private val saved: SessionStateStore = mock()

    @Before
    fun setUp() = runBlocking {
        val known = SessionManager.SessionPeer(peer, device, byteArrayOf(4, 5, 6))
        whenever(saved.saveCfeActions(any())).thenReturn(true)
        whenever(sessions.ensureSession(peer)).thenReturn(known)
        whenever(sessions.resolveTarget(peer)).thenReturn(known)
        whenever(sessions.ensureSessionForDevice(peer, device)).thenReturn(known)
        whenever(sessions.knownPeerDevices(peer)).thenReturn(listOf(known))
        whenever(sessions.knownPeerDevices(myId)).thenReturn(emptyList())
        whenever(sessions.discoverOwnDeviceBundles(myId)).thenReturn(emptyList())
        whenever(crypto.isMessagingReady).thenReturn(true)
        whenever(crypto.currentDeviceId()).thenReturn("a".repeat(32))
        whenever(crypto.deriveDeviceIdFromIdentity(any())).thenReturn(device)
        whenever(crypto.deviceCopyTag(any(), any(), any())).thenReturn("tag")
        whenever(crypto.planSend(any(), any(), any(), any())).thenReturn(listOf(DeliveryTarget(device, DeliveryAudience.RECIPIENT)))
        // The envelope differs on every seal: nothing may be named by it.
        whenever(crypto.sealEnvelope(any(), any())).thenAnswer { Random.nextBytes(64) }
        whenever(orchestrator.handleEvent(any())).thenAnswer {
            val event = it.arguments[0] as CfeIncomingEvent.OutgoingMessage
            listOf(
                CfeAction.SaveToSecureStore(CfeSecureStoreSlot.Session(event.contactId), byteArrayOf(9)),
                CfeAction.SendEncryptedMessage(event.contactId, byteArrayOf(7, (++encrypted).toByte()), "ignored", 0u),
            )
        }
        whenever(messaging.sendSealedMessage(any())).thenAnswer {
            val request = ++requests
            if (notTaken(request)) throw lost()
            val id = serverIdOf(SealedInner.parseFrom(it.arguments[0] as ByteArray).deliveryTag.toByteArray())
            mailbox.merge(id, 1, Int::plus)
            if (answersLost(request)) throw lost()
            MessagingService.SendResult(id, true, "", false, 0, "a")
        }
        Unit
    }

    @After
    fun tearDown() = core.close()

    private fun lost() = StatusException(Status.UNAVAILABLE.withDescription("Keepalive failed. The connection is likely gone"))

    /** The server's rule, written out from the decision and not taken from the core. */
    private fun serverIdOf(deliveryTag: ByteArray): String {
        assertEquals(32, deliveryTag.size)
        val digest = MessageDigest.getInstance("SHA-256").digest("konstruct/sealed-id/v1".toByteArray() + deliveryTag)
        digest[6] = ((digest[6].toInt() and 0x0f) or 0x80).toByte()
        digest[8] = ((digest[8].toInt() and 0x3f) or 0x80).toByte()
        val bytes = ByteBuffer.wrap(digest)
        return UUID(bytes.long, bytes.long).toString()
    }

    private val row get() = messages.rows.keys.single()

    private suspend fun rowsNamed() = mailbox.keys.map { ids.localId(it) }

    /** Mutation: a random delivery tag, or one taken from the envelope — two messages. */
    @Test
    fun `a copy sent again after a lost answer is one message, and its receipt finds it`() = runTest {
        answersLost = { it == 1 }

        assertTrue(send(peer, "hello") is SendOutcome.Sent)

        assertEquals("two requests, one message", listOf(2), mailbox.values.toList())
        assertEquals(listOf(row), rowsNamed())
    }

    /** Mutation: record the id from the answer only — the receipt finds no row. */
    @Test
    fun `a copy no answer ever came for is named by its receipt, and the queue sends the same bytes`() = runTest {
        answersLost = { it <= 3 }

        assertTrue(send(peer, "hello") is SendOutcome.Queued)
        assertEquals("the receipt comes before any answer", listOf(row), rowsNamed())

        assertEquals(ResendOutcome.SENT, send.sendOwed(peer, device, row))
        assertEquals(listOf(4), mailbox.values.toList())
        assertEquals("encrypted once", 1, encrypted)
        assertEquals(DeliveryStatus.SENT, messages.get(row)?.deliveryStatus)
    }

    /** Mutation: hold nothing on this path — the person's retry is a second message. */
    @Test
    fun `retry by hand sends the copy that may have arrived`() = runTest {
        answersLost = { it <= 3 }
        send(peer, "hello")

        assertTrue(send.retry(peer, messages.get(row)!!) is SendOutcome.Sent)

        assertEquals(listOf(4), mailbox.values.toList())
    }

    /** It could not read those bytes. Mutation: send what is held — the same copy, unread again. */
    @Test
    fun `after a decryption error the message is encrypted again, and both copies are ours`() = runTest {
        answersLost = { it <= 3 }
        send(peer, "hello")

        assertEquals(ResendOutcome.SENT, send.resend(peer, device, mailbox.keys.single()))

        assertEquals(2, encrypted)
        assertEquals(listOf(3, 1), mailbox.values.toList())
        assertEquals(listOf(row, row), rowsNamed())
    }

    /** Mutation: never cross a frame off, or cross off another — a taken frame goes again. */
    @Test
    fun `of a long message only the frames not taken go again`() = runTest {
        // The first frame is taken; the second is lost three times over.
        notTaken = { it in 2..4 }
        send(peer, "x".repeat(12_000))
        val frames = encrypted
        assertTrue("several frames", frames > 2)
        assertEquals(1, mailbox.size)

        assertEquals(ResendOutcome.SENT, send.sendOwed(peer, device, row))

        assertEquals("each frame once", List(frames) { 1 }, mailbox.values.toList())
        assertEquals("encrypted once", frames, encrypted)
        assertEquals(setOf(row), rowsNamed().toSet())
    }

    /** Mutation: cross nothing off — the next pass sends the message the server has. */
    @Test
    fun `nothing is held of a copy the server took`() = runTest {
        send(peer, "hello")
        assertTrue(CoreHeldCopyStore(core).held(row, device, System.currentTimeMillis()).isEmpty())
    }

    /**
     * Written as a first flight on a session since replaced: the core will never seal those bytes.
     * Mutation: let the refusal stand — the message is never sent.
     */
    @Test
    fun `held bytes the core cannot seal any more are encrypted again`() = runTest {
        answersLost = { it <= 3 }
        send(peer, "hello")
        // The session is a new one, in its first flights: no envelope, and only its own payloads seal.
        whenever(crypto.sealEnvelope(any(), any())).thenReturn(null)
        whenever(crypto.sealFirstFlight(any(), any(), any(), anyOrNull())).thenAnswer {
            check((it.arguments[2] as ByteArray)[1] > 1) { "FIRST_FLIGHT_OTHER_HANDSHAKE" }
            byteArrayOf(1)
        }

        assertEquals(ResendOutcome.SENT, send.sendOwed(peer, device, row))

        assertEquals(2, encrypted)
        assertEquals(2, mailbox.size)
    }

    /** Nothing sends a reaction again, so nothing is kept of it. Mutation: hold every copy. */
    @Test
    fun `what has no row is not held`() = runTest {
        answersLost = { it <= 3 }
        send.react(peer, byteArrayOf(1))
        assertEquals(1, mailbox.size)
        assertEquals("not recorded as held", mailbox.keys.single(), ids.localId(mailbox.keys.single()))
    }
}

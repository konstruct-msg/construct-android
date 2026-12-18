package com.construct.messenger.service

import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.diagnostics.Diagnostics
import com.construct.messenger.diagnostics.LogCollector
import com.construct.messenger.security.CoreTestDevice
import com.construct.messenger.security.TestCertificateServer
import com.construct.messenger.util.knownLoss
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.mock
import shared.proto.core.v1.EnvelopeOuterClass.ContentType
import uniffi.construct_core.CfeAction
import uniffi.construct_core.CfeIncomingEvent
import uniffi.construct_core.CfeSecureStoreSlot
import uniffi.construct_core.ControlType
import uniffi.construct_core.MessagePart
import uniffi.construct_core.knstEncodeChunks
import java.util.UUID

/**
 * A message whose row was never written after the core had spent its key (todo 428,
 * `decisions/opened-message-is-stored-before-its-key-is-spent.md`). Real cores; iOS
 * `MessageLossWindowTests`.
 */
class MessageLossWindowTest {
    @get:Rule
    val dir = TemporaryFolder()

    private val server = TestCertificateServer()
    private val mine = CoreTestDevice.create()
    private val peer = CoreTestDevice.create()
    private val held = HeldEnvelopes()
    private val sessions: SessionManager = mock()
    private val crypto: CryptoManager = mock()
    private val gateway = object : OrchestratorGateway {
        override fun handleEvent(event: CfeIncomingEvent): List<CfeAction> = mine.core.handleEvent(event)
    }

    /** What the app wrote: rows and marks, in the order they came. */
    private inner class Disk(var refuseRow: Boolean = false) : ProcessorEffects {
        val rows = mutableListOf<String>()
        val marks = mutableSetOf<String>()
        override fun ownAccountId(): String? = "me"
        override suspend fun onDecrypted(contactId: String, messageId: String, part: MessagePart, envelopeSeconds: Long) {
            if (refuseRow) throw IllegalStateException("the row was refused")
            rows += part.body.decodeToString()
            marks += messageId
        }
        override suspend fun markProcessed(messageId: String, senderId: String) { marks += messageId }
        override fun isAckedInDb(messageId: String): Boolean = messageId in marks
        override suspend fun onCallSignal(contactId: String, messageId: String, protoBytes: ByteArray) = Unit
        override suspend fun onControlFrame(contactId: String, messageId: String, control: ControlType, body: ByteArray) = Unit
        override suspend fun sendReceipt(messageId: String, toUserId: String, status: String) = Unit
        override suspend fun notifyNewMessage(chatId: String, preview: String) = Unit
        override suspend fun markDelivered(messageId: String) = Unit
        override suspend fun saveSecureStore(slot: CfeSecureStoreSlot, data: ByteArray) = Unit
        override suspend fun pruneAckStore(cutoffTs: Long) = Unit
        override suspend fun sendDecryptionError(contactId: String, messageId: String, payload: ByteArray, enveloped: Boolean) = Unit
        override suspend fun sessionRetired(contactId: String, withoutOneTimePrekey: Boolean) = Unit
        override suspend fun heardFrom(deviceId: String) = Unit
        override suspend fun resendMessage(contactId: String, messageId: String) = Unit
        override suspend fun openReceiving(device: String, trigger: MessageRouter.IncomingMessage?) = ProcessingOutcome.Deferred
        override suspend fun release(messageIds: List<String>) = Unit
    }

    private val disk = Disk()
    private val processor = MessageProcessor(gateway, disk, sessions, mock(), crypto, held, mock())

    @Before
    fun setUp() {
        Diagnostics.collector = LogCollector(dir.root, enabled = true)
        mine.openSessionFrom(peer, server)
    }

    @After
    fun tearDown() {
        Diagnostics.collector = null
    }

    private fun message(text: String) = UUID.randomUUID().toString().let { id ->
        val frame = knstEncodeChunks(text.toByteArray(), ContentType.CONTENT_TYPE_E2EE_SIGNAL.number.toUByte(), id)!!.single()
        MessageRouter.IncomingMessage(
            messageId = "env-$id",
            senderId = CoreTestDevice.ACCOUNT,
            contentType = ContentType.CONTENT_TYPE_E2EE_SIGNAL,
            encryptedPayload = peer.core.encryptToWire(mine.id, frame),
            timestampMs = 1_000L,
            viaSealedSender = true,
            senderCertificate = server.certificate(peer),
        )
    }

    private fun lossesLogged() = Diagnostics.collector!!.recentLines(50).count { "DUPLICATE_WITHOUT_MARK" in it }

    /** As `MessagingRuntime.collectRouted`: a throw leaves the message to its redelivery. */
    private fun deliver(message: MessageRouter.IncomingMessage) = runBlocking { runCatching { processor.process(message) } }

    /**
     * The row is refused once and the message comes again. It must be in the transcript.
     *
     * KNOWN LOSS, todo 428: the first pass spent the key, so the second is a duplicate. When the core
     * keeps the message until its row is written, this reddens. Until then the loss is counted.
     *
     * Mutations: the marks in the core's order (`marksLast` returns the list) — the mark is there
     * before the row, so the redelivery is passed and not counted; mark before asking in
     * `recordDuplicate` — not counted.
     */
    @Test
    fun `a message whose row was refused is saved when it comes again`() {
        val message = message("hi")
        disk.refuseRow = true
        assertTrue("the fixture", deliver(message).isFailure)
        assertFalse("nothing was stored, so nothing is marked", disk.isAckedInDb(message.messageId))

        disk.refuseRow = false
        assertEquals(ProcessingOutcome.Acked, deliver(message).getOrThrow())

        knownLoss("todo 428") { assertEquals(listOf("hi"), disk.rows) }
        assertEquals(1, lossesLogged())
        assertTrue("the next copy stops at our own check", disk.isAckedInDb(message.messageId))
    }

    /** A message we did handle is not counted when it comes again. Mutation: count every duplicate. */
    @Test
    fun `a redelivery of a saved message is not counted`() {
        val message = message("hi")
        assertEquals(ProcessingOutcome.Processed, deliver(message).getOrThrow())
        assertEquals(ProcessingOutcome.Acked, deliver(message).getOrThrow())

        assertEquals(listOf("hi"), disk.rows)
        assertEquals(0, lossesLogged())
    }

    /** The same for one drained behind an open, which the bridge carries out. Mutations: as above, in
     * `CfeTimerBridge.execute`. */
    @Test
    fun `a drained message is marked after its row and its loss is counted`() = runBlocking {
        val bridge = CfeTimerBridge(gateway, disk, held, sessions)
        val drained = listOf(
            CfeAction.PersistAck("d1", 1uL),
            CfeAction.MessageDecrypted(peer.id, "d1", com.construct.messenger.util.textPart("hi")),
        )
        disk.refuseRow = true
        assertTrue(runCatching { bridge.execute(drained) }.isFailure)
        assertFalse(disk.isAckedInDb("d1"))

        bridge.execute(listOf(CfeAction.DuplicateDropped("d1")))
        assertEquals(1, lossesLogged())
        bridge.execute(listOf(CfeAction.DuplicateDropped("d1")))
        assertEquals("marked by the first", 1, lossesLogged())
    }
}

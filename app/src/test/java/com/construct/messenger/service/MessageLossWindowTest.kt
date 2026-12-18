package com.construct.messenger.service

import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.diagnostics.Diagnostics
import com.construct.messenger.diagnostics.LogCollector
import com.construct.messenger.security.CoreTestDevice
import com.construct.messenger.security.TestCertificateServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import uniffi.construct_core.EnvelopeFacts
import uniffi.construct_core.LocalStore
import uniffi.construct_core.MessagePart
import uniffi.construct_core.OrchestratorCore
import uniffi.construct_core.createOrchestratorCoreFromKeys
import uniffi.construct_core.knstEncodeChunks
import java.util.UUID

/**
 * A message whose key was spent and whose row was not written comes again (todo 428,
 * `decisions/opened-message-is-stored-before-its-key-is-spent.md`). Real cores, a real store; iOS
 * `MessageLossWindowTests`.
 */
class MessageLossWindowTest {
    @get:Rule
    val dir = TemporaryFolder()

    private val server = TestCertificateServer()
    private val mine = CoreTestDevice.create()
    private val peer = CoreTestDevice.create()
    private val store = LocalStore.inMemory(ByteArray(32) { 1 })
    private val disk = Disk()

    /** What the app wrote. The session too: a launch starts from it. */
    private inner class Disk : ProcessorEffects {
        var refuseRow = false
        val rows = mutableListOf<String>()
        lateinit var session: ByteArray
        lateinit var core: OrchestratorCore
        override fun ownAccountId(): String? = "me"
        override suspend fun onDecrypted(contactId: String, messageId: String, part: MessagePart, envelope: EnvelopeFacts) {
            check(!refuseRow) { "the row was refused" }
            rows += "${part.body.decodeToString()} from ${envelope.accountId} at ${envelope.sentAt}"
        }
        override suspend fun handled(messageId: String) = core.openedHandled(messageId)
        override suspend fun saveSecureStore(slot: CfeSecureStoreSlot, data: ByteArray) {
            if (slot is CfeSecureStoreSlot.Session) session = data
        }
        override suspend fun markProcessed(messageId: String, senderId: String) = Unit
        override suspend fun onCallSignal(contactId: String, messageId: String, protoBytes: ByteArray, envelope: EnvelopeFacts) = Unit
        override suspend fun onControlFrame(contactId: String, messageId: String, control: ControlType, body: ByteArray, envelope: EnvelopeFacts) = Unit
        override suspend fun notifyNewMessage(chatId: String, preview: String) = Unit
        override suspend fun markDelivered(messageId: String) = Unit
        override suspend fun sendDecryptionError(contactId: String, messageId: String, payload: ByteArray, enveloped: Boolean) = Unit
        override suspend fun sessionRetired(contactId: String, withoutOneTimePrekey: Boolean) = Unit
        override suspend fun heardFrom(deviceId: String) = Unit
        override suspend fun resendMessage(contactId: String, messageId: String) = Unit
        override suspend fun openReceiving(device: String, trigger: MessageRouter.IncomingMessage?) = ProcessingOutcome.Deferred
    }

    /** One process of the app: the core it runs, and what drives it. */
    private inner class App(val core: OrchestratorCore) {
        private val gateway = object : OrchestratorGateway {
            override fun handleEvent(event: CfeIncomingEvent): List<CfeAction> = core.handleEvent(event)
        }
        private val sessions: SessionManager = mock()
        private val bridge = CfeTimerBridge(gateway, disk, sessions)
        private val processor = MessageProcessor(gateway, disk, sessions, bridge, mock<CryptoManager>(), mock())

        init {
            core.keepOpenedIn(store)
            disk.core = core
        }

        fun deliver(message: MessageRouter.IncomingMessage) = runBlocking { processor.process(message) }

        /** As `MessagingRuntime.start`; what it hands out is carried out beside it. */
        fun launch(rows: Int) = runBlocking {
            bridge.start()
            withTimeout(5_000) { while (disk.rows.size < rows) delay(5) }
            bridge.stop()
        }
    }

    private lateinit var app: App
    private lateinit var state: ByteArray

    @Before
    fun setUp() {
        Diagnostics.collector = LogCollector(dir.root, enabled = true)
        mine.openSessionFrom(peer, server)
        state = mine.core.exportOrchestratorState()
        disk.session = mine.core.exportSession(peer.id)
        app = App(mine.core)
    }

    @After
    fun tearDown() {
        Diagnostics.collector = null
    }

    /** The process died; a new one starts from what is on disk. */
    private fun restart() {
        val core = createOrchestratorCoreFromKeys(mine.core.exportPrivateKeys(), mine.id)
        core.importOrchestratorState(state)
        core.importSession(peer.id, disk.session)
        app = App(core)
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

    private val hi = "hi from ${CoreTestDevice.ACCOUNT} at 1000"

    private fun lossesLogged() = Diagnostics.collector!!.recentLines(50).count { "DUPLICATE_WITHOUT_MARK" in it }

    /**
     * The row was refused, or the app stopped before it. The session with the key spent is on disk,
     * so the server's copy can never be read again; the next launch has the message all the same,
     * with what its envelope said, and once.
     *
     * Mutations: say handled whatever the write did; do not give the core the store; do not send
     * `AppLaunched`.
     */
    @Test
    fun `a message whose row was refused is saved on the next launch`() {
        val message = message("hi")
        disk.refuseRow = true
        assertEquals("the core has it, so the cursor passes", ProcessingOutcome.Processed, app.deliver(message))
        assertTrue(store.isProcessed(message.messageId))
        assertEquals(emptyList<String>(), disk.rows)

        disk.refuseRow = false
        restart()
        app.launch(rows = 1)
        assertEquals(listOf(hi), disk.rows)

        assertEquals(ProcessingOutcome.Acked, app.deliver(message))
        restart()
        app.launch(rows = 1)
        assertEquals("handled, so not again", listOf(hi), disk.rows)
        assertEquals(0, lossesLogged())
    }

    /** The server sends it again before the app is launched again. Mutation: as above. */
    @Test
    fun `a message whose row was refused is saved when it comes again`() {
        val message = message("hi")
        disk.refuseRow = true
        app.deliver(message)

        disk.refuseRow = false
        assertEquals(ProcessingOutcome.Processed, app.deliver(message))
        assertEquals(listOf(hi), disk.rows)
        assertEquals(ProcessingOutcome.Acked, app.deliver(message))
        assertEquals(listOf(hi), disk.rows)
    }

    /** A key spent with nothing to show for it is counted, and one we have is not. Mutations: count
     * every duplicate, or none. */
    @Test
    fun `only a key spent with no record is counted as a loss`() {
        val seen = message("seen")
        app.deliver(seen)
        app.deliver(seen)
        assertEquals(0, lossesLogged())

        val lost = message("lost")
        mine.core.decryptWirePayload(peer.id, lost.encryptedPayload)
        assertEquals(ProcessingOutcome.Acked, app.deliver(lost))
        assertEquals(1, lossesLogged())
        assertFalse(disk.rows.any { it.startsWith("lost") })
    }

    /** No store, no key spent: the message waits on the server and reads once there is a store.
     * Mutation: record it, as any other refusal is. */
    @Test
    fun `nothing is opened while the store does not answer`() {
        val message = message("hi")
        store.wipe()
        assertEquals(ProcessingOutcome.Deferred, app.deliver(message))
        mine.core.keepOpenedIn(LocalStore.inMemory(ByteArray(32) { 2 }))
        assertEquals(ProcessingOutcome.Processed, app.deliver(message))
        assertEquals(listOf(hi), disk.rows)
    }
}

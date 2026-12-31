package com.construct.messenger.data.repository

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.local.CoreMessageStore
import com.construct.messenger.data.local.FakeSessionBlobStore
import com.construct.messenger.data.local.FakeWrap
import com.construct.messenger.data.local.HistoryPinStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.LocalStoreKey
import com.construct.messenger.data.local.LocalStores
import com.construct.messenger.data.local.MessageRecord
import com.construct.messenger.data.local.TransferredMedia
import com.construct.messenger.data.local.ensure
import com.construct.messenger.data.local.ensureForPeer
import com.construct.messenger.data.local.refreshChatPreview
import com.construct.messenger.data.model.DeliveryStatus
import com.construct.messenger.domain.usecase.ChatContinuationUseCase
import com.construct.messenger.history.FakeNearbyNames
import com.construct.messenger.history.HistoryNearby
import com.construct.messenger.history.HistoryTransferFailure
import com.construct.messenger.media.MediaCrypto
import com.construct.messenger.media.OwnOriginals
import com.construct.messenger.security.CoreTestDevice
import com.construct.messenger.service.AndroidMediaPreviewText
import com.construct.messenger.service.SessionManager
import com.construct.messenger.service.SessionManager.PeerBundle
import com.construct.messenger.service.of
import com.construct.messenger.util.MediaWire
import com.construct.messenger.util.ServerMessageOrder
import com.google.protobuf.ByteString
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.mockito.kotlin.wheneverBlocking
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import shared.proto.messaging.v1.Content.MediaAlbumMessage
import shared.proto.messaging.v1.Content.MediaMessage
import uniffi.construct_core.readTakeChatQr

/**
 * Anna kept the chat; Borya lost his account and has a new one (todo 466). Two phones on the real core
 * and real stores, over one Wi-Fi. Each test names the mutation that must redden it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SharedChatTransferTest {
    @get:Rule val dir = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wifi = FakeNearbyNames()

    /** What the server answers for each account. */
    private val directory = mutableMapOf<String, List<PeerBundle>>()

    private inner class Phone(val account: String, name: String) {
        val device = CoreTestDevice.create()
        private val root = dir.newFolder(name)
        val context: Context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Application>()) {
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        }
        val downloads = File(context.filesDir, StorageRepository.MEDIA_DIR).apply { mkdirs() }
        private val key = LocalStoreKey(File(root, "construct.db.key"), FakeWrap())
        private val database = File(root, "construct.db")
        val stores = LocalStores(database, key, { false }, { account }, scope)
        val transferred = TransferredMedia(database, key, downloads)
        private val crypto: CryptoManager = mock<CryptoManager>().also { m ->
            whenever(m.takeChatQr()).thenAnswer { device.core.takeChatQr() }
            whenever(m.historyTakeChat(any(), any(), any(), any(), any(), any(), any())).thenAnswer { c ->
                device.core.historyTakeChat(
                    c.getArgument(0), c.getArgument(1), c.getArgument(2), c.getArgument(3),
                    c.getArgument(4), c.getArgument(5), c.getArgument(6),
                )
            }
            whenever(m.historyShareChat(any(), any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer { c ->
                device.core.historyShareChat(
                    c.getArgument(0), c.getArgument(1), c.getArgument(2), c.getArgument(3), c.getArgument(4),
                    c.getArgument(5), c.getArgument(6), c.getArgument(7), c.getArgument(8),
                )
            }
        }
        private val sessions: SessionManager = mock<SessionManager>().also { m ->
            wheneverBlocking { m.discoverPeerBundles(any(), any()) }.thenAnswer { directory[it.getArgument<String>(0)].orEmpty() }
        }
        private val keystore: KeystoreManager = mock {
            on { getUserId() } doReturn account
            on { getDeviceId() } doReturn device.id
        }
        private val originals: OwnOriginals = mock { on { sizes() } doReturn emptyMap() }
        val previews = AndroidMediaPreviewText(context, com.construct.messenger.data.local.FakeContactStore())
        val transfers = HistoryTransferRepositoryImpl(
            context, stores, crypto, keystore, sessions, HistoryPinStore(FakeSessionBlobStore()), originals,
            transferred, previews, HistoryNearby(wifi), scope,
        )

        init {
            directory[account] = directory[account].orEmpty() + device.served(accountId = account).copy(bundle = device.pqxdhBundle())
        }

        fun <T> on(block: suspend LocalStores.Backing.() -> T): T = runBlocking { stores.backing().block() }

        /** Borya's card in Anna's phone, or Anna's in his. */
        fun continuation() = on {
            ChatContinuationUseCase(chats, contacts, messages, StorageRepository(context, notes, transferred), previews)
        }

        fun state(what: String, wanted: (HistoryTransferState) -> Boolean): HistoryTransferState = runBlocking {
            try {
                withTimeout(20_000) { transfers.state.first(wanted) }
            } catch (e: Exception) {
                throw AssertionError("$what: still ${transfers.state.value}", e)
            }
        }

        fun asked() = state("asked") { it is HistoryTransferState.Asked } as HistoryTransferState.Asked
        fun ended() = state("ended") { !it.isUnderWay && it != HistoryTransferState.Idle }

        fun write(id: String, chat: String, at: Long, mine: Boolean = false, album: ByteArray? = null) = on {
            assertTrue(
                messages.insert(
                    MessageRecord(
                        id, chat, if (album == null) "text $id" else "", mine, at, DeliveryStatus.DELIVERED,
                        mediaType = album?.let { MediaWire.KIND_ALBUM }, mediaPayload = album,
                    ).copy(orderKey = ServerMessageOrder.key(at, 0)!!),
                ),
            )
        }
    }

    private lateinit var anna: Phone
    private lateinit var borya: Phone
    private val photo = ByteArray(200_000) { it.toByte() }
    private val sealed by lazy { MediaCrypto.seal(photo) }

    @Before
    fun setUp() {
        anna = Phone(ANNA, "anna")
        borya = Phone(BORYA, "borya")
        val chat = anna.on {
            listOf(PAST, BORYA, OTHER).forEach { contacts.ensure(it) }
            chats.ensureForPeer(ANNA, PAST)
        }
        anna.write("his", chat, 1_000)
        anna.write("hers", chat, 2_000, mine = true)
        anna.write("photo", chat, 3_000, album = album())
        File(anna.downloads, PHOTO).writeBytes(sealed.blob)
        anna.write("elsewhere", anna.on { chats.ensureForPeer(ANNA, OTHER) }, 2_500)
        assertTrue(runBlocking { anna.continuation().continueWith(chat, BORYA) })
        anna.write("since", chat, 5_000)

        borya.on { contacts.ensure(ANNA) }
        borya.write("since", borya.on { chats.ensureForPeer(BORYA, ANNA) }, 5_000, mine = true)
    }

    @After
    fun close() = scope.cancel()

    private fun album() = MediaAlbumMessage.newBuilder().addItems(
        MediaMessage.newBuilder().setMediaId(PHOTO).setMimeType("image/jpeg").setFileSize(photo.size.toLong())
            .setEncryptionKey(ByteString.copyFrom(sealed.key)).setFileHash(ByteString.copyFrom(sealed.sha256)),
    ).build().toByteArray()

    /** Borya shows his code and Anna scans it. */
    private fun meet(withMedia: Boolean = true, code: String = runBlocking { borya.transfers.takeCode() }) {
        borya.transfers.takeChat(ANNA, code)
        anna.transfers.shareChat(BORYA, withMedia, readTakeChatQr(code)!!)
    }

    private fun Phone.shown(peer: String): List<MessageRecord> = on {
        messages.observeChat(chats.forPeer(peer)!!.id).first()
    }

    /**
     * What they said before is in his chat with her, at its time, his own on his side, marked and closed;
     * nothing else came. Mutations: do not read `copiedFrom`; let a copy be answered; leave the preview;
     * hand the files over unasked.
     */
    @Test
    fun theChatIsHandedOver() {
        assertEquals(3uL, runBlocking { anna.transfers.sharedSize(anna.on { chats.forPeer(BORYA)!!.id }) }?.messages)
        meet()
        assertEquals(HistoryTransferState.Asked(3, borya.asked().mediaBytes, 1_000, 3_000), borya.asked())
        assertTrue(borya.asked().mediaBytes > 0)
        borya.transfers.answer(true)
        assertEquals(HistoryTransferState.Sent(3, media = 1, unsent = 0, mediaMissing = 0, nearby = true), anna.ended())
        assertEquals(HistoryTransferState.Received(3, kept = 0, media = 1, mediaLeftOut = 0, nearby = true), borya.ended())

        val rows = borya.shown(ANNA)
        assertEquals(listOf("his", "hers", "photo", "since"), rows.map { it.id })
        assertEquals(listOf(true, false, true, true), rows.map { it.isSentByMe })
        assertEquals(listOf(ANNA, ANNA, ANNA, null), rows.map { it.copiedFrom })
        assertEquals(listOf(true, true, true, false), rows.map { it.isClosed })
        assertArrayEquals(photo, borya.transferred.read(PHOTO))
        assertEquals("the last message is still the one said since", "text since", borya.on { chats.forPeer(ANNA)?.lastMessageText })
        assertNull("another chat stays where it is", borya.on { messages.get("elsewhere") })
    }

    /** The files go only when she chose them. Mutation: send them always. */
    @Test
    fun thePhotosStayUnlessChosen() {
        meet(withMedia = false)
        assertEquals(0L, borya.asked().mediaBytes)
        borya.transfers.answer(true)
        assertEquals(0L, (borya.ended() as HistoryTransferState.Received).media)
        assertNull(borya.transferred.file(PHOTO))
    }

    /**
     * Until he answers, nothing is his and she is told she waits; a no is a no on both sides. Mutations:
     * answer yes by itself; say the connection was lost; do not show that she waits.
     */
    @Test
    fun nothingIsWrittenBeforeHisWord() {
        meet()
        borya.asked()
        anna.state("waits for his answer") { it == HistoryTransferState.AwaitingAnswer }
        assertNull(borya.on { messages.get("his") })
        borya.transfers.answer(false)
        borya.state("over") { it == HistoryTransferState.Idle }
        assertEquals(HistoryTransferState.Declined, anna.ended())
        assertNull(borya.on { messages.get("his") })
    }

    /** He leaves the screen with the question on it. Mutation: only a wait for the device ends with the screen. */
    @Test
    fun leavingTheQuestionIsANo() {
        meet()
        borya.asked()
        borya.transfers.stopWaiting()
        borya.state("over") { it == HistoryTransferState.Idle }
        assertEquals(HistoryTransferState.Declined, anna.ended())
        assertNull(borya.on { messages.get("his") })
    }

    /** The code of somebody else's phone, scanned by mistake. Mutations: ask the server about the code's own account; name it "device gone". */
    @Test
    fun aCodeOfSomebodyElseIsRefusedOnHerPhone() {
        val other = Phone(OTHER, "other")
        anna.transfers.shareChat(BORYA, true, readTakeChatQr(runBlocking { other.transfers.takeCode() })!!)
        assertEquals(HistoryTransferState.Failed(sending = true, HistoryTransferFailure.NOT_THEIR_CODE, nearby = true), anna.ended())
        assertEquals("nobody was told of it", 0, wifi.offers)
    }

    /** The server names other keys for his device than his code does. Mutation: pass no fingerprint. */
    @Test
    fun keysTheCodeDoesNotNameAreRefused() {
        val code = readTakeChatQr(runBlocking { borya.transfers.takeCode() })!!
        directory[BORYA] = listOf(CoreTestDevice.create().let { it.served(accountId = BORYA).copy(deviceId = borya.device.id, bundle = it.pqxdhBundle()) })
        anna.transfers.shareChat(BORYA, true, code)
        assertEquals(HistoryTransferFailure.NOT_VERIFIED, (anna.ended() as HistoryTransferState.Failed).failure)
    }

    /**
     * Again with the same code adds nothing twice. Then the copy goes whole, with its photo, the chat keeps
     * what is his, and the card no longer offers to take it out. Mutations: leave the files; leave the
     * preview; do not list the copies.
     */
    @Test
    fun theCopyGoesWhole() {
        val code = runBlocking { borya.transfers.takeCode() }
        repeat(2) { round ->
            meet(code = code)
            borya.asked()
            borya.transfers.answer(true)
            assertEquals(if (round == 0) 3L else 0L, (borya.ended() as HistoryTransferState.Received).messages)
            anna.ended()
            borya.transfers.dismiss()
            anna.transfers.dismiss()
        }
        val card = borya.continuation()
        val offer = runBlocking { card.observe(ANNA).first() }!!
        assertFalse("she was never another account of his", offer.canShare)
        assertEquals(listOf(Triple(ANNA, 3, 1_000L to 3_000L)), offer.copies.map { Triple(it.fromAccount, it.messages, it.firstMs to it.lastMs) })
        assertNotNull(borya.transferred.file(PHOTO))

        borya.on { (messages as CoreMessageStore).delete("since") }
        borya.on { messages.refreshChatPreview(chats, offer.chatId, borya.previews::of) }
        runBlocking { card.removeCopy(offer.chatId, ANNA) }
        assertTrue(borya.shown(ANNA).isEmpty())
        assertNull(borya.transferred.file(PHOTO))
        assertNull(borya.on { chats.forPeer(ANNA)?.lastMessageText })
        assertTrue(runBlocking { card.observe(ANNA).first() }!!.copies.isEmpty())
    }

    /** Her card of him offers it, his past account's does not, nor an ordinary contact's. Mutation: offer it wherever there is a chat. */
    @Test
    fun onlyAContinuedChatIsOffered() = runBlocking {
        val card = anna.continuation()
        assertTrue(card.observe(BORYA).first()!!.canShare)
        assertFalse(card.observe(PAST).first()!!.canShare)
        assertFalse(card.observe(OTHER).first()!!.canShare)
        assertNull("nothing past in it", anna.transfers.sharedSize(anna.on { chats.forPeer(OTHER)!!.id }))
    }

    private companion object {
        const val ANNA = "a11a0000-0000-4000-8000-000000000001"
        const val PAST = "b0b00000-0000-4000-8000-000000000002"
        const val BORYA = "b0b00000-0000-4000-8000-000000000003"
        const val OTHER = "0ce00000-0000-4000-8000-000000000004"
        const val PHOTO = "11111111-0000-4000-8000-00000000000a"
    }
}

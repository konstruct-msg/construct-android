package com.construct.messenger.data.repository

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.construct.messenger.R
import com.construct.messenger.calls.CallRecordStatus
import com.construct.messenger.calls.CallTranscript
import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.api.MediaService
import com.construct.messenger.data.local.CallRecord
import com.construct.messenger.data.local.CallStore
import com.construct.messenger.data.local.ContactStore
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
import com.construct.messenger.data.model.MediaItem
import com.construct.messenger.data.model.MessageMedia
import com.construct.messenger.history.FakeNearbyNames
import com.construct.messenger.history.HistoryNearby
import com.construct.messenger.history.HistoryTransferFailure
import com.construct.messenger.history.historyAccountBytes
import com.construct.messenger.history.run
import com.construct.messenger.media.MediaCrypto
import com.construct.messenger.media.OwnOriginals
import com.construct.messenger.security.CoreTestDevice
import com.construct.messenger.service.AndroidMediaPreviewText
import com.construct.messenger.service.SessionManager
import com.construct.messenger.service.SessionManager.PeerBundle
import com.construct.messenger.service.of
import com.construct.messenger.util.MediaWire
import com.google.protobuf.ByteString
import java.io.File
import java.net.InetAddress
import java.net.Socket
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import org.mockito.kotlin.wheneverBlocking
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import shared.proto.messaging.v1.Content.MediaAlbumMessage
import shared.proto.messaging.v1.Content.MediaMessage
import uniffi.construct_core.HistoryContents
import uniffi.construct_core.historyDiscoveryInstanceName
import uniffi.construct_core.historyDiscoveryTag

/** The person's folder: files by name, and the system's "delete this document". */
class FakeDocuments : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.parseMode(mode))

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        @Suppress("DEPRECATION")
        if (method == "android:deleteDocument") file(extras!!.getParcelable("uri")!!).delete()
        return Bundle()
    }

    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(uri: Uri) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0

    companion object {
        const val AUTHORITY = "test.documents"
        lateinit var folder: File

        fun file(uri: Uri) = File(folder, uri.lastPathSegment!!)
    }
}

/**
 * A history file from one device of an account to another, both on the real core and real stores.
 * Each test names the mutation that must redden it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HistoryTransferRepositoryTest {
    @get:Rule val dir = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val place: Uri = Uri.parse("content://${FakeDocuments.AUTHORITY}/document/history.cthf")
    private val written get() = FakeDocuments.file(place)

    /** What the server answers for our account. */
    private var directory: List<PeerBundle> = emptyList()

    /** One of the account's devices: its keys, its store in a file, its folders. */
    private inner class Phone(name: String, transfersOn: CoroutineScope = scope, comesBackMs: Long = 60_000) {
        val device = CoreTestDevice.create()
        private val root = dir.newFolder(name)
        val context: Context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Application>()) {
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        }
        val downloads = File(context.filesDir, StorageRepository.MEDIA_DIR).apply { mkdirs() }
        private val key = LocalStoreKey(File(root, "construct.db.key"), FakeWrap())
        private val database = File(root, "construct.db")
        val stores = LocalStores(database, key, { false }, { ME }, scope)
        val transferred = TransferredMedia(database, key, downloads)
        val pins = HistoryPinStore(FakeSessionBlobStore())
        val originals: OwnOriginals = mock { on { sizes() } doReturn emptyMap() }
        private val crypto: CryptoManager = mock<CryptoManager>().also { m ->
            whenever(m.deviceCheckQr()).thenAnswer { device.core.deviceCheckQr() }
            whenever(m.checkOwnDevice(any(), any(), anyOrNull())).thenAnswer { c ->
                device.core.checkOwnDevice(c.getArgument(0), c.getArgument(1), c.getArgument(2))
            }
            whenever(m.historyExport(any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer { c ->
                device.core.historyExport(
                    c.getArgument(0), c.getArgument(1), c.getArgument(2), c.getArgument(3),
                    c.getArgument(4), c.getArgument(5), c.getArgument(6), c.getArgument(7),
                )
            }
            whenever(m.historyImport(any(), any(), any(), anyOrNull(), any(), any(), any())).thenAnswer { c ->
                device.core.historyImport(
                    c.getArgument(0), c.getArgument(1), c.getArgument(2), c.getArgument(3),
                    c.getArgument(4), c.getArgument(5), c.getArgument(6),
                )
            }
        }
        private val sessions: SessionManager = mock<SessionManager>().also { m ->
            wheneverBlocking { m.discoverOwnDeviceBundles(ME) }.thenAnswer { directory }
        }
        private val keystore: KeystoreManager = mock {
            on { getUserId() } doReturn ME
            on { getDeviceId() } doReturn device.id
        }
        val previews = AndroidMediaPreviewText(context, com.construct.messenger.data.local.FakeContactStore())
        val codes = DeviceCodeRepositoryImpl(crypto, keystore, sessions, pins, mock())
        val transfers = HistoryTransferRepositoryImpl(
            context, stores, crypto, keystore, sessions, pins, originals, transferred, previews, HistoryNearby(wifi), transfersOn, comesBackMs,
        )

        fun served(certificate: ByteArray? = null) = device.served(certificate).copy(bundle = device.pqxdhBundle())

        fun ended(): HistoryTransferState = runBlocking {
            withTimeout(30_000) {
                transfers.state.first { it !is HistoryTransferState.Running && it !is HistoryTransferState.Waiting && it != HistoryTransferState.Idle }
            }
        }

        fun preview(): String? = runBlocking { stores.backing().chats.forPeer(PEER)?.lastMessageText }
    }

    /** The Wi-Fi both devices are on. */
    private val wifi = FakeNearbyNames()

    private lateinit var old: Phone
    private lateinit var new: Phone
    private val photo = ByteArray(200_000) { it.toByte() }
    private val track = ByteArray(90_000) { (it * 7).toByte() }
    private val sealedPhoto by lazy { MediaCrypto.seal(photo) }
    private val sealedTrack by lazy { MediaCrypto.seal(track) }

    @Before
    fun setUp() {
        FakeDocuments.folder = dir.newFolder("documents")
        Robolectric.buildContentProvider(FakeDocuments::class.java).create(FakeDocuments.AUTHORITY)
        old = Phone("old")
        new = Phone("new")
        directory = listOf(old.served(), new.served(old.device.vouch(new.device)))
    }

    @After
    fun close() = scope.cancel()

    private fun album(id: String, sealed: MediaCrypto.Sealed, mime: String, size: Int) = MediaAlbumMessage.newBuilder().addItems(
        MediaMessage.newBuilder().setMediaId(id).setMimeType(mime).setFileSize(size.toLong())
            .setEncryptionKey(ByteString.copyFrom(sealed.key)).setFileHash(ByteString.copyFrom(sealed.sha256)),
    ).build().toByteArray()

    /** A chat with a text, a downloaded photo, a track we sent from its own file, an unsent text, and a call at its end. */
    private fun Phone.live() = runBlocking {
        val b = stores.backing()
        b.contacts.ensure(PEER)
        val chat = b.chats.ensureForPeer(ME, PEER)
        fun row(id: String, at: Long, text: String = "", mine: Boolean = false, status: DeliveryStatus = DeliveryStatus.DELIVERED, media: ByteArray? = null) =
            MessageRecord(
                id = id, chatId = chat, text = text, isSentByMe = mine, timestampMs = at, deliveryStatus = status,
                mediaType = media?.let { MediaWire.KIND_ALBUM }, mediaPayload = media,
            )
        b.messages.insert(row("m-text", 1_000, "hello"))
        b.messages.insert(row("m-photo", 2_000, media = album(PHOTO, sealedPhoto, "image/jpeg", photo.size)))
        b.messages.insert(row("m-track", 3_000, mine = true, media = album(TRACK, sealedTrack, "audio/mpeg", track.size)))
        b.messages.insert(row("m-unsent", 4_000, "later", mine = true, status = DeliveryStatus.FAILED))
        File(downloads, PHOTO).writeBytes(sealedPhoto.blob)
        whenever(originals.sizes()).thenReturn(mapOf(TRACK to track.size.toLong()))
        whenever(originals.read(TRACK)).thenReturn(track)
        val call = CallRecord("c1", PEER, "Peer", incoming = true, CallRecordStatus.MISSED, 5_000, 5_000, 0)
        b.calls.put(call)
        CallTranscript.write(call, announce = true, ME, "Missed", b.messages, b.chats, b.contacts)
        b.messages.refreshChatPreview(b.chats, chat, previews::of)
    }

    private fun send(): HistoryTransferState {
        old.transfers.send(new.device.id, place)
        return old.ended()
    }

    private fun receive(): HistoryTransferState {
        new.transfers.dismiss()
        new.transfers.receive(place)
        return new.ended()
    }

    /**
     * All of it arrives: the texts, the photo from the cache of downloads, the track only the app
     * can read, the call with its words and the chat's line from it. What nobody received yet is
     * left behind and counted. Mutations: pass no `elsewhere`; skip `nameCalls`; skip the
     * previews; skip the media index — each reddens.
     */
    @Test
    fun aFileCarriesTheWholeHistory() {
        old.live()
        runBlocking { new.pins.holdScanned(old.device.fingerprint) }

        val sent = send() as HistoryTransferState.Sent
        assertEquals(listOf(2L, 1L, 0L), listOf(sent.media, sent.unsent, sent.mediaMissing))
        val got = receive() as HistoryTransferState.Received
        assertEquals(sent.messages, got.messages)
        assertEquals(2L, got.media)

        assertArrayEquals(photo, new.transferred.read(PHOTO))
        assertArrayEquals(track, new.transferred.read(TRACK))
        runBlocking {
            val b = new.stores.backing()
            assertEquals("hello", b.messages.get("m-text")?.text)
            assertNull(b.messages.get("m-unsent"))
            val missed = new.context.getString(R.string.call_row_missed)
            assertEquals(missed, b.messages.get(CallTranscript.messageId("c1"))?.text)
            assertEquals(missed, new.preview())
            assertEquals(emptyList<String>(), b.core.unindexedMediaMessages(10u))
        }
        assertTrue("the person's file is theirs", written.exists())
    }

    /**
     * What this app says in words of its own is this device's: a contact's restored account, a message
     * of a newer version. On the other device each would be an empty message. Mutation: their rows
     * are stored as an empty text.
     */
    @Test
    fun whatTheAppSaysItselfStaysHere() {
        old.live()
        runBlocking { new.pins.holdScanned(old.device.fingerprint) }
        val said = listOf(
            com.construct.messenger.data.local.CONTENT_TYPE_ACCOUNT_RESTORED,
            com.construct.messenger.data.local.CONTENT_TYPE_UNSUPPORTED,
        ).map { type ->
            MessageRecord(
                id = "said-$type", chatId = "", text = "", isSentByMe = false, timestampMs = 6_000L + type,
                deliveryStatus = DeliveryStatus.DELIVERED, contentType = type,
            )
        }
        runBlocking {
            val b = old.stores.backing()
            val chat = b.chats.forPeer(PEER)!!.id
            said.forEach { assertTrue(b.messages.insert(it.copy(chatId = chat))) }
            assertEquals(said.first().id, b.messages.latestVisible(chat)?.id)
            assertEquals("", b.messages.get(said.first().id)?.text)
        }

        send()
        receive()
        runBlocking {
            val b = new.stores.backing()
            assertEquals("hello", b.messages.get("m-text")?.text)
            said.forEach { assertNull(b.messages.get(it.id)) }
        }
    }

    /** The second time nothing is added and nothing changes. Mutation: count `kept` as added. */
    @Test
    fun theSameFileAgainAddsNothing() {
        old.live()
        runBlocking { new.pins.holdScanned(old.device.fingerprint) }
        send()
        val first = receive() as HistoryTransferState.Received
        assertEquals(HistoryTransferState.Received(messages = 0, kept = first.messages, media = 0, mediaLeftOut = 0), receive())
    }

    /** A transferred photo is shown without asking the server. Mutation: leave `transferred` out of `bytes`. */
    @Test
    fun aTransferredPhotoIsNotDownloaded() {
        old.live()
        runBlocking { new.pins.holdScanned(old.device.fingerprint) }
        send()
        receive()
        val service: MediaService = mock()
        val media = MediaRepositoryImpl(new.context, service, mock(), mock(), new.transferred, mock())
        runBlocking {
            val row = new.stores.backing().messages.get("m-photo")!!
            val item: MediaItem = (MediaWire.decode(row.mediaType, row.mediaPayload) as MessageMedia.Album).items.single()
            media.prefetch(item)
            assertArrayEquals(photo, media.bytes(item))
        }
        verifyBlocking(service, never()) { download(any(), any()) }
    }

    /**
     * A device that showed the QR takes the first history on the directory's word, and holds its
     * sender from then on. Mutation: do not settle the pin.
     */
    @Test
    fun theFirstImportNamesTheOtherDevice() {
        old.live()
        runBlocking { new.pins.holdDirectoryOnly() }
        send()
        assertTrue(receive() is HistoryTransferState.Received)
        assertArrayEquals(old.device.fingerprint, runBlocking { new.pins.current() })
    }

    /** Nothing vouches for the sender: refused, and nothing is written. Mutation: read an absent pin as the directory's word. */
    @Test
    fun aHistoryFromAnUnknownDeviceIsRefused() {
        old.live()
        send()
        assertEquals(HistoryTransferState.Failed(sending = false, HistoryTransferFailure.NOT_VERIFIED), receive())
        assertNull(runBlocking { new.stores.backing().messages.get("m-text") })
    }

    /**
     * The device refused before its code was read is received from after it, and the one known before
     * stays known. Mutations: do not keep the answer; do not tell the core what is held.
     */
    @Test
    fun aDeviceIsReceivedFromAfterItsCode() {
        old.live()
        val first = Phone("first")
        directory = directory + first.served()
        runBlocking { new.pins.holdScanned(first.device.fingerprint) }
        send()
        assertEquals(HistoryTransferFailure.NOT_VERIFIED, (receive() as HistoryTransferState.Failed).failure)

        assertEquals(DeviceCodeAnswer.KNOWN, runBlocking { new.codes.check(old.codes.code()) })
        assertArrayEquals(first.device.fingerprint + old.device.fingerprint, runBlocking { new.pins.current() })
        assertTrue(receive() is HistoryTransferState.Received)
    }

    /** …and our own history goes to a device whose code was read. Mutation: hold no pins against the receiver. */
    @Test
    fun ourHistoryGoesToADeviceWhoseCodeWasRead() {
        old.live()
        directory = listOf(old.served(), new.served())
        assertEquals(HistoryTransferFailure.NOT_VERIFIED, (send() as HistoryTransferState.Failed).failure)
        assertEquals(DeviceCodeAnswer.KNOWN, runBlocking { old.codes.check(new.codes.code()) })
        old.transfers.dismiss()
        assertTrue(send() is HistoryTransferState.Sent)
    }

    /** Each answer that is not a yes is its own, and nothing is held after it. Mutation: name them all one. */
    @Test
    fun aCodeThatDoesNotFitIsNamed() = runBlocking {
        val code = old.codes.code()
        assertEquals(DeviceCodeAnswer.THIS_DEVICE, old.codes.check(code))
        assertEquals(DeviceCodeAnswer.NOT_A_CODE, new.codes.check("konstruct://link?token=1"))
        directory = listOf(new.served())
        assertEquals(DeviceCodeAnswer.NOT_LISTED, new.codes.check(code))
        directory = listOf(Phone("planted").served().copy(deviceId = old.device.id), new.served())
        assertEquals(DeviceCodeAnswer.OTHER_KEYS, new.codes.check(code))
        assertNull(new.pins.current())
    }

    /**
     * No certificate leads to the device: our history is not sealed to it, and no half of a file is
     * left in the folder. Mutation: leave the document.
     */
    @Test
    fun ourHistoryGoesOnlyToADeviceWeVouchFor() {
        old.live()
        directory = listOf(old.served(), new.served())
        runBlocking { old.pins.holdDirectoryOnly() }
        written.createNewFile()
        assertEquals(HistoryTransferState.Failed(sending = true, HistoryTransferFailure.NOT_VERIFIED), send())
        assertFalse(written.exists())
    }

    /** What stopped it is named. Mutation: any refusal of the target as `UNKNOWN`. */
    @Test
    fun aDeviceThatCannotReceiveIsNamed() {
        directory = listOf(old.served())
        assertEquals(HistoryTransferFailure.DEVICE_GONE, (send() as HistoryTransferState.Failed).failure)
        old.transfers.dismiss()
        directory = listOf(old.served(), new.device.served(old.device.vouch(new.device)))
        assertEquals(HistoryTransferFailure.DEVICE_NOT_READY, (send() as HistoryTransferState.Failed).failure)
    }

    /**
     * A file cut short: what came stays with its line in the chat list, and the person is told so;
     * the whole file adds the rest. Mutations: settle the chats only after a whole import; do not say `partly`.
     */
    @Test
    fun aFileCutShortKeepsWhatCame() {
        old.live()
        runBlocking { new.pins.holdScanned(old.device.fingerprint) }
        send()
        val whole = written.readBytes()
        written.writeBytes(whole.copyOf(whole.size - 1_000))
        assertEquals(HistoryTransferState.Failed(sending = false, HistoryTransferFailure.DAMAGED, partly = true), receive())
        assertEquals(new.context.getString(R.string.call_row_missed), new.preview())
        written.writeBytes(whole)
        assertEquals(0L, (receive() as HistoryTransferState.Received).messages)
        assertArrayEquals(track, new.transferred.read(TRACK))
    }

    /**
     * Over the network, on two connections: the chats, then the photo and the track. The names of
     * both devices meet without anyone passing one on. Mutations: offer under our own device's name;
     * send everything as the transcript; stop after the first connection; add up only the last one.
     */
    @Test
    fun theSameWifiCarriesTheWholeHistory() {
        old.live()
        runBlocking { new.pins.holdScanned(old.device.fingerprint) }
        new.transfers.receiveNearby()
        old.transfers.sendNearby(new.device.id)
        val sent = old.ended() as HistoryTransferState.Sent
        val got = new.ended() as HistoryTransferState.Received
        assertEquals(HistoryTransferState.Sent(sent.messages, media = 2, unsent = 1, mediaMissing = 0, nearby = true), sent)
        assertEquals(HistoryTransferState.Received(sent.messages, kept = 0, media = 2, mediaLeftOut = 0, nearby = true), got)
        assertTrue(sent.messages > 0)
        assertArrayEquals(photo, new.transferred.read(PHOTO))
        assertArrayEquals(track, new.transferred.read(TRACK))
        assertEquals(new.context.getString(R.string.call_row_missed), new.preview())
        assertEquals("the offer is off the network", emptyMap<String, Int>(), wifi.offered)
    }

    /**
     * A connection that ends without an answer was not the other device: the next one gets the same
     * offer, for the chats and for the files. Until then nothing is being sent. Mutations: take the
     * first connection that comes; say it runs before the answer.
     */
    @Test
    fun aConnectionDroppedUnansweredIsPassedOver() {
        old.live()
        runBlocking { new.pins.holdScanned(old.device.fingerprint) }
        wifi.racing = true
        old.transfers.sendNearby(new.device.id)
        runBlocking { withTimeout(5_000) { while (wifi.offered.isEmpty()) delay(5) } }
        Socket(InetAddress.getLoopbackAddress(), wifi.offered.values.single()).close()
        Thread.sleep(300)
        assertEquals(HistoryTransferState.Waiting(sending = true), old.transfers.state.value)
        new.transfers.receiveNearby()
        assertEquals(2L, (old.ended() as HistoryTransferState.Sent).media)
        assertEquals(2L, (new.ended() as HistoryTransferState.Received).media)
    }

    /** Refused before anybody comes for it. Mutation: make the export after the wait. */
    @Test
    fun nothingIsOfferedToADeviceWeDoNotVouchFor() {
        old.live()
        directory = listOf(old.served(), new.served())
        old.transfers.sendNearby(new.device.id)
        assertEquals(HistoryTransferState.Failed(sending = true, HistoryTransferFailure.NOT_VERIFIED, nearby = true), old.ended())
        assertEquals(0, wifi.offers)
    }

    /** The keys of a device just linked come a little later. Mutation: ask the directory once. */
    @Test
    fun aDeviceJustLinkedIsWaitedFor() {
        old.live()
        val whole = directory
        directory = listOf(old.served())
        runBlocking { new.pins.holdScanned(old.device.fingerprint) }
        new.transfers.receiveNearby()
        old.transfers.sendNearby(new.device.id)
        Thread.sleep(500)
        assertEquals(HistoryTransferState.Waiting(sending = true), old.transfers.state.value)
        directory = whole
        assertTrue(old.ended() is HistoryTransferState.Sent)
    }

    /**
     * An iPhone asked for the chats alone does not come back for the files: that is an outcome, not a
     * break. Mutation: say the connection was lost.
     */
    @Test
    fun chatsAloneAreAnOutcome() {
        old.live()
        val alone = Phone("alone", comesBackMs = 300)
        directory = listOf(old.served(), alone.served(old.device.vouch(alone.device)))
        runBlocking { alone.pins.holdScanned(old.device.fingerprint) }
        wifi.once = true
        alone.transfers.receiveNearby()
        old.transfers.sendNearby(alone.device.id)
        val got = alone.ended() as HistoryTransferState.Received
        assertTrue(got.chatsOnly)
        assertTrue(got.messages > 0)
    }

    /**
     * The other device goes after the chats: they stay, and the person is told it was the
     * connection. Mutation: name an early end `DAMAGED` here too.
     */
    @Test
    fun aConnectionLostKeepsWhatCame() {
        old.live()
        runBlocking { new.pins.holdScanned(old.device.fingerprint) }
        wifi.cutSecondAfter = 50_000
        new.transfers.receiveNearby()
        old.transfers.sendNearby(new.device.id)
        assertEquals(
            HistoryTransferState.Failed(sending = false, HistoryTransferFailure.CONNECTION_LOST, partly = true, nearby = true),
            new.ended(),
        )
        assertEquals("hello", runBlocking { new.stores.backing().messages.get("m-text")?.text })
    }

    /** The other device's signed "no". Mutation: read it as an empty history. */
    @Test
    fun aDeclinedHistoryIsSaidSo() {
        runBlocking { new.pins.holdScanned(old.device.fingerprint) }
        new.transfers.receiveNearby()
        runBlocking {
            val target = historyTarget(new.device.id, directory, null)
            val name = historyDiscoveryInstanceName(historyDiscoveryTag(ME, new.device.id))
            old.stores.withKey { backing, key ->
                val no = old.device.core.historyExport(
                    backing.core, historyAccountBytes(ME), false, HistoryContents.SKIP, target, key, old.downloads.path, emptyList(),
                )
                HistoryNearby(wifi).offered(name) { offer -> offer.accept().use { no.run(it, media = { null }) } }
            }
        }
        assertEquals(HistoryTransferState.Declined, new.ended())
    }

    /**
     * Waiting ends with its screen, and gives way to a file; a transfer that runs does neither.
     * Mutations: refuse a file while waiting; stop a running transfer in `stopWaiting`; say it is
     * over from inside the transfer, which a wait stopped at once never begins.
     */
    @Test
    fun waitingGivesWay() {
        old.live()
        runBlocking { new.pins.holdScanned(old.device.fingerprint) }
        send()
        new.transfers.receiveNearby()
        new.transfers.receive(place)
        assertTrue(new.ended() is HistoryTransferState.Received)
        new.transfers.stopWaiting()
        assertTrue("an outcome is not a wait", new.transfers.state.value is HistoryTransferState.Received)
        repeat(20) {
            new.transfers.receiveNearby()
            runBlocking { withTimeout(5_000) { new.transfers.state.first { it is HistoryTransferState.Waiting } } }
            new.transfers.stopWaiting()
            runBlocking { withTimeout(5_000) { new.transfers.state.first { it == HistoryTransferState.Idle } } }
        }
    }

    /**
     * A wait asked for again takes the first one's place, and the end of the first does not end it.
     * Mutation: let the one that gave way say it is over.
     */
    @Test
    fun aNewWaitOutlivesTheOneItReplaced() = runBlocking {
        repeat(3_000) { i ->
            new.transfers.receiveNearby()
            new.transfers.receiveNearby()
            withTimeout(5_000) { new.transfers.state.first { it is HistoryTransferState.Waiting } }
            yield()
            assertTrue("round $i", new.transfers.state.value is HistoryTransferState.Waiting)
        }
        new.transfers.stopWaiting()
        withTimeout(5_000) { new.transfers.state.first { it == HistoryTransferState.Idle } }
        Unit
    }

    /**
     * Asked for again and left at once: the second wait is cancelled before it had begun, and the
     * first one ends with it. Mutation: let the second end without ending the first.
     */
    @Test
    fun aWaitLeftAtOnceEndsTheOneItReplaced() {
        val door = HeldDispatcher()
        val work = CoroutineScope(SupervisorJob() + door)
        val left = Phone("left", work).transfers
        left.receiveNearby()
        door.hold()
        left.receiveNearby()
        left.stopWaiting()
        door.open()
        runBlocking { withTimeout(30_000) { work.coroutineContext.job.children.forEach { it.join() } } }
        assertEquals(HistoryTransferState.Idle, left.state.value)
    }

    /** Some other file. Mutation: map `Malformed` to `UNKNOWN`. */
    @Test
    fun anotherFileIsNotAHistory() {
        written.writeBytes(ByteArray(5_000) { 'x'.code.toByte() })
        assertEquals(HistoryTransferState.Failed(sending = false, HistoryTransferFailure.DAMAGED), receive())
    }

    private companion object {
        const val ME = CoreTestDevice.ACCOUNT
        const val PEER = "b0b00000-0000-4000-8000-000000000002"
        const val PHOTO = "11111111-0000-4000-8000-00000000000a"
        const val TRACK = "22222222-0000-4000-8000-00000000000b"
    }
}

/** Runs nothing between [hold] and [open]. */
private class HeldDispatcher : CoroutineDispatcher() {
    private val kept = mutableListOf<Pair<CoroutineContext, Runnable>>()
    private var held = false

    @Synchronized
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (held) kept += context to block else Dispatchers.IO.dispatch(context, block)
    }

    @Synchronized
    fun hold() {
        held = true
    }

    @Synchronized
    fun open() {
        held = false
        kept.forEach { (context, block) -> Dispatchers.IO.dispatch(context, block) }
        kept.clear()
    }
}

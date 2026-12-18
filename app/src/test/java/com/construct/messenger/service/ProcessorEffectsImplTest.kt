package com.construct.messenger.service

import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.local.AckStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.SessionStateStore
import com.construct.messenger.data.local.FakeChatStore
import com.construct.messenger.data.local.ChatRecord
import com.construct.messenger.data.local.FakeMessageStore
import com.construct.messenger.data.local.MessageRecord
import com.construct.messenger.data.local.FakeContactStore
import com.construct.messenger.data.local.ContactRecord
import com.construct.messenger.data.model.DeliveryStatus
import com.construct.messenger.util.ConversationId
import com.construct.messenger.util.EditWire
import com.construct.messenger.util.KnstFrame
import com.construct.messenger.util.TextWire
import com.construct.messenger.domain.usecase.ReceivingOpenUseCase
import com.construct.messenger.domain.usecase.SessionControlUseCase
import com.construct.messenger.util.SenderSyncRouting
import com.construct.messenger.util.coreMessageParts
import com.construct.messenger.util.splitParts
import com.construct.messenger.util.textPart
import com.construct.messenger.util.wholePart
import shared.proto.messaging.v1.Content.DeleteMessage
import shared.proto.messaging.v1.Content.DeleteScope
import uniffi.construct_core.CfeAction
import uniffi.construct_core.CfeIncomingEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import uniffi.construct_core.AvatarRef
import uniffi.construct_core.ProfileAvatar
import uniffi.construct_core.SharedProfile
import uniffi.construct_core.avatarRefEncode
import uniffi.construct_core.avatarRefRead
import uniffi.construct_core.sharedProfileEncode
import uniffi.construct_core.sharedProfileRead
import shared.proto.core.v1.EnvelopeOuterClass.ContentType
import org.junit.Test
import java.util.UUID
import shared.proto.messaging.v1.Content.MessageContent
import shared.proto.messaging.v1.Content.ReactionAction
import shared.proto.messaging.v1.Content.ReactionMessage
import shared.proto.messaging.v1.Content.TextMessage
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.wheneverBlocking
import org.mockito.kotlin.whenever

class ProcessorEffectsImplTest {

    private val myId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val peer = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    private val alerts = FakeAlerts()

    /** Just enough to receive text messages: store fakes and a known local account. */
    private class Inbox(alerts: IncomingAlerts, myId: String) {
        val chats = FakeChatStore()
        val messages = FakeMessageStore(peerOf = { chats.get(it)?.peerId })
        val users = FakeContactStore()
        val acks = FakeAckStore()
        val partStore = com.construct.messenger.data.local.CoreMessagePartStore(uniffi.construct_core.LocalStore.inMemory(ByteArray(32) { 1 }))
        val reactions = com.construct.messenger.data.local.FakeReactionStore(messages)
        val callSignals = com.construct.messenger.calls.CallSignalInbox()
        /** What auto-download was told arrived: the media kind of each stored message. */
        val arrived = mutableListOf<String?>()
        val avatars = RecordingAvatars()
        val sessionManager = mock<SessionManager>()
        val receipts = mock<DeliveryReceipts>()
        /** What read sync was told: markers (and from whom), and arrivals. */
        val readState = RecordingReadState()
        val effects = ProcessorEffectsImpl(
            cryptoManager = mock<CryptoManager>(),
            keystoreManager = mock<KeystoreManager>().also { whenever(it.getUserId()).thenReturn(myId) },
            messages = messages,
            chats = chats,
            contacts = users,
            ackStore = acks,
            sessionStateStore = mock(),
            sessionManager = sessionManager,
            sessionControl = mock(),
            receipts = receipts,
            sendContactCard = mock(),
            addressBook = mock(),
            intake = mock(),
            receivingOpen = mock(),
            actionExecutor = { mock<CfeTimerBridge>() },
            pendingResends = mock(),
            held = HeldEnvelopes(),
            alerts = alerts,
            parts = MessageParts(partStore),
            mediaPreview = { if (it.caption.isNotBlank()) it.caption else "Photo" },
            contactAvatars = avatars,
            reactions = reactions,
            callSignals = callSignals,
            mediaArrivals = { kind, _ -> arrived += kind },
            readState = readState,
        )
    }

    class RecordingReadState : com.construct.messenger.readsync.ReadState {
        val markers = mutableListOf<Boolean>()
        val arrivals = mutableListOf<com.construct.messenger.readsync.ReadSync.Boundary>()
        var readAlready = false
        override fun isRead(partner: String, message: com.construct.messenger.readsync.ReadSync.Boundary) = readAlready
        override suspend fun arrived(partner: String, message: com.construct.messenger.readsync.ReadSync.Boundary, onScreen: Boolean) {
            arrivals += message
        }
        override suspend fun markers(payload: ByteArray, fromOwnAccount: Boolean, myId: String) {
            markers += fromOwnAccount
        }
    }

    /**
     * Read markers count as ours only when the device whose session opened them is one of this
     * account's (TODO 153). Mutation: trust every sender — a contact's marker reads as ours.
     */
    @Test
    fun `read markers are ours only from a device of this account`() = kotlinx.coroutines.test.runTest {
        val inbox = Inbox(alerts, myId)
        val sibling = "dev-own"
        val theirs = "dev-peer"
        wheneverBlocking { inbox.sessionManager.accountIdForDevice(sibling) }.thenReturn(myId)
        wheneverBlocking { inbox.sessionManager.accountIdForDevice(theirs) }.thenReturn(peer)
        inbox.effects.onControlFrame(sibling, "r1", ContentType.CONTENT_TYPE_READ_SYNC_VALUE, ByteArray(0))
        inbox.effects.onControlFrame(theirs, "r2", ContentType.CONTENT_TYPE_READ_SYNC_VALUE, ByteArray(0))
        inbox.effects.onControlFrame("dev-unknown", "r3", ContentType.CONTENT_TYPE_READ_SYNC_VALUE, ByteArray(0))
        assertEquals(listOf(true, false, false), inbox.readState.markers)
    }

    /**
     * Our own send handed back is not a message from anyone: no row, no chat, no alert, no
     * receipt, and it is acked. Mutation: drop the check — each self-send shows twice (2026-11-23).
     */
    @Test
    fun `a message from our own account is dropped`() = runTest {
        val inbox = Inbox(alerts, myId)
        wheneverBlocking { inbox.sessionManager.accountIdForDevice("dev-us") }.thenReturn(myId)
        inbox.effects.onDecrypted("dev-us", "self1", textPart("hi"), envelopeSeconds = 1_700_000_000)
        assertTrue(inbox.messages.rows.isEmpty())
        assertTrue(inbox.chats.rows.isEmpty())
        verifyBlocking(inbox.receipts, never()) { owe(any(), any()) }
        assertTrue(inbox.acks.isProcessed("self1"))
    }

    /** A sibling's copy for a chat with ourselves makes none here. Mutation: drop the check. */
    @Test
    fun `a sender-sync for a chat with ourselves is dropped`() = runTest {
        val inbox = Inbox(alerts, myId)
        wheneverBlocking { inbox.sessionManager.accountIdForDevice("dev-us") }.thenReturn(myId)
        inbox.effects.onSenderSync("dev-us", "ss1", wholePart(SenderSyncRouting.encode(myId, TextWire.encode("hi")), KnstFrame.TYPE_SENDER_SYNC), 0L)
        assertTrue(inbox.messages.rows.isEmpty())
        assertTrue(inbox.chats.rows.isEmpty())
        assertTrue(inbox.acks.isProcessed("ss1"))
    }

    /** A message read already on another device of ours arrives with no count and no alert (TODO 153). */
    @Test
    fun `a message read elsewhere arrives read, placed by its envelope time`() = kotlinx.coroutines.test.runTest {
        val inbox = Inbox(alerts, myId)
        inbox.readState.readAlready = true
        inbox.effects.onDecrypted(peer, "m1", textPart("hi"), envelopeSeconds = 1_700_000_000)
        assertEquals(0, inbox.chats.get(com.construct.messenger.util.ConversationId.direct(myId, peer))!!.unreadCount)
        assertEquals(1_700_000_000_000L, inbox.readState.arrivals.single().sentAtMs)
    }

    /**
     * A contact card from a contact files their address on their row; the card is not a bubble.
     * Mutation: drop the card branch in `onControlFrame` — this reddens.
     */
    @Test
    fun `a contact card pins the sender's address`() = runTest {
        val users = FakeContactStore().also { it.rows[peer] = ContactRecord(id = peer, isContact = true) }
        val keystore = mock<KeystoreManager>().also { whenever(it.getUserId()).thenReturn(myId) }
        val messages = FakeMessageStore()
        val effects = ProcessorEffectsImpl(
            cryptoManager = mock<CryptoManager>(),
            keystoreManager = keystore,
            messages = messages,
            chats = FakeChatStore(),
            contacts = users,
            ackStore = FakeAckStore(),
            sessionStateStore = mock(),
            sessionManager = mock(),
            sessionControl = mock(),
            receipts = mock(),
            sendContactCard = mock(),
            addressBook = com.construct.messenger.invite.AccountAddressBook(
                users,
                keystore,
                com.construct.messenger.security.SecurityNotices(users, com.construct.messenger.data.local.ChatPresence()),
            ),
            intake = mock(),
            receivingOpen = mock(),
            actionExecutor = { mock<CfeTimerBridge>() },
            pendingResends = mock(),
            held = HeldEnvelopes(),
            alerts = alerts,
            parts = coreMessageParts(),
            mediaPreview = { if (it.caption.isNotBlank()) it.caption else "Photo" },
            contactAvatars = RecordingAvatars(),
            reactions = mock(),
            callSignals = com.construct.messenger.calls.CallSignalInbox(),
        )
        val address = ByteArray(32) { 0x5A }
        val card = uniffi.construct_core.contactCardEncode(uniffi.construct_core.ContactCard(intakeKey = null, accountAddress = address, intakeGeneration = 0u))
        effects.onControlFrame(peer, "card-1", shared.proto.core.v1.EnvelopeOuterClass.ContentType.CONTENT_TYPE_CONTACT_CARD_VALUE, card)
        org.junit.Assert.assertArrayEquals(address, users.rows[peer]?.accountAddress)
        org.junit.Assert.assertTrue("a card is not a bubble", messages.rows.isEmpty())
    }

    @Test
    fun `a contact card hands over the sender's intake key`() = runTest {
        val users = FakeContactStore().also { it.rows[peer] = ContactRecord(id = peer, isContact = true) }
        val keystore = mock<KeystoreManager>().also { whenever(it.getUserId()).thenReturn(myId) }
        val messages = FakeMessageStore()
        val intake = mock<com.construct.messenger.stealth.IntakeCredentials>()
        val effects = ProcessorEffectsImpl(
            cryptoManager = mock<CryptoManager>(),
            keystoreManager = keystore,
            messages = messages,
            chats = FakeChatStore(),
            contacts = users,
            ackStore = FakeAckStore(),
            sessionStateStore = mock(),
            sessionManager = mock(),
            sessionControl = mock(),
            receipts = mock(),
            sendContactCard = mock(),
            addressBook = com.construct.messenger.invite.AccountAddressBook(
                users,
                keystore,
                com.construct.messenger.security.SecurityNotices(users, com.construct.messenger.data.local.ChatPresence()),
            ),
            intake = intake,
            receivingOpen = mock(),
            actionExecutor = { mock<CfeTimerBridge>() },
            pendingResends = mock(),
            held = HeldEnvelopes(),
            alerts = alerts,
            parts = coreMessageParts(),
            mediaPreview = { if (it.caption.isNotBlank()) it.caption else "Photo" },
            contactAvatars = RecordingAvatars(),
            reactions = mock(),
            callSignals = com.construct.messenger.calls.CallSignalInbox(),
        )
        val address = ByteArray(32) { 0x5A }
        val card = uniffi.construct_core.contactCardEncode(uniffi.construct_core.ContactCard(intakeKey = ByteArray(32) { 7 }, accountAddress = address, intakeGeneration = 0u))
        effects.onControlFrame(peer, "card-1", shared.proto.core.v1.EnvelopeOuterClass.ContentType.CONTENT_TYPE_CONTACT_CARD_VALUE, card)
        org.mockito.kotlin.verify(intake).recordPeerKey(org.mockito.kotlin.eq(peer), org.mockito.kotlin.argThat { key.size == 32 && key.all { it == 7.toByte() } && generation == 0u })
    }

    @Test
    fun `an unseen message counts as unread and raises one notification`() = runTest {
        val inbox = Inbox(alerts, myId)
        inbox.effects.onDecrypted(peer, "m1", textPart("hi"))
        inbox.effects.onDecrypted(peer, "m2", textPart("again"))

        assertEquals(2, inbox.chats.rows[ConversationId.direct(myId, peer)]?.unreadCount)
        assertEquals(listOf(peer, peer), alerts.raised)
    }

    /**
     * A message of a type this version does not know is one row saying so (todo 427): no text,
     * counted unread and announced once for all its parts, receipted like a message — it arrived.
     * Mutation: store it as a regular row, write a row per part, or drop the receipt — this reddens.
     */
    @Test
    fun `a message this version cannot show is one placeholder row`() = runTest {
        val inbox = Inbox(alerts, myId)
        val id = "11111111-1111-4111-8111-111111111111"
        inbox.effects.onUnsupported(peer, "env-1", id, 31, 1_000, ownDeviceCopy = false)
        inbox.effects.onUnsupported(peer, "env-2", id, 31, 1_000, ownDeviceCopy = false)

        val row = inbox.messages.rows[id]
        assertEquals(com.construct.messenger.data.local.CONTENT_TYPE_UNSUPPORTED, row?.contentType)
        assertEquals("", row?.text)
        assertEquals(false, row?.isSentByMe)
        assertEquals(1, inbox.messages.rows.size)
        assertEquals(1, inbox.chats.rows[ConversationId.direct(myId, peer)]?.unreadCount)
        assertEquals(listOf(peer), alerts.raised)
        assertTrue("shown in the transcript and the chat list", com.construct.messenger.data.local.isListedContentType(row!!.contentType))
        assertTrue(inbox.acks.isProcessed("env-1"))
        assertTrue(inbox.acks.isProcessed("env-2"))
        verifyBlocking(inbox.receipts, org.mockito.kotlin.atLeastOnce()) { owe(peer, id) }
    }

    /**
     * A blocked sender's placeholder is dropped as their messages are, and one from our own other
     * device names no chat: no row, no receipt, recorded. Mutation: drop either check — this reddens.
     */
    @Test
    fun `a placeholder from a blocked sender or our own device is not written`() = runTest {
        val inbox = Inbox(alerts, myId)
        inbox.users.rows[peer] = ContactRecord(id = peer, displayName = "p", isContact = true, isBlocked = true)
        inbox.effects.onUnsupported(peer, "env-1", "11111111-1111-4111-8111-111111111111", 31, 0, ownDeviceCopy = false)
        inbox.effects.onUnsupported("dev-own", "env-2", "22222222-2222-4222-8222-222222222222", 31, 0, ownDeviceCopy = true)

        assertTrue(inbox.messages.rows.isEmpty())
        assertTrue(inbox.acks.isProcessed("env-1"))
        assertTrue(inbox.acks.isProcessed("env-2"))
        org.mockito.kotlin.verifyNoInteractions(inbox.receipts)
    }

    @Test
    fun `a redelivered message is neither counted nor announced twice`() = runTest {
        val inbox = Inbox(alerts, myId)
        inbox.effects.onDecrypted(peer, "m1", textPart("hi"))
        inbox.effects.onDecrypted(peer, "m1", textPart("hi"))

        assertEquals(1, inbox.chats.rows[ConversationId.direct(myId, peer)]?.unreadCount)
        assertEquals(1, alerts.raised.size)
    }

    @Test
    fun `a message into the chat on screen is read as it lands`() = runTest {
        alerts.visible = peer
        val inbox = Inbox(alerts, myId)
        val chatId = "33333333-3333-4333-8333-333333333333"
        inbox.chats.insert(ChatRecord(chatId, peer))
        inbox.effects.onDecrypted(peer, "m1", textPart("hi"))

        assertEquals("hi", inbox.messages.rows["m1"]?.text)
        assertEquals(chatId, inbox.messages.rows["m1"]?.chatId)
        assertEquals("hi", inbox.chats.rows[chatId]?.lastMessageText)
        assertEquals(0, inbox.chats.rows[chatId]?.unreadCount)
        assertTrue(alerts.raised.isEmpty())
    }

    @Test
    fun `onDecrypted persists message chat and contact`() = runTest {
        val messages = FakeMessageStore()
        val chats = FakeChatStore()
        val users = FakeContactStore()
        val acks = FakeAckStore()
        val keystore: KeystoreManager = mock()
        whenever(keystore.getUserId()).thenReturn(myId)

        val effects = ProcessorEffectsImpl(
            cryptoManager = mock<CryptoManager>(),
            keystoreManager = keystore,
            messages = messages,
            chats = chats,
            contacts = users,
            ackStore = acks,
            sessionStateStore = mock(),
            sessionManager = mock(),
            sessionControl = mock(),
            receipts = mock(),
            sendContactCard = mock(),
            addressBook = mock(),
            intake = mock(),
            receivingOpen = mock(),
            actionExecutor = { mock<CfeTimerBridge>() },
            pendingResends = mock(),
            held = HeldEnvelopes(),
            alerts = alerts,
            parts = coreMessageParts(),
            mediaPreview = { if (it.caption.isNotBlank()) it.caption else "Photo" },
            contactAvatars = RecordingAvatars(),
            reactions = mock(),
            callSignals = com.construct.messenger.calls.CallSignalInbox(),
        )

        effects.onDecrypted(peer, "msg-1", textPart("hello"))

        val chatId = ConversationId.direct(myId, peer)
        assertEquals("hello", messages.rows["msg-1"]?.text)
        assertEquals(chatId, messages.rows["msg-1"]?.chatId)
        assertEquals(peer, chats.rows[chatId]?.peerId)
        assertEquals(1, chats.rows[chatId]?.unreadCount)
        assertEquals(peer, users.rows[peer]?.id)
        assertTrue(acks.isProcessed("msg-1"))
    }

    /** Mutation: store the sender's clock instead of the book's key — this reddens. */
    @Test
    fun `a message is stored in the server order its envelope arrived with`() = runTest {
        val messages = FakeMessageStore()
        val chats = FakeChatStore()
        val users = FakeContactStore()
        val acks = FakeAckStore()
        val book = ServerOrderBook().also { it.remember("MSG-1", com.construct.messenger.util.ServerMessageOrder.key(1_760_000_000_000, 3)) }
        val keystore: KeystoreManager = mock()
        whenever(keystore.getUserId()).thenReturn(myId)

        val effects = ProcessorEffectsImpl(
            cryptoManager = mock<CryptoManager>(),
            keystoreManager = keystore,
            messages = messages,
            chats = chats,
            contacts = users,
            ackStore = acks,
            sessionStateStore = mock(),
            sessionManager = mock(),
            sessionControl = mock(),
            receipts = mock(),
            sendContactCard = mock(),
            addressBook = mock(),
            intake = mock(),
            receivingOpen = mock(),
            actionExecutor = { mock<CfeTimerBridge>() },
            pendingResends = mock(),
            held = HeldEnvelopes(),
            alerts = alerts,
            parts = coreMessageParts(),
            mediaPreview = { if (it.caption.isNotBlank()) it.caption else "Photo" },
            contactAvatars = RecordingAvatars(),
            reactions = mock(),
            callSignals = com.construct.messenger.calls.CallSignalInbox(),
            orderBook = book,
        )

        effects.onDecrypted(peer, "msg-1", textPart("hello"))
        effects.onDecrypted(peer, "msg-2", textPart("no key"))

        assertEquals("00000001760000000000-00000000000000000003", messages.rows["msg-1"]?.orderKey)
        // Its key gone (a restart, a chunked message): at its own time, as iOS stores a row with no position.
        assertTrue(messages.rows["msg-2"]!!.orderKey.endsWith("-00000000000000000000-msg-2"))
    }

    @Test
    fun `onSenderSync strips SSR1 and persists sent copy under base id`() = runTest {
        val messages = FakeMessageStore()
        val chats = FakeChatStore()
        val users = FakeContactStore()
        val acks = FakeAckStore()
        val keystore: KeystoreManager = mock()
        whenever(keystore.getUserId()).thenReturn(myId)
        val effects = ProcessorEffectsImpl(
            cryptoManager = mock<CryptoManager>(),
            keystoreManager = keystore,
            messages = messages,
            chats = chats,
            contacts = users,
            ackStore = acks,
            sessionStateStore = mock(),
            sessionManager = mock(),
            sessionControl = mock(),
            receipts = mock(),
            sendContactCard = mock(),
            addressBook = mock(),
            intake = mock(),
            receivingOpen = mock(),
            actionExecutor = { mock<CfeTimerBridge>() },
            pendingResends = mock(),
            held = HeldEnvelopes(),
            alerts = alerts,
            parts = coreMessageParts(),
            mediaPreview = { if (it.caption.isNotBlank()) it.caption else "Photo" },
            contactAvatars = RecordingAvatars(),
            reactions = mock(),
            callSignals = com.construct.messenger.calls.CallSignalInbox(),
        )
        val baseId = "550e8400-e29b-41d4-a716-446655440000"
        val content = MessageContent.newBuilder()
            .setText(TextMessage.newBuilder().setText("mirrored"))
            .build()
            .toByteArray()
        val routed = wholePart(SenderSyncRouting.encode(peer, content), KnstFrame.TYPE_SENDER_SYNC, UUID.fromString(baseId))

        val chatId = "33333333-3333-4333-8333-333333333333"
        chats.insert(ChatRecord(chatId, peer))
        effects.onSenderSync(
            contactId = "source-device-opaque",
            messageId = "$baseId-ss-0123456789abcdef",
            part = routed,
            envelopeSeconds = 1_700_000_000L,
        )
        assertEquals("mirrored", messages.rows[baseId]?.text)
        assertEquals(true, messages.rows[baseId]?.isSentByMe)
        // The envelope's seconds, as milliseconds. Mutation: store them unconverted — 1970.
        assertEquals(1_700_000_000_000L, messages.rows[baseId]?.timestampMs)
        assertEquals(chatId, messages.rows[baseId]?.chatId)
        assertEquals(0, chats.rows[chatId]?.unreadCount)
        assertTrue(acks.isProcessed("$baseId-ss-0123456789abcdef"))
    }

    /**
     * A copy from a build that wrote milliseconds into the envelope's seconds is from the far
     * future: it is dated now, not where it claims. Mutation: drop the clamp — this reddens.
     */
    @Test
    fun `a sibling copy from the future is dated now`() = runTest {
        val inbox = Inbox(alerts, myId)
        val id = UUID.randomUUID()
        val content = MessageContent.newBuilder().setText(TextMessage.newBuilder().setText("old build")).build().toByteArray()
        val before = System.currentTimeMillis()

        inbox.effects.onSenderSync(
            "sibling", "$id-ss-0123456789abcdef",
            wholePart(SenderSyncRouting.encode(peer, content), KnstFrame.TYPE_SENDER_SYNC, id),
            envelopeSeconds = 1_700_000_000_000L,
        )

        val at = inbox.messages.rows[id.toString()]!!.timestampMs
        assertTrue(at in before..System.currentTimeMillis())
    }

    /** A profile as the core names it (core 0.30): `ControlFrameDecrypted`, body without the header. */
    private suspend fun Inbox.profile(messageId: String, name: String, editedAtMs: Long, avatar: ProfileAvatar) =
        effects.onControlFrame(peer, messageId, ContentType.CONTENT_TYPE_PROFILE_VALUE, sharedProfileEncode(SharedProfile(name, editedAtMs.toULong(), avatar)))

    private val avatarRef = AvatarRef("m-1", "https://media.example/m-1", ByteArray(32) { 3 }, "image/jpeg")

    /**
     * Type 29: applied by version, the avatar by its state, no bubble. Mutation: compare `>=` —
     * the replayed profile renames again and this reddens.
     */
    @Test
    fun `a typed profile applies only when newer, and names its avatar to fetch`() = runTest {
        val inbox = Inbox(alerts, myId)
        inbox.users.rows[peer] = ContactRecord(id = peer, displayName = "quick hotfix", isContact = true)

        inbox.profile("p1", "Konstantin", 20, ProfileAvatar.Set(avatarRef))
        var row = inbox.users.rows[peer]!!
        assertEquals("Konstantin", row.displayName)
        assertTrue(row.isSharingWithMe)
        assertEquals(20L, row.profileEditedAtMs)
        org.junit.Assert.assertArrayEquals(avatarRefEncode(avatarRef), row.pendingAvatarRef)
        assertEquals(listOf(peer), inbox.avatars.fetched)

        // The same version again, then an older one: neither changes anything.
        inbox.profile("p2", "Old Name", 20, ProfileAvatar.Removed)
        inbox.profile("p3", "Older Name", 19, ProfileAvatar.Removed)
        row = inbox.users.rows[peer]!!
        assertEquals("Konstantin", row.displayName)
        assertTrue(row.pendingAvatarRef != null)

        assertTrue(inbox.messages.rows.isEmpty())
        assertTrue(listOf("p1", "p2", "p3").all { inbox.acks.isProcessed(it) })
    }

    /** `removed` clears the avatar and anything still pending — the hole TODO 92 found. */
    @Test
    fun `a typed profile with the avatar removed clears it`() = runTest {
        val inbox = Inbox(alerts, myId)
        inbox.users.rows[peer] = ContactRecord(
            id = peer, isContact = true, avatarData = byteArrayOf(1), profileEditedAtMs = 5,
            pendingAvatarRef = avatarRefEncode(avatarRef), pendingAvatarSinceMs = 1,
        )
        inbox.profile("p1", "K", 6, ProfileAvatar.Removed)
        val row = inbox.users.rows[peer]!!
        assertNull(row.avatarData)
        assertNull(row.pendingAvatarRef)
        assertTrue(inbox.avatars.fetched.isEmpty())
    }

    @Test
    fun `a typed profile from someone with no row adds no one`() = runTest {
        val inbox = Inbox(alerts, myId)
        inbox.profile("p1", "Stranger", 1, ProfileAvatar.Unchanged)
        assertTrue(inbox.users.rows.isEmpty())
        assertTrue(inbox.acks.isProcessed("p1"))
    }

    @Test
    fun `incoming text is stored under the knst id, not the envelope id`() = runTest {
        val inbox = Inbox(alerts, myId)
        val id = UUID.fromString("11111111-1111-4111-8111-111111111111")
        val frame = wholePart(TextWire.encode("hi"), KnstFrame.TYPE_E2EE_SIGNAL, id)
        inbox.effects.onDecrypted(peer, "envelope-rewritten", frame)

        assertEquals("hi", inbox.messages.rows[id.toString()]?.text)
        assertNull(inbox.messages.rows["envelope-rewritten"])
        // Their phone knows the message by that id too. Mutations: owe nothing; owe the envelope id.
        verifyBlocking(inbox.receipts) { owe(peer, inbox.messages.rows.keys.single()) }
    }

    @Test
    fun `an edit replaces the authors text and adds no bubble`() = runTest {
        val inbox = Inbox(alerts, myId)
        val id = UUID.fromString("22222222-2222-4222-8222-222222222222")
        inbox.effects.onDecrypted(
            peer,
            "env",
            wholePart(TextWire.encode("before"), KnstFrame.TYPE_E2EE_SIGNAL, id),
        )
        val chatId = ConversationId.direct(myId, peer)
        inbox.effects.onDecrypted(
            peer,
            "env-edit",
            wholePart(EditWire.encode(id.toString(), "after"), KnstFrame.TYPE_E2EE_SIGNAL, UUID.randomUUID()),
        )

        assertEquals("after", inbox.messages.rows[id.toString()]?.text)
        assertTrue(inbox.messages.rows[id.toString()]!!.isEdited)
        assertEquals(1, inbox.messages.rows.size)
        assertEquals(1, inbox.chats.rows[chatId]?.unreadCount)
        assertEquals("after", inbox.chats.rows[chatId]?.lastMessageText)
    }

    /**
     * A call signal the core opened reaches the call machine when a contact sent it, and is
     * dropped when a stranger did; acknowledged either way. Mutation: deliver without the contact
     * check — the stranger's ring gets through.
     */
    @Test
    fun `a call signal from a contact is delivered, from a stranger dropped`() = runTest {
        val inbox = Inbox(alerts, myId)
        inbox.users.rows[peer] = ContactRecord(id = peer, isContact = true)
        val got = mutableListOf<com.construct.messenger.calls.CallSignalInbox.Incoming>()
        val job = backgroundScope.launch(kotlinx.coroutines.Dispatchers.Unconfined) { inbox.callSignals.signals.collect { got += it } }
        val signal = com.construct.messenger.calls.CallSignalWire.ringing("call-1", "dev", 1)

        inbox.effects.onCallSignal(peer, "sig-1", signal.toByteArray())
        val stranger = "cccccccc-cccc-cccc-cccc-cccccccccccc"
        inbox.effects.onCallSignal(stranger, "sig-2", signal.toByteArray())

        assertEquals(1, got.size)
        assertEquals(peer, got[0].accountId)
        assertEquals("call-1", got[0].signal.callId)
        assertTrue(inbox.acks.isProcessed("sig-1"))
        assertTrue(inbox.acks.isProcessed("sig-2"))
        assertTrue(inbox.messages.rows.isEmpty())
        job.cancel()
    }

    /**
     * The core names every silent control frame itself, so one arriving as a decrypted message is
     * dropped and acknowledged — never rung, never applied, never kept, never a bubble. Mutation:
     * drop the type check in `onDecrypted` — the part of one stays in the store.
     */
    @Test
    fun `a control frame in a decrypted message is dropped, not handled`() = runTest {
        val inbox = Inbox(alerts, myId)
        inbox.users.rows[peer] = ContactRecord(id = peer, displayName = "before", isContact = true)
        val got = mutableListOf<com.construct.messenger.calls.CallSignalInbox.Incoming>()
        val job = backgroundScope.launch(kotlinx.coroutines.Dispatchers.Unconfined) { inbox.callSignals.signals.collect { got += it } }
        val signal = wholePart(
            com.construct.messenger.calls.CallSignalWire.ringing("call-1", "dev", 1).toByteArray(),
            KnstFrame.TYPE_CALL_SIGNAL,
            UUID.fromString("22222222-2222-4222-8222-222222222222"),
        )
        val profile = wholePart(
            sharedProfileEncode(SharedProfile("after", 9u, ProfileAvatar.Removed)), ContentType.CONTENT_TYPE_PROFILE_VALUE, UUID.randomUUID(),
        )

        inbox.effects.onDecrypted(peer, "env-1", signal)
        inbox.effects.onDecrypted(peer, "env-2", profile)
        // Nobody sends a control message in parts: one is not kept to wait for the others.
        val oversized = splitParts(ByteArray(5000), ContentType.CONTENT_TYPE_PROFILE_VALUE, UUID.randomUUID())
        inbox.effects.onDecrypted(peer, "env-3", oversized[0])
        assertTrue(inbox.partStore.giveUp(Long.MAX_VALUE).isEmpty())
        assertTrue(inbox.acks.isProcessed("env-3"))

        assertTrue(got.isEmpty())
        assertEquals("before", inbox.users.rows[peer]?.displayName)
        assertTrue(inbox.acks.isProcessed("env-1"))
        assertTrue(inbox.acks.isProcessed("env-2"))
        assertTrue(inbox.messages.rows.isEmpty())
        job.cancel()
    }

    /**
     * The core names the peer of a control frame by the device whose session opened it; the
     * profile lands on the account. Mutation: file it under the action's contact id — no row
     * matches the device, nothing is renamed, this reddens (iOS lost every call signal this way
     * with 0.29, construct-ios #49).
     */
    @Test
    fun `a control frame named by a device lands on its account`() = runTest {
        val inbox = Inbox(alerts, myId)
        inbox.users.rows[peer] = ContactRecord(id = peer, displayName = "before", isContact = true)
        val device = "dddddddd-dddd-dddd-dddd-dddddddddddd"
        org.mockito.kotlin.wheneverBlocking { inbox.sessionManager.accountIdForDevice(device) }.thenReturn(peer)

        inbox.effects.onControlFrame(device, "p1", ContentType.CONTENT_TYPE_PROFILE_VALUE, sharedProfileEncode(SharedProfile("after", 9u, ProfileAvatar.Removed)))

        assertEquals("after", inbox.users.rows[peer]?.displayName)
        assertTrue(inbox.acks.isProcessed("p1"))
    }

    /**
     * A blocked contact reaches nothing: its control frames are not applied and its messages not
     * stored or receipted, both acknowledged so the queue drains. Mutation: drop either block
     * check — the profile renames or the bubble appears, and this reddens.
     */
    @Test
    fun `a blocked contact's frames and messages are dropped`() = runTest {
        val inbox = Inbox(alerts, myId)
        inbox.users.rows[peer] = ContactRecord(id = peer, displayName = "before", isContact = true, isBlocked = true)

        inbox.effects.onControlFrame(peer, "p1", ContentType.CONTENT_TYPE_PROFILE_VALUE, sharedProfileEncode(SharedProfile("after", 9u, ProfileAvatar.Removed)))
        inbox.effects.onDecrypted(peer, "m1", textPart("hi"))

        assertEquals("before", inbox.users.rows[peer]?.displayName)
        assertTrue(inbox.messages.rows.isEmpty())
        assertTrue(inbox.acks.isProcessed("p1"))
        assertTrue(inbox.acks.isProcessed("m1"))
        org.mockito.kotlin.verifyNoInteractions(inbox.receipts)
    }

    /** A receipt the core named marks our message delivered. */
    @Test
    fun `a receipt frame marks our message delivered`() = runTest {
        val inbox = Inbox(alerts, myId)
        inbox.messages.rows["ours-1"] = MessageRecord(
            id = "ours-1", chatId = "c", text = "x", isSentByMe = true, timestampMs = 1,
            deliveryStatus = com.construct.messenger.data.model.DeliveryStatus.SENT,
        )
        val receipt = shared.proto.signaling.v1.Presence.DeliveryReceipt.newBuilder()
            .setDirect(shared.proto.signaling.v1.Presence.DirectReceipt.newBuilder().addMessageIds("ours-1"))
            .build().toByteArray()

        inbox.effects.onControlFrame(peer, "r1", ContentType.CONTENT_TYPE_DELIVERY_RECEIPT_VALUE, receipt)

        assertEquals(com.construct.messenger.data.model.DeliveryStatus.DELIVERED, inbox.messages.rows["ours-1"]?.deliveryStatus)
        assertTrue(inbox.acks.isProcessed("r1"))
    }

    /** The store's own rule (`delivery_receipt::read`): the peer's receipt is not about what they sent us. */
    @Test
    fun `a receipt naming a message we received changes nothing`() = runTest {
        val inbox = Inbox(alerts, myId)
        inbox.messages.rows["theirs-1"] = MessageRecord(
            id = "theirs-1", chatId = "c", text = "x", isSentByMe = false, timestampMs = 1,
            deliveryStatus = com.construct.messenger.data.model.DeliveryStatus.SENT,
        )
        val receipt = shared.proto.signaling.v1.Presence.DeliveryReceipt.newBuilder()
            .setDirect(shared.proto.signaling.v1.Presence.DirectReceipt.newBuilder().addMessageIds("theirs-1"))
            .build().toByteArray()

        inbox.effects.onControlFrame(peer, "r2", ContentType.CONTENT_TYPE_DELIVERY_RECEIPT_VALUE, receipt)

        assertEquals(com.construct.messenger.data.model.DeliveryStatus.SENT, inbox.messages.rows["theirs-1"]?.deliveryStatus)
        assertTrue(inbox.acks.isProcessed("r2"))
    }

    /**
     * The receipt is filed under the account, not the device whose session opened it: the message
     * went to the account. Mutation: pass `contactId` — the status stays "sent".
     */
    @Test
    fun `a receipt from any device of the peer is the account's`() = runTest {
        val inbox = Inbox(alerts, myId)
        val device = "d".repeat(32)
        wheneverBlocking { inbox.sessionManager.accountIdForDevice(device) }.thenReturn(peer)
        inbox.chats.insert(ChatRecord(id = "c", peerId = peer))
        val ours = "6822f099-b9cc-404b-bff8-750b553f1c5d"
        inbox.messages.insert(
            MessageRecord(id = ours, chatId = "c", text = "x", isSentByMe = true, timestampMs = 1, deliveryStatus = DeliveryStatus.SENT),
        )
        val receipt = shared.proto.signaling.v1.Presence.DeliveryReceipt.newBuilder()
            .setDirect(shared.proto.signaling.v1.Presence.DirectReceipt.newBuilder().addMessageIds(ours))
            .build().toByteArray()

        inbox.effects.onControlFrame(device, "r4", ContentType.CONTENT_TYPE_DELIVERY_RECEIPT_VALUE, receipt)

        assertEquals(DeliveryStatus.DELIVERED, inbox.messages.get(ours)?.deliveryStatus)
    }

    /** iOS matches receipt ids case-insensitively; an upper-case id still finds our row. */
    @Test
    fun `a receipt id in another case still marks our message`() = runTest {
        val inbox = Inbox(alerts, myId)
        inbox.messages.rows["ours-2"] = MessageRecord(
            id = "ours-2", chatId = "c", text = "x", isSentByMe = true, timestampMs = 1,
            deliveryStatus = com.construct.messenger.data.model.DeliveryStatus.SENT,
        )
        val receipt = shared.proto.signaling.v1.Presence.DeliveryReceipt.newBuilder()
            .setDirect(shared.proto.signaling.v1.Presence.DirectReceipt.newBuilder().addMessageIds("OURS-2"))
            .build().toByteArray()

        inbox.effects.onControlFrame(peer, "r3", ContentType.CONTENT_TYPE_DELIVERY_RECEIPT_VALUE, receipt)

        assertEquals(com.construct.messenger.data.model.DeliveryStatus.DELIVERED, inbox.messages.rows["ours-2"]?.deliveryStatus)
    }

    /**
     * A reaction is metadata on its target: applied under the peer's account, never a row. From a
     * sibling device it is ours. Mutation: drop either reaction branch — its message turns into
     * nothing at all and the reaction stays.
     */
    @Test
    fun `a reaction is applied under its reactor and adds no bubble`() = runTest {
        val inbox = Inbox(alerts, myId)
        val target = "22222222-2222-4222-8222-222222222222"
        val reaction = com.construct.messenger.util.ReactionWire.encode(
            uniffi.construct_core.reactionSendPlan(target, "😂", "😂", 77)!!,
        )
        for (reactor in listOf(peer, myId)) {
            inbox.reactions.rows[target to reactor] = com.construct.messenger.data.local.ReactionRecord(target, reactor, "😂", 10, System.currentTimeMillis())
        }
        inbox.effects.onDecrypted(peer, "env-r", wholePart(reaction, KnstFrame.TYPE_E2EE_SIGNAL, UUID.randomUUID()))
        assertNull(inbox.reactions.rows[target to peer])
        assertEquals("😂", inbox.reactions.rows[target to myId]?.emoji)
        assertTrue(inbox.messages.rows.isEmpty())
        assertTrue(inbox.acks.isProcessed("env-r"))

        val id = UUID.randomUUID()
        inbox.effects.onSenderSync(
            "sibling", "$id-ss-0123456789abcdef",
            wholePart(SenderSyncRouting.encode(peer, reaction), KnstFrame.TYPE_SENDER_SYNC, id), 42L,
        )
        assertNull(inbox.reactions.rows[target to myId])
        assertTrue(inbox.messages.rows.isEmpty())
    }

    /**
     * An add lands with its emoji and its clock; one the rule refuses — a letter — lands nothing,
     * and is still done with. Mutations: pass another action, or the receive time as the clock —
     * this reddens.
     */
    @Test
    fun `a peer's added reaction is kept with its clock, a letter is dropped`() = runTest {
        val inbox = Inbox(alerts, myId)
        val target = "33333333-3333-4333-8333-333333333333"
        fun added(emoji: String, at: Long) = MessageContent.newBuilder().setReaction(
            ReactionMessage.newBuilder().setTargetMessageId(target).setEmoji(emoji)
                .setAction(ReactionAction.REACTION_ACTION_ADD).setTimestampMs(at),
        ).build().toByteArray()

        inbox.effects.onDecrypted(peer, "env-a", wholePart(added("🔥", 55), KnstFrame.TYPE_E2EE_SIGNAL, UUID.randomUUID()))
        assertEquals("🔥", inbox.reactions.rows[target to peer]?.emoji)
        assertEquals(55L, inbox.reactions.rows[target to peer]?.timestampMs)

        inbox.effects.onDecrypted(peer, "env-h", wholePart(added("H", 60), KnstFrame.TYPE_E2EE_SIGNAL, UUID.randomUUID()))
        assertEquals("🔥", inbox.reactions.rows[target to peer]?.emoji)
        assertTrue(inbox.acks.isProcessed("env-h"))
        assertTrue(inbox.messages.rows.isEmpty())
    }

    /**
     * A text too long for one frame arrives as several; it is one bubble, and only once the last
     * frame is in. Each frame's envelope is done with as soon as its bytes are held. Mutation:
     * mark the envelope only once the message is whole — the first part comes back forever.
     */
    @Test
    fun `a message in several frames is one bubble once the last arrives`() = runTest {
        val inbox = Inbox(alerts, myId)
        val id = UUID.fromString("66666666-6666-4666-8666-666666666666")
        val long = "ж".repeat(3000)
        val frames = splitParts(TextWire.encode(long), KnstFrame.TYPE_E2EE_SIGNAL, id)
        assertEquals(2, frames.size)

        inbox.effects.onDecrypted(peer, "env-c1", frames[1])
        assertTrue(inbox.messages.rows.isEmpty())
        assertTrue(inbox.acks.isProcessed("env-c1"))

        inbox.effects.onDecrypted(peer, "env-c0", frames[0])
        assertEquals(long, inbox.messages.rows[id.toString()]?.text)
        assertEquals(1, inbox.messages.rows.size)
        assertTrue("nothing is left waiting", inbox.partStore.giveUp(Long.MAX_VALUE).isEmpty())
    }

    /**
     * iOS frames its copy to our own device as type 23 around `SSR1 ‖ content`, cut into chunks
     * when long (`MultiDeviceSendCoordinator`). Mutation: read `SSR1` off each part rather than off the
     * whole message — the second part names no one and the copy never appears.
     */
    @Test
    fun `sender sync in the iOS layout lands in the partner's chat`() = runTest {
        val inbox = Inbox(alerts, myId)
        val id = UUID.fromString("77777777-7777-4777-8777-777777777777")
        val long = "q".repeat(5000)
        val frames = splitParts(
            SenderSyncRouting.encode(peer, TextWire.encode(long)),
            KnstFrame.TYPE_SENDER_SYNC,
            id,
        )
        assertEquals(2, frames.size)

        inbox.effects.onSenderSync("sibling", "$id-ss-0123456789abcdef-c0", frames[0], 42L)
        assertTrue("its bytes are held, so its envelope is done with", inbox.acks.isProcessed("$id-ss-0123456789abcdef-c0"))
        inbox.effects.onSenderSync("sibling", "$id-ss-0123456789abcdef-c1", frames[1], 42L)

        val row = inbox.messages.rows[id.toString()]
        assertEquals(long, row?.text)
        assertEquals(true, row?.isSentByMe)
        assertEquals(ConversationId.direct(myId, peer), row?.chatId)
    }

    /**
     * A photo from iOS is a row: its caption as the text, the album kept whole for the bubble,
     * and the chat list says what it is. Until C3 it was acknowledged and dropped.
     */
    @Test
    fun `a photo album is kept with the message`() = runTest {
        val inbox = Inbox(alerts, myId)
        val id = UUID.fromString("88888888-8888-4888-8888-888888888888")
        val album = shared.proto.messaging.v1.Content.MediaAlbumMessage.newBuilder().addItems(
            shared.proto.messaging.v1.Content.MediaMessage.newBuilder()
                .setMediaId("m1")
                .setEncryptionKey(com.google.protobuf.ByteString.copyFrom(ByteArray(32)))
                .setMimeType("image/jpeg"),
        )
        val content = MessageContent.newBuilder().setMediaAlbum(album).build().toByteArray()
        inbox.effects.onDecrypted(peer, "env-photo", wholePart(content, KnstFrame.TYPE_E2EE_SIGNAL, id))

        val row = inbox.messages.rows[id.toString()]!!
        assertEquals("", row.text)
        assertEquals(com.construct.messenger.util.MediaWire.KIND_ALBUM, row.mediaType)
        assertEquals(album.build().toByteArray().toList(), row.mediaPayload?.toList())
        assertEquals("Photo", inbox.chats.rows[ConversationId.direct(myId, peer)]?.lastMessageText)
    }

    /**
     * Auto-download hears of an album once, as it is stored — not again when the same message is
     * delivered a second time (a lost ACK, a replayed queue), and not for a text.
     * Mutation that reddens it: drop `firstSight &&` from the call in `persistIncoming`.
     */
    @Test
    fun `an arriving album is offered to auto-download once`() = runTest {
        val inbox = Inbox(alerts, myId)
        val id = UUID.fromString("99999999-9999-4999-8999-999999999999")
        val album = shared.proto.messaging.v1.Content.MediaAlbumMessage.newBuilder().addItems(
            shared.proto.messaging.v1.Content.MediaMessage.newBuilder()
                .setMediaId("m2")
                .setEncryptionKey(com.google.protobuf.ByteString.copyFrom(ByteArray(32)))
                .setMimeType("image/jpeg"),
        )
        val content = MessageContent.newBuilder().setMediaAlbum(album).build().toByteArray()
        inbox.effects.onDecrypted(peer, "env-a", wholePart(content, KnstFrame.TYPE_E2EE_SIGNAL, id))
        inbox.effects.onDecrypted(peer, "env-b", wholePart(content, KnstFrame.TYPE_E2EE_SIGNAL, id))
        val text = MessageContent.newBuilder().setText(
            shared.proto.messaging.v1.Content.TextMessage.newBuilder().setText("hi"),
        ).build().toByteArray()
        inbox.effects.onDecrypted(peer, "env-c", wholePart(text, KnstFrame.TYPE_E2EE_SIGNAL, UUID.randomUUID()))

        assertEquals(listOf<String?>(com.construct.messenger.util.MediaWire.KIND_ALBUM), inbox.arrived)
    }

    @Test
    fun `a peer cannot edit a message we sent`() = runTest {
        val inbox = Inbox(alerts, myId)
        val id = "33333333-3333-4333-8333-333333333333"
        val chatId = ConversationId.direct(myId, peer)
        inbox.messages.rows[id] = MessageRecord(
            id = id,
            chatId = chatId,
            text = "mine",
            isSentByMe = true,
            timestampMs = 1L,
            deliveryStatus = DeliveryStatus.SENT,
        )
        inbox.effects.onDecrypted(
            peer,
            "env-edit",
            wholePart(EditWire.encode(id, "hijack"), KnstFrame.TYPE_E2EE_SIGNAL, UUID.randomUUID()),
        )

        assertEquals("mine", inbox.messages.rows[id]?.text)
        assertFalse(inbox.messages.rows[id]!!.isEdited)
    }

    @Test
    fun `sender sync applies our own edit`() = runTest {
        val inbox = Inbox(alerts, myId)
        val id = "44444444-4444-4444-8444-444444444444"
        val chatId = ConversationId.direct(myId, peer)
        inbox.messages.rows[id] = MessageRecord(
            id = id,
            chatId = chatId,
            text = "before",
            isSentByMe = true,
            timestampMs = 1L,
            deliveryStatus = DeliveryStatus.SENT,
        )
        inbox.chats.rows[chatId] = ChatRecord(id = chatId, peerId = peer, lastMessageText = "before", lastMessageTimeMs = 1L)
        val edit = wholePart(SenderSyncRouting.encode(peer, EditWire.encode(id, "after")), KnstFrame.TYPE_SENDER_SYNC, UUID.randomUUID())
        inbox.effects.onSenderSync(peer, "edit-ss-0123456789abcdef", edit, 50L)

        assertEquals("after", inbox.messages.rows[id]?.text)
        assertTrue(inbox.messages.rows[id]!!.isEdited)
        assertEquals(1, inbox.messages.rows.size)
        assertEquals("after", inbox.chats.rows[chatId]?.lastMessageText)
    }

    @Test
    fun `delete for everyone removes the authors row`() = runTest {
        val inbox = Inbox(alerts, myId)
        val id = UUID.fromString("55555555-5555-4555-8555-555555555555")
        inbox.effects.onDecrypted(
            peer,
            "env",
            wholePart(TextWire.encode("gone"), KnstFrame.TYPE_E2EE_SIGNAL, id),
        )
        val deletion = shared.proto.messaging.v1.Content.MessageContent.newBuilder()
            .setDelete(
                DeleteMessage.newBuilder()
                    .setTargetMessageId(id.toString())
                    .setScope(DeleteScope.DELETE_SCOPE_EVERYONE),
            )
            .build()
            .toByteArray()
        inbox.effects.onDecrypted(
            peer,
            "env-del",
            wholePart(deletion, KnstFrame.TYPE_E2EE_SIGNAL, UUID.randomUUID()),
        )

        assertNull(inbox.messages.rows[id.toString()])
        val chatId = ConversationId.direct(myId, peer)
        assertNull(inbox.chats.rows[chatId]?.lastMessageText)
    }

    // ── openReceiving: what an open leaves behind ─────────────────────────

    private val incoming = MessageRouter.IncomingMessage(
        messageId = "init-1",
        senderId = peer,
        contentType = shared.proto.core.v1.EnvelopeOuterClass.ContentType.CONTENT_TYPE_E2EE_SIGNAL,
        encryptedPayload = ByteArray(0),
        timestampMs = 0L,
        viaSealedSender = true,
    )

    private val control: SessionControlUseCase = mock()

    private fun effectsFor(
        outcome: ReceivingOpenUseCase.Outcome,
        crypto: CryptoManager,
        bridge: CfeTimerBridge,
        acks: FakeAckStore,
        opener: ReceivingOpenUseCase = mock(),
    ): ProcessorEffectsImpl {
        val keystore: KeystoreManager = mock()
        whenever(keystore.getUserId()).thenReturn(myId)
        wheneverBlocking { opener.open(any(), anyOrNull()) }.thenReturn(outcome)
        return ProcessorEffectsImpl(
            cryptoManager = crypto,
            keystoreManager = keystore,
            messages = FakeMessageStore(),
            chats = FakeChatStore(),
            contacts = FakeContactStore(),
            ackStore = acks,
            sessionStateStore = mock(),
            sessionManager = mock(),
            sessionControl = control,
            receipts = mock(),
            sendContactCard = mock(),
            addressBook = mock(),
            intake = mock(),
            receivingOpen = opener,
            actionExecutor = { bridge },
            pendingResends = mock(),
            held = HeldEnvelopes(),
            alerts = alerts,
            parts = coreMessageParts(),
            mediaPreview = { if (it.caption.isNotBlank()) it.caption else "Photo" },
            contactAvatars = RecordingAvatars(),
            reactions = mock(),
            callSignals = com.construct.messenger.calls.CallSignalInbox(),
        )
    }

    /** The open's actions carry the opener's decrypt and everything that waited behind it;
     * unexecuted, those messages are lost. Nothing is announced after them: the peer learns the
     * session opened from our next message. Mutation that reddens it: skip `execute`. */
    @Test
    fun `an open executes what it produced`() = runTest {
        val actions = listOf<CfeAction>(CfeAction.NotifySessionCreated(contactId = "dev"))
        val bridge: CfeTimerBridge = mock()
        val opener: ReceivingOpenUseCase = mock()
        val acks = FakeAckStore().apply { markProcessed("init-1", peer) }

        val outcome = effectsFor(ReceivingOpenUseCase.Outcome.Opened("dev", "init-1", actions), mock(), bridge, acks, opener)
            .openReceiving("dev", incoming)

        assertEquals(ProcessingOutcome.Processed, outcome)
        verifyBlocking(bridge) { execute(actions) }
    }

    /** A failed open is let go, and its writer is told by the core: the decryption errors are
     * among the open's own actions, executed here. Nothing further is asked — until 2026-09-27
     * this asked the core for a teardown. Mutation that reddens it: skip `execute` on failure. */
    @Test
    fun `a failed open is let go and its actions tell the writer`() = runTest {
        val crypto: CryptoManager = mock()
        val bridge: CfeTimerBridge = mock()
        val acks = FakeAckStore()
        val errors = listOf<CfeAction>(
            CfeAction.SendDecryptionError(contactId = "dev", messageId = "q-1", payload = byteArrayOf(1), enveloped = false),
        )
        val failed = ReceivingOpenUseCase.Outcome.Failed(listOf("q-1"), listOf("q-2"), "AEAD", errors)

        val outcome = effectsFor(failed, crypto, bridge, acks).openReceiving("dev", incoming)

        assertEquals(ProcessingOutcome.Acked, outcome)
        assertTrue(acks.isProcessed("init-1"))
        assertTrue(acks.isProcessed("q-1"))
        assertTrue(acks.isProcessed("q-2"))
        verifyBlocking(bridge) { execute(errors) }
        verify(crypto, never()).handleEvent(any())
    }

    /** A refused certificate says nothing about who sent the message; nothing here asks the core
     * anything more about it (the core itself sends no error to a writer it could not vouch for). */
    @Test
    fun `a refused certificate asks nothing more`() = runTest {
        val crypto: CryptoManager = mock()
        val acks = FakeAckStore()
        val refused = ReceivingOpenUseCase.Outcome.Failed(listOf("init-1"), emptyList(), "SENDER_CERTIFICATE_REFUSED: BadSignature", emptyList())

        effectsFor(refused, crypto, mock(), acks).openReceiving("dev", incoming)

        assertTrue(acks.isProcessed("init-1"))
        verify(crypto, never()).handleEvent(any())
    }

    @Test
    fun `an unreachable open leaves the carrier for a later delivery`() = runTest {
        val acks = FakeAckStore()

        val outcome = effectsFor(ReceivingOpenUseCase.Outcome.Unreachable, mock(), mock(), acks)
            .openReceiving("dev", incoming)

        assertEquals(ProcessingOutcome.Deferred, outcome)
        assertFalse(acks.isProcessed("init-1"))
    }
}

private class FakeAckStore : AckStore {
    private val ids = mutableSetOf<String>()
    override suspend fun hydrate() = Unit
    override fun isProcessed(messageId: String) = messageId in ids
    override suspend fun markProcessed(messageId: String, senderId: String) { ids += messageId }
    override suspend fun prune(olderThanMs: Long) = 0
}

private class FakeAlerts : IncomingAlerts {
    var visible: String? = null
    val raised = mutableListOf<String>()
    override fun isChatVisible(contactId: String) = contactId == visible
    override fun onUnseenMessage(contactId: String) { raised += contactId }
    override fun clear(contactId: String) = Unit
}

/** Which rows had a pending avatar fetch started. */
internal class RecordingAvatars : ContactAvatars {
    val fetched = mutableListOf<String>()
    override fun fetchPending(accountId: String) { fetched += accountId }
    override fun retryPending() = Unit
}

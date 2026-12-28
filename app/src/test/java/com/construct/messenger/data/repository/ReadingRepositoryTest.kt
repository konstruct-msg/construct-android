package com.construct.messenger.data.repository

import com.construct.messenger.data.local.ChatPresence
import com.construct.messenger.data.local.ChatRecord
import com.construct.messenger.data.local.CoreChatStore
import com.construct.messenger.data.local.CoreContactStore
import com.construct.messenger.data.local.CoreMessageStore
import com.construct.messenger.data.local.CoreReactionStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.LocalStoreFeed
import com.construct.messenger.data.local.MessageRecord
import com.construct.messenger.data.local.ensure
import com.construct.messenger.data.model.DeliveryStatus
import com.construct.messenger.data.model.MessageMatch
import com.construct.messenger.util.ServerMessageOrder
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import uniffi.construct_core.LocalStore

/** What a chat that opens asks the store, and the search over every chat, on the core's own store. */
class ReadingRepositoryTest {
    private val store = LocalStore.inMemory(ByteArray(32) { 1 })
    private val feed = LocalStoreFeed(store)
    private val chats = CoreChatStore(feed) { ME }
    private val messages = CoreMessageStore(feed, { ME })
    private val presence = mock<ChatPresence>()
    private val repository = MessagesRepositoryImpl(
        messages = messages,
        keystoreManager = mock<KeystoreManager>().also { whenever(it.getUserId()).thenReturn(ME) },
        sendMessage = mock(),
        chats = chats,
        presence = presence,
        alerts = mock(),
        sendContactCard = mock(),
        receipts = mock(),
        sendMedia = mock(),
        media = mock(),
        pickedFiles = mock(),
        reactions = CoreReactionStore(feed),
        stickers = mock(),
        suspended = com.construct.messenger.data.repository.openAccount(),
        readSync = mock(),
        mediaPreview = mock(),
        queuedAhead = mock(),
    )

    @After
    fun close() = store.close()

    private suspend fun incoming(id: String, chat: String, at: Long, text: String) =
        messages.insert(MessageRecord(id, chat, text, false, at, DeliveryStatus.DELIVERED, orderKey = ServerMessageOrder.key(at, 0)!!))

    private suspend fun chatWith(peer: String, id: String) {
        CoreContactStore(feed, { ME }).ensure(peer)
        chats.insert(ChatRecord(id, peer))
    }

    /** Asked after the count went to zero, the store has no answer and the line never shows. */
    @Test
    fun theFirstUnreadIsReadBeforeTheChatIsMarkedRead() = runBlocking {
        chatWith(PEER, "chat")
        incoming("a", "chat", 10, "one")
        incoming("b", "chat", 20, "two")
        incoming("c", "chat", 30, "three")
        chats.setUnread("chat", 2)

        assertEquals("b", repository.chatShown(PEER))
        assertEquals(0, chats.get("chat")!!.unreadCount)
        assertNull(repository.chatShown(PEER))
        assertEquals(1, repository.incomingAfter(PEER, "b"))
        assertNull(repository.chatShown("nobody"))
    }

    @Test
    fun aSearchOverTheChatsNamesThePersonAndShowsTheWords() = runBlocking {
        chatWith(PEER, "chat")
        // Our own account is no peer to the stores now; a chat with it can be there from an older build.
        CoreContactStore(feed, { null }).ensure(ME)
        chats.insert(ChatRecord("self", ME))
        incoming("a", "chat", 10, "the keys are here")
        incoming("b", "chat", 20, "nothing")
        incoming("mine", "self", 30, "keys, to myself")

        assertEquals(listOf(MessageMatch("a", PEER, 10, "the keys are here")), repository.search("keys", 10))
        assertEquals(listOf("a"), repository.searchChat(PEER, "keys", 10))
        assertEquals(emptyList<String>(), repository.searchChat("nobody", "keys", 10))
    }

    private companion object {
        const val ME = "11111111-1111-4111-8111-111111111111"
        const val PEER = "22222222-2222-4222-8222-222222222222"
    }
}

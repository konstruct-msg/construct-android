package com.construct.messenger.data.repository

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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import uniffi.construct_core.LocalStore

class LocalChatAddressTest {
    @Test
    fun opensTheTranscriptOfAChatWithAnImportedId() = runBlocking {
        LocalStore.inMemory(ByteArray(32) { 1 }).use { store ->
            val feed = LocalStoreFeed(store)
            val chats = CoreChatStore(feed) { ME }
            val messages = CoreMessageStore(feed, { ME })
            CoreContactStore(feed, { ME }).ensure(PEER)
            chats.insert(ChatRecord(CHAT, PEER))
            messages.insert(MessageRecord(MESSAGE, CHAT, "from the file", false, 10, DeliveryStatus.DELIVERED))
            val repository = repository(feed, chats, messages)

            assertEquals(listOf(MESSAGE), repository.observeContact(PEER).first().map { it.id })
            repository.delete(PEER, MESSAGE)
            assertNull(messages.get(MESSAGE))
        }
    }

    private fun repository(feed: LocalStoreFeed, chats: CoreChatStore, messages: CoreMessageStore) = MessagesRepositoryImpl(
        messages = messages,
        keystoreManager = mock<KeystoreManager>().also { whenever(it.getUserId()).thenReturn(ME) },
        sendMessage = mock(),
        chats = chats,
        presence = mock(),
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

    private companion object {
        const val ME = "11111111-1111-4111-8111-111111111111"
        const val PEER = "22222222-2222-4222-8222-222222222222"
        const val CHAT = "33333333-3333-4333-8333-333333333333"
        const val MESSAGE = "44444444-4444-4444-8444-444444444444"
    }
}

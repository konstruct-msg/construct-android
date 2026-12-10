package com.construct.messenger.domain.usecase

import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.PeerDeviceRegistry
import com.construct.messenger.data.local.SessionStateStore
import com.construct.messenger.data.local.ChatStore
import com.construct.messenger.data.local.MessageStore
import com.construct.messenger.data.local.PeerDeviceRecord
import com.construct.messenger.data.local.ContactStore
import com.construct.messenger.data.local.FakeContactStore
import com.construct.messenger.data.local.ContactRecord
import com.construct.messenger.data.local.ChatRecord
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import uniffi.construct_core.CfeSecureStoreSlot

class ContactActionsUseCaseTest {

    private val me = "00000000-0000-0000-0000-000000000001"
    private val peer = "00000000-0000-0000-0000-000000000002"
    private val chatId = "33333333-3333-4333-8333-333333333333"
    private val devices = listOf("a".repeat(32), "b".repeat(32))

    private val keystore = mock<KeystoreManager>().also { whenever(it.getUserId()).thenReturn(me) }
    private val users = mock<ContactStore>()
    private val chats = mock<ChatStore>()
    private val messages = mock<MessageStore>()
    private val registry = mock<PeerDeviceRegistry>()
    private val crypto = mock<CryptoManager>()
    private val sessions = mock<SessionStateStore>()
    private val rotation = mock<IntakeRotationUseCase>()

    private val actions = ContactActionsUseCase(keystore, users, chats, messages, registry, crypto, sessions, mock(), mock(), rotation)

    /**
     * Every device of theirs is forgotten in the core and its stored blob removed — the blob alone
     * would restore the session on the next launch. Devices are read before the row goes.
     * Mutation: skip the blob delete — this reddens.
     */
    @Test
    fun `removing a contact forgets every device session and deletes its rows`() = runTest {
        whenever(registry.knownDevices(peer)).thenReturn(
            devices.map { PeerDeviceRecord(it, peer, ByteArray(32), firstSeenAtMs = 0) },
        )

        whenever(chats.forPeer(peer)).thenReturn(ChatRecord(chatId, peer))
        actions.delete(peer)

        verify(messages).deleteChat(chatId)
        verify(chats).delete(chatId)
        inOrder(registry, users) {
            verify(registry).knownDevices(peer)
            verify(users).delete(peer)
        }
        devices.forEach { device ->
            verify(crypto).forgetContactState(device)
            verify(sessions).saveSecureStore(eq(CfeSecureStoreSlot.Session(device)), argThat { isEmpty() })
        }
    }

    /**
     * Deleting a chat takes the chat, its messages and every device session, and keeps the
     * contact (iOS: the contact lives on in Synaps). Mutation: delete the user row — this reddens.
     */
    @Test
    fun `deleting a chat keeps the contact and forgets its sessions`() = runTest {
        whenever(registry.knownDevices(peer)).thenReturn(
            devices.map { PeerDeviceRecord(it, peer, ByteArray(32), firstSeenAtMs = 0) },
        )

        whenever(chats.forPeer(peer)).thenReturn(ChatRecord(chatId, peer))
        actions.deleteChat(peer)

        verify(messages).deleteChat(chatId)
        verify(chats).delete(chatId)
        verify(users, never()).delete(any())
        devices.forEach { device ->
            verify(crypto).forgetContactState(device)
            verify(sessions).saveSecureStore(eq(CfeSecureStoreSlot.Session(device)), argThat { isEmpty() })
        }
    }

    /** Local only, trimmed; blank is "no name", not an empty one. Mutation: store it as typed — this reddens. */
    @Test
    fun `a local name is stored trimmed and a blank one clears it`() = runTest {
        val store = FakeContactStore().also { it.rows[peer] = ContactRecord(id = peer, isContact = true) }
        val actions = ContactActionsUseCase(keystore, store, chats, messages, registry, crypto, sessions, mock(), mock(), mock())
        actions.setLocalName(peer, "  Kostya ")
        assertEquals("Kostya", store.rows[peer]!!.localAlias)
        actions.setLocalName(peer, "   ")
        assertNull(store.rows[peer]!!.localAlias)
    }

    /**
     * The trigger: a block or a removal made here rotates the account's key; an unblock does not.
     * (A block learnt from another of our devices goes through BlockSyncService, which holds no
     * rotation: that device rotated.) Mutation: rotate on unblock, or not on remove — this reddens.
     */
    @Test
    fun `blocking or removing here rotates the intake key, unblocking does not`() = runTest {
        actions.setBlocked(peer, blocked = false)
        verify(rotation, never()).onContactDropped(any(), any())

        actions.setBlocked(peer, blocked = true)
        verify(rotation).onContactDropped(eq(peer), eq("blocked"))

        whenever(registry.knownDevices(peer)).thenReturn(emptyList())
        actions.delete(peer)
        verify(rotation).onContactDropped(eq(peer), eq("removed"))
    }
}

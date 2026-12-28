package com.construct.messenger.domain.usecase

import com.construct.messenger.data.local.ChatRecord
import com.construct.messenger.data.local.CoreChatStore
import com.construct.messenger.data.local.CoreContactStore
import com.construct.messenger.data.local.CoreMessageStore
import com.construct.messenger.data.local.CoreReactionStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.LocalStoreFeed
import com.construct.messenger.data.local.MessageRecord
import com.construct.messenger.data.local.ensure
import com.construct.messenger.data.local.ensureForPeer
import com.construct.messenger.data.model.DeliveryStatus
import com.construct.messenger.data.model.Message
import com.construct.messenger.data.repository.MessagesRepositoryImpl
import com.construct.messenger.util.ConversationId
import com.construct.messenger.util.ServerMessageOrder
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import uniffi.construct_core.LocalStore

/**
 * A chat goes on with a contact's new account, and back (vault todo 459), on the core's store: the
 * same claims as iOS `ChatContinuationTests`. Each test names the mutation that must redden it.
 */
class ChatContinuationTest {
    private val core = LocalStore.inMemory(ByteArray(32) { 1 })
    private val feed = LocalStoreFeed(core)
    private val contacts = CoreContactStore(feed, { ME })
    private val chats = CoreChatStore(feed) { ME }
    private val messages = CoreMessageStore(feed, { ME })
    private val continuation = ChatContinuationUseCase(chats, contacts, messages, mock()) { "Photo" }
    private val repository = MessagesRepositoryImpl(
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

    @After
    fun close() = core.close()

    /** The old account's chat with two messages, and the new account as a contact. */
    private suspend fun setUp(): String {
        contacts.ensure(OLD)
        contacts.ensure(NEW)
        val chat = chats.ensureForPeer(ME, OLD)
        write("a", chat, 1)
        write("b", chat, 2, mine = true)
        return chat
    }

    private suspend fun write(id: String, chat: String, second: Long, mine: Boolean = false) {
        assertTrue(
            messages.insert(
                MessageRecord(id, chat, "text $id", mine, second * 1000, DeliveryStatus.DELIVERED)
                    .copy(orderKey = ServerMessageOrder.key(second * 1000, 0)!!),
            ),
        )
    }

    private suspend fun shown(account: String): List<Message> = repository.observeContact(account).first()
    private suspend fun offer(account: String) = continuation.observe(account).first()

    /** Mutations: `startsNextAccount` or `endsPastAccount` never set, or set on every row; `isClosed` lost. */
    @Test
    fun theHistoryStaysAndALineSaysWhereTheNewAccountBegins() = runBlocking {
        val chat = setUp()
        assertTrue(continuation.continueWith(chat, NEW))

        var rows = shown(NEW)
        assertEquals("the new account is silent yet: the line is under the last message", listOf(false, true), rows.map { it.endsPastAccount })
        assertEquals(listOf(false, false), rows.map { it.startsNextAccount })

        write("c", chat, 3)
        write("d", chat, 4)
        rows = shown(NEW)
        assertEquals(listOf("a", "b", "c", "d"), rows.map { it.id })
        assertEquals(listOf(false, false, true, false), rows.map { it.startsNextAccount })
        assertFalse(rows.any { it.endsPastAccount })
        assertEquals(listOf(false, false, true, true), rows.map { it.isAnswerable })
    }

    /**
     * One person is shown once, and again once the old account has a chat of its own.
     * Mutation: `observeLeftAccounts` keeps an account that has its own chat.
     */
    @Test
    fun theOldAccountIsLeftUntilItHasAChatAgain() = runBlocking {
        val chat = setUp()
        assertEquals(emptySet<String>(), chats.observeLeftAccounts().first())
        continuation.continueWith(chat, NEW)
        assertEquals(setOf(OLD), chats.observeLeftAccounts().first())
        chats.ensureForPeer(ME, OLD)
        assertEquals(emptySet<String>(), chats.observeLeftAccounts().first())
        assertTrue(continuation.separate(chat, OLD))
        assertEquals(emptySet<String>(), chats.observeLeftAccounts().first())
    }

    /** Mutation: a chat that never went on is given a line. */
    @Test
    fun anOrdinaryChatHasNoLine() = runBlocking {
        setUp()
        assertFalse(shown(OLD).any { it.startsNextAccount || it.endsPastAccount || it.isClosed })
    }

    /** Mutation: `observeNextAccount` names the account's own peer — every chat would leave itself. */
    @Test
    fun theOldAccountsScreenLearnsWhomTheChatIsWithNow() = runBlocking {
        val chat = setUp()
        assertNull(repository.observeNextAccount(OLD).first())
        continuation.continueWith(chat, NEW)
        assertEquals(NEW, repository.observeNextAccount(OLD).first())
        assertNull(repository.observeNextAccount(NEW).first())
    }

    /**
     * The old phone is found, or somebody has it: what it writes is its own chat, not a message of
     * the new account. The chat that went on still holds the id that account's chat would get.
     * Mutation: `ensureForPeer` takes the direct id whether or not it is held — it throws.
     */
    @Test
    fun aLateMessageFromTheOldAccountOpensAChatOfItsOwn() = runBlocking {
        val chat = setUp()
        assertEquals(ConversationId.direct(ME, OLD), chat)
        continuation.continueWith(chat, NEW)

        val late = chats.ensureForPeer(ME, OLD)
        assertNotEquals(chat, late)
        write("late", late, 5)
        assertEquals(listOf("late"), shown(OLD).map { it.id })
        assertEquals(listOf("a", "b"), shown(NEW).map { it.id })
        assertNull("the old account has a chat again", repository.observeNextAccount(OLD).first())
    }

    /** Mutations: `canContinue`, `past` or `continuesWith` of the core not carried over. */
    @Test
    fun whatEachCardOffers() = runBlocking {
        assertNull("no chat, nothing to go on with", offer(OLD))
        val chat = setUp()
        with(offer(OLD)!!) {
            assertTrue(canContinue)
            assertEquals(emptyList<ChatContinuationUseCase.Past>(), past)
            assertNull(continuesWith)
        }
        assertNull(offer(NEW))

        continuation.continueWith(chat, NEW)
        with(offer(OLD)!!) {
            assertFalse(canContinue)
            assertEquals(listOf(OLD), past.map { it.accountId })
            assertEquals(contacts.get(NEW)!!.displayName, continuesWith)
        }
        with(offer(NEW)!!) {
            assertTrue("a second lost phone", canContinue)
            assertEquals(listOf(OLD), past.map { it.accountId })
            assertNull(continuesWith)
        }
    }

    /** Mutations: the account itself, or a blocked one, among those offered. */
    @Test
    fun theNewAccountIsChosenAmongTheOtherContacts() = runBlocking {
        setUp()
        contacts.ensure(BLOCKED)
        contacts.setBlocked(BLOCKED, true)
        val offered = continuation.candidates(insteadOf = OLD).first()
        assertEquals(listOf(NEW), offered.map { it.accountId })
        assertTrue("the day it was added tells two of one name apart", offered.single().addedAtMs!! > 0)
    }

    /** Mutation: a preview not refreshed — the store leaves both chats without one. */
    @Test
    fun separatedAgainEachHasItsMessagesAndItsPreview() = runBlocking {
        val chat = setUp()
        continuation.continueWith(chat, NEW)
        write("c", chat, 3)

        assertTrue(continuation.separate(chat, OLD))
        assertEquals(listOf("a", "b"), shown(OLD).map { it.id })
        assertEquals(listOf("c"), shown(NEW).map { it.id })
        assertFalse((shown(OLD) + shown(NEW)).any { it.isClosed || it.startsNextAccount || it.endsPastAccount })
        assertEquals("text b", chats.forPeer(OLD)!!.lastMessageText)
        assertEquals("text c", chats.forPeer(NEW)!!.lastMessageText)
        assertFalse("there is nothing left to take out", continuation.separate(chat, OLD))
    }

    /** Both had chats: one chat, in the order of the messages. Mutation: rows of the past account not marked. */
    @Test
    fun theNewAccountsOwnChatIsMergedByOrder() = runBlocking {
        val chat = setUp()
        val theirs = ConversationId.direct(ME, NEW)
        assertTrue(chats.insert(ChatRecord(theirs, NEW)))
        write("between", theirs, 1)
        write("after", theirs, 6)
        assertTrue(continuation.continueWith(chat, NEW))
        assertEquals(setOf("a", "b", "between", "after"), shown(NEW).map { it.id }.toSet())
        assertEquals(setOf("a", "b"), shown(NEW).filter { it.isClosed }.map { it.id }.toSet())
        assertEquals("one line", 1, shown(NEW).count { it.startsNextAccount })
    }

    private companion object {
        const val ME = "11111111-1111-4111-8111-111111111111"
        const val OLD = "22222222-2222-4222-8222-222222222222"
        const val NEW = "33333333-3333-4333-8333-333333333333"
        const val BLOCKED = "44444444-4444-4444-8444-444444444444"
    }
}

package com.construct.messenger.data.repository

import com.construct.messenger.data.local.FakeReactionStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.domain.usecase.SendMessageUseCase
import com.construct.messenger.domain.usecase.SendOutcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import shared.proto.messaging.v1.Content.MessageContent
import shared.proto.messaging.v1.Content.ReactionAction
import shared.proto.messaging.v1.Content.ReactionMessage

/**
 * A tap on a reaction: what it means is the core's (`reaction_send_plan`), what is shown at once and
 * what is sent follow it, and a send no device took puts the badge back.
 */
class ReactingTest {

    private val me = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val target = "CCCCCCCC-CCCC-4CCC-8CCC-CCCCCCCCCCCC"
    private val key = target.lowercase() to me
    private val reactions = FakeReactionStore()
    private val sent = mutableListOf<ReactionMessage>()
    private var outcome: SendOutcome = SendOutcome.Sent("r")
    private val sendMessage: SendMessageUseCase = mock()
    private val keystore: KeystoreManager = mock { on { getUserId() } doReturn me }

    private fun repository() = MessagesRepositoryImpl(
        messages = mock(),
        keystoreManager = keystore,
        sendMessage = sendMessage,
        chats = mock(),
        presence = mock(),
        alerts = mock(),
        sendContactCard = mock(),
        receipts = mock(),
        sendMedia = mock(),
        media = mock(),
        pickedFiles = mock(),
        reactions = reactions,
        stickers = mock(),
        suspended = com.construct.messenger.data.repository.openAccount(),
        readSync = mock(),
        mediaPreview = mock(),
        queuedAhead = mock(),
    )

    private suspend fun answering() {
        whenever(sendMessage.react(any(), any())).doSuspendableAnswer { call ->
            sent += MessageContent.parseFrom(call.arguments[1] as ByteArray).reaction
            outcome
        }
    }

    /**
     * The first tap puts it on, the same emoji again takes it off — here and on the wire, under the
     * lower-cased target. Mutation: ask the core without our current emoji — this reddens.
     */
    @Test
    fun `a tap puts it on, the same tap takes it off`() = runBlocking<Unit> {
        answering()
        val repository = repository()

        assertTrue(repository.react("peer", target, "🔥"))
        assertEquals("🔥", reactions.rows[key]?.emoji)

        // The clock is the wall's, in milliseconds, and a tie keeps what is there: a second tap
        // within the same millisecond as the first would be kept out — no hand taps that fast.
        Thread.sleep(2)
        assertTrue(repository.react("peer", target, "🔥"))
        assertNull(reactions.rows[key])

        assertEquals(listOf(ReactionAction.REACTION_ACTION_ADD, ReactionAction.REACTION_ACTION_REMOVE), sent.map { it.action })
        assertEquals(listOf(target.lowercase(), target.lowercase()), sent.map { it.targetMessageId })
        assertTrue(sent.all { it.timestampMs > 0 })
    }

    /** Not an emoji: nothing shown, nothing sent. Mutation: send whatever was tapped — reddens. */
    @Test
    fun `a letter is neither shown nor sent`() = runBlocking<Unit> {
        answering()
        assertFalse(repository().react("peer", target, "H"))
        assertTrue(reactions.rows.isEmpty())
        assertTrue(sent.isEmpty())
    }

    /** No device took it: the badge goes back to what it was. Mutation: drop the restore — reddens. */
    @Test
    fun `a send no device took puts the previous reaction back`() = runBlocking<Unit> {
        answering()
        val repository = repository()
        assertTrue(repository.react("peer", target, "❤️"))
        outcome = SendOutcome.Failed("r", "offline")
        Thread.sleep(2) // a later clock, so the tap is shown before it is undone

        assertFalse(repository.react("peer", target, "😂"))

        assertEquals("❤️", reactions.rows[key]?.emoji)
    }
}

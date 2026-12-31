package com.construct.messenger.ui.screens.chat

import com.construct.messenger.data.model.DeliveryStatus
import com.construct.messenger.data.model.Message
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which messages of a group show their status line. Until 2026-12-10 only the last did: a message
 * that failed, followed by one that arrived, looked delivered.
 */
class StatusLineInAGroupTest {
    @Test
    fun theLastOfAGroupShowsItsLine() {
        assertTrue(row(DeliveryStatus.DELIVERED).shows(null))
        assertTrue(row(DeliveryStatus.DELIVERED, mine = false).shows(null))
    }

    @Test
    fun messagesAlikeShareOneLine() {
        for (status in listOf(DeliveryStatus.SENDING, DeliveryStatus.SENT, DeliveryStatus.DELIVERED)) {
            assertFalse(row(status).shows(row(status)))
        }
    }

    @Test
    fun aDeliveredMessageBeforeOneStillGoingShowsItsOwn() {
        assertTrue(row(DeliveryStatus.DELIVERED).shows(row(DeliveryStatus.SENDING)))
        assertTrue(row(DeliveryStatus.DELIVERED).shows(row(DeliveryStatus.SENT)))
    }

    @Test
    fun aMessageNotSentAlwaysShowsIt() {
        for (status in listOf(DeliveryStatus.FAILED, DeliveryStatus.QUEUED)) {
            assertTrue("$status before a delivered one", row(status).shows(row(DeliveryStatus.DELIVERED)))
            assertTrue("$status before the same", row(status).shows(row(status)))
        }
    }

    @Test
    fun anEditedMessageSaysSo() {
        assertTrue(row(DeliveryStatus.DELIVERED, edited = true).shows(row(DeliveryStatus.DELIVERED)))
        assertTrue(row(DeliveryStatus.DELIVERED, mine = false, edited = true).shows(row(DeliveryStatus.DELIVERED, mine = false)))
    }

    @Test
    fun aReceivedMessageInTheMiddleShowsNone() {
        assertFalse(row(DeliveryStatus.DELIVERED, mine = false).shows(row(DeliveryStatus.SENT, mine = false)))
        assertFalse(row(DeliveryStatus.FAILED, mine = false).shows(row(DeliveryStatus.SENT, mine = false)))
    }

    @Test
    fun aCallInTheGroupDoesNotTakeTheLineAway() {
        assertTrue(row(DeliveryStatus.DELIVERED).shows(row(DeliveryStatus.DELIVERED, call = true)))
        val theirs = row(DeliveryStatus.DELIVERED, mine = false)
        assertTrue("nor does the line of a restored account", theirs.shows(row(DeliveryStatus.DELIVERED, mine = false, restored = true)))
        assertFalse(theirs.shows(theirs))
    }

    @Test
    fun theNextInAGroupStopsAtItsEnd() {
        val start = 1_700_000_000_000L
        val rows = listOf(
            row(DeliveryStatus.SENT, at = start, id = "a"),
            row(DeliveryStatus.SENT, at = start + 10_000, id = "b"),
            row(DeliveryStatus.SENT, mine = false, at = start + 20_000, id = "c"),
            row(DeliveryStatus.SENT, mine = false, at = start + 400_000, id = "d"),
        )
        assertEquals(listOf("b", null, null, null), rows.indices.map { nextInGroup(it, rows)?.id })
        assertEquals(listOf(false, true, true, true), rows.indices.map { isLastInGroup(it, rows) })
    }

    @Test
    fun theLineAndTheGapAreDifferentDecisions() {
        val chat = File("src/main/java/com/construct/messenger/ui/screens/chat/ChatScreen.kt").readText()
        val bubble = File("src/main/java/com/construct/messenger/ui/components/MessageBubble.kt").readText()
        assertTrue(chat.contains("showsStatusLine = showsStatusLine(message, sections.nextInGroup(index))"))
        assertTrue(chat.contains("isLastInGroup = sections.nextInGroup(index) == null"))
        assertTrue(bubble.contains("bottom = if (isLastInGroup)"))
        assertTrue(bubble.contains("if (showsStatusLine)"))
        assertFalse(bubble.contains("if (isLastInGroup) {"))
    }

    @Test
    fun aDifferentStatusDoesNotMoveTheGroupBoundary() {
        val rows = listOf(
            row(DeliveryStatus.FAILED, id = "a"),
            row(DeliveryStatus.DELIVERED, id = "b"),
        )
        assertFalse(isLastInGroup(0, rows))
        assertTrue(showsStatusLine(rows[0], nextInGroup(0, rows)))
    }

    private fun Message.shows(next: Message?) = showsStatusLine(this, next)

    private fun row(
        status: DeliveryStatus,
        mine: Boolean = true,
        edited: Boolean = false,
        call: Boolean = false,
        restored: Boolean = false,
        at: Long = 1_700_000_000_000L,
        id: String = "m",
    ) = Message(
        id = id,
        chatId = "c",
        body = "hello",
        isOutgoing = mine,
        timestamp = at,
        deliveryStatus = status,
        isEdited = edited,
        callId = if (call) "call-$id" else null,
        isAccountRestored = restored,
    )
}

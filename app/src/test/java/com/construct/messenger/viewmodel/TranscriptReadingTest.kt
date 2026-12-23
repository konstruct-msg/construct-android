package com.construct.messenger.viewmodel

import com.construct.messenger.data.model.Message
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where a chat opens, its "new messages" line, and the count on the "down" button (454). */
@OptIn(ExperimentalCoroutinesApi::class)
class TranscriptReadingTest {
    private val rows = MutableStateFlow<List<Message>?>(null)

    private fun theirs(id: String) = Message(id = id, chatId = "c", body = id, isOutgoing = false)
    private fun mine(id: String) = Message(id = id, chatId = "c", body = id, isOutgoing = true)

    private fun TestScope.reading() = TranscriptReading(backgroundScope, rows.filterNotNull()) { after ->
        val incoming = rows.value.orEmpty().filter { !it.isOutgoing }.map { it.id }
        if (after == null) incoming.size else incoming.indexOf(after).takeIf { it >= 0 }?.let { incoming.size - 1 - it }
    }.also { backgroundScope.launch { it.newBelow.collect {} } }

    private fun test(body: suspend TestScope.() -> Unit) = runTest(UnconfinedTestDispatcher(), testBody = body)

    @Test
    fun aChatWithUnreadOpensAtTheLineAndCountsDown() = test {
        val reading = reading()
        rows.value = listOf(theirs("a"), theirs("b"), mine("m"), theirs("c"), theirs("d"))
        assertFalse(reading.placed.value)
        reading.shown(firstUnread = "b", focus = null)
        assertTrue(reading.placed.value)
        assertEquals("b", reading.unreadLine.value)
        assertEquals(TranscriptJump.ToLine("b", onlyIfFollowing = false), reading.jump.value)
        assertEquals(3, reading.newBelow.value)

        reading.noteSeen("m")
        assertEquals(2, reading.newBelow.value)
        // Back up: what has been read stays read.
        reading.noteSeen("a")
        assertEquals(2, reading.newBelow.value)
        reading.noteSeen("d")
        assertEquals(0, reading.newBelow.value)
    }

    @Test
    fun aChatReadToItsEndOpensThereWithNothingBelow() = test {
        val reading = reading()
        rows.value = listOf(theirs("a"), theirs("b"), mine("m"))
        reading.shown(firstUnread = null, focus = null)
        assertNull(reading.jump.value)
        assertNull(reading.unreadLine.value)
        assertEquals(0, reading.newBelow.value)
        rows.value = rows.value!! + theirs("c")
        assertEquals(1, reading.newBelow.value)
    }

    /** Opened from a search deep in the history: what stands below was read long ago. */
    @Test
    fun aChatOpenedAtAMessageCountsOnlyTheUnread() = test {
        val reading = reading()
        rows.value = listOf(theirs("a"), theirs("b"), theirs("c"), theirs("d"))
        reading.shown(firstUnread = "d", focus = "a")
        assertEquals(TranscriptJump.ToMessage("a", opening = true), reading.jump.value)
        assertEquals("d", reading.unreadLine.value)
        assertEquals(1, reading.newBelow.value)
    }

    /** The app comes back to an open chat: new ones move the line, none leave it where it was. */
    @Test
    fun theLineMovesOnlyWhenThereIsSomethingNew() = test {
        val reading = reading()
        rows.value = listOf(theirs("a"), theirs("b"))
        reading.shown(firstUnread = "b", focus = null)
        reading.arrived(reading.jump.value!!)
        reading.noteSeen("b")

        reading.shown(firstUnread = null, focus = null)
        assertEquals("b", reading.unreadLine.value)
        assertNull(reading.jump.value)

        rows.value = rows.value!! + theirs("c")
        reading.shown(firstUnread = "c", focus = null)
        assertEquals("c", reading.unreadLine.value)
        assertEquals(TranscriptJump.ToLine("c", onlyIfFollowing = true), reading.jump.value)
        assertEquals(1, reading.newBelow.value)

        reading.answered()
        assertNull(reading.unreadLine.value)
    }

    @Test
    fun theLastSeenMessageMayBeDeleted() = test {
        val reading = reading()
        val (a, b, c) = listOf(theirs("a"), theirs("b"), theirs("c"))
        rows.value = listOf(a, mine("m"), b, c)
        reading.shown(firstUnread = "c", focus = null)
        rows.value = listOf(a, mine("m"), c)
        assertEquals(1, reading.newBelow.value)
        rows.value = listOf(mine("m"), c)
        assertEquals(1, reading.newBelow.value)
    }

    @Test
    fun aJumpAskedForOnTheWayToAnotherStays() = test {
        val reading = reading()
        reading.show("a")
        val first = reading.jump.value!!
        reading.show("b", from = "reply")
        reading.arrived(first)
        assertEquals(TranscriptJump.ToMessage("b", from = "reply"), reading.jump.value)
        reading.arrived(reading.jump.value!!)
        assertNull(reading.jump.value)
    }

    /** Rows seen while the list is not yet where the chat opens say nothing about the reader. */
    @Test
    fun nothingIsSeenBeforeTheChatIsPlaced() = test {
        val reading = reading()
        rows.value = listOf(theirs("a"), theirs("b"))
        reading.noteSeen("b")
        assertEquals("a count before it is known what was read", 0, reading.newBelow.value)
        reading.shown(firstUnread = "a", focus = null)
        assertEquals(2, reading.newBelow.value)
    }
}

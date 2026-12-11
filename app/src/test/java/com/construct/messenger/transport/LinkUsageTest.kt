package com.construct.messenger.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a failure line says about the connection it was using. Mutation: keep the count across a reconnect — this reddens. */
class LinkUsageTest {
    private var clock = 1_000_000L
    private val usage = LinkUsage { clock }

    @Test
    fun aFreshConnectionCountsItsCallsFromOne() {
        usage.ready()
        clock += 2_000
        assertEquals(1, usage.callStarted())
        clock += 1_000
        assertEquals(2, usage.callStarted())
        assertEquals("READY, up 3 s, call 2", usage.describe("READY"))
    }

    /** A connection that dropped and came back is a new connection: the age starts again. */
    @Test
    fun aNewConnectionStartsOver() {
        usage.ready()
        clock += 60_000
        assertEquals(1, usage.callStarted())
        assertEquals("READY, up 60 s, call 1", usage.describe("READY"))
        usage.idle()
        assertEquals("IDLE, no connection up", usage.describe("IDLE"))
        usage.ready()
        assertEquals(1, usage.callStarted())
        assertEquals("READY, up 0 s, call 1", usage.describe("READY"))
    }

    /**
     * A repeated READY is not a new connection: the age must not start over, or an old socket
     * would always look fresh. Mutation: stamp the age on every `ready()` — this reddens.
     */
    @Test
    fun aRepeatedReadyDoesNotMakeAnOldConnectionLookNew() {
        usage.ready()
        clock += 60_000
        usage.ready()
        assertEquals("READY, up 60 s, call 0", usage.describe("READY"))
    }

    /** The call that dialled is the first one on the connection it dialled, not call 0. */
    @Test
    fun theCallThatDialsCountsOnTheConnectionItOpened() {
        assertEquals(1, usage.callStarted())
        usage.ready()
        assertEquals("READY, up 0 s, call 1", usage.describe("READY"))
    }

    /** A channel that never came up says so, rather than claiming an age. */
    @Test
    fun nothingUpSaysSo() {
        assertEquals(1, usage.callStarted())
        assertTrue(usage.describe("CONNECTING").startsWith("CONNECTING, no connection up"))
    }
}

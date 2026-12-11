package com.construct.messenger.data.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The decision that replaced the whole-call deadline. Mutation: compare against any byte ever seen — this reddens. */
class WireWatchTest {
    private var clock = 0L
    private val watch = WireWatch(quietMs = 5_000) { clock }

    @Test
    fun aWireThatKeepsCarryingIsNeverAbandoned() {
        repeat(10) {
            clock += 4_000
            assertFalse(watch.stalled())
            watch.sawBytes()
        }
        assertEquals(0, watch.quietFor())
    }

    @Test
    fun aWireThatGoesQuietEnds() {
        watch.sawBytes()
        clock += 4_999
        assertFalse(watch.stalled())
        clock += 1
        assertTrue(watch.stalled())
    }

    @Test
    fun aTransferThatNeverStartedEndsToo() {
        clock += 5_000
        assertTrue(watch.stalled())
    }
}

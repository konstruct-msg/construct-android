package com.construct.messenger.data.local

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.construct_core.LocalStore

/** [CoreAckStore] over a real store. */
class AckStoreTest {
    private val core = LocalStore.inMemory(ByteArray(32) { 1 })

    /** The core writes most marks, not this class: what it wrote is seen at once, with nothing to
     * warm. Mutation: answer from a set of what was marked here. */
    @Test
    fun `a mark made by the core is seen`() = runTest {
        val acks = CoreAckStore { core }
        assertFalse(acks.isProcessed("m1"))
        core.markProcessed("m1", "", 1)
        assertTrue(acks.isProcessed("m1"))

        acks.markProcessed("m2", "sender")
        assertTrue(core.isProcessed("m2"))
    }

    /** "Processed" lets the cursor pass a message. A store that is not open yet, or does not
     * answer, has not said so. Mutations: answer true in either case. */
    @Test
    fun `a store that does not answer has not said processed`() = runTest {
        assertFalse(CoreAckStore { null }.isProcessed("m1"))
        assertTrue("a mark not made is said", runCatching { CoreAckStore { null }.markProcessed("m1", "s") }.isFailure)

        core.markProcessed("m1", "", 1)
        core.wipe()
        assertFalse(CoreAckStore { core }.isProcessed("m1"))
    }
}

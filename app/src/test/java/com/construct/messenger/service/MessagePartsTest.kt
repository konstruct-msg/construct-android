package com.construct.messenger.service

import com.construct.messenger.data.local.CoreMessagePartStore
import com.construct.messenger.util.KnstFrame
import com.construct.messenger.util.splitParts
import com.construct.messenger.util.wholePart
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.construct_core.LocalStore

/** The rule is the core's and is tested there; here, what this app makes of its answers. */
class MessagePartsTest {
    private val core = LocalStore.inMemory(ByteArray(32) { 1 })
    private val store = CoreMessagePartStore(core)
    private val id = UUID.fromString("12345678-1234-4234-8234-123456789abc")
    private val sender = "0b6e9f6a-3c1d-4f7e-9a2b-5d8c7e6f1a2b"
    private val body = ByteArray(KnstFrame.MAX_PAYLOAD * 2 + 5) { (it % 251).toByte() }
    private val split = splitParts(body, KnstFrame.TYPE_E2EE_SIGNAL, id)

    @After
    fun close() = core.close()

    @Test
    fun `a message is handed over once, whole, when its last part comes`() = runTest {
        val parts = MessageParts(store)
        assertNull(parts.accept(sender, split[2]))
        assertNull(parts.accept(sender, split[0]))
        assertNull("a second copy of a part completes nothing", parts.accept(sender, split[0]))
        assertArrayEquals(body, parts.accept(sender, split[1]))
        assertArrayEquals(byteArrayOf(7), parts.accept(sender, wholePart(byteArrayOf(7))))
    }

    @Test
    fun `a damaged part gives nothing and leaves nothing`() = runTest {
        val parts = MessageParts(store)
        assertNull(parts.accept(sender, split[0].copy(index = 9u)))
        assertTrue(store.giveUp(Long.MAX_VALUE).isEmpty())
    }

    /** Parts survive a restart; a message past its week is given up at the next one. Mutation: drop the `giveUp` call. */
    @Test
    fun `what waited past its week is given up at the next start`() = runTest {
        val eightDays = 8L * 24 * 60 * 60 * 1000
        assertNull(MessageParts(store).accept(sender, split[0], nowMs = 0))
        assertNull(MessageParts(store).accept(sender, split[1], nowMs = eightDays))
        assertNull("the first part is gone", MessageParts(store).accept(sender, split[2], nowMs = eightDays))
    }
}

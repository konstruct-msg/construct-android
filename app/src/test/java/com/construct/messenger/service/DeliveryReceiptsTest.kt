package com.construct.messenger.service

import com.construct.messenger.data.local.FakeSessionBlobStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.construct_core.OwedReceipt

/**
 * The clock, the disk and the sending around the core's `owed_receipts`, on the real rule
 * (todo 426). The test's clock starts at [EPOCH]: the rule compares moments, not durations.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeliveryReceiptsTest {
    private val store = FakeSessionBlobStore()
    private val sent = mutableListOf<OwedReceipt>()
    private var missed = emptyList<String>()
    private var enabled = true
    private var blocked = false
    private var online = true
    private var watched = false

    private fun TestScope.receipts() = DeliveryReceipts(
        store = store,
        send = { sent += it; missed },
        enabled = { enabled },
        blocked = { blocked },
        canSend = { online },
        watchedPath = { watched },
        scope = backgroundScope,
        now = { EPOCH + currentTime },
    )

    private fun TestScope.pass(ms: Long) { advanceTimeBy(ms); runCurrent() }

    /** The stand: 18 messages waiting for the phone. Mutation: send from `owe`. */
    @Test
    fun `a backlog is one receipt, sent once`() = runTest {
        val receipts = receipts()
        repeat(18) { receipts.owe("bob", "m$it"); pass(100) }
        pass(1_000)
        assertEquals(listOf(18), sent.map { it.messageIds.size })
        assertTrue("nothing owed, nothing kept", store.rows.isEmpty())
        pass(3_600_000)
        assertEquals(1, sent.size)
    }

    /**
     * The server refused one device: it alone gets the receipt again, a minute later, and nobody
     * after that. Mutations: settle with nobody missed; do not schedule after a pass.
     */
    @Test
    fun `a refused receipt goes again`() = runTest {
        missed = listOf("tablet")
        val receipts = receipts()
        receipts.owe("bob", "m")
        pass(1_000)
        missed = emptyList()
        pass(58_000)
        assertEquals(1, sent.size)
        pass(3_000)
        assertEquals(listOf(emptyList(), listOf("tablet")), sent.map { it.onlyDevices })
        pass(3_600_000)
        assertEquals(2, sent.size)
    }

    /** The process died before the receipt left. Mutations: do not save; do not schedule on the path. */
    @Test
    fun `a receipt survives a restart`() = runTest {
        online = false
        receipts().owe("bob", "m")
        pass(10_000)
        assertTrue(sent.isEmpty())

        online = true
        receipts().pathIsBack()
        pass(1)
        assertEquals(listOf("m"), sent.single().messageIds)
    }

    /** Mutation: take what is due without a path — the attempt is spent, and the receipt waits a minute for nothing. */
    @Test
    fun `without a path nothing is spent`() = runTest {
        val receipts = receipts()
        receipts.owe("bob", "m")
        online = false
        pass(5_000)
        assertTrue(sent.isEmpty())
        online = true
        receipts.pathIsBack()
        pass(1)
        assertEquals(1, sent.size)
    }

    /** The switch in Settings: a message that came while it was off is never receipted. Mutation: drop the check. */
    @Test
    fun `switched off, nothing is owed`() = runTest {
        val receipts = receipts()
        enabled = false
        receipts.owe("bob", "m")
        enabled = true
        receipts.pathIsBack()
        pass(3_600_000)
        assertTrue(sent.isEmpty())
    }

    /** Mutation: drop the check at the send. */
    @Test
    fun `switched off since, what was owed is dropped`() = runTest {
        val receipts = receipts()
        receipts.owe("bob", "before")
        enabled = false
        pass(5_000)
        enabled = true
        receipts.pathIsBack()
        pass(3_600_000)
        assertTrue(sent.isEmpty())
        assertTrue(store.rows.isEmpty())
    }

    /** A receipt tells a person blocked since that their message arrived. Mutation: drop the check. */
    @Test
    fun `a person blocked since gets none`() = runTest {
        receipts().owe("bob", "m")
        blocked = true
        pass(3_600_000)
        assertTrue(sent.isEmpty())
    }

    /**
     * Under VEIL two messages that came seconds apart leave at one instant, up to a grid's width
     * later; a message to the person takes theirs along. Mutations: no grid; `goWith` does nothing.
     */
    @Test
    fun `on a watched path receipts wait for the grid or for a message`() = runTest {
        watched = true
        val receipts = receipts()
        receipts.owe("bob", "m")
        receipts.owe("eve", "n")
        pass(20_001)
        assertEquals(setOf("bob", "eve"), sent.map { it.peerId }.toSet())

        sent.clear()
        // Just after an instant: the next one is almost a whole cell away.
        while (sent.isEmpty()) { receipts.owe("tick", "t$currentTime"); pass(50) }
        sent.clear()
        receipts.owe("bob", "o")
        receipts.owe("eve", "p")
        pass(5_000)
        assertTrue("no reflex on the wire", sent.isEmpty())
        receipts.goWith("bob")
        runCurrent()
        assertEquals(listOf("bob"), sent.map { it.peerId })
    }

    private companion object {
        const val EPOCH = 1_797_500_000_000L
    }
}

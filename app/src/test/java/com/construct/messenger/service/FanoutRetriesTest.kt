package com.construct.messenger.service

import com.construct.messenger.data.local.FakeSessionBlobStore
import com.construct.messenger.domain.usecase.ResendOutcome
import com.construct.messenger.domain.usecase.SendMessageUseCase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * TODO 155. A copy one of the recipient's devices refused is sent again — to that device only, on
 * a schedule of its own, within five attempts and a day. **Canon:** iOS `FanoutRetryQueueTests`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FanoutRetriesTest {

    private val store = FakeSessionBlobStore()
    private val send: SendMessageUseCase = mock()

    private fun TestScope.queue() = FanoutRetryQueue(store) { testScheduler.currentTime }

    private fun TestScope.retries(queue: FanoutRetryQueue = queue()) =
        FanoutRetries(queue, { send }, backgroundScope) { testScheduler.currentTime }

    private suspend fun ready() {
        whenever(send.isReady()).thenReturn(true)
        whenever(send.sendOwed(any(), any(), any())).thenReturn(ResendOutcome.SENT)
    }

    /** Mutation: retry every device the entry ever named, or the recipient's whole set — this reddens. */
    @Test
    fun `only the owed device gets the copy again, and only once it took it`() = runTest {
        ready()
        val r = retries()
        r.owed("m-1", "peer", "me", listOf("dev-2"))

        advanceTimeBy(FanoutRetryQueue.BASE_BACKOFF_MS + 2_000)
        runCurrent()

        verify(send).sendOwed("peer", "dev-2", "m-1")
        verify(send, never()).sendOwed(any(), eq("dev-1"), any())
        assertTrue(queue().all().isEmpty())
    }

    /** #236: no network change needed — the pass comes at the entry's own due time. */
    @Test
    fun `the pass comes when the entry is due, not before`() = runTest {
        ready()
        val r = retries()
        r.owed("m-1", "peer", "me", listOf("dev-2"))

        advanceTimeBy(FanoutRetryQueue.BASE_BACKOFF_MS - 1_000)
        runCurrent()
        verify(send, never()).sendOwed(any(), any(), any())

        advanceTimeBy(3_000)
        runCurrent()
        verify(send).sendOwed("peer", "dev-2", "m-1")
    }

    /** Mutation: union the devices lost into the entry instead of replacing — the reached one is sent twice. */
    @Test
    fun `a pass that reaches one device and loses another owes only the lost one`() = runTest {
        ready()
        whenever(send.sendOwed("peer", "dev-2", "m-1")).thenReturn(ResendOutcome.FAILED)
        val q = queue()
        val r = retries(q)
        r.owed("m-1", "peer", "me", listOf("dev-2", "dev-3"))

        advanceTimeBy(FanoutRetryQueue.BASE_BACKOFF_MS + 2_000)
        runCurrent()

        val entry = q.all().single()
        assertEquals(listOf("dev-2"), entry.owedDeviceIds)
        assertEquals(1, entry.attempts)
    }

    /** The original send is the first attempt; four retries follow, then the entry goes unsent. */
    @Test
    fun `after five attempts the entry is dropped`() = runTest {
        ready()
        whenever(send.sendOwed(any(), any(), any())).thenReturn(ResendOutcome.FAILED)
        val q = queue()
        val r = retries(q)
        r.owed("m-1", "peer", "me", listOf("dev-2"))

        advanceTimeBy(FanoutRetryQueue.ENTRY_TTL_MS - 60_000)
        runCurrent()

        verify(send, times(FanoutRetryQueue.MAX_ATTEMPTS - 1)).sendOwed("peer", "dev-2", "m-1")
        assertTrue(q.all().isEmpty())
        // A message that waited for a session nobody opened is said to be not sent (todo 305).
        verify(send).givenUp("m-1")
    }

    /**
     * Todo 305: a copy that waited for another send's open goes once the core opened it — at once,
     * not at the entry's due time, and without spending an attempt. Only copies owed to that
     * device. Mutations, one at a time: walk nothing (no resend before the due time); resend every
     * owed device (dev-3 gets one); count an attempt (the attempts reddens).
     */
    @Test
    fun `the copies that waited for an open go once it opened, and only to that device`() = runTest {
        ready()
        val q = queue()
        val r = retries(q)
        r.owed("m-1", "peer", "me", listOf("dev-2", "dev-3"))
        r.owed("m-2", "peer", "me", listOf("dev-3"))

        r.openAnswered("dev-2")
        runCurrent()

        verify(send).sendOwed("peer", "dev-2", "m-1")
        verify(send, never()).sendOwed(any(), eq("dev-3"), any())
        verify(send, never()).sendOwed(any(), any(), eq("m-2"))
        assertEquals(listOf(listOf("dev-3"), listOf("dev-3")), q.all().map { it.owedDeviceIds })
        assertEquals(listOf(0, 0), q.all().map { it.attempts })
    }

    @Test
    fun `the wait doubles from thirty seconds`() = runTest {
        val q = queue()
        q.enqueue("m-1", "peer", "me", listOf("dev-2"))
        assertEquals(30_000L, q.all().single().nextAttemptAtMs)

        val after = q.recordAttempt("m-1|peer")!!
        assertEquals(60_000L, after.nextAttemptAtMs - testScheduler.currentTime)
        val again = q.recordAttempt("m-1|peer")!!
        assertEquals(120_000L, again.nextAttemptAtMs - testScheduler.currentTime)
    }

    /** Mutation: reset `createdAt` on a second enqueue — the entry outlives its day. */
    @Test
    fun `failing again does not extend the day, and an expired entry is dropped on read`() = runTest {
        val q = queue()
        q.enqueue("m-1", "peer", "me", listOf("dev-2"))
        advanceTimeBy(FanoutRetryQueue.ENTRY_TTL_MS - 1_000)
        q.enqueue("m-1", "peer", "me", listOf("dev-3"))
        assertEquals(listOf("dev-2", "dev-3"), q.all().single().owedDeviceIds)
        assertEquals(0L, q.all().single().createdAtMs)

        advanceTimeBy(2_000)
        assertTrue(q.due().isEmpty())
        assertNull(q.nextDue())
        assertTrue(q.all().isEmpty())
    }

    @Test
    fun `owed copies survive a restart`() = runTest {
        queue().enqueue("m-1", "peer", "me", listOf("dev-2"))

        val reopened = FanoutRetryQueue(store) { testScheduler.currentTime }

        assertEquals(listOf("dev-2"), reopened.all().single().owedDeviceIds)
        assertNotNull(store.rows[FanoutRetryQueue.STORAGE_KEY])
    }

    /** Before the core is up nothing can go; the attempt is not spent, the pass comes again. */
    @Test
    fun `a pass that cannot send yet spends nothing and comes back`() = runTest {
        whenever(send.isReady()).thenReturn(false)
        val q = queue()
        val r = retries(q)
        r.owed("m-1", "peer", "me", listOf("dev-2"))

        advanceTimeBy(FanoutRetryQueue.BASE_BACKOFF_MS + 2_000)
        runCurrent()
        assertEquals(0, q.all().single().attempts)

        ready()
        advanceTimeBy(FanoutRetryQueue.BASE_BACKOFF_MS + 2_000)
        runCurrent()
        verify(send).sendOwed("peer", "dev-2", "m-1")
        assertTrue(q.all().isEmpty())
    }

    /**
     * Todo 321: without a path nothing goes and no attempt is spent — as Signal's job waits for its
     * NetworkConstraint; a reconnect drains it. Mutation: drop the path check — the hour offline
     * spends the attempts.
     */
    @Test
    fun `a pass without a path spends nothing, and the reconnect sends it`() = runTest {
        ready()
        var path = false
        val q = queue()
        val r = FanoutRetries(q, { send }, backgroundScope, { path }) { testScheduler.currentTime }
        r.owed("m-1", "peer", "me", listOf("dev-2"))

        advanceTimeBy(4 * FanoutRetryQueue.BASE_BACKOFF_MS)
        runCurrent()
        assertEquals(0, q.all().single().attempts)
        verify(send, never()).sendOwed(any(), any(), any())

        path = true
        r.drain()
        verify(send).sendOwed("peer", "dev-2", "m-1")
        assertTrue(q.all().isEmpty())
    }

    /**
     * What waited when the account was suspended is failed and gone from the queue: kept, it would
     * leave by itself when that is lifted. Mutation: only return from the pass.
     */
    @Test
    fun `a suspended account's queue is given up, not kept`() = runTest {
        ready()
        var open = true
        val q = queue()
        val r = FanoutRetries(q, { send }, backgroundScope, mayWrite = { open }) { testScheduler.currentTime }
        r.owed("m-1", "peer", "me", listOf("dev-2"), late = listOf("dev-2"))
        val entry = q.all().single()

        open = false
        r.drain()
        verify(send).givenUp("m-1")
        assertTrue(q.all().isEmpty())
        assertFalse(r.owesLateCopy(entry))

        open = true
        advanceTimeBy(10 * FanoutRetryQueue.BASE_BACKOFF_MS)
        runCurrent()
        verify(send, never()).sendOwed(any(), any(), any())
    }

    /** Todo 321: a copy the path cut off is late, one refused is not; the lane holds only for late ones. Mutation: every owed device late. */
    @Test
    fun `only a copy on its way is late`() = runTest {
        val r = retries()
        r.owed("m-1", "peer", "me", listOf("dev-1", "dev-2"), late = listOf("dev-2"))
        r.owed("m-2", "peer", "me", listOf("dev-1"))

        val entries = queue().all().associateBy { it.baseMessageId }
        assertTrue(r.owesLateCopy(entries.getValue("m-1")))
        assertFalse(r.owesLateCopy(entries.getValue("m-2")))
        assertFalse("once dev-2 has it", r.owesLateCopy(entries.getValue("m-1").copy(owedDeviceIds = listOf("dev-1"))))
    }

    @Test
    fun `a message no longer ours to send is dropped`() = runTest {
        ready()
        whenever(send.sendOwed(any(), any(), any())).thenReturn(ResendOutcome.NOT_OURS)
        val q = queue()
        retries(q).owed("m-1", "peer", "me", listOf("dev-2", "dev-3"))

        advanceTimeBy(FanoutRetryQueue.BASE_BACKOFF_MS + 2_000)
        runCurrent()

        assertTrue(q.all().isEmpty())
        verify(send, times(1)).sendOwed(any(), any(), any())
    }

    @Test
    fun `a message every device took clears what an earlier attempt left`() = runTest {
        val q = queue()
        val r = retries(q)
        r.owed("m-1", "peer", "me", listOf("dev-2"))

        r.settled("m-1", "peer")

        assertTrue(q.all().isEmpty())
        assertNull(store.rows[FanoutRetryQueue.STORAGE_KEY])
    }

    /**
     * Identifiers only: no text, no media — the copy is rebuilt from the row. Kept as the core's CFE,
     * not JSON (rule 6). Mutation that reddens it: save with `encodeV1`.
     */
    @Test
    fun `what is stored is the cores state of ids and times`() = runTest {
        queue().enqueue("m-1", "peer", "me", listOf("dev-2"))
        val stored = store.rows.getValue(FanoutRetryQueue.STORAGE_KEY)
        assertTrue(runCatching { org.json.JSONArray(String(stored)) }.isFailure)
        val kept = uniffi.construct_core.FanoutRetryState.fromBytes(stored).all().single()
        assertEquals(Triple("m-1", "peer", listOf("dev-2")), Triple(kept.baseMessageId, kept.recipientUserId, kept.owedDeviceIds))
    }

    /** v1 JSON is read once into the core's state and removed. Mutation: skip the v1 read, or keep v1. */
    @Test
    fun `v1 is moved once`() = runTest {
        val old = FanoutRetryEntry("m-old", "peer", "me", listOf("d1"), attempts = 2, nextAttemptAtMs = 5_000, createdAtMs = 1_000)
        store.rows[FanoutRetryQueue.LEGACY_KEY] = FanoutRetryQueue.encodeV1(listOf(old))
        assertEquals(listOf(old), queue().all())
        assertTrue(FanoutRetryQueue.LEGACY_KEY !in store.rows)
        assertTrue(FanoutRetryQueue.STORAGE_KEY in store.rows)
    }

    /** Rule 11: reading v1 is temporary, and this fails on the day it should be gone. */
    @Test
    fun `the v1 reading has an end`() {
        assertTrue(
            "2027-01-31 has passed: remove the v1 reading in FanoutRetryQueue.load and this test",
            System.currentTimeMillis() < FanoutRetryQueue.LEGACY_UNTIL_MS,
        )
    }
}

package com.construct.messenger.veil

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Failure-ordered front selection. Pure, so no keystore or network.
 * **Canon:** iOS `RelayPool` ordering.
 */
class VeilFrontPoolTest {

    private val pin = "ab".repeat(32)
    private fun front(addr: String, learnedAtMs: Long) = LearnedFront(addr, addr.substringBefore(':'), pin, learnedAtMs)

    private val a = front("a.example:443", learnedAtMs = 300)
    private val b = front("b.example:443", learnedAtMs = 200)
    private val c = front("c.example:443", learnedAtMs = 100)

    @Test
    fun `with no failures, newest first`() {
        val ordered = VeilFrontPool.order(listOf(c, a, b), failures = emptyMap())
        assertEquals(listOf(a.address, b.address, c.address), ordered.map { it.address })
    }

    @Test
    fun `a failed front sinks below the ones that have not failed`() {
        // a is newest but has failed twice; b and c (no failures) lead, a trails.
        val ordered = VeilFrontPool.order(listOf(a, b, c), failures = mapOf(a.address to 2))
        assertEquals(listOf(b.address, c.address, a.address), ordered.map { it.address })
    }

    @Test
    fun `fewer failures beats more failures`() {
        val ordered = VeilFrontPool.order(listOf(a, b, c), failures = mapOf(a.address to 3, b.address to 1))
        // c (0) < b (1) < a (3)
        assertEquals(listOf(c.address, b.address, a.address), ordered.map { it.address })
    }
}

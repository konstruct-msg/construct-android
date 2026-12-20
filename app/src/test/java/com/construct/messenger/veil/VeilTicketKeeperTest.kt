package com.construct.messenger.veil

import io.grpc.Status
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.construct_core.FrontTicket

/**
 * Which front to ask by is the core's rule, tested there (`veil_tickets`). Here: that what the
 * server answered reaches the rule, and that nothing is asked twice at once. Canon: iOS
 * `VeilTicketKeeperTests`.
 */
class VeilTicketKeeperTest {

    /** The device and the server the keeper sees. */
    private class World : VeilTicketSource {
        var nowMs = 1_000_000_000L
        val addresses = mutableListOf<String>()
        val bearer = mutableMapOf<String, Long>()
        val keyBound = mutableMapOf<String, Long>()
        val disputed = mutableSetOf<String>()
        var signedIn = true
        val asked = mutableListOf<String>()
        var unnamedAsks = 0
        var answer: suspend (String, FrontTicket) -> List<String> = { _, _ -> emptyList() }
        var unnamedAnswer: suspend () -> List<String> = { emptyList() }

        override fun addresses(): List<String> = addresses.toList()
        override fun bearerUntil(address: String) = bearer[address]
        override fun keyBoundUntil(address: String) = keyBound[address]
        override fun isSignedIn() = signedIn
        override fun isDisputed(address: String) = address in disputed
        override suspend fun ask(address: String, ticket: FrontTicket): List<String> {
            asked += "$address $ticket"
            return answer(address, ticket)
        }
        override suspend fun askUnnamed(): List<String> {
            unnamedAsks++
            return unnamedAnswer()
        }

        val keeper = VeilTicketKeeper(this) { nowMs }

        suspend fun look(afterS: Long = 0) {
            nowMs += afterS * 1000
            keeper.keep(inUse = null, failing = emptySet())
        }

        fun held() = keeper.heldFronts(null, emptySet())
    }

    private val notFound = Status.NOT_FOUND.asException()
    private val unavailable = Status.UNAVAILABLE.asException()

    /** The owner's phones, 2026-12-19: the retired front was asked by for ever. */
    @Test
    fun `a front the server does not have is not asked by again`() = runTest {
        val world = World()
        world.addresses += listOf("retired:443", "live:443")
        world.answer = { address, _ ->
            if (address == "retired:443") throw notFound
            world.keyBound[address] = FAR
            listOf(address)
        }
        repeat(5) { world.look(afterS = 3_600) }
        assertEquals(1, world.asked.count { it.startsWith("retired") })
        assertEquals("live:443 BEARER", world.asked[1])
        assertEquals(listOf(true, false), world.held().map { it.unknown })
    }

    /** Any other refusal may pass: the front goes behind the rest and is asked by again. */
    @Test
    fun `a front asked in vain waits behind the others`() = runTest {
        val world = World()
        world.addresses += listOf("a:443", "b:443")
        world.answer = { _, _ -> throw unavailable }
        repeat(4) { world.look(afterS = 60) }
        assertEquals(listOf("a:443 BEARER", "b:443 BEARER", "a:443 BEARER", "b:443 BEARER"), world.asked)
        assertEquals(listOf(false, false), world.held().map { it.unknown })
    }

    @Test
    fun `an answer that was not kept is in vain`() = runTest {
        val world = World()
        world.addresses += listOf("a:443", "b:443")
        world.look()
        assertEquals(listOf(1u, 0u), world.held().map { it.askedInVain })
    }

    @Test
    fun `a stored ticket clears what was held against the front`() = runTest {
        val world = World()
        world.addresses += listOf("a:443", "b:443")
        world.answer = { address, _ -> if (address == "a:443") throw notFound else listOf("b:443", "a:443") }
        world.look()
        assertEquals(true, world.held()[0].unknown)
        world.look(afterS = 60)
        assertEquals(listOf(false, false), world.held().map { it.unknown })
        assertEquals(listOf(0u, 0u), world.held().map { it.askedInVain })
    }

    @Test
    fun `nothing is asked between intervals`() = runTest {
        val world = World()
        world.addresses += "a:443"
        world.answer = { _, _ -> throw unavailable }
        world.look()
        world.look(afterS = 59)
        assertEquals(1, world.asked.size)
        world.look(afterS = 1)
        assertEquals(2, world.asked.size)
    }

    /** Spares wait ten minutes; a ticket that runs out meanwhile does not wait with them. */
    @Test
    fun `spares have an interval of their own`() = runTest {
        val world = World()
        world.addresses += "a:443"
        world.keyBound["a:443"] = FAR
        world.answer = { address, _ -> listOf(address) }
        world.look()
        world.look(afterS = 599)
        assertEquals(listOf("a:443 SPARES"), world.asked)
        world.keyBound.clear()
        world.look()
        assertEquals(listOf("a:443 SPARES", "a:443 BEARER"), world.asked)
    }

    /** Every request needs a session. Asked without one it would fail and take the interval. */
    @Test
    fun `without a session nothing is asked and no interval is spent`() = runTest {
        val world = World()
        world.addresses += "a:443"
        world.signedIn = false
        world.look()
        assertEquals(emptyList<String>(), world.asked)
        world.signedIn = true
        world.look()
        assertEquals(1, world.asked.size)
    }

    /** One at a time; and switching VEIL off ends the request, which says nothing about the front. */
    @Test
    fun `a request under way is the only one, and stopping it is not held against the front`() = runTest {
        val world = World()
        world.addresses += listOf("a:443", "b:443")
        val asking = CompletableDeferred<Unit>()
        // As grpc-kotlin ends a call whose coroutine was cancelled: a failed call, not a cancellation.
        world.answer = { _, _ ->
            asking.complete(Unit)
            try { awaitCancellation() } finally { throw Status.CANCELLED.asException() }
        }
        val first = launch { world.keeper.keep(null, emptySet()) }
        asking.await()
        world.look(afterS = 3_600)
        assertEquals(1, world.asked.size)
        first.cancelAndJoin()
        assertEquals(listOf(0u, 0u), world.held().map { it.askedInVain })
    }

    @Test
    fun `when the server knows none of the fronts another is asked for`() = runTest {
        val world = World()
        world.addresses += "retired:443"
        world.answer = { _, _ -> throw notFound }
        world.unnamedAnswer = { world.addresses.add(0, "new:443"); listOf("new:443") }
        world.look()
        assertEquals(0, world.unnamedAsks)
        world.look(afterS = 60)
        assertEquals(1, world.unnamedAsks)
        world.look(afterS = 60)
        assertEquals("new:443 BEARER", world.asked.last())
    }

    /** The server gives an account three links a day. A device that never had a front asks as before. */
    @Test
    fun `how often a front is asked for depends on whether one was ever held`() = runTest {
        val retired = World()
        retired.addresses += "retired:443"
        retired.answer = { _, _ -> throw notFound }
        retired.look()
        repeat(23 * 60) { retired.look(afterS = 60) }
        assertEquals(3, retired.unnamedAsks)

        val empty = World()
        empty.look()
        empty.look(afterS = 599)
        assertEquals(1, empty.unnamedAsks)
        empty.look(afterS = 1)
        assertEquals(2, empty.unnamedAsks)
    }

    @Test
    fun `the held fronts say what the device knows`() {
        val world = World()
        world.addresses += listOf("a:443", "b:443")
        world.bearer["a:443"] = 5
        world.keyBound["b:443"] = 7
        val held = world.keeper.heldFronts(inUse = "a:443", failing = setOf("b:443"))
        assertEquals(listOf("a:443", "b:443"), held.map { it.address })
        assertEquals(listOf(5L, null), held.map { it.bearerUntilS })
        assertEquals(listOf(null, 7L), held.map { it.keyBoundUntilS })
        assertEquals(listOf(true, false), held.map { it.inUse })
        assertEquals(listOf(false, true), held.map { it.failing })
    }

    /**
     * iPhone, 2026-12-20: the front that came back with a new key was not asked by, since two
     * others passed for spares. Mutation: say no front is disputed.
     */
    @Test
    fun `a front that changed its key is asked by, spares or not`() = runTest {
        val world = World()
        world.addresses += listOf("a:443", "b:443", "changed:443")
        world.addresses.forEach { world.keyBound[it] = FAR }
        world.look()
        assertEquals(emptyList<String>(), world.asked)
        world.disputed += "changed:443"
        world.look(afterS = 600)
        assertEquals(listOf("changed:443 SPARES"), world.asked)
    }

    private companion object {
        const val FAR = 100_000_000_000L
    }
}

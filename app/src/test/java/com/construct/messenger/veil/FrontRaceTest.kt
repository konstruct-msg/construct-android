package com.construct.messenger.veil

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.construct_core.FrontResult
import uniffi.construct_core.FrontStanding

/**
 * Which front is dialled and when is the core's rule, tested there (`veil_race`). Here: that the
 * dials are run, timed and reported to it, and that nothing but the winner stays open. The core's
 * seconds run [SPEED] times faster. Canon: iOS `FrontRaceTests`.
 */
class FrontRaceTest {
    private class Conn(val address: String) : Closeable {
        private val gone = CountDownLatch(1)
        val closed: Boolean get() = gone.count == 0L
        override fun close() = gone.countDown()

        /** A handshake nothing answers: only a close ends it. */
        fun silent(): Nothing {
            assertTrue("never closed", gone.await(20, TimeUnit.SECONDS))
            throw IOException("Socket closed")
        }
    }

    private val conns: MutableList<Conn> = Collections.synchronizedList(mutableListOf())
    private val discarded: MutableList<Conn> = Collections.synchronizedList(mutableListOf())
    private val fallbacks = mutableListOf<String>()

    /** [dial] answers for the n-th dial to the address, n from 0, with a connection already handed over. */
    private fun race(fallback: (String) -> Conn = { throw IOException("rustls: $it") }, dial: (Conn, Int) -> Conn) = FrontRace(
        native = { address, opened ->
            val conn = Conn(address)
            val n = synchronized(conns) { conns.count { it.address == address }.also { conns += conn } }
            opened(conn)
            dial(conn, n)
        },
        fallback = { fallbacks += it; fallback(it) },
        discard = { discarded += it },
        speed = SPEED,
    )

    private fun tookMs(block: () -> Unit): Long {
        val t = System.nanoTime()
        block()
        return (System.nanoTime() - t) / 1_000_000
    }

    private fun dialled() = conns.map { it.address }

    /** Mutation: wait for the first to end. */
    @Test
    fun `a silent first front does not hold the next`() {
        val ms = tookMs {
            val end = race { conn, _ -> if (conn.address == "a") conn.silent() else conn }.run(listOf("a", "b"))
            assertEquals("b", end.won)
            assertSame(conns[1], end.value)
            assertEquals(listOf(FrontResult("a", FrontStanding.SILENT), FrontResult("b", FrontStanding.CAME_UP)), end.results)
        }
        assertTrue("$ms ms", ms < 8_000 / SPEED)
        assertTrue("the loser is closed", conns[0].closed)
        assertFalse("the winner is not", conns[1].closed)
    }

    /** Mutation: start the next one at once. */
    @Test
    fun `an answer in time is the only dial`() {
        val end = race { conn, _ -> conn }.run(listOf("a", "b"))
        assertEquals("a", end.won)
        Thread.sleep(2_000L / SPEED)
        assertEquals(listOf("a"), dialled())
    }

    /** Mutation: report a refusal as silence. */
    @Test
    fun `a refusal moves on at once`() {
        val ms = tookMs {
            val end = race { conn, _ -> if (conn.address == "a") throw IOException("refused") else conn }.run(listOf("a", "b"))
            assertEquals("b", end.won)
            assertEquals(FrontResult("a", FrontStanding.FAILED), end.results[0])
        }
        assertTrue("$ms ms", ms < 1_000)
    }

    /** The only front: a second connection beside a silent first. Mutation: close the winner with the rest. */
    @Test
    fun `the only front is dialled again`() {
        val end = race { conn, n -> if (n == 0) conn.silent() else conn }.run(listOf("a"))
        assertEquals("a", end.won)
        assertSame(conns[1], end.value)
        assertTrue(conns[0].closed)
        assertFalse(conns[1].closed)
    }

    /** Mutations: no bound on a dial; leave the dials that ran out open. */
    @Test
    fun `fronts that answer nobody are given up on and closed`() {
        val ms = tookMs {
            val end = race(fallback = { throw IOException(if (conns.all { c -> c.closed }) "rustls: $it" else "a dial is still open") }) { conn, _ ->
                conn.silent()
            }.run(listOf("a", "b"))
            assertNull(end.won)
            assertEquals(listOf(FrontStanding.FAILED, FrontStanding.FAILED), end.results.map { it.standing })
            assertEquals("rustls: b", end.error?.message)
        }
        assertTrue("$ms ms", ms in 8_000 / SPEED..40_000 / SPEED)
        assertTrue(conns.all { it.closed })
        assertEquals("rustls, after both", listOf("a", "b"), fallbacks)
    }

    @Test
    fun `rustls that comes up wins`() {
        val up = Conn("rustls")
        val end = race(fallback = { if (it == "b") up else throw IOException(it) }) { _, _ -> throw IOException("refused") }.run(listOf("a", "b"))
        assertEquals("b", end.won)
        assertSame(up, end.value)
        assertFalse(up.closed)
    }

    /** rustls would meet the same key. Mutation: report it as any failure. */
    @Test
    fun `a front with another key is not tried through rustls`() {
        val end = race { conn, _ -> throw if (conn.address == "a") IOException(AnotherKeyException("x")) else IOException("refused") }
            .run(listOf("a", "b"))
        assertNull(end.won)
        assertEquals(listOf("b"), fallbacks)
    }

    /** Mutation: keep what comes late, or leave a socket opened late. */
    @Test
    fun `what comes after the race is let go`() {
        val late = Conn("late socket")
        val end = FrontRace(
            native = { address, opened ->
                val conn = Conn(address)
                if (address == "a") {
                    Thread.sleep(3_000L / SPEED) // A name lookup cannot be woken: it ends after the race.
                    opened(late)
                }
                conn.also { conns += it }
            },
            discard = { discarded += it },
            speed = SPEED,
        ).run(listOf("a", "b"))
        assertEquals("b", end.won)
        Thread.sleep(6_000L / SPEED)
        assertTrue(late.closed)
        assertEquals(listOf("a"), discarded.map { it.address })
    }

    /** A start the router replaced. Mutation: swallow the interrupt. */
    @Test
    fun `an interrupt ends the race and closes every dial`() {
        var thrown: Throwable? = null
        val racing = thread { thrown = runCatching { race { conn, _ -> conn.silent() }.run(listOf("a", "b")) }.exceptionOrNull() }
        while (conns.size < 2) Thread.sleep(5)
        racing.interrupt()
        racing.join(2_000)
        assertTrue("$thrown", thrown is InterruptedException)
        assertTrue(conns.all { it.closed })
        assertEquals(emptyList<String>(), fallbacks)
    }

    /** A listener that accepts TCP and says nothing is dialled twice and given up on. */
    @Test
    fun `a silent listener is dialled twice`() {
        ServerSocket(0, 16, InetAddress.getLoopbackAddress()).use { server ->
            val end = FrontRace<Socket>(
                native = { _, opened ->
                    Socket().also { s ->
                        opened(s)
                        s.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort))
                        check(s.getInputStream().read() >= 0)
                    }
                },
                discard = { it.close() },
                speed = SPEED,
            ).run(listOf("a"))
            assertNull(end.won)
            server.soTimeout = 200
            repeat(2) { server.accept().close() }
            assertThrows(SocketTimeoutException::class.java) { server.accept() }
        }
    }

    /** Mutations: a success that forgives nothing; silence counted as a failure. */
    @Test
    fun `what the dials showed is remembered until a front comes up or the network changes`() {
        val standings = FrontStandings()
        standings.note(listOf(FrontResult("a", FrontStanding.FAILED), FrontResult("b", FrontStanding.SILENT)))
        standings.failed("a")
        assertEquals(2, standings.failures("a"))
        assertEquals(setOf("a"), standings.failing())
        assertTrue(standings.isSilent("b") && !standings.isSilent("a"))

        standings.note(listOf(FrontResult("a", FrontStanding.CAME_UP), FrontResult("b", FrontStanding.CAME_UP)))
        assertEquals(emptySet<String>(), standings.failing())
        assertFalse(standings.isSilent("b"))

        standings.note(listOf(FrontResult("a", FrontStanding.FAILED), FrontResult("b", FrontStanding.SILENT)))
        standings.clear()
        assertEquals(0, standings.failures("a"))
        assertFalse(standings.isSilent("b"))
    }

    /** A handshake has no bound but the race's. Mutation: call it directly. */
    @Test
    fun `every handshake goes through the race`() {
        val main = java.io.File("src/main/java/com/construct/messenger/veil")
        val calls = main.listFiles()!!.flatMap { file -> file.readLines().filter { Regex("""[ .]handshake\(""").containsMatchIn(it) && "fun " !in it } }
        assertEquals(calls.toString(), 2, calls.size)
        assertTrue(calls.toString(), calls.all { "opened)" in it })
        assertTrue(java.io.File(main, "VeilFrontExternalDialer.kt").readText().contains("opened(ssl)\n"))
    }

    private companion object {
        const val SPEED = 10
    }
}

package com.construct.messenger.history

import android.net.nsd.NsdServiceInfo
import java.io.EOFException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** One Wi-Fi in this process: who offers which name, on the loopback. */
class FakeNearbyNames : NearbyNames {
    val offered = ConcurrentHashMap<String, Int>()
    private val count = AtomicInteger()
    val offers: Int get() = count.get()

    /** Places remembered from before, told ahead of the real one. */
    val stale = mutableListOf<Int>()

    /** Before each connection another one comes and goes: an iPhone tries every address at once and keeps one. */
    var racing = false

    /** The second connection breaks after this many bytes. */
    var cutSecondAfter: Int? = null

    /** The offer is there for one connection only: an iPhone that was asked for the chats alone. */
    var once = false
    private val found = AtomicInteger()

    /**
     * Not 127.0.0.1: macOS gives a socket for every address a port that another program already holds
     * on that one alone, and the connection is then theirs. Seen with the Docker machine's.
     */
    private val loopback = InetAddress.getByName("::1")

    override suspend fun <T> advertised(name: String, port: Int, block: suspend () -> T): T {
        count.incrementAndGet()
        offered[name] = port
        try {
            return block()
        } finally {
            offered.remove(name)
        }
    }

    override suspend fun find(name: String): List<NearbyPlace> {
        while (true) {
            if (stale.isNotEmpty()) return listOf(place(stale.removeAt(0)))
            offered[name]?.let { port ->
                if (racing) Socket(loopback, port).close()
                val nth = found.incrementAndGet()
                if (once && nth > 1) return@let
                val cut = cutSecondAfter?.takeIf { nth == 2 } ?: return listOf(place(port))
                return listOf(place(cutting(port, cut)))
            }
            delay(5)
        }
    }

    private fun place(port: Int) = NearbyPlace(InetSocketAddress(loopback, port))

    /** A door to [port] that shuts both ways after [bytes] from it. */
    private fun cutting(port: Int, bytes: Int): Int {
        val door = ServerSocket(0)
        thread(isDaemon = true) {
            door.use {
                door.accept().use { near ->
                    Socket(loopback, port).use { far ->
                        thread(isDaemon = true) { runCatching { near.getInputStream().copyTo(far.getOutputStream()) } }
                        repeat(bytes) { near.getOutputStream().write(far.getInputStream().read()) }
                    }
                }
            }
        }
        return door.localPort
    }
}

/** The pipe between two devices, over real sockets. Each test names its mutation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class HistoryNearbyTest {
    private val names = FakeNearbyNames()
    private val nearby = HistoryNearby(names)

    private fun test(body: suspend CoroutineScope.() -> Unit) =
        runBlocking(Dispatchers.IO) { withTimeout(20_000, body) }

    /** One name for both connections; the bytes come as sent. Mutation: a server socket for each connection. */
    @Test
    fun twoConnectionsUnderOneName() = test {
        val offering = async {
            nearby.offered("n") { offer ->
                List(2) { offer.accept().use { c -> c.write(byteArrayOf(1, 2, 3)); c.readExactly(4) } }
            }
        }
        repeat(2) { i ->
            nearby.connect("n").use { c ->
                assertArrayEquals(byteArrayOf(1, 2, 3), c.readExactly(3))
                c.write(byteArrayOf(9, i.toByte()))
                c.write(byteArrayOf(8, 7))
                assertNull(c.read(10))
            }
        }
        assertEquals(listOf(listOf<Byte>(9, 0, 8, 7), listOf<Byte>(9, 1, 8, 7)), offering.await().map { it.toList() })
        assertEquals(1, names.offers)
    }

    /** The port an iPhone had a moment ago. Mutation: fail on the first place that does not answer. */
    @Test
    fun aPlaceThatDoesNotAnswerIsAskedForAgain() = test {
        names.stale += ServerSocket(0).use { it.localPort }
        val offering = async { nearby.offered("n") { it.accept().use { c -> c.write(byteArrayOf(5)) } } }
        nearby.connect("n").use { assertArrayEquals(byteArrayOf(5), it.readExactly(1)) }
        offering.await()
    }

    /** Fewer bytes than the answer takes. Mutation: hand over what there is. */
    @Test
    fun anAnswerCutShortIsNotAnAnswer() = test {
        val offering = async { nearby.offered("n") { it.accept().use { c -> c.write(ByteArray(3)) } } }
        nearby.connect("n").use { c -> assertThrows(EOFException::class.java) { runBlocking { c.readExactly(4) } } }
        offering.await()
    }

    /**
     * Cancelled in the middle of a wait nothing else ends: for a connection, and for bytes. The
     * waits live outside the test, so one that is not woken fails it and does not hold it.
     * Mutation: do not close the socket on cancellation.
     */
    @Test
    fun cancellingEndsABlockedWait() = test {
        val devices = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        suspend fun Job.endsWhenCancelled() {
            delay(300)
            cancel()
            assertNotNull("still blocked", withTimeoutOrNull(2_000) { join() })
        }
        devices.launch { nearby.offered("a") { it.accept() } }.endsWhenCancelled()
        assertTrue(names.offered.isEmpty())

        devices.launch { nearby.offered("b") { it.accept().use { delay(10_000) } } }
        devices.launch { nearby.connect("b").use { it.read(1) } }.endsWhenCancelled()
        devices.cancel()
    }

    /** IPv4 first. Mutation: the order the system gives. */
    @Test
    fun anIpv4PlaceComesFirst() {
        val info = NsdServiceInfo().apply {
            port = 4321
            hostAddresses = listOf(InetAddress.getByName("fe80::1"), InetAddress.getByName("192.168.1.7"))
        }
        val places = NsdNames.placesOf(info)
        assertEquals(listOf("192.168.1.7", "fe80:0:0:0:0:0:0:1"), places.map { it.address.address.hostAddress })
        assertEquals(4321, places[0].address.port)
    }
}

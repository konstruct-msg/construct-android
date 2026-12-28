package com.construct.messenger.history

import android.net.Network
import com.construct.messenger.diagnostics.Log
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import javax.inject.Inject
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine

/** Where a name on the local network leads. [network] is the one it was seen on, when the system says. */
class NearbyPlace(val address: InetSocketAddress, val network: Network? = null)

/** The names on the local network. */
interface NearbyNames {
    /** [name] leads to [port] of this device while [block] runs. */
    suspend fun <T> advertised(name: String, port: Int, block: suspend () -> T): T

    /** Waits until somebody offers [name]; the places it leads to, the best first. */
    suspend fun find(name: String): List<NearbyPlace>
}

/** The person on the other device did not take what was offered. */
class HistoryDeclinedException : IOException("the other person did not take the chat")

/** The local network does not serve this app: no service, or the system refused the name. */
class NearbyUnavailableException(message: String) : IOException(message)

/**
 * The account's other device on the same Wi-Fi: the pipe iOS `HistoryNearbyChannel` speaks (CTT1).
 * The device with the history offers a name, the other one connects to it, once for the chats and
 * once for the photos and files. A name says nothing of who is behind it: that is the core's to check.
 */
class HistoryNearby @Inject constructor(private val names: NearbyNames) {
    /**
     * [name] and one port for the whole of [block], so the second connection finds the place the
     * first one did.
     */
    suspend fun <T> offered(name: String, block: suspend (HistoryOffer) -> T): T =
        ServerSocket(0).use { server -> names.advertised(name, server.localPort) { block(HistoryOffer(server)) } }

    /**
     * Waits for whoever offers [name]. A place that does not answer is asked again: between its two
     * connections an iPhone takes a new port, and the old one is still remembered on the network.
     */
    suspend fun connect(name: String): HistoryConnection {
        while (true) {
            for (place in names.find(name)) open(place)?.let { return it }
            delay(RETRY_MS)
        }
    }

    private suspend fun open(place: NearbyPlace): HistoryConnection? {
        val socket = Socket()
        return try {
            socket.unlessCancelled {
                // The network it was seen on: a VPN would take the connection away from the Wi-Fi.
                place.network?.bindSocket(socket)
                socket.connect(place.address, CONNECT_MS)
            }
            HistoryConnection(socket)
        } catch (e: IOException) {
            socket.close()
            null
        }
    }

    private companion object {
        const val RETRY_MS = 1_000L
        const val CONNECT_MS = 5_000
    }
}

class HistoryOffer internal constructor(private val server: ServerSocket) {
    /** The next device that connects. */
    suspend fun accept(): HistoryConnection = HistoryConnection(server.unlessCancelled { server.accept() })
}

/**
 * What we send, to whichever connection answers it. A device tries every address it was told at once
 * and keeps the first that opens, so a connection that ends unanswered was not the other device: the
 * next one gets the same opening.
 */
class HistoryCall(private val offer: HistoryOffer) : HistoryOutput, Closeable {
    private var opening = ByteArray(0)
    private var answered: HistoryConnection? = null

    val isAnswered: Boolean get() = answered != null

    override suspend fun write(bytes: ByteArray) {
        answered?.write(bytes) ?: run { opening += bytes }
    }

    /** The first [size] bytes anybody answers with. */
    suspend fun answer(size: Int): ByteArray {
        while (true) {
            val connection = offer.accept()
            try {
                connection.write(opening)
                return connection.readExactly(size).also { answered = connection }
            } catch (e: IOException) {
                Log.i(TAG, "a connection ended unanswered: ${e.message}")
            } finally {
                if (answered !== connection) connection.close()
            }
        }
    }

    /**
     * The [size] bytes that say the other person takes the chat. They read what is offered first, and
     * that takes as long as it takes. A connection they closed instead is a no: [HistoryDeclinedException].
     */
    suspend fun consent(size: Int): ByteArray {
        val connection = checkNotNull(answered) { "nobody has answered yet" }
        return try {
            connection.patiently { connection.readExactly(size) }
        } catch (e: EOFException) {
            throw HistoryDeclinedException()
        }
    }

    override fun close() {
        answered?.close()
    }

    private companion object {
        const val TAG = "HistoryNearby"
    }
}

/** One connection to the other device. Its bytes are for the core: nothing here trusts them. */
class HistoryConnection internal constructor(private val socket: Socket) : HistoryInput, HistoryOutput, Closeable {
    init {
        socket.soTimeout = SILENCE_MS
    }

    override suspend fun read(max: Int): ByteArray? {
        val buffer = ByteArray(max.coerceAtMost(BUFFER))
        val n = socket.unlessCancelled { socket.getInputStream().read(buffer) }
        return if (n < 0) null else buffer.copyOf(n)
    }

    suspend fun readExactly(size: Int): ByteArray {
        var got = ByteArray(0)
        while (got.size < size) got += read(size - got.size) ?: throw EOFException("closed after ${got.size} of $size bytes")
        return got
    }

    override suspend fun write(bytes: ByteArray) = socket.unlessCancelled { socket.getOutputStream().write(bytes) }

    /** [block] may wait for a person, not for a device. */
    internal suspend fun <T> patiently(block: suspend () -> T): T {
        socket.soTimeout = PERSON_MS
        return try {
            block()
        } finally {
            if (!socket.isClosed) socket.soTimeout = SILENCE_MS
        }
    }

    override fun close() = socket.close()

    private companion object {
        const val BUFFER = 1 shl 16

        /** The other device asks the server who we are before it answers; longer than this it is gone. */
        const val SILENCE_MS = 60_000

        /** Somebody reads what they are offered; after this long nobody is there. */
        const val PERSON_MS = 10 * 60_000
    }
}

/** Blocking [io] on this socket. Closing it is the only thing that wakes it, so cancellation does. */
private suspend fun <T> Closeable.unlessCancelled(io: () -> T): T = suspendCancellableCoroutine { waiting ->
    waiting.invokeOnCancellation { runCatching { close() } }
    runCatching(io).fold({ value -> waiting.resume(value) { _, _, _ -> runCatching { (value as? Closeable)?.close() } } }, waiting::resumeWithException)
}

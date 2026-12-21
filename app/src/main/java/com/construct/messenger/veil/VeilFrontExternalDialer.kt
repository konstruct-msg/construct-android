package com.construct.messenger.veil

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import com.construct.messenger.diagnostics.Log
import java.io.Closeable
import java.io.FileDescriptor
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import org.conscrypt.Conscrypt
import uniffi.construct_core.FrontKeyCheck
import uniffi.construct_core.checkFrontKey

/**
 * Native-TLS veil-front path for Android, mirroring iOS `VeilFrontExternalDialer`. The TLS to the
 * relay is terminated in **bundled Conscrypt** — a genuine Android ClientHello (gate (b): JA3
 * `2be3ae04`, byte-for-byte the platform Conscrypt the Android-app crowd sends) instead of the
 * rustls-`Chrome131` oddball. Rust runs the post-TLS veil-front framing + AUTH over the decrypted
 * duplex ([VeilLib.veil_front_ferry_fd]), bound to the TLS exporter (gate (a): Conscrypt's exporter
 * == rustls byte-for-byte).
 *
 * The host owns a **stable** local gRPC listener (so the local port outlives reconnects — no
 * startup flap), accepts each connection, dials a fresh Conscrypt `SSLSocket` to the relay, derives
 * the exporter, and hands Rust the accepted local fd + a socketpair fd carrying the decrypted relay
 * bytes; two pump threads move plaintext between the `SSLSocket` and that socketpair while Rust
 * ferries the gRPC side.
 *
 * [VeilProxy] races the fronts through [handshake] and hands the connection that won to [start]; it
 * falls back to rustls (`veil_start`) when no front came up natively.
 */
class VeilFrontExternalDialer(
    /**
     * The listener died while nobody stopped it — its port, its relay. Without this the route goes
     * on pointing gRPC at a port nothing accepts on, and finds out only when the stream has been
     * silent for a minute. Asked of the listener itself, not read off a failed accept: the
     * tester's `getsockopt failed: EBADF` (2026-10-16) was one accepted connection going bad, with
     * the listener fine (TODO 164).
     */
    private val onListenerLost: (port: Int, relay: String) -> Unit = { _, _ -> },
    /** After each handshake that got as far as the front's key: whether it was the pinned one. */
    private val onKeyMet: (relay: VeilRelay, itsKey: Boolean) -> Unit = { _, _ -> },
    private val onDialFinished: (port: Int, relay: String, connected: Boolean) -> Unit = { _, _, _ -> },
) {

    @Volatile private var listenFd: FileDescriptor? = null
    @Volatile private var running = false
    @Volatile private var listenPort = 0

    /** Whether the local listener still accepts. The rustls coordinator knows nothing of it. */
    val isListening: Boolean get() = running
    private val sessions = Collections.synchronizedSet(mutableSetOf<Session>())

    // AUTH material for the accept loop; set by start().
    private var ticketB64: String = ""
    private var capabilityB64: String = ""
    private var veilSkHex: String = ""

    /** The connection that won the race, until the first gRPC connection takes it. */
    private val first = AtomicReference<SSLSocket?>()

    /**
     * Bind a stable local listener for [relay] and start accepting. [handshaken] is the connection
     * that showed the front reachable and its key the pinned one; it serves the first gRPC
     * connection, the later ones dial their own. Returns the local port, or null when there is none.
     */
    fun start(relay: VeilRelay, handshaken: SSLSocket, ticketB64: String, capabilityB64: String, veilSkHex: String): Int? {
        this.ticketB64 = ticketB64
        this.capabilityB64 = capabilityB64
        this.veilSkHex = veilSkHex

        val fd = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_STREAM, 0)
        try {
            Os.bind(fd, InetAddress.getByName("127.0.0.1"), 0)
            Os.listen(fd, 16)
        } catch (e: Exception) {
            runCatching { Os.close(fd) }
            runCatching { handshaken.close() }
            Log.e(TAG, "native veil-front listener bind failed: ${e.message}")
            return null
        }
        first.getAndSet(handshaken)?.let { runCatching { it.close() } }
        val port = (Os.getsockname(fd) as InetSocketAddress).port
        listenFd = fd
        listenPort = port
        running = true
        thread(name = "veil-front-accept", isDaemon = true) { acceptLoop(fd, port, relay) }
        Log.i(TAG, "native veil-front up (Conscrypt), local :$port")
        return port
    }

    fun stop() {
        running = false
        listenFd?.let {
            // On Linux close() does not wake a thread blocked in accept() (close(2), NOTES), and
            // libcore's Os.close signals nobody: without the shutdown every stop left the old
            // accept thread waiting and the old port still listening.
            runCatching { Os.shutdown(it, OsConstants.SHUT_RDWR) }
            runCatching { Os.close(it) }
        }
        listenFd = null
        first.getAndSet(null)?.let { runCatching { it.close() } }
        synchronized(sessions) { sessions.toList() }.forEach { it.close(FerrySessionEnd.STOPPED) }
        sessions.clear()
    }

    private fun acceptLoop(fd: FileDescriptor, port: Int, relay: VeilRelay) {
        runAcceptLoop(
            isRunning = { running && listenPort == port },
            accept = { Os.accept(fd, null) },
            // Our socket, still bound where it was: a number closed under us and reused by another
            // socket answers with a different port.
            listenerAlive = { runCatching { (Os.getsockname(fd) as InetSocketAddress).port == port }.getOrDefault(false) },
            onDropped = { e -> Log.w(TAG, "accept on :$port: ${e.message} — one connection lost, listener fine") },
            handle = { client ->
                if (!running || listenFd !== fd) {
                    runCatching { Os.close(client) }
                    false
                } else {
                    thread(name = "veil-front-conn", isDaemon = true) { handleConnection(client, fd, port, relay) }
                    true
                }
            },
            onLost = { e ->
                Log.w(TAG, "accept ended: ${e.message} — listener :$port lost")
                running = false
                onListenerLost(port, relay.address)
            },
        )
    }

    /** One accepted local gRPC connection → one Conscrypt relay session → one Rust ferry. */
    private fun handleConnection(clientFd: FileDescriptor, listener: FileDescriptor, port: Int, r: VeilRelay) {
        var ssl: SSLSocket? = null
        var hostSide: FileDescriptor? = null // our pump end of the socketpair
        var rustSide: FileDescriptor? = null
        var session: Session? = null
        try {
            ssl = first.getAndSet(null) ?: run {
                val fresh = try {
                    dial(r)
                } catch (e: Exception) {
                    if (running && listenFd === listener) onDialFinished(port, r.address, false)
                    throw e
                }
                if (running && listenFd === listener) onDialFinished(port, r.address, true)
                fresh
            }
            val exporter = Conscrypt.exportKeyingMaterial(ssl, EXPORTER_LABEL, ByteArray(0), EXPORTER_LEN)

            val rust = FileDescriptor()
            val host = FileDescriptor()
            Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_STREAM, 0, rust, host)
            rustSide = rust
            hostSide = host

            session = Session(ssl, host).also { sessions.add(it) }
            startPumps(session)

            // Hand Rust its own dups; it adopts and closes them. We keep `host` + `ssl`. Held as
            // descriptors until the call, so a failed second dup leaves no bare number behind.
            val localPfd = ParcelFileDescriptor.dup(clientFd)
            val rustPfd = try {
                ParcelFileDescriptor.dup(rust)
            } catch (e: Exception) {
                runCatching { localPfd.close() }
                throw e
            }
            runCatching { Os.close(clientFd) }
            runCatching { Os.close(rust) }

            val rc = VeilLib.INSTANCE.veil_front_ferry_fd(
                localPfd.detachFd(), rustPfd.detachFd(), exporter, SizeT(EXPORTER_LEN.toLong()),
                capabilityB64.ifEmpty { null }, veilSkHex.ifEmpty { null }, ticketB64.ifEmpty { null },
            )
            if (rc != 0) {
                // Rust already closed localInt/rustInt. Tear down our side.
                Log.e(TAG, "veil_front_ferry_fd rc=$rc")
                session.close(FerrySessionEnd.FERRY_FAILED)
            }
        } catch (e: Exception) {
            Log.e(TAG, "native veil-front connection failed: ${e.message}")
            // A descriptor already closed above reads -1 now, and closing it again does nothing.
            runCatching { Os.close(clientFd) }
            rustSide?.let { runCatching { Os.close(it) } }
            val live = session
            if (live != null) {
                // The pumps run: they close `host` too, so it goes only through the session's
                // once-only close. Closing it here as well raced them — libcore reads the number and
                // then marks it -1, so two threads could both close it, the second hitting whatever
                // took the number next.
                live.close(FerrySessionEnd.FERRY_FAILED)
            } else {
                runCatching { ssl?.close() }
                hostSide?.let { runCatching { Os.close(it) } }
            }
        }
    }

    /**
     * Pump plaintext between the SSLSocket and the socketpair host end. Either side's end closes
     * both, and the side that ended first names the reason: once one side closes, the other's
     * read or write fails because of that close, not on its own.
     */
    private fun startPumps(s: Session) {
        thread(name = "veil-ferry-r2h", isDaemon = true) {
            val buf = ByteArray(BUF)
            val end = runCatching { s.ssl.inputStream }.fold(
                onSuccess = { input -> pumpFromRelay({ input.read(buf) }, { n -> Os.write(s.host, buf, 0, n) }, s.stats) },
                onFailure = { FerrySessionEnd.RELAY_ERROR },
            )
            s.close(end)
        }
        thread(name = "veil-ferry-h2r", isDaemon = true) {
            val buf = ByteArray(BUF)
            val end = runCatching { s.ssl.outputStream }.fold(
                onSuccess = { output ->
                    pumpToRelay({ Os.read(s.host, buf, 0, buf.size) }, { n -> output.write(buf, 0, n); output.flush() }, s.stats)
                },
                onFailure = { FerrySessionEnd.SEND_FAILED },
            )
            s.close(end)
        }
    }

    /** A handshaken, pin-checked connection to the front that is up. */
    private fun dial(r: VeilRelay): SSLSocket {
        val race = FrontRace(native = { _, opened -> handshake(r, opened) }, discard = { runCatching { it.close() } })
        return race.run(listOf(r.address)).let { it.value ?: throw it.error!! }
    }

    /**
     * A handshaken, pin-checked connection to [r]. It has no bound of its own: [FrontRace] closes
     * the socket handed to [opened]. Throws [AnotherKeyException], wrapped, when the front answered
     * with another key.
     */
    internal fun handshake(r: VeilRelay, opened: (Closeable) -> Unit): SSLSocket {
        val startedMs = SystemClock.elapsedRealtime()
        val host = r.address.substringBeforeLast(':')
        val port = r.address.substringAfterLast(':').toInt()
        val ctx = SSLContext.getInstance("TLS", Conscrypt.newProvider())
        ctx.init(null, arrayOf<javax.net.ssl.TrustManager>(SpkiPinTrustManager(r.spkiHex) { itsKey -> onKeyMet(r, itsKey) }), SecureRandom())
        val ssl = ctx.socketFactory.createSocket() as SSLSocket
        opened(ssl)
        try {
            ssl.connect(InetSocketAddress(host, port))
            ssl.soTimeout = 0 // long-lived tunnel; no read timeout
            // SNI = the pinned front name (may differ from the dialed host). Default enabled
            // protocols (TLS 1.2 + 1.3) — the shippable Conscrypt hello, never 1.3-only.
            val params = ssl.sslParameters
            params.serverNames = listOf(SNIHostName(r.sni))
            ssl.sslParameters = params
            Conscrypt.setApplicationProtocols(ssl, arrayOf("h2"))
            ssl.startHandshake()
        } catch (e: Exception) {
            runCatching { ssl.close() }
            Log.i(TAG, "${r.address}: no native handshake after ${SystemClock.elapsedRealtime() - startedMs}ms: ${e.message}")
            throw e
        }
        Log.i(TAG, "${r.address}: native handshake in ${SystemClock.elapsedRealtime() - startedMs}ms")
        return ssl
    }

    /**
     * A live ferry: the SSLSocket and our socketpair end, torn down exactly once. The first close
     * logs how the session ended ([FerrySessionStats]).
     */
    private inner class Session(val ssl: SSLSocket, val host: FileDescriptor) {
        private val closed = AtomicBoolean(false)
        val stats = FerrySessionStats(SystemClock::elapsedRealtime)
        fun close(reason: FerrySessionEnd) {
            if (!closed.compareAndSet(false, true)) return
            stats.end(reason)?.let { Log.i(TAG, it) }
            sessions.remove(this)
            runCatching { ssl.close() } // unblocks the r2h read / h2r write
            runCatching { Os.shutdown(host, OsConstants.SHUT_RDWR) } // unblocks the h2r Os.read
            runCatching { Os.close(host) }
        }
    }

    private companion object {
        const val TAG = "VEIL"
        // EXPORTER_LABEL / EXPORTER_LEN — construct-veil-protocol/src/lib.rs. Must match the relay.
        const val EXPORTER_LABEL = "construct veil-front auth v1"
        const val EXPORTER_LEN = 32
        const val BUF = 16384
    }
}

/** The front showed another key than the one it is pinned to. */
internal class AnotherKeyException(got: String) : CertificateException("SPKI pin mismatch (got $got)") {
    companion object {
        /** The one behind [e]: TLS hands it over wrapped in an exception of its own. */
        fun behind(e: Throwable): AnotherKeyException? =
            generateSequence(e) { it.cause }.take(MAX_CAUSES).filterIsInstance<AnotherKeyException>().firstOrNull()

        private const val MAX_CAUSES = 8
    }
}

/** Verifies the leaf by its key alone, not a CA chain, as the relay does. Whose key it is says the core ([checkFrontKey]), for iOS too. */
internal class SpkiPinTrustManager(private val spkiHexPin: String, private val met: (itsKey: Boolean) -> Unit) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("empty certificate chain")
        val key = checkFrontKey(leaf.encoded, spkiHexPin)
        met(key == FrontKeyCheck.Pinned)
        when (key) {
            FrontKeyCheck.Pinned -> Unit
            is FrontKeyCheck.Another -> throw AnotherKeyException(key.spki)
            FrontKeyCheck.Unreadable -> throw AnotherKeyException("a certificate that does not read")
        }
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        throw CertificateException("client auth not supported")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/**
 * Accept until [handle] says stop, the loop is stopped, or the listener is gone. After `stop()` a
 * throw is the shutdown it did. A throw while running is not by itself the listener dying: libcore
 * checks the *accepted* socket after a successful accept (`BlockGuardOs.accept` → `getsockopt`),
 * so one connection whose number was closed in that window throws too (TODO 164). [listenerAlive]
 * decides: alive, that one connection is dropped ([onDropped]) and accepting goes on after a short
 * pause that grows while throws repeat, so a fault that recurs cannot spin; gone, [onLost], once.
 */
internal fun runAcceptLoop(
    isRunning: () -> Boolean,
    accept: () -> FileDescriptor,
    handle: (FileDescriptor) -> Boolean,
    listenerAlive: () -> Boolean,
    onLost: (Exception) -> Unit,
    onDropped: (Exception) -> Unit = {},
    pause: (Long) -> Unit = Thread::sleep,
) {
    var misses = 0
    while (isRunning()) {
        val client = try {
            accept()
        } catch (e: Exception) {
            if (!isRunning()) return
            if (!listenerAlive()) {
                onLost(e)
                return
            }
            onDropped(e)
            pause(acceptBackoffMs(misses++))
            continue
        }
        misses = 0
        if (!handle(client)) return
    }
}

/** 10 ms doubling to 1 s. */
internal fun acceptBackoffMs(misses: Int): Long = minOf(1_000L, 10L shl misses.coerceAtMost(7))

/**
 * Relay → gRPC until one side ends; returns which. [readRelay] answers bytes read, or < 0 at the
 * relay's EOF; [writeLocal] writes that many to the socketpair.
 */
internal fun pumpFromRelay(readRelay: () -> Int, writeLocal: (Int) -> Unit, stats: FerrySessionStats): FerrySessionEnd {
    while (true) {
        val n = try {
            readRelay()
        } catch (_: Exception) {
            return FerrySessionEnd.RELAY_ERROR
        }
        if (n < 0) return FerrySessionEnd.RELAY_CLOSED
        if (n == 0) continue
        stats.received(n)
        try {
            writeLocal(n)
        } catch (_: Exception) {
            return FerrySessionEnd.LOCAL_CLOSED
        }
    }
}

/**
 * gRPC → relay until one side ends; returns which. [readLocal] answers bytes read from the
 * socketpair, 0 at its EOF; [writeRelay] sends that many to the relay.
 */
internal fun pumpToRelay(readLocal: () -> Int, writeRelay: (Int) -> Unit, stats: FerrySessionStats): FerrySessionEnd {
    while (true) {
        val n = try {
            readLocal()
        } catch (_: Exception) {
            return FerrySessionEnd.LOCAL_CLOSED
        }
        if (n <= 0) return FerrySessionEnd.LOCAL_CLOSED
        try {
            writeRelay(n)
        } catch (_: Exception) {
            return FerrySessionEnd.SEND_FAILED
        }
        stats.sent(n)
    }
}

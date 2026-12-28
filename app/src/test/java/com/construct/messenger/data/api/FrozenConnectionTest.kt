package com.construct.messenger.data.api

import com.construct.messenger.data.auth.AuthInterceptor
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.transport.TransportEvents
import com.construct.messenger.transport.TransportRoute
import com.construct.messenger.veil.VeilMode
import com.construct.messenger.veil.VeilModeStore
import io.grpc.InsecureServerCredentials
import io.grpc.Server
import io.grpc.Status
import io.grpc.okhttp.OkHttpServerBuilder
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import shared.proto.services.v1.MessagingServiceGrpcKt
import shared.proto.services.v1.MessagingServiceOuterClass.SendMessageResponse
import shared.proto.services.v1.MessagingServiceOuterClass.SendSealedMessageRequest
import uniffi.construct_core.RouteRpcFailure

/**
 * A network that freezes a connection once it has answered a few calls: no reset, both ends still
 * "established" (a filtered Wi-Fi, 2026-12-19, vault todo 434). A sealed send on one waited the
 * whole 30 s of its deadline, was sent again on the same connection and waited 30 s more; the
 * message arrived after 62 s and the four behind it with it.
 */
class FrozenConnectionTest {

    private val service = object : MessagingServiceGrpcKt.MessagingServiceCoroutineImplBase() {
        override suspend fun sendSealedMessage(request: SendSealedMessageRequest): SendMessageResponse =
            SendMessageResponse.newBuilder().setSuccess(true).build()
    }
    private val veilModes: VeilModeStore = mock { on { state } doReturn MutableStateFlow(VeilMode.AUTO) }
    private lateinit var server: Server
    private lateinit var path: FreezingPath
    private lateinit var client: GrpcClient
    private val events = TransportEvents()
    private val seen = CopyOnWriteArrayList<TransportRoute.Event>()
    private val watching = CoroutineScope(Dispatchers.IO)

    @Before
    fun setUp() {
        server = OkHttpServerBuilder.forPort(0, InsecureServerCredentials.create()).addService(service).build().start()
        path = FreezingPath(server.port)
        watching.launch(start = CoroutineStart.UNDISPATCHED) { events.events.collect { seen += it } }
        client = GrpcClient(AuthInterceptor(mock<KeystoreManager>()), com.construct.messenger.data.repository.openAccountInterceptor(), events, veilModes)
        // The one plaintext loopback address the client dials.
        client.routeThrough(path.port)
    }

    @After
    fun tearDown() {
        watching.cancel()
        client.shutdown()
        path.close()
        server.shutdownNow().awaitTermination(3, TimeUnit.SECONDS)
    }

    /**
     * The call on the frozen connection ends well before its deadline, and the next one goes out on
     * a new connection. The worst case: frozen right after an answer, so the whole keepalive time
     * passes before the ping. Mutation: drop `keepAliveTime` from the sealed channel — the call ends
     * DEADLINE_EXCEEDED after 30 s and the next one hangs as well.
     */
    @Test(timeout = 70_000)
    fun aSealedSendLeavesAFrozenConnection() = runBlocking {
        suspend fun send() = client.sealedMessaging.sendSealedMessage(SendSealedMessageRequest.getDefaultInstance())
        assertTrue(send().success)

        path.freezeOpenConnections()
        val started = System.nanoTime()
        val status = Status.fromThrowable(runCatching { send() }.exceptionOrNull()!!)
        val ms = (System.nanoTime() - started) / 1_000_000

        assertEquals(status.toString(), Status.Code.UNAVAILABLE, status.code)
        assertTrue("$ms ms", ms < 23_000)
        // The router hears that the path answered and went silent: it leaves it at once. Mutation:
        // report the plain failure, or count the answers on the link that replaced this one.
        withTimeout(5_000) { while (seen.none { it is TransportRoute.Event.RpcFailed }) delay(10) }
        assertEquals(RouteRpcFailure.WENT_SILENT, seen.filterIsInstance<TransportRoute.Event.RpcFailed>().single().failure)
        assertTrue(send().success)
        assertEquals(2, path.accepted)
    }

    /**
     * The message stream's channel pings too, and only after the server's 30 s heartbeat is missed.
     * Read from the source: a real freeze of it takes 43 s. Mutation: drop either line, or set
     * `STREAM_KEEPALIVE_S` to 30.
     */
    @Test
    fun theStreamsConnectionIsCheckedOnlyWhenAHeartbeatIsMissed() {
        val source = java.io.File("src/main/java/com/construct/messenger/data/api/GrpcClient.kt").readText()
        val auth = source.substringAfter("auth = base()").substringBefore(".build()")
        assertTrue(auth, auth.contains(".keepAliveTime(STREAM_KEEPALIVE_S, TimeUnit.SECONDS)"))
        assertTrue(auth, auth.contains(".keepAliveTimeout(ANSWER_S, TimeUnit.SECONDS)"))
        assertTrue(Regex("""STREAM_KEEPALIVE_S = (\d+)L""").find(source)!!.groupValues[1].toInt() > 30)
    }

    /** Carries bytes until told to freeze; then the connections it has swallow everything, new ones work. */
    private class FreezingPath(private val upstream: Int) : AutoCloseable {
        private val listener = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val workers = Executors.newCachedThreadPool()
        private val sockets = CopyOnWriteArrayList<Socket>()
        private val open = CopyOnWriteArrayList<AtomicBoolean>()
        val port: Int get() = listener.localPort
        val accepted: Int get() = open.size

        init {
            workers.execute {
                runCatching {
                    while (true) {
                        val a = listener.accept().also { it.tcpNoDelay = true; sockets += it }
                        val b = Socket("127.0.0.1", upstream).also { it.tcpNoDelay = true; sockets += it }
                        val frozen = AtomicBoolean(false).also { open += it }
                        carry(a, b, frozen)
                        carry(b, a, frozen)
                    }
                }
            }
        }

        fun freezeOpenConnections() = open.forEach { it.set(true) }

        private fun carry(from: Socket, to: Socket, frozen: AtomicBoolean) = workers.execute {
            runCatching {
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = from.getInputStream().read(buffer)
                    if (n < 0) break
                    if (!frozen.get()) to.getOutputStream().run { write(buffer, 0, n); flush() }
                }
            }
        }

        override fun close() {
            listener.close()
            sockets.forEach { runCatching { it.close() } }
            workers.shutdownNow()
        }
    }
}

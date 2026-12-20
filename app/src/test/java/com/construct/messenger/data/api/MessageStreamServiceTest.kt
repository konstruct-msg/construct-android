package com.construct.messenger.data.api

import com.construct.messenger.data.auth.AuthSessionManager
import com.construct.messenger.diagnostics.ConnectionSummary
import com.construct.messenger.transport.StreamRoute
import com.construct.messenger.transport.TransportRoute.Target
import com.construct.messenger.transport.TransportRouter
import io.grpc.InsecureServerCredentials
import io.grpc.Status
import io.grpc.okhttp.OkHttpChannelBuilder
import io.grpc.okhttp.OkHttpServerBuilder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import shared.proto.services.v1.MessagingServiceGrpcKt.MessagingServiceCoroutineImplBase
import shared.proto.services.v1.MessagingServiceGrpcKt.MessagingServiceCoroutineStub
import shared.proto.services.v1.MessagingServiceOuterClass.HeartbeatAck
import shared.proto.services.v1.MessagingServiceOuterClass.MessageStreamRequest
import shared.proto.services.v1.MessagingServiceOuterClass.MessageStreamResponse
import shared.proto.services.v1.MessagingServiceOuterClass.SubscribeRequest
import uniffi.construct_core.RouteEvent
import uniffi.construct_core.RouteMode
import uniffi.construct_core.RouteState
import uniffi.construct_core.RouteVia
import uniffi.construct_core.StreamLinkNow

/** One stream over a real gRPC call: what is asked of the server, and what its end is told as. */
class MessageStreamServiceTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val asked = Channel<MessageStreamRequest>(Channel.UNLIMITED)

    /** What the server does with a stream once it has read the first request. */
    @Volatile private var answer: Flow<MessageStreamResponse> = flow { emit(ACK); awaitCancellation() }

    private val server = OkHttpServerBuilder.forPort(0, InsecureServerCredentials.create())
        .addService(
            object : MessagingServiceCoroutineImplBase() {
                override fun messageStream(requests: Flow<MessageStreamRequest>) = flow {
                    val subscribed = CompletableDeferred<Unit>()
                    scope.launch { runCatching { requests.collect { asked.send(it); subscribed.complete(Unit) } } }
                    subscribed.await()
                    answer.collect { emit(it) }
                }
            },
        ).build().start()
    private val channel = OkHttpChannelBuilder.forAddress("127.0.0.1", server.port).usePlaintext().build()

    @Volatile private var generation = 1L

    @Volatile private var token: String? = "token"
    private val renewals = CopyOnWriteArrayList<String?>()
    private val reports = Channel<RouteEvent>(Channel.UNLIMITED)
    private val grpc = mock<GrpcClient> {
        on { messaging } doReturn MessagingServiceCoroutineStub(channel)
        on { this.generation } doAnswer { this@MessageStreamServiceTest.generation }
        on { target } doReturn Target.Direct
    }
    private val auth = mock<AuthSessionManager> {
        on { liveToken(any()) } doAnswer { token }
        onBlocking { renewForStream(anyOrNull()) } doSuspendableAnswer { renewals += it.getArgument<String?>(0); token = "new"; true }
    }
    private val router = mock<TransportRouter> {
        on { streamRoute } doReturn MutableStateFlow(StreamRoute(1, 1, RouteState.Direct(0u, 0u)))
        on { streamLinkNow() } doReturn StreamLinkNow(0, 0, RouteMode.OFF, false, emptyList())
        onBlocking { streamReports(any(), any()) } doSuspendableAnswer { reports.send(it.getArgument(0)) }
    }
    private val cursor = mock<StreamCursorTracker> { on { committedCursor() } doReturn "42-0" }
    private val summary = ConnectionSummary(now = { 0 }, trafficBytes = { null }, write = {})
    private val stream = MessageStreamService(grpc, cursor, auth, mock(), router, mock(), summary)

    private fun <T> within(block: suspend CoroutineScope.() -> T): T = runBlocking { withTimeout(10_000, block) }

    @After
    fun close() {
        stream.stop()
        scope.cancel()
        channel.shutdownNow()
        server.shutdownNow().awaitTermination(3, TimeUnit.SECONDS)
    }

    /**
     * The server reads the cursor and nothing else of a subscription; which conversations there are
     * is not its business. Mutation: name one, or ask for presence.
     */
    @Test
    fun `it asks from the cursor and says nothing of the conversations`() = within {
        stream.start(scope) {}
        val expected = MessageStreamRequest.newBuilder().setSubscribe(SubscribeRequest.newBuilder().setSinceCursor("42-0")).build()
        assertEquals(expected, asked.receive())
        stream.isConnected.first { it }
        assertEquals(RouteEvent.StreamOpened(RouteVia.DIRECT), reports.receive())
        stream.probe()
        assertTrue("a probe is a heartbeat", asked.receive().hasHeartbeat())
        stream.stop()
        stream.isConnected.first { !it }
        assertNull(withTimeoutOrNull(200) { reports.receive() })
    }

    /** Mutation: open on it all the same, and hear nothing for a minute. */
    @Test
    fun `a token that has ended is renewed before anything is asked`() = within {
        token = null
        stream.start(scope) {}
        assertTrue(asked.receive().hasSubscribe())
        assertEquals(listOf<String?>(null), renewals)
    }

    /** Mutation: renew whatever token is in store by then. */
    @Test
    fun `a refusal names the token the stream carried`() = within {
        answer = flow { answer = flow { emit(ACK); awaitCancellation() }; throw Status.UNAUTHENTICATED.asException() }
        stream.start(scope) {}
        stream.isConnected.first { it }
        assertEquals(listOf<String?>("token"), renewals)
    }

    @Test
    fun `a broken stream is the path's failure`() = within {
        answer = flow { throw Status.UNAVAILABLE.asException() }
        stream.start(scope) {}
        assertTrue(reports.receive() is RouteEvent.StreamFailed)
    }

    /** Mutation: do not compare the generation — every switch of ours counts against the path. */
    @Test
    fun `a stream cut by our own new channels is nobody's failure`() = within {
        answer = flow { generation = 2; throw Status.UNAVAILABLE.withDescription("Channel shutdownNow invoked").asException() }
        stream.start(scope) {}
        assertTrue(asked.receive().hasSubscribe())
        assertNull(withTimeoutOrNull(300) { reports.receive() })
    }

    private companion object {
        val ACK: MessageStreamResponse = MessageStreamResponse.newBuilder().setHeartbeatAck(HeartbeatAck.getDefaultInstance()).build()
    }
}

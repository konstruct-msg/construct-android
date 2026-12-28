package com.construct.messenger.transport

import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.auth.AuthInterceptor
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.veil.VeilMode
import com.construct.messenger.veil.VeilModeStore
import com.google.protobuf.ByteString
import io.grpc.InsecureServerCredentials
import io.grpc.Server
import io.grpc.Status
import io.grpc.okhttp.OkHttpServerBuilder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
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
import shared.proto.services.v1.MediaServiceGrpcKt
import shared.proto.services.v1.MediaServiceOuterClass.DownloadMediaRequest
import shared.proto.services.v1.MediaServiceOuterClass.DownloadMediaResponse
import shared.proto.services.v1.MediaServiceOuterClass.GenerateUploadTokenRequest
import shared.proto.services.v1.MediaServiceOuterClass.GenerateUploadTokenResponse
import shared.proto.services.v1.MediaServiceOuterClass.UploadMediaRequest
import shared.proto.services.v1.MediaServiceOuterClass.UploadMediaResponse
import shared.proto.services.v1.MessagingServiceGrpcKt
import shared.proto.services.v1.MessagingServiceOuterClass.MessageStreamRequest
import shared.proto.services.v1.MessagingServiceOuterClass.MessageStreamResponse
import uniffi.construct_core.RouteLane
import uniffi.construct_core.RouteRpcFailure

/**
 * A download is a server stream, and until 2026-12-10 the router heard nothing about it: the
 * observer returned the call untouched for anything but a unary. Four failed downloads in three
 * minutes on an OnePlus moved the path machine by nothing.
 */
class MediaFailureReachesRouterTest {
    private val veilMode = MutableStateFlow(VeilMode.AUTO)
    private val veilModes: VeilModeStore = mock { on { state } doReturn veilMode }
    private val events = TransportEvents()
    private val client = GrpcClient(AuthInterceptor(mock<KeystoreManager>()), com.construct.messenger.data.repository.openAccountInterceptor(), events, veilModes)
    private val seen = CopyOnWriteArrayList<TransportRoute.Event>()
    private val servers = CopyOnWriteArrayList<Server>()

    @Before
    fun collect() {
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Default)
        scope.launch(start = CoroutineStart.UNDISPATCHED) { events.events.collect { seen += it } }
    }

    @After
    fun tearDown() {
        client.shutdown()
        servers.forEach { it.shutdownNow().awaitTermination(3, TimeUnit.SECONDS) }
    }

    private fun server(answer: suspend kotlinx.coroutines.flow.FlowCollector<DownloadMediaResponse>.() -> Unit): Server {
        val service = object : MediaServiceGrpcKt.MediaServiceCoroutineImplBase() {
            override fun downloadMedia(request: DownloadMediaRequest): kotlinx.coroutines.flow.Flow<DownloadMediaResponse> =
                flow { answer() }
        }
        return OkHttpServerBuilder.forPort(0, InsecureServerCredentials.create()).addService(service).build().start()
            .also { servers += it }
    }

    private fun uploadServer(answer: suspend (kotlinx.coroutines.flow.Flow<UploadMediaRequest>) -> UploadMediaResponse): Server {
        val service = object : MediaServiceGrpcKt.MediaServiceCoroutineImplBase() {
            override suspend fun generateUploadToken(request: GenerateUploadTokenRequest): GenerateUploadTokenResponse =
                GenerateUploadTokenResponse.getDefaultInstance()

            override suspend fun uploadMedia(requests: kotlinx.coroutines.flow.Flow<UploadMediaRequest>): UploadMediaResponse = answer(requests)
        }
        return OkHttpServerBuilder.forPort(0, InsecureServerCredentials.create()).addService(service).build().start()
            .also { servers += it }
    }

    /** A token, then the blob, on one connection: what `MediaService.upload` does. */
    private suspend fun upload() = runCatching {
        client.media.generateUploadToken(GenerateUploadTokenRequest.getDefaultInstance())
        client.media.uploadMedia(flow { emit(UploadMediaRequest.newBuilder().setChunk(ByteString.copyFrom(ByteArray(64))).build()) })
    }

    private inline fun <reified E : TransportRoute.Event> seenOf(count: Int): List<E> = runBlocking {
        withTimeout(5_000) { while (seen.filterIsInstance<E>().size < count) delay(10) }
        seen.filterIsInstance<E>()
    }

    /**
     * Testers, 0.41.0: a voice message was sent three times in 114 s on a direct path that answers a
     * call and then freezes, and the route did not move (vault todo 443). The token came, so the path
     * answered and went silent: that leaves it at once. The text is grpc-java's, as in `wentSilent`.
     */
    @Test(timeout = 30_000)
    fun anUploadThatFrozeSaysThePathWentSilent() = runBlocking {
        val server = uploadServer { throw io.grpc.StatusException(Status.UNAVAILABLE.withDescription("Keepalive failed. The connection is likely gone")) }
        client.routeThrough(server.port)
        assertTrue(upload().isFailure)
        val failed = seenOf<TransportRoute.Event.RpcFailed>(1).single()
        assertEquals(RouteRpcFailure.WENT_SILENT, failed.failure)
        assertEquals(RouteLane.AUTH, failed.lane)
        assertEquals(TransportRoute.Target.Veil(server.port, ""), failed.via)
    }

    /** The token and the blob: two calls the path carried. */
    @Test(timeout = 30_000)
    fun aFinishedUploadSaysThePathWorks() = runBlocking {
        val server = uploadServer { requests -> requests.collect { }; UploadMediaResponse.getDefaultInstance() }
        client.routeThrough(server.port)
        assertTrue(upload().isSuccess)
        assertTrue(seenOf<TransportRoute.Event.RpcSucceeded>(2).all { it.lane == RouteLane.AUTH })
        assertTrue("no call counted: ${client.mediaUpLink()}", client.mediaUpLink().contains("call 2"))
    }

    /** The cancel button of an upload, like that of a download. */
    @Test(timeout = 30_000)
    fun anUploadThePersonStoppedIsNotTransportEvidence() = runBlocking {
        val server = uploadServer { delay(60_000); UploadMediaResponse.getDefaultInstance() }
        client.routeThrough(server.port)
        val call = async(Dispatchers.IO) { upload() }
        delay(500)
        call.cancel()
        val failed = seenOf<TransportRoute.Event.RpcFailed>(1).single()
        assertTrue("a cancel must not count as a transport failure: ${failed.failure}", failed.failure.isAnswer)
    }

    /** The message stream tells the router itself (`StreamLink`); told twice, one death counts as two. */
    @Test(timeout = 30_000)
    fun aBrokenMessageStreamIsNotReportedHere() = runBlocking {
        val service = object : MessagingServiceGrpcKt.MessagingServiceCoroutineImplBase() {
            override fun messageStream(requests: kotlinx.coroutines.flow.Flow<MessageStreamRequest>): kotlinx.coroutines.flow.Flow<MessageStreamResponse> =
                flow { throw io.grpc.StatusException(Status.UNAVAILABLE) }
        }
        val server = OkHttpServerBuilder.forPort(0, InsecureServerCredentials.create()).addService(service).build().start().also { servers += it }
        client.routeThrough(server.port)
        val ended = runCatching { client.messaging.messageStream(flow { emit(MessageStreamRequest.getDefaultInstance()) }).collect { } }
        assertEquals(Status.Code.UNAVAILABLE, Status.fromThrowable(ended.exceptionOrNull()!!).code)
        delay(300)
        assertTrue("reported as a call: $seen", seen.isEmpty())
    }

    private suspend fun download(port: Int) = runCatching {
        client.publicMedia.withDeadlineAfter(20, TimeUnit.SECONDS)
            .downloadMedia(DownloadMediaRequest.newBuilder().setMediaId("x").build()).collect { }
    }

    /**
     * A stream that answers with an error reaches the router as a path failure on the download
     * lane. Mutation: `if (method.type != UNARY) return call` — this reddens.
     */
    @Test(timeout = 30_000)
    fun aFailedDownloadIsEvidenceAboutThePath() = runBlocking {
        val server = server { throw io.grpc.StatusException(Status.UNAVAILABLE.withDescription("connection lost")) }
        client.routeThrough(server.port)
        download(server.port)
        withTimeout(5_000) { while (seen.none { it is TransportRoute.Event.RpcFailed }) delay(10) }
        val failed = seen.filterIsInstance<TransportRoute.Event.RpcFailed>().single()
        assertEquals(RouteRpcFailure.TRANSPORT_UNKNOWN, failed.failure)
        assertEquals(RouteLane.SEALED, failed.lane)
        assertEquals(TransportRoute.Target.Veil(server.port, ""), failed.via)
    }

    /** A stream that carries the whole blob is evidence the other way. Mutation: post nothing on success. */
    @Test(timeout = 30_000)
    fun aFinishedDownloadSaysThePathWorks() = runBlocking {
        val server = server { emit(DownloadMediaResponse.newBuilder().setChunk(ByteString.copyFrom(ByteArray(8))).build()) }
        client.routeThrough(server.port)
        download(server.port)
        withTimeout(5_000) { while (seen.none { it is TransportRoute.Event.RpcSucceeded }) delay(10) }
        assertTrue(seen.filterIsInstance<TransportRoute.Event.RpcSucceeded>().any { it.lane == RouteLane.SEALED })
        // The failure line's "call N" comes from here. Mutation: drop `usage?.callStarted()`. 
        assertTrue("no call counted: ${client.mediaDownLink()}", client.mediaDownLink().contains("call 1"))
    }

    /**
     * The failure line's numbers come from the stream itself: how many bytes arrived and how long
     * the first took. Mutation: drop `stats.bytes = out.size()` — this reddens.
     */
    @Test(timeout = 30_000)
    fun aFailedDownloadKnowsHowFarItGot() = runBlocking {
        val server = server {
            emit(DownloadMediaResponse.newBuilder().setChunk(ByteString.copyFrom(ByteArray(4096))).build())
            emit(DownloadMediaResponse.newBuilder().setChunk(ByteString.copyFrom(ByteArray(2048))).build())
            throw io.grpc.StatusException(Status.UNAVAILABLE.withDescription("connection lost"))
        }
        client.routeThrough(server.port)
        val service = com.construct.messenger.data.api.MediaService(client, mock())
        val stats = com.construct.messenger.data.api.MediaService.TransferStats()
        val failure = runCatching { service.download("x", stats) }.exceptionOrNull()
        assertTrue("expected a failure, got $failure", failure is io.grpc.StatusException)
        assertEquals(4096 + 2048, stats.bytes)
        assertTrue("no first-byte time", stats.firstByteMs != null)
    }

    /**
     * Our own route change cancels what is on the old channels. That is not the network failing:
     * on iOS counting it demoted a front that was working, and here it wrote `TRANSPORT_UNKNOWN`
     * into the tester log at 17:34:03. Mutation: drop the `stopping` guard — this reddens.
     */
    @Test(timeout = 30_000)
    fun aDownloadWeCancelIsNotThePathsFailure() = runBlocking {
        val stalling = server { delay(60_000) }
        client.routeThrough(stalling.port)
        val call = async(Dispatchers.IO) { download(stalling.port) }
        delay(500) // the call is on the wire
        client.routeThrough(null)
        call.await()
        delay(500)
        assertTrue("we reported our own cancellation: $seen", seen.none { it is TransportRoute.Event.RpcFailed })
    }

    /**
     * A person who stops a download says nothing about the path. `CANCELLED` is read as a
     * transient cancellation, not a transport failure, so it can never escalate to VEIL — the
     * cancel button of the progress ring depends on it (2026-12-10).
     */
    @Test(timeout = 30_000)
    fun aDownloadThePersonStoppedIsNotTransportEvidence() = runBlocking {
        val stalling = server { delay(60_000) }
        client.routeThrough(stalling.port)
        val call = async(Dispatchers.IO) { download(stalling.port) }
        delay(500)
        call.cancel()
        withTimeout(5_000) { while (seen.none { it is TransportRoute.Event.RpcFailed }) delay(10) }
        val failed = seen.filterIsInstance<TransportRoute.Event.RpcFailed>().single()
        // CANCELLED is read as a transient cancellation; under load the same cancel can surface as
        // a bare UNKNOWN, which is an application error. Neither is transport evidence.
        assertTrue("a cancel must not count as a transport failure: ${failed.failure}", failed.failure.isAnswer)
    }
}

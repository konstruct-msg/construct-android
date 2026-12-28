package com.construct.messenger.data.api

import com.construct.messenger.data.auth.AuthInterceptor
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.transport.TransportEvents
import com.construct.messenger.veil.VeilMode
import com.construct.messenger.veil.VeilModeStore
import com.google.protobuf.ByteString
import io.grpc.InsecureServerCredentials
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.okhttp.OkHttpServerBuilder
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import shared.proto.services.v1.MediaServiceGrpcKt
import shared.proto.services.v1.MediaServiceOuterClass.DownloadMediaRequest
import shared.proto.services.v1.MediaServiceOuterClass.DownloadMediaResponse
import shared.proto.services.v1.MediaServiceOuterClass.UploadMediaRequest
import shared.proto.services.v1.MediaServiceOuterClass.UploadMediaResponse

/**
 * Media on its own channels. Real OkHttp sockets: the "VEIL port" [GrpcClient] is routed through is
 * this test's server, the one plaintext loopback address it dials. Each test names the mutation
 * that reddens it.
 */
class MediaChannelTest {

    private val firstChunkSeen = CompletableDeferred<Unit>()
    private val mayFinish = CompletableDeferred<Unit>()

    private val service = object : MediaServiceGrpcKt.MediaServiceCoroutineImplBase() {
        override suspend fun uploadMedia(requests: Flow<UploadMediaRequest>): UploadMediaResponse {
            var n = 0
            requests.collect {
                n += it.chunk.size()
                firstChunkSeen.complete(Unit)
            }
            return UploadMediaResponse.newBuilder().setMediaId("got-$n").build()
        }

        override fun downloadMedia(request: DownloadMediaRequest): Flow<DownloadMediaResponse> = flow {
            val chunk = ByteString.copyFrom(ByteArray(256 * 1024))
            repeat(DOWNLOAD_BYTES / chunk.size()) { emit(DownloadMediaResponse.newBuilder().setChunk(chunk).build()) }
        }
    }

    private val veilMode = MutableStateFlow(VeilMode.AUTO)
    private val veilModes: VeilModeStore = mock { on { state } doReturn veilMode }
    private val keystore: KeystoreManager = mock()
    private lateinit var server: Server
    private lateinit var client: GrpcClient

    @Before
    fun setUp() {
        server = OkHttpServerBuilder.forPort(0, InsecureServerCredentials.create()).addService(service).build().start()
        client = GrpcClient(AuthInterceptor(keystore), com.construct.messenger.data.repository.openAccountInterceptor(), TransportEvents(), veilModes)
    }

    @After
    fun tearDown() {
        client.shutdown()
        server.shutdownNow().awaitTermination(3, TimeUnit.SECONDS)
    }

    /** An upload held halfway until [mayFinish]. */
    private fun slowUpload() = flow {
        emit(UploadMediaRequest.newBuilder().setChunk(ByteString.copyFrom(ByteArray(1000))).build())
        mayFinish.await()
        emit(UploadMediaRequest.newBuilder().setChunk(ByteString.copyFrom(ByteArray(1000))).setIsLast(true).build())
    }

    /**
     * The message stream went silent and the router asked for a fresh client: the photo being sent
     * goes on. Tester log 2026-12-01: the stream silent for 60 s, the channels replaced, the upload
     * on them cancelled (`UNAVAILABLE: Channel shutdownNow invoked`) and started from its first
     * byte — nine times running. Mutation: build fresh media channels in `reconnect` and shut the
     * old ones down now — this reddens.
     */
    @Test(timeout = 20_000)
    fun aReconnectDoesNotCutAnUploadInFlight() = runBlocking {
        client.routeThrough(server.port)
        val upload = async(Dispatchers.IO) { client.media.uploadMedia(slowUpload()) }
        withTimeout(5_000) { firstChunkSeen.await() }

        client.reconnect()
        mayFinish.complete(Unit)

        assertEquals("got-2000", withTimeout(5_000) { upload.await() }.mediaId)
    }

    /**
     * Auto moved to another path while a photo was being sent: the old channel takes no new call and
     * lets that one finish (the same log, 17:12:31: the stream was up and carrying frames on the
     * direct path when the tunnel came up and the switch cancelled the upload). Mutation:
     * `shutdownNow` on the media channels of the old route — this reddens.
     */
    @Test(timeout = 20_000)
    fun aRouteSwitchLetsAnUploadInFlightFinish() = runBlocking {
        client.routeThrough(server.port)
        val before = client.media.channel as ManagedChannel
        val upload = async(Dispatchers.IO) { client.media.uploadMedia(slowUpload()) }
        withTimeout(5_000) { firstChunkSeen.await() }

        client.routeThrough(null)
        assertTrue("the old route takes no new call", before.isShutdown)
        assertNotSame(before, client.media.channel)
        mayFinish.complete(Unit)

        assertEquals("got-2000", withTimeout(5_000) { upload.await() }.mediaId)
    }

    /**
     * VEIL On: nothing stays on the direct path, a photo included (vault
     * `decisions/veil-on-never-goes-direct.md`). Mutation: keep the media channels in `reconnect`
     * whatever the mode — this reddens.
     */
    @Test
    fun veilOnDropsTheDirectMediaChannels() {
        val up = client.media.channel as ManagedChannel
        val down = client.publicMedia.channel as ManagedChannel
        veilMode.value = VeilMode.ON
        client.reconnect()
        for (old in listOf(up, down)) assertTrue(old.isShutdown)
        assertNotSame(up, client.media.channel)
        assertNotSame(down, client.publicMedia.channel)
    }

    /** In Auto a reconnect leaves them. Mutation: as in `aReconnectDoesNotCutAnUploadInFlight`. */
    @Test
    fun aReconnectKeepsTheMediaChannels() {
        val up = client.media.channel
        val down = client.publicMedia.channel as ManagedChannel
        client.reconnect()
        assertSame(up, client.media.channel)
        assertSame(down, client.publicMedia.channel)
        assertFalse(down.isShutdown)
    }

    /**
     * Four channels, no two the same connection: a download names no account and a sealed send does
     * not wait behind one; a photo does not hold up the message stream. Mutation: hand `media` the
     * auth channel, or `publicMedia` the sealed or the upload one — this reddens.
     */
    @Test
    fun mediaSharesNoConnection() {
        val channels = listOf(
            client.messaging.channel, client.sealedMessaging.channel, client.media.channel, client.publicMedia.channel,
        )
        assertEquals(channels.size, channels.distinct().size)
    }

    /**
     * A download is not held to 64 KB per round trip. grpc-okhttp's window is 65 535 bytes and never
     * grows, so at [RTT_MS] it carries some 640 KB/s whatever the network can do. Mutation: drop
     * `flowControlWindow` from the download channel — this reddens.
     */
    @Test(timeout = 60_000)
    fun aDownloadIsNotHeldToOneSmallWindowPerRoundTrip() = runBlocking {
        LongPath(server.port, RTT_MS / 2).use { path ->
            client.routeThrough(path.port)
            var got = 0
            val started = System.nanoTime()
            client.publicMedia.downloadMedia(DownloadMediaRequest.newBuilder().setMediaId("x").build())
                .collect { got += it.chunk.size() }
            val ms = (System.nanoTime() - started) / 1_000_000
            println("MEDIA_WINDOW ${got / 1024} KB over a $RTT_MS ms round trip: $ms ms")
            assertEquals(DOWNLOAD_BYTES, got)
            // 4 MB takes 64 windows of 64 KB, 6.4 s of round trips at the least; one 4 MiB window, a few.
            assertTrue("$ms ms for ${got / 1024} KB", ms < 3_000)
        }
    }

    /** A path with delay and no limit on speed: what is read is written [delayMs] later. */
    private class LongPath(private val upstream: Int, private val delayMs: Int) : AutoCloseable {
        private val listener = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val workers = Executors.newCachedThreadPool()
        private val sockets = CopyOnWriteArrayList<Socket>()
        val port: Int get() = listener.localPort

        init {
            workers.execute {
                runCatching {
                    while (true) {
                        val a = listener.accept().also { it.tcpNoDelay = true; sockets += it }
                        val b = Socket("127.0.0.1", upstream).also { it.tcpNoDelay = true; sockets += it }
                        carry(a, b)
                        carry(b, a)
                    }
                }
            }
        }

        private fun carry(from: Socket, to: Socket) {
            val queue = LinkedBlockingQueue<Pair<Long, ByteArray>>()
            workers.execute {
                runCatching {
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = from.getInputStream().read(buffer)
                        if (n < 0) break
                        queue += (System.nanoTime() + delayMs * 1_000_000L) to buffer.copyOf(n)
                    }
                }
            }
            workers.execute {
                runCatching {
                    while (true) {
                        val (due, bytes) = queue.take()
                        val wait = due - System.nanoTime()
                        if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait)
                        to.getOutputStream().write(bytes)
                    }
                }
            }
        }

        override fun close() {
            listener.close()
            sockets.forEach { it.close() }
            workers.shutdownNow()
        }
    }

    private companion object {
        const val RTT_MS = 100
        const val DOWNLOAD_BYTES = 4 * 1024 * 1024
    }
}

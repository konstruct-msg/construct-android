package com.construct.messenger.data.api

import com.construct.messenger.data.auth.AuthInterceptor
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.transport.TransportEvents
import com.construct.messenger.veil.VeilMode
import com.construct.messenger.veil.VeilModeStore
import com.google.protobuf.ByteString
import io.grpc.InsecureServerCredentials
import io.grpc.okhttp.OkHttpServerBuilder
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import shared.proto.services.v1.MediaServiceGrpcKt
import shared.proto.services.v1.MediaServiceOuterClass.DownloadMediaRequest
import shared.proto.services.v1.MediaServiceOuterClass.DownloadMediaResponse

/**
 * A gRPC message here is 256 KiB, so a path that stalls inside one used to read as "nothing
 * arrived": the counter saw only complete messages. What is blocked in Russia since 2025 freezes a
 * connection after the first 16–20 KB of a response (2026-12-11), which is exactly that shape.
 *
 * The bytes on the wire are counted by `ClientStreamTracer.inboundWireSize`, and this proves the
 * count reaches a partial message. Mutation: count delivered messages instead — this reddens.
 */
class MediaWireBytesTest {
    private val veilMode = MutableStateFlow(VeilMode.AUTO)
    private val veilModes: VeilModeStore = mock { on { state } doReturn veilMode }
    private val client = GrpcClient(AuthInterceptor(mock<KeystoreManager>()), com.construct.messenger.data.repository.openAccountInterceptor(), TransportEvents(), veilModes)

    @After
    fun tearDown() = client.shutdown()

    /** Relays the download until [allowBytes] have come back, then stops carrying anything. */
    private class StopsAfter(private val upstream: Int, private val allowBytes: Int) : AutoCloseable {
        private val listener = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val workers = Executors.newCachedThreadPool()
        private val sockets = CopyOnWriteArrayList<Socket>()
        private val back = AtomicInteger(0)
        private val live = AtomicBoolean(true)
        val port: Int get() = listener.localPort

        init {
            workers.execute {
                runCatching {
                    while (true) {
                        val client = listener.accept().also { it.tcpNoDelay = true; sockets += it }
                        val server = Socket("127.0.0.1", upstream).also { it.tcpNoDelay = true; sockets += it }
                        relay(client, server, count = false)
                        relay(server, client, count = true)
                    }
                }
            }
        }

        private fun relay(from: Socket, to: Socket, count: Boolean) = workers.execute {
            runCatching {
                val buffer = ByteArray(16 * 1024)
                while (live.get()) {
                    val read = from.getInputStream().read(buffer)
                    if (read < 0) break
                    if (!live.get()) break
                    to.getOutputStream().write(buffer, 0, read)
                    to.getOutputStream().flush()
                    if (count && back.addAndGet(read) > allowBytes) {
                        live.set(false)
                        println("PROBE_WIRE stopped carrying after ${back.get()} bytes back")
                    }
                }
            }
        }

        override fun close() {
            live.set(false)
            sockets.forEach { runCatching { it.close() } }
            runCatching { listener.close() }
            workers.shutdownNow()
        }
    }

    @Test(timeout = 60_000)
    fun bytesOfAMessageThatNeverCompletedAreOnTheLine() = runBlocking {
        val chunk = ByteString.copyFrom(ByteArray(1024 * 1024))
        val service = object : MediaServiceGrpcKt.MediaServiceCoroutineImplBase() {
            override fun downloadMedia(request: DownloadMediaRequest) = flow {
                emit(DownloadMediaResponse.newBuilder().setChunk(chunk).build())
            }
        }
        val server = OkHttpServerBuilder.forPort(0, InsecureServerCredentials.create())
            .maxInboundMessageSize(16 * 1024 * 1024).addService(service).build().start()
        val path = StopsAfter(server.port, allowBytes = 18_000)
        try {
            client.routeThrough(path.port)
            // A short deadline keeps the stand quick; the shape is the tester's 35 s one.
            val stats = MediaService.TransferStats()
            val failure = runCatching {
                kotlinx.coroutines.withTimeoutOrNull(3_000) { MediaService(client, mock()).download("x", stats) }
            }.exceptionOrNull()
            println("PROBE_WIRE wire=${stats.wire} delivered=${stats.bytes}")
            assertTrue("nothing reached the wire counter: ${stats.wire}", stats.wire >= 16_000)
            assertTrue("more than the allowance came back: ${stats.wire}", stats.wire < 128 * 1024)
            assertEquals(0, stats.bytes)
        } finally {
            path.close()
            runCatching { server.shutdownNow().awaitTermination(3, TimeUnit.SECONDS) }
        }
    }

}

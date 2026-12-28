package com.construct.messenger.data.api

import com.construct.messenger.data.auth.AuthSessionManager
import com.construct.messenger.data.auth.AuthInterceptor
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.transport.TransportEvents
import com.construct.messenger.veil.VeilMode
import com.construct.messenger.veil.VeilModeStore
import com.google.protobuf.ByteString
import io.grpc.InsecureServerCredentials
import io.grpc.Server
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.okhttp.OkHttpServerBuilder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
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
import shared.proto.services.v1.MediaServiceOuterClass.UploadMediaRequest
import shared.proto.services.v1.MediaServiceOuterClass.UploadMediaResponse

/**
 * A transfer ends when the wire goes quiet, not when a clock runs out. The OnePlus of 2026-12-11
 * lost a 70 MB video at exactly 300 s and had to start again; a 70 MB download would have met the
 * same 180 s wall. Each test names the mutation that reddens it.
 */
class MediaTransferUntilSilentTest {
    private val veilMode = MutableStateFlow(VeilMode.AUTO)
    private val veilModes: VeilModeStore = mock { on { state } doReturn veilMode }
    private val client = GrpcClient(AuthInterceptor(mock<KeystoreManager>()), com.construct.messenger.data.repository.openAccountInterceptor(), TransportEvents(), veilModes)
    private val servers = CopyOnWriteArrayList<Server>()
    private lateinit var service: MediaService

    private companion object {
        const val QUIET_MS = 1_000L
    }

    @After
    fun tearDown() {
        servers.forEach { it.shutdownNow().awaitTermination(3, TimeUnit.SECONDS) }
        client.shutdown()
    }

    private fun server(impl: MediaServiceGrpcKt.MediaServiceCoroutineImplBase): Server =
        OkHttpServerBuilder.forPort(0, InsecureServerCredentials.create())
            .maxInboundMessageSize(16 * 1024 * 1024)
            .addService(impl)
            .build()
            .start()
            .also { server ->
                servers += server
                client.routeThrough(server.port)
                service = MediaService(client, mock<AuthSessionManager>()).apply {
                    uploadToken = { "t" }
                    stallTimeoutMs = QUIET_MS
                    stallTickMs = 50
                }
            }

    /**
     * A download that keeps arriving is not cut, however long it takes — and it takes longer than
     * the watchdog window, which is the whole point. Mutation: restore `withDeadlineAfter` — red.
     */
    @Test(timeout = 30_000)
    fun aDownloadThatKeepsArrivingIsNotCut() = runBlocking {
        val impl = object : MediaServiceGrpcKt.MediaServiceCoroutineImplBase() {
            override fun downloadMedia(request: DownloadMediaRequest) = flow {
                repeat(6) {
                    delay(400) // 2.4 s in all, with no silence longer than 400 ms
                    emit(DownloadMediaResponse.newBuilder().setChunk(ByteString.copyFrom(ByteArray(1024))).build())
                }
            }
        }
        server(impl)
        val started = System.nanoTime()
        val blob = service.download("x")
        val ms = (System.nanoTime() - started) / 1_000_000
        assertEquals(6 * 1024, blob.size)
        assertTrue("finished in $ms ms, under the ${QUIET_MS} ms window: not the case under test", ms > QUIET_MS)
    }

    /** Bytes stop mid-message: the guard ends the call as a deadline, which the retry loop already knows. */
    @Test(timeout = 30_000)
    fun aDownloadThatGoesQuietEndsAsADeadline() = runBlocking {
        val impl = object : MediaServiceGrpcKt.MediaServiceCoroutineImplBase() {
            override fun downloadMedia(request: DownloadMediaRequest) = flow {
                emit(DownloadMediaResponse.newBuilder().setChunk(ByteString.copyFrom(ByteArray(1024))).build())
                delay(60_000)
            }
        }
        server(impl)
        val started = System.nanoTime()
        val failure = runCatching { service.download("x") }.exceptionOrNull()
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("expected a deadline, got $failure", failure is StatusException)
        assertEquals(Status.Code.DEADLINE_EXCEEDED, (failure as StatusException).status.code)
        assertTrue("took $ms ms with a ${QUIET_MS} ms window", ms < 5_000)
    }

    /**
     * A slow upload that keeps sending is not cut either: the server takes each chunk slowly, so the
     * whole call outlives the window while no single gap does. Mutation: deadline of any fixed length
     * shorter than the call — red.
     */
    @Test(timeout = 60_000)
    fun aSlowUploadThatKeepsSendingIsNotCut() = runBlocking {
        var chunks = 0
        val impl = object : MediaServiceGrpcKt.MediaServiceCoroutineImplBase() {
            override suspend fun uploadMedia(requests: kotlinx.coroutines.flow.Flow<UploadMediaRequest>): UploadMediaResponse {
                requests.collect {
                    chunks++
                    delay(100)
                }
                return UploadMediaResponse.newBuilder().setMediaId("m").setDownloadUrl("u").build()
            }
        }
        server(impl)
        val started = System.nanoTime()
        // More than the stream window (64 KiB), so the sends are flow-controlled and the peer reads
        // one chunk per 100 ms: the call lasts seconds, longer than the quiet window.
        val uploaded = service.upload(ByteArray(40 * 64 * 1024), ByteArray(32))
        val ms = (System.nanoTime() - started) / 1_000_000
        assertEquals("m", uploaded.mediaId)
        assertEquals(40, chunks)
        assertTrue("uploaded in $ms ms", ms > QUIET_MS)
    }

    /** The server takes every byte and then says nothing: the answer has a limit too. */
    @Test(timeout = 30_000)
    fun anUploadWhoseAnswerNeverComesEndsAsADeadline() = runBlocking {
        val impl = object : MediaServiceGrpcKt.MediaServiceCoroutineImplBase() {
            override suspend fun uploadMedia(requests: kotlinx.coroutines.flow.Flow<UploadMediaRequest>): UploadMediaResponse {
                requests.collect { }
                delay(60_000)
                return UploadMediaResponse.newBuilder().setMediaId("m").build()
            }
        }
        server(impl)
        val failure = runCatching { service.upload(ByteArray(64 * 1024), ByteArray(32)) }.exceptionOrNull()
        assertTrue("expected a deadline, got $failure", failure is StatusException)
        assertEquals(Status.Code.DEADLINE_EXCEEDED, (failure as StatusException).status.code)
    }

    /**
     * No whole-call deadline is back on a transfer: a fixed one is what cut the 70 MB upload at
     * 300 s and the download at 180 s, whatever the link was doing. One deadline remains, on the
     * short token request. Mutation: add `withDeadlineAfter` to either transfer — this reddens.
     */
    @Test
    fun onlyTheTokenRequestHasAFixedDeadline() {
        val source = java.io.File("src/main/java/com/construct/messenger/data/api/MediaService.kt").readText()
        assertEquals(
            "one fixed deadline, on the token request only",
            1,
            Regex("withDeadlineAfter").findAll(source).count(),
        )
        assertTrue(source.contains("TOKEN_TIMEOUT_S"))
    }
}

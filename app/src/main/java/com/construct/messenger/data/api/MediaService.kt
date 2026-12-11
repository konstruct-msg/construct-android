package com.construct.messenger.data.api

import com.construct.messenger.data.auth.AuthSessionManager
import io.grpc.Status
import io.grpc.StatusException
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import com.google.protobuf.ByteString
import kotlinx.coroutines.flow.flow
import shared.proto.services.v1.MediaServiceOuterClass.DownloadMediaRequest
import shared.proto.services.v1.MediaServiceOuterClass.GenerateUploadTokenRequest
import shared.proto.services.v1.MediaServiceOuterClass.UploadMediaRequest

/**
 * `MediaService` RPCs. **Canon:** iOS `MediaServiceClient`.
 *
 * The server stores what it is given — ciphertext — for 7 days and serves it to whoever names its
 * id; see `construct-server/media-service`.
 */
@Singleton
class MediaService @Inject constructor(
    private val grpcClient: GrpcClient,
    private val authSession: AuthSessionManager,
) {
    /** The media store no longer has it: expired (7 days) or never existed. Not worth a retry. */
    class NotFound(mediaId: String) : Exception("media ${mediaId.take(8)}… not found")

    /**
     * What a transfer carried before it ended: the numbers a failure line needs. The tester log of
     * 2026-12-10 said only "failed (UNAVAILABLE) after 34521 ms" — whether a single byte arrived was
     * not in it, and neither was whether the connection had ever come up.
     */
    class TransferStats {
        /**
         * Bytes that arrived on the wire, frame and header included, before the call ended:
         * `ClientStreamTracer.inboundWireSize`, so a message that never completed still counts.
         * A gRPC message here is 256 KiB, and a path that stalls after 16–20 KB of a message
         * would otherwise read as "nothing arrived".
         */
        @Volatile var wire: Long = 0

        /** Bytes of blob received so far, whole messages only. */
        @Volatile var bytes: Int = 0

        /** Milliseconds from the call to the first complete message, or null when none arrived. */
        @Volatile var firstByteMs: Long? = null
    }

    /**
     * The encrypted blob of [mediaId], whole. Over the channel with no token (see
     * [GrpcClient.publicMedia]). The server streams it in 256 KiB messages (measured 2026-12-11:
     * a 5 MB blob is 20 of them); the inbound cap stays at 8 MiB for framing headroom.
     */
    suspend fun download(mediaId: String, stats: TransferStats = TransferStats()): ByteArray {
        val out = ByteArrayOutputStream()
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            grpcClient.publicMedia
                .withMaxInboundMessageSize(MAX_MESSAGE_BYTES)
                .withDeadlineAfter(DOWNLOAD_TIMEOUT_S, TimeUnit.SECONDS)
                .withInterceptors(wireCounter(stats))
                .downloadMedia(DownloadMediaRequest.newBuilder().setMediaId(mediaId).build())
                .collect { chunk ->
                    if (stats.firstByteMs == null) stats.firstByteMs = android.os.SystemClock.elapsedRealtime() - started
                    if (out.size().toLong() + chunk.chunk.size() > MAX_BLOB_BYTES) {
                        throw StatusException(Status.RESOURCE_EXHAUSTED.withDescription("media over $MAX_BLOB_BYTES bytes"))
                    }
                    chunk.chunk.writeTo(out)
                    stats.bytes = out.size()
                }
        } catch (e: StatusException) {
            if (e.status.code == Status.Code.NOT_FOUND) throw NotFound(mediaId)
            throw e
        }
        return out.toByteArray()
    }

    /**
     * Counts what arrives on the wire, not whole messages: a message here is 256 KiB, so a path
     * that stalls after 16–20 KB of one would otherwise read as "nothing arrived" (2026-12-11).
     */
    private fun wireCounter(stats: TransferStats) = object : io.grpc.ClientInterceptor {
        override fun <ReqT : Any, RespT : Any> interceptCall(
            method: io.grpc.MethodDescriptor<ReqT, RespT>,
            options: io.grpc.CallOptions,
            next: io.grpc.Channel,
        ): io.grpc.ClientCall<ReqT, RespT> = next.newCall(
            method,
            options.withStreamTracerFactory(object : io.grpc.ClientStreamTracer.Factory() {
                override fun newClientStreamTracer(
                    info: io.grpc.ClientStreamTracer.StreamInfo,
                    headers: io.grpc.Metadata,
                ) = object : io.grpc.ClientStreamTracer() {
                    override fun inboundWireSize(bytes: Long) {
                        stats.wire += bytes
                    }
                }
            }),
        )
    }

    /** The download connection's state, for a failure line; never starts a dial. */
    fun downloadLink(): String = grpcClient.mediaDownLink()

    /** The upload connection's state, for the same reason. */
    fun uploadLink(): String = grpcClient.mediaUpLink()

    class Uploaded(val mediaId: String, val downloadUrl: String)

    /**
     * Put an encrypted [blob] in the store: a one-time token, then the blob in 64 KiB messages —
     * the token on every one and the hex SHA-256 of the blob, as iOS `MediaServiceClient.uploadMedia`
     * sends them — both on the authenticated channel, the same one, as the token is bound to it.
     *
     * The token request says how big the blob is and nothing else: iOS also names the file's
     * type, which the store neither checks nor keeps.
     */
    suspend fun upload(blob: ByteArray, sha256: ByteArray, onProgress: (Float) -> Unit = {}): Uploaded {
        val stub = grpcClient.media.withDeadlineAfter(UPLOAD_TIMEOUT_S, TimeUnit.SECONDS)
        val token = authSession.withAuthRetry {
            stub.generateUploadToken(
                GenerateUploadTokenRequest.newBuilder().setExpectedSize(blob.size.toLong()).build(),
            )
        }.uploadToken
        val hashHex = sha256.joinToString("") { "%02x".format(it) }
        val total = maxOf(1, (blob.size + UPLOAD_CHUNK - 1) / UPLOAD_CHUNK)
        val requests = flow {
            for (i in 0 until total) {
                val start = i * UPLOAD_CHUNK
                val end = minOf(start + UPLOAD_CHUNK, blob.size)
                emit(
                    UploadMediaRequest.newBuilder()
                        .setUploadToken(token)
                        .setChunk(ByteString.copyFrom(blob, start, end - start))
                        .setChunkNumber(i)
                        .setIsLast(i == total - 1)
                        .setTotalSize(blob.size.toLong())
                        .setFileHash(hashHex)
                        .build(),
                )
                // The last 5 % is the store putting it together and answering.
                onProgress(minOf(0.95f, end.toFloat() / blob.size))
            }
        }
        val response = stub.uploadMedia(requests)
        onProgress(1f)
        return Uploaded(response.mediaId, response.downloadUrl)
    }

    companion object {
        /** iOS `NetworkTiming.mediaUploadTimeout`. */
        private const val UPLOAD_TIMEOUT_S = 300L
        private const val UPLOAD_CHUNK = 64 * 1024

        /** iOS `NetworkTiming.mediaDownloadTimeout`. */
        private const val DOWNLOAD_TIMEOUT_S = 180L
        private const val MAX_MESSAGE_BYTES = 8 * 1024 * 1024

        /** The server refuses uploads over 100 MiB (`MEDIA_MAX_FILE_SIZE`); a little room over it. */
        const val MAX_BLOB_BYTES = 110L * 1024 * 1024
    }
}

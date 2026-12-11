package com.construct.messenger.transport

import android.os.SystemClock
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ClientInterceptor
import io.grpc.ForwardingClientCall
import io.grpc.ForwardingClientCallListener
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Status
import java.net.ConnectException

/**
 * Reports what an RPC says about the path: the evidence Auto mode decides on. Unary calls and a
 * server-streaming download are watched here; the bidi message stream reports itself
 * (`MessageStreamService`), so it is not counted twice.
 * Canon: iOS `GRPCCallExecutor` posting `rpcSucceeded` / `rpcFailed` after `RPCFailureClassifier`.
 *
 * Until 2026-12-10 only unary calls were watched, so `DownloadMedia` — a server stream — moved
 * nothing: four failed downloads in three minutes left the router on a path that carried no bytes.
 *
 * One instance per channel, built with the route that channel takes — [via] is fixed for its life.
 */
class RouteObservingInterceptor(
    private val via: TransportRoute.Target,
    private val events: TransportEvents,
    /** Which channel this one watches: VEIL counts soft failures per lane. */
    private val lane: TransportRoute.Lane,
    /**
     * True once we are stopping this channel ourselves. A call cut by that says nothing about the
     * path: on iOS counting it demoted a front that was working (2026-12-10), and here it turned a
     * route change into `TRANSPORT_UNKNOWN` at 17:34:03 in the tester's log.
     */
    private val stopping: () -> Boolean = { false },
    /** Counts the calls this connection carries, for a failure line's "call N on an age-old link". */
    private val usage: LinkUsage? = null,
) : ClientInterceptor {

    override fun <ReqT, RespT> interceptCall(
        method: MethodDescriptor<ReqT, RespT>,
        callOptions: CallOptions,
        next: Channel,
    ): ClientCall<ReqT, RespT> {
        val call = next.newCall(method, callOptions)
        // Bidi is the message stream, which reports itself; client-streaming is an upload, whose
        // progress the uploader already logs.
        if (method.type != MethodDescriptor.MethodType.UNARY &&
            method.type != MethodDescriptor.MethodType.SERVER_STREAMING
        ) return call
        return object : ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(call) {
            override fun start(responseListener: Listener<RespT>, headers: Metadata) {
                usage?.callStarted()
                val startedAt = SystemClock.elapsedRealtime()
                super.start(object : ForwardingClientCallListener.SimpleForwardingClientCallListener<RespT>(responseListener) {
                    override fun onClose(status: Status, trailers: Metadata) {
                        if (!stopping()) {
                            events.post(
                                if (status.isOk) {
                                    TransportRoute.Event.RpcSucceeded(via, (SystemClock.elapsedRealtime() - startedAt).toInt(), lane)
                                } else {
                                    TransportRoute.Event.RpcFailed(classify(status, via), via, foreground = true, lane = lane)
                                },
                            )
                        }
                        super.onClose(status, trailers)
                    }
                }, headers)
            }
        }
    }

    companion object {
        /**
         * A status into what it says about the path. Canon: iOS `RPCFailureClassifier` — an
         * answer from the server (auth, application errors) says the path works; a refused
         * loopback connection says the local proxy is gone.
         */
        fun classify(status: Status, via: TransportRoute.Target): TransportRoute.RpcFailure = when {
            // The server's edge answered — before the codes below, which read UNAVAILABLE as the
            // path's failure. Over VEIL the inner HTTP/2 is the server's: the relay writes no status.
            edgeHttpStatus(status.description)?.let { it in 500..599 } == true -> TransportRoute.RpcFailure.SERVER_NOT_READY
            else -> classifyCode(status, via)
        }

        /**
         * The HTTP status of a response that carried no gRPC status, from the description grpc-java
         * gives it ("HTTP status code 502", `Http2ClientStreamTransportState`); null otherwise.
         */
        internal fun edgeHttpStatus(description: String?): Int? =
            description?.let { Regex("""^HTTP status code (\d{3})\b""").find(it) }?.groupValues?.get(1)?.toInt()

        private fun classifyCode(status: Status, via: TransportRoute.Target): TransportRoute.RpcFailure = when (status.code) {
            Status.Code.UNAUTHENTICATED, Status.Code.PERMISSION_DENIED -> TransportRoute.RpcFailure.AUTH_REJECTED
            Status.Code.CANCELLED -> TransportRoute.RpcFailure.TRANSIENT_CANCELLATION
            Status.Code.DEADLINE_EXCEEDED -> TransportRoute.RpcFailure.STREAM_TIMEOUT
            Status.Code.UNAVAILABLE, Status.Code.UNKNOWN, Status.Code.INTERNAL ->
                if (via is TransportRoute.Target.Veil && status.cause.isConnectRefused()) {
                    TransportRoute.RpcFailure.STALE_LOCAL_PROXY
                } else if (status.code == Status.Code.UNAVAILABLE || status.cause != null) {
                    TransportRoute.RpcFailure.TRANSPORT_UNKNOWN
                } else {
                    TransportRoute.RpcFailure.APPLICATION_ERROR
                }
            else -> TransportRoute.RpcFailure.APPLICATION_ERROR
        }

        private fun Throwable?.isConnectRefused(): Boolean {
            var t = this
            while (t != null) {
                if (t is ConnectException) return true
                t = t.cause
            }
            return false
        }
    }
}

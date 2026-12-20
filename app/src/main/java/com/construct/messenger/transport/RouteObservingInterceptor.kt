package com.construct.messenger.transport

import android.os.SystemClock
import com.construct.messenger.data.api.GrpcClient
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
import uniffi.construct_core.RouteLane
import uniffi.construct_core.RouteRpcFailure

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
    private val lane: RouteLane,
    /**
     * True once we are stopping this channel ourselves. A call cut by that says nothing about the
     * path: on iOS counting it demoted a front that was working (2026-12-10), and here it turned a
     * route change into `TRANSPORT_UNKNOWN` at 17:34:03 in the tester's log.
     */
    private val stopping: () -> Boolean = { false },
    /** The connection this one watches: how many calls it carried, and whether it ever answered. */
    private val usage: LinkUsage,
) : ClientInterceptor {

    override fun <ReqT, RespT> interceptCall(
        method: MethodDescriptor<ReqT, RespT>,
        callOptions: CallOptions,
        next: Channel,
    ): ClientCall<ReqT, RespT> {
        val call = next.newCall(method, callOptions)
        // Bidi is the message stream, which reports itself; what it receives still shows the
        // connection alive. An upload was left out until 2026-12-20: a voice message froze three
        // times on the direct path and VEIL was never asked for (vault todo 443).
        val reported = method.type != MethodDescriptor.MethodType.BIDI_STREAMING
        return object : ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(call) {
            override fun start(responseListener: Listener<RespT>, headers: Metadata) {
                if (reported) usage.callStarted()
                val link = usage.link
                val startedAt = SystemClock.elapsedRealtime()
                super.start(object : ForwardingClientCallListener.SimpleForwardingClientCallListener<RespT>(responseListener) {
                    override fun onHeaders(headers: Metadata) {
                        link.answered()
                        super.onHeaders(headers)
                    }

                    override fun onMessage(message: RespT) {
                        link.answered()
                        super.onMessage(message)
                    }

                    override fun onClose(status: Status, trailers: Metadata) {
                        val failure = if (status.isOk) null else classify(status, via)
                        if (failure?.isAnswer == true && failure != RouteRpcFailure.TRANSIENT_CANCELLATION) link.answered()
                        if (reported && !stopping()) {
                            events.post(
                                if (failure == null) {
                                    TransportRoute.Event.RpcSucceeded(via, (SystemClock.elapsedRealtime() - startedAt).toInt(), lane)
                                } else {
                                    TransportRoute.Event.RpcFailed(
                                        if (wentSilent(status, link.quietMs())) RouteRpcFailure.WENT_SILENT else failure,
                                        via, foreground = true, lane = lane,
                                    )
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
        fun classify(status: Status, via: TransportRoute.Target): RouteRpcFailure = when {
            // The server's edge answered — before the codes below, which read UNAVAILABLE as the
            // path's failure. Over VEIL the inner HTTP/2 is the server's: the relay writes no status.
            edgeHttpStatus(status.description)?.let { it in 500..599 } == true -> RouteRpcFailure.SERVER_NOT_READY
            else -> classifyCode(status, via)
        }

        /**
         * The connection had answered and now carries nothing: a filter that freezes a connection
         * looks like this (vault todo 434). Our ping went unanswered (the text is grpc-java's,
         * `KeepAliveManager.ClientKeepAlivePinger`), or a call's deadline passed and nobody on the
         * connection had got anything for as long as a ping may wait. At launch a burst of calls
         * goes out and the first few are answered, so "nothing since this call began" missed it.
         * [quietMs] is [LinkUsage.Link.quietMs]: null for a connection that never answered.
         */
        internal fun wentSilent(status: Status, quietMs: Long?): Boolean = when {
            quietMs == null -> false
            status.description?.startsWith("Keepalive failed") == true -> true
            status.code == Status.Code.DEADLINE_EXCEEDED -> quietMs >= GrpcClient.ANSWER_S * 1000
            else -> false
        }

        /**
         * The HTTP status of a response that carried no gRPC status, from the description grpc-java
         * gives it ("HTTP status code 502", `Http2ClientStreamTransportState`); null otherwise.
         */
        internal fun edgeHttpStatus(description: String?): Int? =
            description?.let { Regex("""^HTTP status code (\d{3})\b""").find(it) }?.groupValues?.get(1)?.toInt()

        private fun classifyCode(status: Status, via: TransportRoute.Target): RouteRpcFailure = when (status.code) {
            Status.Code.UNAUTHENTICATED, Status.Code.PERMISSION_DENIED -> RouteRpcFailure.AUTH_REJECTED
            Status.Code.CANCELLED -> RouteRpcFailure.TRANSIENT_CANCELLATION
            Status.Code.DEADLINE_EXCEEDED -> RouteRpcFailure.STREAM_TIMEOUT
            Status.Code.UNAVAILABLE, Status.Code.UNKNOWN, Status.Code.INTERNAL ->
                if (via is TransportRoute.Target.Veil && status.cause.isConnectRefused()) {
                    RouteRpcFailure.STALE_LOCAL_PROXY
                } else if (status.code == Status.Code.UNAVAILABLE || status.cause != null) {
                    RouteRpcFailure.TRANSPORT_UNKNOWN
                } else {
                    RouteRpcFailure.APPLICATION_ERROR
                }
            else -> RouteRpcFailure.APPLICATION_ERROR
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

/** The server answered, or we gave up ourselves: nothing against the path. */
internal val RouteRpcFailure.isAnswer: Boolean
    get() = when (this) {
        RouteRpcFailure.AUTH_REJECTED, RouteRpcFailure.APPLICATION_ERROR,
        RouteRpcFailure.SERVER_NOT_READY, RouteRpcFailure.TRANSIENT_CANCELLATION -> true
        else -> false
    }

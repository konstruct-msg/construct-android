package com.construct.messenger.data.api

import android.os.SystemClock
import com.construct.messenger.data.auth.AuthSessionManager
import com.construct.messenger.data.repository.MailboxGap
import com.construct.messenger.diagnostics.ConnectionSummary
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.transport.RouteObservingInterceptor
import com.construct.messenger.transport.StreamEnd
import com.construct.messenger.transport.StreamLinkRunner
import com.construct.messenger.transport.StreamLinkWork
import com.construct.messenger.transport.StreamRoute
import com.construct.messenger.transport.TransportRoute
import com.construct.messenger.transport.TransportRouter
import com.construct.messenger.transport.isAnswer
import com.construct.messenger.veil.VeilProxy
import io.grpc.Status
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import shared.proto.core.v1.EnvelopeOuterClass.Envelope
import shared.proto.services.v1.MessagingServiceOuterClass.Heartbeat
import shared.proto.services.v1.MessagingServiceOuterClass.MessageStreamRequest
import shared.proto.services.v1.MessagingServiceOuterClass.MessageStreamResponse
import shared.proto.services.v1.MessagingServiceOuterClass.SubscribeRequest
import shared.proto.signaling.v1.Presence.DeliveryReceipt
import shared.proto.signaling.v1.Presence.TypingIndicator
import uniffi.construct_core.RouteEvent
import uniffi.construct_core.RouteRpcFailure
import uniffi.construct_core.StreamCloseReason
import uniffi.construct_core.StreamLinkNow
import uniffi.construct_core.StreamOpenPath
import uniffi.construct_core.StreamStanding

/**
 * Bidi `MessageStream`: the live receive path. When it is opened, how long it is waited for and what
 * follows its end is the core's ([StreamLinkRunner]); one stream, its frames and its cursor are here.
 *
 * ## Lifecycle
 *
 * [start] keeps a stream open on the given scope until [stop]. Each one subscribes from the
 * committed cursor, and the server replays everything after it, receipts included.
 *
 * ## Consuming
 *
 * Collect [events] — a hot [SharedFlow] of [StreamEvent]. Decryption/routing
 * belongs to the layer above (MessageRouter-equivalent), NOT here: this class
 * is transport only. Sealed-sender envelopes arrive with an empty `sender` and
 * `sealed_sender.sealed_inner` set — resolve identity via
 * [com.construct.messenger.stealth.StealthSenderService.resolveSender].
 *
 * Sends go through [MessagingService] (unary) — same split as iOS, where the
 * stream's send branch is unused.
 */
@Singleton
class MessageStreamService @Inject constructor(
    private val grpcClient: GrpcClient,
    private val cursorTracker: StreamCursorTracker,
    private val authSession: AuthSessionManager,
    private val veil: VeilProxy,
    private val router: TransportRouter,
    private val mailboxGap: com.construct.messenger.data.repository.MailboxGapNotice,
    private val summary: com.construct.messenger.diagnostics.ConnectionSummary,
) {
    sealed interface StreamEvent {
        /** [cursor]: the stream entry's `serverMs-seq`, the order's tie-breaker (`ServerMessageOrder`). */
        data class Message(val envelope: Envelope, val cursor: String? = null) : StreamEvent
        data class Receipt(val receipt: DeliveryReceipt) : StreamEvent
        data class Typing(val typing: TypingIndicator) : StreamEvent
        data object Connected : StreamEvent
        data object Disconnected : StreamEvent
    }

    private val _events = MutableSharedFlow<StreamEvent>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Hot stream of transport events. Late subscribers see only new events. */
    val events: SharedFlow<StreamEvent> = _events.asSharedFlow()

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    /** Wall-clock time the server last answered a heartbeat — the Network screen's "last heartbeat". */
    private val _lastHeartbeatAt = MutableStateFlow<Long?>(null)
    val lastHeartbeatAt: StateFlow<Long?> = _lastHeartbeatAt.asStateFlow()

    private var connectJob: Job? = null
    private val work = Work()
    private val runner = StreamLinkRunner(work)

    /** Keeps a stream open until [stop]. Idempotent. [fetchPage]: one page of the messages missed. */
    fun start(scope: CoroutineScope, fetchPage: suspend () -> Unit) {
        if (connectJob?.isActive == true) return
        work.page = fetchPage
        connectJob = scope.launch { runner.run(router.streamRoute) }
    }

    fun stop() {
        connectJob?.cancel()
        connectJob = null
    }

    /**
     * Prove the stream is alive now rather than when its silence would be noticed. For a moment that
     * cannot wait a minute: a call whose media just dropped, where the peer's HANGUP is about to be
     * sent down this stream. Seen 2026-10-03: a direct stream swallowed mid-call, the HANGUP arrived
     * 51 s late, the call hung until ICE gave up.
     */
    fun probe() = runner.check()

    /** One stream, as the hourly `CONN` line and the log need it. */
    private class Connection(val attempt: ULong, val via: TransportRoute.Target) {
        val placedAt = SystemClock.elapsedRealtime()

        @Volatile var openedAt: Long? = null

        @Volatile var lastFrameAt = placedAt
        val viaVeil get() = via is TransportRoute.Target.Veil
    }

    private inner class Work : StreamLinkWork {
        @Volatile var page: suspend () -> Unit = {}

        @Volatile private var connection: Connection? = null

        /** What the last stream carried: a refusal names it. Null: there was none that lives. */
        @Volatile private var carried: String? = null

        override suspend fun stream(attempt: ULong, over: StreamOpenPath, channel: Long, probes: Channel<Unit>, onFrame: () -> Unit): StreamEnd {
            val here = Connection(attempt, if (over == StreamOpenPath.VEIL) grpcClient.target else TransportRoute.Target.Direct)
            connection = here
            if (grpcClient.generation != channel) return StreamEnd.Superseded
            carried = authSession.liveToken()
            if (carried == null) {
                Log.i(TAG, "attempt $attempt: the token has ended")
                return StreamEnd.Over(RouteRpcFailure.AUTH_REJECTED)
            }
            Log.i(TAG, "attempt $attempt: opening over ${over.name}")
            // Its replay tracks anew whatever was tracked on the last one.
            cursorTracker.reset()
            val failure = try {
                grpcClient.messaging.messageStream(requests(probes)).collect { frame ->
                    val at = SystemClock.elapsedRealtime()
                    here.lastFrameAt = at
                    onFrame()
                    if (here.openedAt == null) {
                        here.openedAt = at
                        summary.opened(here.viaVeil)
                        Log.i(TAG, "attempt $attempt: stream connected in ${at - here.placedAt}ms")
                    }
                    received(frame)
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e
            }
            // Bumped before the old channels are stopped, so a stream cut by that is never read as the path's end.
            if (grpcClient.generation != channel) return StreamEnd.Superseded
            Log.w(TAG, "attempt $attempt: stream ended after ${here.livedMs()}ms", failure)
            count(here, if (failure == null) ConnectionSummary.End.CLOSED else endOf(failure))
            return StreamEnd.Over(failureOf(failure, here.via))
        }

        private fun failureOf(failure: Throwable?, via: TransportRoute.Target): RouteRpcFailure? {
            val kind = failure?.let { RouteObservingInterceptor.classify(Status.fromThrowable(it), via) }
            if (kind != null && kind.isAnswer) return kind
            return if (localProxyGone(failure, via, veil::isAlive)) RouteRpcFailure.STALE_LOCAL_PROXY else kind
        }

        override fun closed(attempt: ULong, why: StreamCloseReason) {
            val here = connection?.takeIf { it.attempt == attempt } ?: return
            Log.i(TAG, "attempt $attempt: closed after ${here.livedMs()}ms ($why)")
            val silentMs = SystemClock.elapsedRealtime() - here.lastFrameAt
            when (why) {
                StreamCloseReason.OPEN_TIMEOUT -> summary.failedToOpen(here.viaVeil)
                StreamCloseReason.SILENT ->
                    count(here, if (silentMs > STALE_AFTER_MS + ASLEEP_SLACK_MS) ConnectionSummary.End.SILENT_ASLEEP else ConnectionSummary.End.SILENT)
                StreamCloseReason.ROUTE_CHANGED -> if (here.openedAt != null) count(here, ConnectionSummary.End.ROUTE_SWITCH)
                StreamCloseReason.STOPPED -> if (here.openedAt != null) count(here, ConnectionSummary.End.OTHER)
            }
        }

        private fun count(here: Connection, end: ConnectionSummary.End) =
            if (here.openedAt == null) summary.failedToOpen(here.viaVeil) else summary.ended(end, here.viaVeil)

        private fun Connection.livedMs() = SystemClock.elapsedRealtime() - (openedAt ?: placedAt)

        override suspend fun fetchPage() = page()

        override suspend fun renewToken(): Boolean = authSession.renewForStream(carried)

        override suspend fun report(event: RouteEvent) =
            router.streamReports(event, connection?.via ?: TransportRoute.Target.Direct)

        override fun route(): StreamRoute = router.streamRoute.value

        override fun now(): StreamLinkNow = router.streamLinkNow()

        override fun nowMs(): Long = SystemClock.elapsedRealtime()

        override fun stands(standing: StreamStanding) {
            Log.i(TAG, "stream: $standing")
            val open = standing == StreamStanding.OPEN
            if (open == _isConnected.value) return
            _isConnected.value = open
            _events.tryEmit(if (open) StreamEvent.Connected else StreamEvent.Disconnected)
        }
    }

    /**
     * What we send: the subscription, and a heartbeat when asked to prove the stream. No others: the
     * server sends one about every 30 s on every stream and answers ours with nothing more than an
     * ack, so ours only doubled the radio's wake-ups (testers, battery, 2026-10-03).
     */
    private fun requests(probes: Channel<Unit>) = flow {
        emit(subscribeFrame())
        for (probe in probes) {
            emit(MessageStreamRequest.newBuilder().setHeartbeat(Heartbeat.newBuilder().setTimestamp(System.currentTimeMillis())).build())
        }
    }

    private suspend fun received(response: MessageStreamResponse) {
        // Never committed here: the cursor tells the server what it may delete, so it
        // moves only when the message reaches a durable end (StreamCursorTracker).
        val cursor = response.streamCursor.takeIf { response.hasStreamCursor() && it.isNotEmpty() }
        if (cursor != null) {
            if (response.hasMessage()) {
                cursorTracker.track(response.message.messageId, cursor)
            } else {
                cursorTracker.trackResolved(cursor)
            }
        }
        if (!response.hasHeartbeatAck()) summary.frame()
        when {
            response.hasMessage() -> _events.tryEmit(StreamEvent.Message(response.message, cursor))
            response.hasReceipt() -> _events.tryEmit(StreamEvent.Receipt(response.receipt))
            response.hasTyping() -> _events.tryEmit(StreamEvent.Typing(response.typing))
            response.hasHeartbeatAck() -> {
                _lastHeartbeatAt.value = System.currentTimeMillis()
                summary.heartbeat()
            }
            // The mailbox trimmed messages after our cursor: told to the person, not refetched (TODO 79).
            response.hasMailboxGap() -> mailboxGap.record(MailboxGap.of(response))
            // acks/errors/presence: no consumer yet — extend StreamEvent when needed.
            else -> Log.d(TAG, "unhandled stream frame: ${response.responseCase}")
        }
    }

    /**
     * The cursor alone. The server reads neither the conversations nor `include_presence`, and which
     * conversations there are is not its business (messaging-service `stream.rs`, `Subscribe`).
     */
    private fun subscribeFrame(): MessageStreamRequest {
        val builder = SubscribeRequest.newBuilder()
        cursorTracker.committedCursor()?.let(builder::setSinceCursor)
        return MessageStreamRequest.newBuilder().setSubscribe(builder).build()
    }

    internal companion object {
        private const val TAG = "MessageStream"

        /** The core's `SILENCE_MS`, for the `CONN` line alone. */
        private const val STALE_AFTER_MS = 60_000L

        /** A silence noticed this late was noticed as the phone woke: it was asleep. */
        private const val ASLEEP_SLACK_MS = 15_000L

        private val NETWORK_CODES = setOf(
            Status.Code.UNAVAILABLE, Status.Code.CANCELLED, Status.Code.DEADLINE_EXCEEDED, Status.Code.INTERNAL,
        )

        private fun endOf(failure: Throwable): ConnectionSummary.End =
            if (Status.fromThrowable(failure).code in NETWORK_CODES) ConnectionSummary.End.NETWORK else ConnectionSummary.End.OTHER
    }
}

/**
 * Whether a stream that ended over VEIL ended because the local proxy is gone. A refused loopback
 * connection says so by itself; [proxyAlive] (`veil_is_alive`) is asked only otherwise — it answers
 * from the coordinator's session, not the listener, and on iOS said "alive" with the socket closed
 * after a suspension (TODO 102). Trusted alone, a dead proxy would be reconnected to forever rather
 * than replaced. Unary RPCs already rotate on a refused connection (`RouteObservingInterceptor`).
 */
internal fun localProxyGone(failure: Throwable?, via: TransportRoute.Target, proxyAlive: () -> Boolean): Boolean {
    if (via !is TransportRoute.Target.Veil) return false
    if (failure != null &&
        RouteObservingInterceptor.classify(Status.fromThrowable(failure), via) == RouteRpcFailure.STALE_LOCAL_PROXY
    ) return true
    return !proxyAlive()
}

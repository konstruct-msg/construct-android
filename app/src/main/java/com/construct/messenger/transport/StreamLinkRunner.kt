package com.construct.messenger.transport

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import uniffi.construct_core.RouteEvent
import uniffi.construct_core.RouteRpcFailure
import uniffi.construct_core.RouteState
import uniffi.construct_core.StreamCloseReason
import uniffi.construct_core.StreamLink
import uniffi.construct_core.StreamLinkCommand
import uniffi.construct_core.StreamLinkEvent
import uniffi.construct_core.StreamLinkNow
import uniffi.construct_core.StreamLinkStep
import uniffi.construct_core.StreamOpenPath
import uniffi.construct_core.StreamStanding

/** Where calls go now. [network] moves with the phone's network, [channel] with `GrpcClient.generation`. */
data class StreamRoute(val network: Long, val channel: Long, val state: RouteState)

/** How a stream came to its end by itself. */
internal sealed interface StreamEnd {
    /** [failure] null: the server ended it without an error. */
    data class Over(val failure: RouteRpcFailure?) : StreamEnd

    /** Cut by our own change of channels, which says nothing of the path: the new route says the rest. */
    data object Superseded : StreamEnd
}

/** What the machine's commands take in this app; [StreamLinkRunner] calls it. */
internal interface StreamLinkWork {
    /**
     * One stream, from placing the call to its end. [onFrame] for every frame; a [probes] item asks
     * for a heartbeat. [channel] is the one the machine was told of: another now is [StreamEnd.Superseded].
     */
    suspend fun stream(attempt: ULong, over: StreamOpenPath, channel: Long, probes: Channel<Unit>, onFrame: () -> Unit): StreamEnd

    /** The stream was ended from this side; [stream] has returned. */
    fun closed(attempt: ULong, why: StreamCloseReason)

    /** One page of the messages missed. */
    suspend fun fetchPage()
    suspend fun renewToken(): Boolean

    /** Gives [event] to the route and returns once it has answered. */
    suspend fun report(event: RouteEvent)
    fun route(): StreamRoute
    fun now(): StreamLinkNow

    /** The same clock alone: [now] may read the keystore, and this is asked for every frame. */
    fun nowMs(): Long
    fun stands(standing: StreamStanding)
}

/**
 * Carries out what the core's [StreamLink] says: when to open the message stream, over what, how
 * long to wait, what an end means and what comes next are decided there, the same for iOS and
 * Android (vault `decisions/one-connection-loop-in-the-core.md`). Here are the coroutines and the
 * one timer. Events go to the machine one at a time, in the order they came.
 */
internal class StreamLinkRunner(private val work: StreamLinkWork) {
    private val link = StreamLink()

    private sealed interface Input {
        data class Event(val event: StreamLinkEvent) : Input

        /** Read when its turn comes: an older route behind a newer one would look like a way back. */
        data object RouteMoved : Input
        data class Frame(val attempt: ULong, val atMs: Long) : Input
    }

    private class Running(val attempt: ULong, val job: Job, val probes: Channel<Unit>)

    private val checks = Channel<Unit>(Channel.CONFLATED)

    /** Something hangs on the stream now: prove it alive, or open it without the rest of a pause. */
    fun check() {
        checks.trySend(Unit)
    }

    /** Keeps the stream open until cancelled. */
    suspend fun run(routes: Flow<StreamRoute>): Unit = coroutineScope {
        val inbox = Channel<Input>(Channel.UNLIMITED)
        val loop = Loop(this, inbox)
        launch { routes.collect { inbox.send(Input.RouteMoved) } }
        launch { for (check in checks) inbox.send(Input.Event(StreamLinkEvent.Check)) }
        try {
            loop.take(link.step(StreamLinkEvent.Start(fastUdp = false), work.now()))
            for (input in inbox) {
                when (input) {
                    is Input.Event -> loop.happened(input.event)
                    Input.RouteMoved -> loop.take(loop.tellRoute())
                    is Input.Frame -> loop.take(link.frame(input.attempt, input.atMs))
                }
            }
        } finally {
            // Cancelled: the stream goes with this scope, and the machine must not think it open.
            link.step(StreamLinkEvent.Stop, work.now())
            loop.stopped()
        }
    }

    private inner class Loop(private val scope: CoroutineScope, private val inbox: Channel<Input>) {
        private var running: Running? = null
        private var wake: Job? = null
        private var wakeAtMs: Long? = null
        private var standing: StreamStanding? = null
        private var channel = 0L

        suspend fun happened(event: StreamLinkEvent) {
            when (event) {
                is StreamLinkEvent.Ended -> if (running?.attempt == event.attempt) running = null
                // A timer may fire a millisecond early, and is then set for the same time again.
                StreamLinkEvent.Wake -> wake?.cancel().also { wake = null }
                else -> Unit
            }
            take(link.step(event, work.now()))
        }

        fun tellRoute(): StreamLinkStep {
            val route = work.route()
            channel = route.channel
            return link.step(StreamLinkEvent.Route(route.network.toULong(), route.channel.toULong(), route.state), work.now())
        }

        suspend fun take(step: StreamLinkStep) {
            var last = step
            val commands = ArrayDeque(step.commands)
            while (true) {
                val command = commands.removeFirstOrNull() ?: break
                if (command is StreamLinkCommand.Report) {
                    work.report(command.event)
                    last = tellRoute()
                    commands += last.commands
                } else {
                    carryOut(command)
                }
            }
            wakeAt(last.wakeAtMs)
            if (last.standing != standing) {
                standing = last.standing
                work.stands(last.standing)
            }
        }

        private suspend fun carryOut(command: StreamLinkCommand) {
            when (command) {
                is StreamLinkCommand.Open -> open(command.attempt, command.over)
                is StreamLinkCommand.Close -> close(command.attempt, command.why)
                is StreamLinkCommand.Probe -> running?.takeIf { it.attempt == command.attempt }?.probes?.trySend(Unit)
                is StreamLinkCommand.FetchPage -> scope.launch {
                    work.fetchPage()
                    inbox.send(Input.Event(StreamLinkEvent.PageEnded(command.page)))
                }
                StreamLinkCommand.RenewToken -> scope.launch {
                    inbox.send(Input.Event(StreamLinkEvent.Token(work.renewToken())))
                }
                // No QUIC here.
                is StreamLinkCommand.Migrate -> inbox.send(Input.Event(StreamLinkEvent.Migrated(command.attempt, kept = false)))
                is StreamLinkCommand.Report -> error("taken in take()")
            }
        }

        private fun open(attempt: ULong, over: StreamOpenPath) {
            val probes = Channel<Unit>(Channel.CONFLATED)
            val told = channel
            val job = scope.launch {
                val end = work.stream(attempt, over, told, probes) {
                    inbox.trySend(Input.Frame(attempt, work.nowMs()))
                }
                if (end is StreamEnd.Over) inbox.send(Input.Event(StreamLinkEvent.Ended(attempt, end.failure)))
            }
            running = Running(attempt, job, probes)
        }

        /** The next stream resets the cursor's tracking, so this one must be over before it opens. */
        private suspend fun close(attempt: ULong, why: StreamCloseReason) {
            val stream = running?.takeIf { it.attempt == attempt } ?: return
            running = null
            stream.job.cancelAndJoin()
            work.closed(attempt, why)
        }

        private fun wakeAt(ms: Long?) {
            if (ms == wakeAtMs && wake != null) return
            wake?.cancel()
            wakeAtMs = ms
            wake = ms?.let {
                scope.launch {
                    delay(it - work.nowMs())
                    inbox.send(Input.Event(StreamLinkEvent.Wake))
                }
            }
        }

        fun stopped() {
            running?.let { work.closed(it.attempt, StreamCloseReason.STOPPED) }
            if (standing != StreamStanding.STOPPED) work.stands(StreamStanding.STOPPED)
        }
    }
}

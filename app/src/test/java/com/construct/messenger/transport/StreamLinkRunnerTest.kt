package com.construct.messenger.transport

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.construct_core.RouteEvent
import uniffi.construct_core.RouteMode
import uniffi.construct_core.RouteRpcFailure
import uniffi.construct_core.RouteState
import uniffi.construct_core.StreamCloseReason
import uniffi.construct_core.StreamLinkNow
import uniffi.construct_core.StreamOpenPath
import uniffi.construct_core.StreamStanding

/**
 * When a stream opens is the core's and tested there (`stream_link`). Here: its commands are carried
 * out, in order and once, and what happened reaches it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StreamLinkRunnerTest {
    private val direct = RouteState.Direct(0u, 0u)
    private val veil = RouteState.VeilActive("front:443", 5000u, 0, uniffi.construct_core.RouteSoftFails(0u, 0u), 0u, false)

    private inner class App(private val scope: TestScope) : StreamLinkWork {
        val log = mutableListOf<String>()
        val routes = MutableStateFlow(StreamRoute(1, 1, direct))

        /** What the next streams do; silent when none is left. */
        val streams = ArrayDeque<suspend (onFrame: () -> Unit, probes: Channel<Unit>) -> StreamEnd>()
        var alive = 0
        var renewed = true
        var onReport: (RouteEvent) -> Unit = {}
        var clock: () -> Long = { scope.testScheduler.currentTime }

        private fun note(what: String) {
            log += "${scope.testScheduler.currentTime} $what"
        }

        override suspend fun stream(attempt: ULong, over: StreamOpenPath, channel: Long, probes: Channel<Unit>, onFrame: () -> Unit): StreamEnd {
            note("open $attempt ${over.name} on $channel")
            check(++alive == 1) { "two streams at once" }
            try {
                return (streams.removeFirstOrNull() ?: { _, _ -> awaitCancellation() })(onFrame, probes)
            } finally {
                alive--
            }
        }

        override fun closed(attempt: ULong, why: StreamCloseReason) = note("closed $attempt $why, $alive alive")
        override suspend fun fetchPage() = note("page")
        override suspend fun renewToken() = renewed.also { note("token") }
        override suspend fun report(event: RouteEvent) {
            note(event.toString().substringBefore('('))
            onReport(event)
        }
        override fun route() = routes.value
        override fun now() = StreamLinkNow(nowMs(), 0, RouteMode.OFF, mayEscalate = false, fronts = emptyList())
        override fun nowMs() = clock()
        override fun stands(standing: StreamStanding) = note(standing.name)
    }

    private fun ended(failure: RouteRpcFailure?): suspend (() -> Unit, Channel<Unit>) -> StreamEnd = { _, _ -> StreamEnd.Over(failure) }

    private fun run(test: suspend TestScope.(App, StreamLinkRunner) -> Unit) = runTest {
        val app = App(this)
        val runner = StreamLinkRunner(app)
        val job = launch { runner.run(app.routes) }
        test(app, runner)
        job.cancel()
    }

    /** Mutation: no wake, no page, or the close not waited for. */
    @Test
    fun aStreamThatDoesNotOpenIsClosedAndReportedAndOpenedAgain() = run { app, _ ->
        advanceTimeBy(20_001)
        assertEquals(
            listOf(
                "0 OPENING", "0 open 1 DIRECT on 1", "2000 page",
                "20000 closed 1 OPEN_TIMEOUT, 0 alive", "20000 StreamFailed", "20000 PAUSED",
            ),
            app.log.filter { "NO_WAY" !in it },
        )
        advanceTimeBy(1_300)
        assertEquals(1, app.log.count { "open 2 DIRECT" in it })
    }

    /** Mutation: frames not passed on, or with the wrong time. */
    @Test
    fun framesKeepItOpenAndSilenceEndsIt() = run { app, _ ->
        app.streams += { onFrame, probes ->
            delay(100)
            onFrame()
            delay(30_000)
            onFrame()
            probes.receive()
            app.log += "${testScheduler.currentTime} probe"
            awaitCancellation()
        }
        advanceTimeBy(75_101)
        assertEquals("75100 probe", app.log.last())
        advanceTimeBy(7_998)
        assertEquals(listOf("100 StreamOpened", "100 OPEN", "75100 probe"), app.log.takeLast(3))
        advanceTimeBy(2)
        assertEquals(1, app.log.count { it == "83100 closed 1 SILENT, 0 alive" })
    }

    /** The clock of the timers and the machine's may differ by a millisecond. Mutation: the same time is not set again. */
    @Test
    fun aTimerThatFiresEarlyIsSetAgain() = run { app, _ ->
        app.clock = { (testScheduler.currentTime - 1).coerceAtLeast(0) }
        advanceTimeBy(20_100)
        assertEquals(1, app.log.count { "OPEN_TIMEOUT" in it })
    }

    /** The answer to a report is the route as that report left it. Mutation: the route not told after it. */
    @Test
    fun aFailureIsAnsweredByTheRouteAndTheStreamGoesWhereItSays() = run { app, _ ->
        app.streams += ended(RouteRpcFailure.TRANSPORT_UNKNOWN)
        app.onReport = { if (it is RouteEvent.StreamFailed) app.routes.value = StreamRoute(1, 2, veil) }
        advanceTimeBy(1)
        assertEquals("0 open 2 VEIL on 2", app.log.last())
        assertEquals("no page, no pause", 0, app.log.count { "page" in it || "PAUSED" in it })
    }

    /** Mutation: a route read as it was when it was announced. */
    @Test
    fun channelsReplacedMoveTheStreamOnce() = run { app, _ ->
        app.streams += { onFrame, _ -> onFrame(); awaitCancellation() }
        runCurrent()
        app.routes.value = StreamRoute(1, 2, direct)
        app.routes.value = StreamRoute(1, 3, direct)
        runCurrent()
        assertEquals(listOf("0 closed 1 ROUTE_CHANGED, 0 alive", "0 open 2 DIRECT on 3"), app.log.filter { "ROUTE_CHANGED" in it || "open 2" in it })
        assertEquals(0, app.log.count { "open 3" in it })
    }

    /** Mutation: what our own change of channels cut is told as the path's end. */
    @Test
    fun aStreamCutByOurOwnSwitchSaysNothing() = run { app, _ ->
        app.streams += { _, _ -> StreamEnd.Superseded }
        runCurrent()
        assertEquals("0 OPENING", app.log.last { "open 1" !in it })
        app.routes.value = StreamRoute(1, 2, direct)
        runCurrent()
        assertEquals(1, app.log.count { "open 2 DIRECT on 2" in it })
        assertEquals(0, app.log.count { "StreamFailed" in it })
    }

    @Test
    fun aRefusedTokenIsRenewedAndTheStreamOpenedAtOnce() = run { app, _ ->
        app.streams += ended(RouteRpcFailure.AUTH_REJECTED)
        runCurrent()
        assertEquals(1, app.log.count { it == "0 token" })
        assertEquals(1, app.log.count { "0 open 2" in it })
        app.renewed = false
    }

    /** Mutation: what came of the renewal not passed on. */
    @Test
    fun aTokenNotRenewedIsWaitedOut() = run { app, _ ->
        app.renewed = false
        app.streams += ended(RouteRpcFailure.AUTH_REJECTED)
        runCurrent()
        assertEquals("0 PAUSED", app.log.last())
    }

    /** One page at a time: the next waits for the end of this one. Mutation: the end not reported. */
    @Test
    fun theEndOfAPageIsHeard() = run { app, _ ->
        repeat(2) { app.streams += ended(RouteRpcFailure.TRANSPORT_UNKNOWN) }
        advanceTimeBy(1_400)
        assertEquals(2, app.log.count { "page" in it })
    }

    /** Mutation: the probe goes nowhere, or the check is not passed on. */
    @Test
    fun aCheckAsksTheOpenStreamForAHeartbeat() = run { app, runner ->
        val asked = CompletableDeferred<Long>()
        app.streams += { onFrame, probes ->
            onFrame()
            probes.receive()
            asked.complete(testScheduler.currentTime)
            awaitCancellation()
        }
        advanceTimeBy(5_000)
        runner.check()
        runCurrent()
        assertEquals(5_000, asked.getCompleted())
        advanceTimeBy(8_001)
        assertEquals(1, app.log.count { it == "13000 closed 1 SILENT, 0 alive" })
    }

    /** Stopped and started again, it opens anew. Mutation: the machine left thinking it is open, or its end not told. */
    @Test
    fun stoppedItEndsTheStreamAndStartedItOpensAnother() = runTest {
        val app = App(this)
        val runner = StreamLinkRunner(app)
        repeat(2) { app.streams += { onFrame, _ -> onFrame(); awaitCancellation() } }
        val first = launch { runner.run(app.routes) }
        runCurrent()
        first.cancel()
        runCurrent()
        assertEquals("0 STOPPED", app.log.last())
        assertEquals(1, app.log.count { "closed 1 STOPPED" in it })
        val second = launch { runner.run(app.routes) }
        runCurrent()
        assertEquals("0 OPEN", app.log.last())
        assertEquals(1, app.log.count { "open 2" in it })
        second.cancel()
    }

    /** Its end was counted as it came. Mutation: keep it as the one under way. */
    @Test
    fun aStreamThatEndedByItselfIsNotClosedOnceMore() = runTest {
        val app = App(this)
        app.streams += ended(failure = null)
        val job = launch { StreamLinkRunner(app).run(app.routes) }
        runCurrent()
        assertEquals("0 PAUSED", app.log.last())
        job.cancel()
        runCurrent()
        assertEquals("0 STOPPED", app.log.last())
        assertEquals(0, app.log.count { "closed" in it })
    }
}

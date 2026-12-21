package com.construct.messenger.transport

import com.construct.messenger.transport.RouteObservingInterceptor.Companion.wentSilent
import com.construct.messenger.transport.TransportRoute.Event
import com.construct.messenger.transport.TransportRoute.StreamMethod
import com.construct.messenger.transport.TransportRoute.Target
import com.construct.messenger.transport.TransportRoute.toCore
import io.grpc.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.construct_core.RouteEvent
import uniffi.construct_core.RouteLane
import uniffi.construct_core.RouteMode
import uniffi.construct_core.RouteRpcFailure
import uniffi.construct_core.RouteState
import uniffi.construct_core.RouteStreamFailure
import uniffi.construct_core.RouteVia

/** The rule and its vectors are the core's; here is only what this app tells it. */
class RouteRuleFromCoreTest {
    private val veil = Target.Veil(40_001, "front")

    /** Mutation: swap the two paths, drop `foreground`, or send one lane for both. */
    @Test
    fun everyEventReachesTheRuleAsItHappened() {
        val sent = listOf(
            Event.RpcSucceeded(veil, 12, RouteLane.SEALED) to RouteEvent.RpcSucceeded(RouteVia.VEIL, RouteLane.SEALED),
            Event.RpcFailed(RouteRpcFailure.STREAM_TIMEOUT, Target.Direct, foreground = false, RouteLane.SEALED) to
                RouteEvent.RpcFailed(RouteRpcFailure.STREAM_TIMEOUT, RouteVia.DIRECT, false, RouteLane.SEALED),
            Event.StreamOpened(StreamMethod.VEIL, veil) to RouteEvent.StreamOpened(RouteVia.VEIL),
            Event.StreamFailed(StreamMethod.H2, RouteStreamFailure.WRITE_FAILED, Target.Direct) to
                RouteEvent.StreamFailed(RouteStreamFailure.WRITE_FAILED, RouteVia.DIRECT),
            Event.NetworkPathChanged(reachable = false) to RouteEvent.NetworkPathChanged(false),
            Event.VeilModeChanged to RouteEvent.VeilModeChanged,
            Event.VeilConfigChanged to RouteEvent.VeilConfigChanged,
            Event.BackgroundWake to RouteEvent.BackgroundWake,
            Event.ProxyStarted("front", 65_535, restarted = true) to RouteEvent.ProxyStarted("front", 65_535u, true),
            Event.ProxyStartFailed("front", "no answer") to RouteEvent.ProxyStartFailed,
            Event.FrontDialFinished(veil, connected = true) to RouteEvent.FrontDialed(veil.relay, 40_001u),
            Event.FrontDialFinished(veil, connected = false) to RouteEvent.FrontDialFailed(veil.relay, 40_001u),
            Event.CooldownElapsed to RouteEvent.CooldownElapsed,
            Event.ManualReset to RouteEvent.ManualReset,
        )
        for ((ours, theirs) in sent) assertEquals(theirs, ours.toCore())
    }

    /** What the interceptor reports for a frozen connection moves Auto to VEIL the first time. */
    @Test
    fun aDirectPathThatWentSilentIsLeftAtOnce() {
        fun after(failure: RouteRpcFailure) = TransportRoute.reduce(
            RouteState.Direct(0u, 0u), Event.RpcFailed(failure, Target.Direct, foreground = true), RouteMode.AUTO, nowMs = 0,
        ).state

        assertEquals(RouteState.VeilProbing, after(RouteRpcFailure.WENT_SILENT))
        assertEquals(RouteState.Direct(1u, 0u), after(RouteRpcFailure.TRANSPORT_UNKNOWN))
    }

    /**
     * A network that filters lets the small answers through: one between two streams that did not open
     * forgives neither. And an answer that left over the direct path before VEIL came up does not stop it.
     */
    @Test
    fun anAnswerNeitherForgivesAStreamNorStopsVeil() {
        fun after(vararg events: Event) = events.fold<Event, RouteState>(RouteState.Direct(0u, 0u)) { state, event ->
            TransportRoute.reduce(state, event, RouteMode.AUTO, nowMs = 0).state
        }
        val notOpened = Event.StreamFailed(StreamMethod.H2, RouteStreamFailure.OPEN_TIMEOUT, Target.Direct)
        val answer = Event.RpcSucceeded(Target.Direct, latencyMs = 50)

        assertEquals(RouteState.Direct(1u, 1u), after(notOpened, answer))
        assertEquals(RouteState.VeilProbing, after(notOpened, answer, notOpened))
        val up = after(notOpened, notOpened, Event.ProxyStarted("front", 40_001, restarted = false))
        assertTrue(up is RouteState.VeilActive)
        assertEquals(up, TransportRoute.reduce(up, answer, RouteMode.AUTO, nowMs = 0).state)
    }

    /** Mutation: drop the null branch, the quiet time, or take any UNAVAILABLE for silence. */
    @Test
    fun onlyAConnectionThatHadAnsweredCanGoSilent() {
        val ping = Status.UNAVAILABLE.withDescription("Keepalive failed. The connection is likely gone")
        assertTrue(wentSilent(ping, quietMs = 0))
        assertFalse("never answered", wentSilent(ping, quietMs = null))
        assertTrue(wentSilent(Status.DEADLINE_EXCEEDED, quietMs = 8_000))
        assertFalse("never answered", wentSilent(Status.DEADLINE_EXCEEDED, quietMs = null))
        assertFalse("others were answered: one slow call", wentSilent(Status.DEADLINE_EXCEEDED, quietMs = 7_999))
        assertFalse(wentSilent(Status.UNAVAILABLE.withDescription("End of stream"), quietMs = 60_000))
    }

    /**
     * The launch: two calls go out together, one is answered, and the connection freezes. The other
     * one's deadline finds it quiet. A connection opened since is not the one it was on. Mutation:
     * read the answers of the link held now.
     */
    @Test
    fun aCallLooksAtTheConnectionItWasOn() {
        var clock = 1_000L
        val usage = LinkUsage { clock }
        val mine = usage.link
        assertEquals(null, mine.quietMs())
        mine.answered()
        clock += 29_000
        assertTrue(wentSilent(Status.DEADLINE_EXCEEDED, mine.quietMs()))
        usage.idle()
        assertEquals(null, usage.link.quietMs())
        assertEquals(29_000L, mine.quietMs())
    }

    /** The log names the states: the generated objects print as a hash. */
    @Test
    fun theLogNamesTheState() {
        assertEquals("VeilProbing", RouteState.VeilProbing.label())
        assertEquals("Direct(fails=1, streamFails=1)", RouteState.Direct(1u, 1u).label())
    }
}

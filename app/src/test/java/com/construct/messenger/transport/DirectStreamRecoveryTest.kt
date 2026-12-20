package com.construct.messenger.transport

import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.transport.TransportRoute.Event
import com.construct.messenger.transport.TransportRoute.StreamMethod
import com.construct.messenger.transport.TransportRoute.Target
import com.construct.messenger.veil.VeilMode
import com.construct.messenger.veil.VeilProxy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import uniffi.construct_core.RouteEffect
import uniffi.construct_core.RouteMode
import uniffi.construct_core.RouteState
import uniffi.construct_core.RouteStreamFailure

class DirectStreamRecoveryTest {
    /**
     * OnePlus, 2026-11-05 14:00:58..14:02:48 UTC: Auto under VPN stayed Direct after a
     * silent stream, but four subsequent streams timed out on the same channel. Off forced a fresh one.
     * The socket, rather than just its HTTP/2 stream, must be replaced.
     */
    @Test
    fun aSilentDirectStreamUnderVpnGetsAFreshChannelWithoutStartingVeil() {
        for ((failure, fails) in listOf(RouteStreamFailure.MID_SESSION_TIMEOUT to 2u, RouteStreamFailure.OPEN_TIMEOUT to 1u)) {
            val event = Event.StreamFailed(StreamMethod.H2, failure, Target.Direct)
            val outcome = routeOutcome(RouteState.Direct(0u, 0u), event, RouteMode.AUTO, underVpn = true, nowMs = 0)

            assertEquals(RouteState.Direct(fails, fails), outcome.state)
            assertEquals(listOf(RouteEffect.InvalidateGrpcClient), outcome.effects)
        }
    }

    @Test
    fun offAlsoReplacesASilentDirectConnection() {
        val event = Event.StreamFailed(StreamMethod.H2, RouteStreamFailure.MID_SESSION_TIMEOUT, Target.Direct)
        val outcome = routeOutcome(RouteState.Direct(0u, 0u), event, RouteMode.OFF, underVpn = false, nowMs = 0)

        assertEquals(RouteState.Direct(2u, 2u), outcome.state)
        assertEquals(listOf(RouteEffect.InvalidateGrpcClient), outcome.effects)
    }

    @Test
    fun theRouterActuallyReplacesTheClientAfterADirectTimeout() = runBlocking<Unit> {
        val modes = MutableStateFlow(VeilMode.OFF)
        val veil: VeilProxy = mock { on { modeState } doReturn modes }
        val grpc: GrpcClient = mock()
        val router = TransportRouter(mock(), veil, grpc, TransportEvents())

        router.send(Event.StreamFailed(StreamMethod.H2, RouteStreamFailure.MID_SESSION_TIMEOUT, Target.Direct))

        assertEquals(RouteState.Direct(2u, 2u), router.route.value)
        verify(grpc).reconnect()
        verify(veil, never()).start()
    }

    @Test
    fun withoutVpnTheSameTimeoutStillStartsVeilAndInvalidatesOnlyOnce() {
        val event = Event.StreamFailed(StreamMethod.H2, RouteStreamFailure.MID_SESSION_TIMEOUT, Target.Direct)
        val outcome = routeOutcome(RouteState.Direct(0u, 0u), event, RouteMode.AUTO, underVpn = false, nowMs = 0)

        assertEquals(RouteState.VeilProbing, outcome.state)
        assertEquals(listOf(RouteEffect.RequestProxyStart, RouteEffect.InvalidateGrpcClient), outcome.effects)
    }

    @Test
    fun closedStreamsAndOldVeilFailuresDoNotReplaceADirectConnection() {
        for (event in listOf(
            Event.StreamFailed(StreamMethod.H2, RouteStreamFailure.MID_SESSION_CLOSED, Target.Direct),
            Event.StreamFailed(StreamMethod.VEIL, RouteStreamFailure.OPEN_TIMEOUT, Target.Veil(40000, "front")),
        )) {
            val outcome = routeOutcome(RouteState.Direct(0u, 0u), event, RouteMode.AUTO, underVpn = true, nowMs = 0)
            assertEquals(emptyList<RouteEffect>(), outcome.effects)
        }
    }

    @Test
    fun lateDirectTimeoutDoesNotRestartAProbeOrAnOfflineRoute() {
        val event = Event.StreamFailed(StreamMethod.H2, RouteStreamFailure.MID_SESSION_TIMEOUT, Target.Direct)
        for (state in listOf(RouteState.VeilProbing, RouteState.Offline)) {
            val outcome = routeOutcome(state, event, RouteMode.AUTO, underVpn = true, nowMs = 0)
            assertEquals(state, outcome.state)
            assertEquals(emptyList<RouteEffect>(), outcome.effects)
        }
    }
}

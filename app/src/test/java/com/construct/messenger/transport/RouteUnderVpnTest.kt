package com.construct.messenger.transport

import com.construct.messenger.transport.TransportRoute.Event
import com.construct.messenger.transport.TransportRoute.StreamMethod
import com.construct.messenger.transport.TransportRoute.Target
import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.construct_core.RouteEffect
import uniffi.construct_core.RouteMode
import uniffi.construct_core.RouteState
import uniffi.construct_core.RouteStreamFailure

/** Under a VPN, Auto stays direct; without one, and under On, nothing changes. */
class RouteUnderVpnTest {
    private val streamDied = Event.StreamFailed(StreamMethod.H2, RouteStreamFailure.MID_SESSION_TIMEOUT, Target.Direct)

    /** The tester's case: one direct stream dies mid-session. Mutation: ignoring the flag — VEIL. */
    @Test
    fun autoUnderVpnStaysDirectWhenAStreamDies() {
        val outcome = TransportRoute.reduce(RouteState.Direct(0u, 0u), streamDied, RouteMode.AUTO, routeConfig(underVpn = true), nowMs = 0)

        assertEquals(RouteState.Direct(2u, 2u), outcome.state)
        assertEquals(emptyList<RouteEffect>(), outcome.effects)
    }

    /** The rule against DPI that kills established streams still holds without a VPN. */
    @Test
    fun autoWithoutVpnStillEscalates() {
        val outcome = TransportRoute.reduce(RouteState.Direct(0u, 0u), streamDied, RouteMode.AUTO, routeConfig(underVpn = false), nowMs = 0)

        assertEquals(RouteState.VeilProbing, outcome.state)
    }

    /** On never goes direct, VPN or not. */
    @Test
    fun onUnderVpnStillGoesToTheFront() {
        val outcome = TransportRoute.reduce(RouteState.Direct(0u, 0u), Event.ManualReset, RouteMode.ON, routeConfig(underVpn = true), nowMs = 0)

        assertEquals(RouteState.VeilProbing, outcome.state)
    }
}

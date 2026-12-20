package com.construct.messenger.transport

import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.transport.TransportRoute.Event
import com.construct.messenger.transport.TransportRoute.Target
import com.construct.messenger.veil.VeilMode
import com.construct.messenger.veil.VeilProxy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import uniffi.construct_core.HeldFront
import uniffi.construct_core.RouteMode
import uniffi.construct_core.RouteStreamFailure

/**
 * The rule itself is tested in the core (`stream_open`). Here: that this app gives it the right
 * facts. Canon: iOS `StreamOpenWaitTests`.
 */
class StreamOpenWaitTest {
    private val wait = StreamOpenWait { 1_000_000 }
    private val veil = Target.Veil(40_000, "a:443")
    private val directFailed =
        Event.StreamFailed(TransportRoute.StreamMethod.H2, RouteStreamFailure.OPEN_TIMEOUT, Target.Direct)

    private fun front(untilS: Long = 2_000) = HeldFront("a:443", untilS, null, inUse = false, failing = false, disputed = false, unknown = false, askedInVain = 0u)

    private fun direct(mode: RouteMode = RouteMode.AUTO, mayEscalate: Boolean = true, front: HeldFront = front()) =
        wait.millis(Target.Direct, mode, mayEscalate) { listOf(front) }

    @Test
    fun withAFrontToGoToTheWaitIsShort() {
        assertEquals(2_000, direct())
        wait.note(directFailed)
        assertEquals(800, direct())
    }

    @Test
    fun withNowhereToGoItIsTheWholeWait() {
        wait.note(directFailed)
        assertEquals("VEIL is off", 20_000, direct(mode = RouteMode.OFF))
        assertEquals("under a VPN", 20_000, direct(mayEscalate = false))
        assertEquals("the ticket has ended", 20_000, direct(front = front(untilS = 999)))
        assertEquals("the tunnel itself", 20_000, wait.millis(veil, RouteMode.ON, true) { listOf(front()) })
    }

    /** Each front costs a keystore read. */
    @Test
    fun theFrontsAreReadOnlyWhereTheyDecide() {
        var reads = 0
        val fronts = { reads++; listOf(front()) }
        wait.millis(veil, RouteMode.AUTO, true, fronts)
        wait.millis(Target.Direct, RouteMode.OFF, true, fronts)
        wait.millis(Target.Direct, RouteMode.AUTO, false, fronts)
        assertEquals(0, reads)
        wait.millis(Target.Direct, RouteMode.AUTO, true, fronts)
        assertEquals(1, reads)
    }

    /** A stream that failed inside the tunnel says nothing of the direct path. */
    @Test
    fun whatBecameOfTheTwoWaysIsRemembered() {
        wait.note(Event.StreamFailed(TransportRoute.StreamMethod.VEIL, RouteStreamFailure.OPEN_TIMEOUT, veil))
        assertEquals(2_000, direct())
        wait.note(Event.ProxyStartFailed("a:443", "test"))
        assertEquals("no front came up", 20_000, direct())
        wait.note(Event.ProxyStarted("a:443", 40_000, restarted = true))
        assertEquals(2_000, direct())
        wait.note(directFailed)
        assertEquals(800, direct())
        wait.note(Event.NetworkPathChanged(reachable = true))
        assertEquals("another network starts afresh", 2_000, direct())
    }

    /** Mutation: drop `openWait.note(event)` from the router — the second wait stays short. */
    @Test
    fun theRouterTellsItWhatHappens() = runBlocking {
        val now = System.currentTimeMillis() / 1000
        val modes = MutableStateFlow(VeilMode.AUTO)
        val proxy: VeilProxy = mock {
            on { modeState } doReturn modes
            on { heldFronts() } doReturn listOf(front(untilS = now + 3_600))
        }
        val router = TransportRouter(mock(), proxy, mock<GrpcClient>(), TransportEvents())
        assertEquals(2_000, router.streamOpenWaitMs(Target.Direct))
        router.send(Event.ProxyStartFailed("a:443", "test"))
        assertEquals(20_000, router.streamOpenWaitMs(Target.Direct))
    }
}

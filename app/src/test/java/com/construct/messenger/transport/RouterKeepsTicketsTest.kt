package com.construct.messenger.transport

import com.construct.messenger.transport.TransportRoute.Event
import com.construct.messenger.transport.TransportRoute.Target
import com.construct.messenger.veil.VeilMode
import com.construct.messenger.veil.VeilProxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.timeout
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever

/** When the router looks at what VEIL tickets are due; what is asked is `VeilTicketKeeperTest`'s. */
class RouterKeepsTicketsTest {
    private val modes = MutableStateFlow(VeilMode.AUTO)
    private val veil: VeilProxy = mock { on { modeState } doReturn modes }
    private val router = TransportRouter(mock(), veil, mock(), TransportEvents())
    private val answered = Event.RpcSucceeded(Target.Direct, latencyMs = 50)

    /** Mutation: drop the interval — a look, with its keystore reads, for every call. */
    @Test
    fun aPathThatCarriesCallsIsLookedAtOnceInAWhile() = runBlocking<Unit> {
        repeat(3) { router.send(answered) }
        Thread.sleep(200)
        verifyBlocking(veil, timeout(2_000).times(1)) { keepTickets() }
    }

    /** Mutation: drop the cancel — the request outlives the switch. */
    @Test
    fun switchingVeilOffEndsTheRequestUnderWay() = runBlocking<Unit> {
        val asking = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        whenever(veil.keepTickets()).doSuspendableAnswer {
            asking.complete(Unit)
            try { awaitCancellation() } finally { ended.complete(Unit) }
        }
        router.send(answered)
        withTimeout(5_000) { asking.await() }
        modes.value = VeilMode.OFF
        router.setMode(VeilMode.OFF)
        withTimeout(5_000) { ended.await() }
    }
}

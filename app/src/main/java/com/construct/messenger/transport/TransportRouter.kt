package com.construct.messenger.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.transport.TransportRoute.Event
import com.construct.messenger.veil.VeilMode
import com.construct.messenger.veil.VeilProxy
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.construct_core.RouteConfig
import uniffi.construct_core.RouteEffect
import uniffi.construct_core.RouteEvent
import uniffi.construct_core.RouteMode
import uniffi.construct_core.RouteOutcome
import uniffi.construct_core.RouteState
import uniffi.construct_core.RouteStreamFailure
import uniffi.construct_core.StreamLinkNow
import uniffi.construct_core.routeDefaultConfig
import uniffi.construct_core.routeInitial

/**
 * Owns the route: feeds the core's rule ([TransportRoute]) what the wire shows and applies what it answers — the
 * proxy up or down, gRPC pointed at a port or the server, a fresh client, the end of a cooldown.
 * **Canon:** iOS `TransportRouter` (actor): serial `send`, the proxy start off the lock so the
 * machine keeps answering during a probe, and a generation so a superseded start is not adopted.
 */
@Singleton
class TransportRouter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val veil: VeilProxy,
    private val grpcClient: GrpcClient,
    private val events: TransportEvents,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val state = MutableStateFlow(routeInitial(veil.modeState.value.toRouteMode(), reachable = true))
    val route: StateFlow<RouteState> = state.asStateFlow()

    private var started = false
    private var generation = 0L
    private var startJob: Job? = null
    private var cooldownJob: Job? = null

    /** The last look at what tickets are due; switching VEIL off ends its request. */
    @Volatile private var ticketJob: Job? = null
    private var lastTicketLookMs = 0L

    private var networks = 0L
    private val streamRoutes = MutableStateFlow(StreamRoute(network = 0, channel = grpcClient.generation, state = state.value))

    /** Where the message stream is to go. After [send] returns it is what that event led to. */
    val streamRoute: StateFlow<StreamRoute> = streamRoutes.asStateFlow()

    /** The app's default network is a VPN: Auto does not escalate to VEIL ([routeConfig]). */
    @Volatile private var underVpn = false

    /** Once, when messaging starts: listen, and fire the start the initial state asks for. */
    fun start() {
        synchronized(this) {
            if (started) return
            started = true
        }
        scope.launch { events.events.collect { send(it) } }
        watchNetwork()
        Log.i(TAG, "route starts ${state.value.label()} (mode ${veil.modeState.value}, vpn $underVpn)")
        if (state.value == RouteState.VeilProbing) {
            scope.launch { mutex.withLock { beginProxyStart() } }
        } else {
            // While the direct path still works, so VEIL has a front when it is needed.
            keepTickets()
        }
    }

    suspend fun setMode(mode: VeilMode) {
        veil.saveMode(mode)
        send(Event.VeilModeChanged)
    }

    suspend fun send(event: Event) = mutex.withLock {
        val from = state.value
        val outcome = routeOutcome(from, event, veil.modeState.value.toRouteMode(), underVpn, System.currentTimeMillis())
        state.value = outcome.state
        if (from != outcome.state || outcome.effects.isNotEmpty()) {
            Log.i(TAG, "${from.label()} → ${outcome.state.label()} | $event | ${outcome.effects.map { it.label() }}")
        }
        for (effect in outcome.effects) apply(effect)
        if (event is Event.NetworkPathChanged) networks++
        // Last: the channels are those the effects left.
        streamRoutes.value = StreamRoute(networks, grpcClient.generation, outcome.state)
        when {
            event == Event.VeilModeChanged && veil.modeState.value == VeilMode.OFF -> ticketJob?.cancel()
            // A path carries calls: what is due can be asked over it. Through a fresh tunnel at once.
            outcome.state is RouteState.VeilActive && from !is RouteState.VeilActive -> keepTickets()
            event is Event.RpcSucceeded || event is Event.StreamOpened -> {
                val now = System.currentTimeMillis()
                if (now - lastTicketLookMs >= TICKET_LOOK_INTERVAL_MS) {
                    lastTicketLookMs = now
                    keepTickets()
                }
            }
        }
    }

    /** What the stream's machine asks beside an event. The fronts cost a keystore read each, and decide only here. */
    fun streamLinkNow(): StreamLinkNow {
        val mode = veil.modeState.value.toRouteMode()
        val mayEscalate = !underVpn
        val mayLeave = mode == RouteMode.AUTO && mayEscalate && state.value is RouteState.Direct
        return StreamLinkNow(
            ms = SystemClock.elapsedRealtime(),
            unixS = System.currentTimeMillis() / 1000,
            mode = mode,
            mayEscalate = mayEscalate,
            fronts = if (mayLeave) veil.heldFronts() else emptyList(),
        )
    }

    /** What the core says of a stream, as this app's [Event] with the [via] it ran over. */
    suspend fun streamReports(event: RouteEvent, via: TransportRoute.Target) {
        val method = if (via is TransportRoute.Target.Veil) TransportRoute.StreamMethod.VEIL else TransportRoute.StreamMethod.H2
        send(
            when (event) {
                is RouteEvent.StreamOpened -> Event.StreamOpened(method, via)
                is RouteEvent.StreamFailed -> Event.StreamFailed(method, event.failure, via)
                is RouteEvent.RpcFailed -> Event.RpcFailed(event.failure, via, event.foreground, event.lane)
                else -> error("the stream's machine reports only what its stream showed, not $event")
            },
        )
    }

    @Synchronized
    private fun keepTickets() {
        if (ticketJob?.isActive == true) return
        ticketJob = scope.launch { veil.keepTickets() }
    }

    private fun apply(effect: RouteEffect) {
        when (effect) {
            RouteEffect.InvalidateGrpcClient -> grpcClient.reconnect()
            is RouteEffect.SetVeilPort -> grpcClient.routeThrough(effect.port?.toInt())
            RouteEffect.RequestProxyStop -> {
                cooldownJob?.cancel()
                // An in-flight start is superseded: its result, if it comes, is torn down.
                generation++
                startJob?.cancel()
                startJob = null
                veil.stop()
            }
            RouteEffect.RequestProxyStart -> beginProxyStart()
            is RouteEffect.DemoteRelay -> veil.demote(effect.relay)
            is RouteEffect.ScheduleCooldownEnd -> {
                cooldownJob?.cancel()
                cooldownJob = scope.launch {
                    delay((effect.atMs - System.currentTimeMillis()).coerceAtLeast(0))
                    send(Event.CooldownElapsed)
                }
            }
        }
    }

    /** Off the lock: `veil_start` blocks for the whole probe, and the machine must keep answering. */
    private fun beginProxyStart() {
        val mine = ++generation
        startJob?.cancel()
        startJob = scope.launch {
            val result = veil.start()
            val current = mutex.withLock { mine == generation }
            // Superseded: dropped, not stopped. What superseded it took the tunnel down already
            // (RequestProxyStop) or will as it starts (VeilProxy starts replace what is up); a
            // stop from here reached whichever tunnel was current by then — the newer one too.
            if (!current) return@launch
            send(
                when (result) {
                    is VeilProxy.StartResult.Up -> Event.ProxyStarted(result.relay, result.port, restarted = true)
                    is VeilProxy.StartResult.Failed -> Event.ProxyStartFailed(result.relay, result.reason)
                },
            )
            // On a failure, fetch a replacement without delaying the event into cooldown; on
            // success, make sure a spare is on hand for the next block.
            keepTickets()
        }
    }

    /** Interface switch, VPN on/off, loss of network: the route starts over from the mode. */
    private fun watchNetwork() {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        var last: Network? = cm.activeNetwork
        underVpn = last?.let { cm.getNetworkCapabilities(it) }?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (network == last) return
                last = network
                veil.onNetworkChanged() // old failure counts say nothing about the new path
                events.post(Event.NetworkPathChanged(reachable = true))
            }

            override fun onLost(network: Network) {
                if (network != last) return
                last = null
                veil.onNetworkChanged()
                events.post(Event.NetworkPathChanged(reachable = false))
            }

            // Follows every onAvailable (API 26+), and the default callback hears only the
            // default network: this is where a VPN coming up is seen.
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                if (vpn == underVpn) return
                underVpn = vpn
                Log.i(TAG, if (vpn) "default network is a VPN: Auto stays direct" else "default network is not a VPN")
            }
        })
    }

    private fun VeilMode.toRouteMode() = when (this) {
        VeilMode.OFF -> RouteMode.OFF
        VeilMode.AUTO -> RouteMode.AUTO
        VeilMode.ON -> RouteMode.ON
    }

    private companion object {
        const val TAG = "Transport"

        /** A look reads the tickets of every front; calls succeed far more often than one is due. */
        const val TICKET_LOOK_INTERVAL_MS = 10_000L
    }
}

/**
 * Under a VPN, Auto stays on the direct path (vault `decisions/auto-under-vpn-stays-direct.md`).
 * VEIL's traffic runs inside the same VPN, so it routes around nothing the VPN does not, and a VPN
 * that drops connections killed streams through the front as often as direct ones: a tester's
 * OnePlus, 2026-10-18..20, 27 escalations and a reconnect every few minutes for hours. On is
 * untouched — it never reaches the direct state this switch governs.
 */
internal fun routeConfig(underVpn: Boolean) = routeDefaultConfig().copy(allowDirectToVeilEscalation = !underVpn)

/**
 * Android's channel recovery around the shared route decision. Cancelling a silent gRPC call
 * leaves OkHttp's HTTP/2 connection in place, so the next stream can reuse the same blackholed
 * socket. If the route stays direct (Auto under VPN, Off, or below Auto's escalation threshold),
 * replace the channels before retrying. The route decision and its failure count stay intact.
 */
internal fun routeOutcome(
    state: RouteState,
    event: Event,
    mode: RouteMode,
    underVpn: Boolean,
    nowMs: Long,
): RouteOutcome {
    val outcome = TransportRoute.reduce(state, event, mode, routeConfig(underVpn), nowMs)
    val silentDirectStream = event is Event.StreamFailed && event.via == TransportRoute.Target.Direct &&
        (event.failure == RouteStreamFailure.OPEN_TIMEOUT || event.failure == RouteStreamFailure.MID_SESSION_TIMEOUT)
    if (outcome.state !is RouteState.Direct || !silentDirectStream) return outcome
    return outcome.copy(effects = (outcome.effects + RouteEffect.InvalidateGrpcClient).distinct())
}

package com.construct.messenger.transport

import uniffi.construct_core.RouteConfig
import uniffi.construct_core.RouteEffect
import uniffi.construct_core.RouteEvent
import uniffi.construct_core.RouteLane
import uniffi.construct_core.RouteMode
import uniffi.construct_core.RouteOutcome
import uniffi.construct_core.RouteRpcFailure
import uniffi.construct_core.RouteState
import uniffi.construct_core.RouteStreamFailure
import uniffi.construct_core.RouteVia
import uniffi.construct_core.routeDefaultConfig
import uniffi.construct_core.routeStep

/**
 * What this app tells the core's route rule (`route_step`): which path the next call takes, the
 * server directly or a VEIL front, is decided there, the same for iOS and Android (vault
 * `decisions/a-front-that-does-not-answer-is-left.md`). Until 2026-12-19 the rule was written here
 * as well. An [Event] keeps what only our log reads — a latency, a reason — and drops it on the way.
 *
 * Times are Unix milliseconds.
 */
object TransportRoute {

    sealed interface Target {
        data object Direct : Target
        data class Veil(val port: Int, val relay: String) : Target
    }

    enum class StreamMethod { QUIC, H2, VEIL }

    sealed interface Event {
        data class RpcSucceeded(val via: Target, val latencyMs: Int, val lane: RouteLane = RouteLane.AUTH) : Event
        /** [foreground]: a user-visible call; background maintenance does not move the path. */
        data class RpcFailed(val failure: RouteRpcFailure, val via: Target, val foreground: Boolean, val lane: RouteLane = RouteLane.AUTH) : Event
        data class StreamOpened(val method: StreamMethod, val via: Target) : Event
        data class StreamFailed(val method: StreamMethod, val failure: RouteStreamFailure, val via: Target) : Event
        data class NetworkPathChanged(val reachable: Boolean) : Event
        /** The mode changed; the new one is the `mode` argument. */
        data object VeilModeChanged : Event
        data object VeilConfigChanged : Event
        data object BackgroundWake : Event
        data class ProxyStarted(val relay: String, val port: Int, val restarted: Boolean) : Event
        data class ProxyStartFailed(val relay: String?, val reason: String) : Event
        data class FrontDialFinished(val front: Target.Veil, val connected: Boolean) : Event
        data object CooldownElapsed : Event
        data object ManualReset : Event
    }

    fun reduce(state: RouteState, event: Event, mode: RouteMode, config: RouteConfig = routeDefaultConfig(), nowMs: Long): RouteOutcome =
        routeStep(state, event.toCore(), mode, config, nowMs)

    internal fun Event.toCore(): RouteEvent = when (this) {
        is Event.RpcSucceeded -> RouteEvent.RpcSucceeded(via.toCore(), lane)
        is Event.RpcFailed -> RouteEvent.RpcFailed(failure, via.toCore(), foreground, lane)
        is Event.StreamOpened -> RouteEvent.StreamOpened(via.toCore())
        is Event.StreamFailed -> RouteEvent.StreamFailed(failure, via.toCore())
        is Event.NetworkPathChanged -> RouteEvent.NetworkPathChanged(reachable)
        Event.VeilModeChanged -> RouteEvent.VeilModeChanged
        Event.VeilConfigChanged -> RouteEvent.VeilConfigChanged
        Event.BackgroundWake -> RouteEvent.BackgroundWake
        is Event.ProxyStarted -> RouteEvent.ProxyStarted(relay, port.toUShort(), restarted)
        is Event.ProxyStartFailed -> RouteEvent.ProxyStartFailed
        is Event.FrontDialFinished -> if (connected) {
            RouteEvent.FrontDialed(front.relay, front.port.toUShort())
        } else {
            RouteEvent.FrontDialFailed(front.relay, front.port.toUShort())
        }
        Event.CooldownElapsed -> RouteEvent.CooldownElapsed
        Event.ManualReset -> RouteEvent.ManualReset
    }

    private fun Target.toCore() = if (this is Target.Veil) RouteVia.VEIL else RouteVia.DIRECT
}

/** For the log: the generated objects print as a class name and a hash. */
internal fun RouteState.label(): String = when (this) {
    RouteState.Offline -> "Offline"
    RouteState.VeilProbing -> "VeilProbing"
    else -> toString()
}

internal fun RouteEffect.label(): String = when (this) {
    RouteEffect.InvalidateGrpcClient -> "InvalidateGrpcClient"
    RouteEffect.RequestProxyStart -> "RequestProxyStart"
    RouteEffect.RequestProxyStop -> "RequestProxyStop"
    else -> toString()
}

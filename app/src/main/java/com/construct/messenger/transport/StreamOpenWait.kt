package com.construct.messenger.transport

import uniffi.construct_core.HeldFront
import uniffi.construct_core.RouteMode
import uniffi.construct_core.StreamOpenEvent
import uniffi.construct_core.StreamOpenMemory
import uniffi.construct_core.StreamOpenPath
import uniffi.construct_core.streamOpenAfter
import uniffi.construct_core.streamOpenDeadlineMs

/**
 * How long a message stream may take to open. The rule is the core's ([streamOpenDeadlineMs]):
 * short only when the next attempt takes another way, else 20 s. This holds what the rule
 * remembers and reads the facts it needs. **Canon:** iOS `StreamOpenWait`; vault
 * `decisions/short-wait-only-with-somewhere-to-go.md`.
 */
internal class StreamOpenWait(private val nowMs: () -> Long = System::currentTimeMillis) {
    private var memory = StreamOpenMemory(directFailed = false, veilFailed = false)

    @Synchronized
    fun note(event: TransportRoute.Event) {
        memory = streamOpenAfter(memory, openEventOf(event) ?: return)
    }

    /** [fronts] is read only where it decides: it costs a keystore read for each front. */
    fun millis(via: TransportRoute.Target, mode: TransportRoute.Mode, mayEscalate: Boolean, fronts: () -> List<HeldFront>): Long {
        val direct = via == TransportRoute.Target.Direct
        val held = if (direct && mode == TransportRoute.Mode.AUTO && mayEscalate) fronts() else emptyList()
        val coreMode = when (mode) {
            TransportRoute.Mode.OFF -> RouteMode.OFF
            TransportRoute.Mode.AUTO -> RouteMode.AUTO
            TransportRoute.Mode.ON -> RouteMode.ON
        }
        val path = if (direct) StreamOpenPath.DIRECT else StreamOpenPath.VEIL
        return streamOpenDeadlineMs(path, coreMode, mayEscalate, synchronized(this) { memory }, held, nowMs() / 1000).toLong()
    }
}

/** What a route event says of the two ways a stream may open; null for most. */
internal fun openEventOf(event: TransportRoute.Event): StreamOpenEvent? = when (event) {
    is TransportRoute.Event.StreamFailed ->
        StreamOpenEvent.DIRECT_STREAM_FAILED.takeIf { event.via == TransportRoute.Target.Direct }
    is TransportRoute.Event.ProxyStarted -> StreamOpenEvent.VEIL_STARTED
    is TransportRoute.Event.ProxyStartFailed -> StreamOpenEvent.VEIL_START_FAILED
    is TransportRoute.Event.NetworkPathChanged -> StreamOpenEvent.NETWORK_CHANGED
    else -> null
}

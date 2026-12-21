package com.construct.messenger.veil

import android.content.Context
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.transport.TransportEvents
import com.construct.messenger.transport.TransportRoute
import com.sun.jna.Memory
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import uniffi.construct_core.FrontCandidate
import uniffi.construct_core.HeldFront
import uniffi.construct_core.RouteRpcFailure
import uniffi.construct_core.frontDialOrder

/** What the last start did, for the Network screen. Which path is in use is the router's state. */
data class VeilStartInfo(
    val relay: String? = null,
    val method: VeilMethod? = null,
    val latencyMs: Int? = null,
    /** Why the last start failed, as construct-veil named it; null once one succeeds. */
    val lastError: String? = null,
)

/**
 * The VEIL proxy as an effector: bring a tunnel up, tear it down, say whether it lives. It decides
 * nothing — when to start and stop is `TransportRouter`'s, from the mode and what the wire shows.
 * **Canon:** iOS `VeilProxyManager` (mode, relay state) + `NativeVeilRuntime` (the FFI).
 */
@Singleton
class VeilProxy @Inject constructor(
    @ApplicationContext private val context: Context,
    private val fronts: VeilFrontStore,
    private val tickets: VeilTicketKeeper,
    private val keystore: KeystoreManager,
    private val accessKey: VeilAccessKey,
    private val modes: VeilModeStore,
    private val events: TransportEvents,
    private val scoringKey: VeilScoringKey,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val modeState: StateFlow<VeilMode> get() = modes.state
    private val info = MutableStateFlow(VeilStartInfo())
    val startInfo: StateFlow<VeilStartInfo> = info.asStateFlow()

    /** Native-TLS veil-front dialer (Conscrypt). Used only when [nativeTlsEnabled]. */
    private val externalDialer = VeilFrontExternalDialer(onKeyMet = fronts::met, onListenerLost = { port, relay ->
        // The same verdict a refused loopback connection gets: the proxy is gone, replace it.
        events.post(
            TransportRoute.Event.RpcFailed(
                RouteRpcFailure.STALE_LOCAL_PROXY, TransportRoute.Target.Veil(port, relay), foreground = true,
            ),
        )
    }, onDialFinished = { port, relay, connected ->
        events.post(TransportRoute.Event.FrontDialFinished(TransportRoute.Target.Veil(port, relay), connected))
    })

    /** Which tunnel is up: the Conscrypt listener or the rustls coordinator. They answer liveness differently. */
    @Volatile private var nativeUp = false

    private val standings = FrontStandings()

    fun saveMode(value: VeilMode) = modes.save(value)

    /**
     * Terminate veil-front TLS in Conscrypt (a genuine Android ClientHello) instead of
     * rustls-Chrome131. **Default on** — validated 2026-10-09 on a real device (Redmi, Android 11)
     * against the production relay: exporter parity with the relay's rustls, a mainstream-Conscrypt
     * ClientHello (not the Chrome131 oddball), end-to-end key-bound AUTH, and bucket-aligned L4. The
     * rustls path stays the automatic fallback when the dial / SPKI pin / bind fails. Canon: iOS
     * `veil_front_native_tls` (default on since #141).
     */
    fun nativeTlsEnabled(): Boolean = prefs.getBoolean(KEY_NATIVE_TLS, true)

    fun setNativeTls(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NATIVE_TLS, enabled).apply()
    }

    sealed interface StartResult {
        data class Up(val relay: String, val port: Int) : StartResult
        data class Failed(val relay: String?, val reason: String) : StartResult
    }

    /**
     * Tickets if there are none, then the race of the fronts ([FrontRace]). Does not route
     * anything: the router points gRPC at the port when it adopts the result.
     */
    suspend fun start(): StartResult = serialStarts.run { startNow() }

    private val serialStarts = SerialStart(::stop)

    private suspend fun startNow(): StartResult {
        // No front is bundled (`VeilFrontStore`). With none to dial — none learned, or no ticket
        // alive — ask the server over the path that works now; failing that, say so plainly.
        var candidates = dialable()
        if (candidates.isEmpty()) {
            tickets.keep(inUse = null, failing = standings.failing())
            candidates = dialable()
        }
        if (candidates.isEmpty()) return failed(null, if (fronts.preferred() == null) NO_FRONT else NO_TICKET)

        val byAddress = candidates.associateBy { it.address }
        val order = frontDialOrder(candidates.map(::candidate))
        // A failed start is followed by a request for tickets, so a replacement is fetched without
        // delaying the failure event into cooldown.
        return dialKeepingResult({ race(order, byAddress) }) { if (it is StartResult.Up) stop() }!!
    }

    private fun candidate(dial: Dial) = FrontCandidate(
        address = dial.address,
        spki = dial.relay.spkiHex,
        failures = standings.failures(dial.address).toUInt(),
        silent = standings.isSilent(dial.address),
        disputed = dial.disputed,
    )

    /** What a front came up by. */
    private sealed interface Tunnel {
        class Handshaken(val ssl: SSLSocket) : Tunnel
        class Rustls(val outcome: Outcome) : Tunnel
    }

    /** Dials the fronts as the core says and puts the first that comes up to work. Blocks. */
    private fun race(order: List<String>, dials: Map<String, Dial>): StartResult {
        val native = nativeTlsEnabled()
        val outcome = FrontRace<Tunnel>(
            native = { address, opened ->
                if (!native) throw IOException("native TLS is off")
                Tunnel.Handshaken(externalDialer.handshake(dials.getValue(address).relay, opened))
            },
            fallback = { address ->
                Log.w(TAG, "no front came up natively; $address through rustls")
                val started = startNative(dials.getValue(address))
                if (started.port <= 0) throw IOException(started.error ?: "veil_start failed")
                Tunnel.Rustls(started)
            },
            discard = { if (it is Tunnel.Handshaken) runCatching { it.ssl.close() } },
        ).run(order)
        standings.note(outcome.results)
        val won = outcome.won ?: return failed(null, outcome.error?.message ?: NO_FRONT)
        return putToWork(dials.getValue(won), outcome.value!!)
    }

    private fun putToWork(dial: Dial, tunnel: Tunnel): StartResult {
        val relay = dial.relay
        val keyBound = dial.keyBound
        when (tunnel) {
            is Tunnel.Handshaken -> {
                val port = externalDialer.start(
                    relay, tunnel.ssl, dial.bearerB64, keyBound?.capabilityB64.orEmpty(), keyBound?.veilSkHex.orEmpty(),
                ) ?: return failed(relay, "no local port")
                nativeUp = true
                info.value = VeilStartInfo(relay.address, VeilMethod.VEIL_FRONT, latencyMs = null, lastError = null)
                Log.i(TAG, "VEIL up: ${relay.address} via VEIL_FRONT (native Conscrypt), local :$port, key-bound ${keyBound != null}")
                return StartResult.Up(relay.address, port)
            }
            is Tunnel.Rustls -> {
                val up = tunnel.outcome
                nativeUp = false
                info.value = VeilStartInfo(relay.address, up.method, up.latencyMs, lastError = null)
                Log.i(TAG, "VEIL up: ${relay.address} via ${up.method} in ${up.latencyMs}ms, local :${up.port}, key-bound ${keyBound != null}")
                return StartResult.Up(relay.address, up.port)
            }
        }
    }

    /** A front and the tickets alive for it: at least one. */
    private class Dial(val relay: VeilRelay, val disputed: Boolean, val bearerB64: String, val keyBound: KeyBound?) {
        val address get() = relay.address
    }

    private class KeyBound(val capabilityB64: String, val veilSkHex: String)

    /** Newest first, as `frontDialOrder` takes them. */
    private fun dialable(nowSeconds: Long = System.currentTimeMillis() / 1000): List<Dial> =
        fronts.all().mapNotNull { front ->
            val bearer = keystore.veilCapability(front.address)?.takeIf { it.second > nowSeconds }?.first
            val keyBound = keystore.veilKeyBoundCapability(front.address)?.takeIf { it.second > nowSeconds }?.first
            if (bearer == null && keyBound == null) return@mapNotNull null
            Dial(front.relay, fronts.isDisputed(front), bearer.orEmpty(), keyBound?.let { KeyBound(it, accessKey.get().seedHex) })
        }

    /** Get or renew the tickets this device dials fronts with, if any is due; nothing with VEIL off. */
    suspend fun keepTickets() {
        if (modes.state.value == VeilMode.OFF) return
        tickets.keep(inUse = info.value.relay, failing = standings.failing())
    }

    /** The fronts held, for the rule that decides how long a direct stream may take to open. */
    fun heldFronts(): List<HeldFront> = tickets.heldFronts(inUse = info.value.relay, failing = standings.failing())

    /**
     * The route is leaving this front for its own fault: count it as a failed dial, so the next
     * [start] tries the others first. A later successful dial of it forgives it, as any failure is.
     */
    fun demote(address: String) {
        standings.failed(address)
    }

    /** Network path changed: old failures say nothing about the new path — start the counts over. */
    fun onNetworkChanged() = standings.clear()

    fun stop() {
        nativeUp = false
        runCatching { externalDialer.stop() } // closes the native listener + live Conscrypt sessions
        runCatching { VeilLib.INSTANCE.veil_stop() }
        info.update { it.copy(relay = null, method = null, latencyMs = null) }
    }

    /**
     * Whether the tunnel gRPC points at still lives. `veil_is_alive` asks the rustls coordinator,
     * which the Conscrypt path never starts — asked alone it said "dead" for every stall over a
     * healthy native tunnel, and each one was replaced as a hard failure.
     */
    fun isAlive(): Boolean = tunnelAlive(nativeUp, externalDialer.isListening) {
        runCatching { VeilLib.INSTANCE.veil_is_alive() != 0 }.getOrDefault(false)
    }

    private fun failed(relay: VeilRelay?, reason: String): StartResult {
        Log.e(TAG, "VEIL start via ${relay?.address ?: "no front"} failed: $reason")
        info.value = VeilStartInfo(lastError = reason)
        return StartResult.Failed(relay?.address, reason)
    }

    private class Outcome(val port: Int, val method: VeilMethod?, val latencyMs: Int, val error: String?)

    private fun startNative(dial: Dial): Outcome {
        val relay = dial.relay
        // Key-bound when there is one — `veil_start` then signs with `veil_sk` and ignores the
        // bearer field. The bearer one is still what opens the first tunnel on a new device.
        val keyBound = dial.keyBound
        val lib = VeilLib.INSTANCE
        val scoreKey = scoringKey.get()
        val scoreKeyMem = Memory(scoreKey.size.toLong()).also { it.write(0, scoreKey, 0, scoreKey.size) }
        val request = VeilStartRequest.ByValue().apply {
            relay_addr = relay.address
            bundle = "" // obfs4 bridge line: obfs4 is disabled below, as on iOS.
            tls_sni = relay.sni
            spki_hex = relay.spkiHex
            host_header = ""
            wt_base_path = ""
            allowed_methods = VeilMethod.DISABLED_EXCEPT_VEIL_FRONT
            // Method scores survive restarts; the file is this device's, not a backup's.
            scores_path = File(context.noBackupFilesDir, SCORES_FILE).absolutePath
            veil_front_ticket_b64 = dial.bearerB64
            // Empty = AUTH v3 not configured: the relay is authenticated with the bearer ticket.
            veil_capability_v2_b64 = keyBound?.capabilityB64.orEmpty()
            veil_sk_hex = keyBound?.veilSkHex.orEmpty()
            scoring_key = scoreKeyMem
            scoring_key_len = SizeT(scoreKey.size.toLong())
        }
        val out = VeilStartResult()
        val rc = runCatching { lib.veil_start(request, out) }.getOrElse {
            return Outcome(0, null, 0, "veil_start threw: ${it.message}")
        }
        val port = out.port.toInt() and 0xFFFF
        if (rc != 0 || port == 0) return Outcome(0, null, 0, lastError(lib) ?: "veil_start rc=$rc")
        return Outcome(port, VeilMethod.of(out.method.toInt()), out.latency_ms, null)
    }

    private fun lastError(lib: VeilLib): String? = runCatching {
        val buf = ByteArray(ERROR_BUFFER)
        val len = lib.veil_last_error(buf, SizeT(buf.size.toLong())).toLong().toInt()
        if (len <= 0) null else String(buf, 0, minOf(len, buf.size - 1), Charsets.UTF_8)
    }.getOrNull()

    companion object {
        /** [StartResult.Failed.reason] when no front has been learned; the Network screen names it. */
        const val NO_FRONT = "no VEIL front: import a veil-config link"
        private const val NO_TICKET = "no live ticket for any VEIL front"
        private const val TAG = "VEIL"
        private const val PREFS = "veil_prefs"
        private const val KEY_NATIVE_TLS = "native_tls"
        private const val SCORES_FILE = "veil_scores.sqlite"
        private const val ERROR_BUFFER = 512
    }
}

internal fun tunnelAlive(nativeUp: Boolean, nativeListening: Boolean, coordinatorAlive: () -> Boolean): Boolean =
    if (nativeUp) nativeListening else coordinatorAlive()

package com.construct.messenger.veil

import com.construct.messenger.diagnostics.Log
import io.grpc.Status
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import uniffi.construct_core.FrontAsk
import uniffi.construct_core.FrontTicket
import uniffi.construct_core.HeldFront
import uniffi.construct_core.nextFrontAsk

/**
 * Gets the tickets this device dials VEIL fronts with, and keeps them from running out. Which
 * front to ask the server by, and for which ticket, is the core's rule ([nextFrontAsk]); this says
 * what the device holds, how often to ask, and keeps what was answered. Until 2026-12 the rule was
 * here, and a front the server had retired was asked by every ten minutes while the count of
 * spares stayed short (vault `decisions/short-wait-only-with-somewhere-to-go.md`).
 * **Canon:** iOS `VeilTicketKeeper`.
 */
@Singleton
class VeilTicketKeeper internal constructor(
    private val source: VeilTicketSource,
    private val nowMs: () -> Long,
) {
    @Inject constructor(source: VeilTicketIssue) : this(source, System::currentTimeMillis)

    private enum class Kind { DUE, SPARES, UNNAMED }

    private val lock = Mutex()
    private val lastAskMs = ConcurrentHashMap<Kind, Long>()

    // Of this process only: what the server answered is not written down
    // (`decisions/no-client-side-network-learning.md`).
    private val unknown: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val askedInVain = ConcurrentHashMap<String, Int>()

    /** The fronts as the core's rules read them. [inUse]: the one that carries the traffic; [failing]: the last dial to them failed. */
    fun heldFronts(inUse: String?, failing: Set<String>): List<HeldFront> = source.addresses().map {
        HeldFront(
            address = it,
            bearerUntilS = source.bearerUntil(it),
            keyBoundUntilS = source.keyBoundUntil(it),
            inUse = it == inUse,
            failing = it in failing,
            disputed = source.isDisputed(it),
            unknown = it in unknown,
            askedInVain = (askedInVain[it] ?: 0).toUInt(),
        )
    }

    /**
     * Ask for what is due, if anything is, and wait for the answer. Safe to call often: one request
     * at a time, and no sooner than the interval of its kind.
     */
    suspend fun keep(inUse: String?, failing: Set<String>) {
        // Every request here needs a session; without one it would only spend the interval.
        if (!source.isSignedIn() || !lock.tryLock()) return
        try {
            val held = heldFronts(inUse, failing)
            val now = nowMs()
            val ask = nextFrontAsk(held, now / 1000)
            val (kind, intervalMs) = when (ask) {
                FrontAsk.NoneDue -> return
                // A device with no way out yet asks often; one whose fronts were all retired
                // minds the three links a day an account gets.
                FrontAsk.Unnamed -> Kind.UNNAMED to if (held.isEmpty()) FIRST_FRONT_INTERVAL_MS else UNNAMED_INTERVAL_MS
                is FrontAsk.By -> if (ask.ticket == FrontTicket.SPARES) Kind.SPARES to SPARE_INTERVAL_MS else Kind.DUE to DUE_INTERVAL_MS
            }
            lastAskMs[kind]?.let { if (now - it < intervalMs) return }
            lastAskMs[kind] = now
            perform(ask)
        } finally {
            lock.unlock()
        }
    }

    private suspend fun perform(ask: FrontAsk) {
        try {
            when (ask) {
                FrontAsk.NoneDue -> Unit
                FrontAsk.Unnamed -> {
                    Log.i(TAG, "tickets: no front the server knows — asking for one")
                    received(source.askUnnamed())
                }
                is FrontAsk.By -> {
                    Log.i(TAG, "tickets: asking by ${ask.address} for ${ask.ticket}")
                    val stored = source.ask(ask.address, ask.ticket)
                    received(stored)
                    if (ask.address !in stored) inVain(ask.address)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Stopped by us, seen as a failed call: it says nothing about the front.
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "tickets: ${(ask as? FrontAsk.By)?.address ?: "a new front"}: ${e.message}")
            if (ask !is FrontAsk.By) return
            inVain(ask.address)
            if (Status.fromThrowable(e).code == Status.Code.NOT_FOUND) unknown += ask.address
        }
    }

    private fun inVain(address: String) {
        askedInVain.merge(address, 1, Int::plus)
    }

    private fun received(addresses: List<String>) {
        unknown -= addresses.toSet()
        addresses.forEach(askedInVain::remove)
    }

    internal companion object {
        private const val TAG = "VEIL"

        /** Between asks for a ticket that is due. A voucher's lasts 45 minutes, so it must be short. */
        const val DUE_INTERVAL_MS = 60_000L
        const val SPARE_INTERVAL_MS = 10 * 60_000L
        const val FIRST_FRONT_INTERVAL_MS = 10 * 60_000L
        const val UNNAMED_INTERVAL_MS = 8 * 60 * 60_000L
    }
}

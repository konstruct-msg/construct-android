package com.construct.messenger.stealth

import com.construct.messenger.crypto.ServerTrust
import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.diagnostics.Log
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import shared.proto.services.v1.ServerTrustServiceOuterClass.GetServerTrustRequest
import uniffi.construct_core.ReceivingOpenResult
import uniffi.construct_core.ServerTrustNeed
import uniffi.construct_core.serverTrustAskDue

/**
 * Asks for the delegations of the server's signing keys when the core's rule says it is time
 * ([serverTrustAskDue]), one ask at a time.
 *
 * Over gRPC in every VEIL mode: under On the call rides the tunnel, and `/.well-known` may not be
 * fetched at all (vault `decisions/veil-on-never-goes-direct.md`). Until 2026-12-30 they came only
 * from there, at launch and once a day at most; under On never, and nothing asked when one was
 * missing, so a first message signed with a new key waited with nobody to bring it (todo 479).
 *
 * **Canon:** iOS `ServerTrustRefresh`.
 */
@Singleton
class ServerTrustRefresh internal constructor(
    private val keys: ServerKeysProvider,
    private val ask: suspend () -> List<ByteArray>,
) {
    @Inject
    constructor(grpc: GrpcClient, keys: ServerKeysProvider) : this(
        keys,
        {
            grpc.serverTrust.getServerTrust(GetServerTrustRequest.getDefaultInstance())
                .delegationsList.map { it.toByteArray() }
        },
    )

    private val mutex = Mutex()

    @Volatile
    private var ended = 0

    /**
     * Returns when the server has answered, or at once when there is nothing to ask. An ask
     * already under way serves this need too, whichever way it ends.
     */
    suspend fun ifDue(need: ServerTrustNeed) {
        val seen = ended
        mutex.withLock {
            if (ended != seen) return
            if (!serverTrustAskDue(need, keys.trustAnsweredAt(), System.currentTimeMillis() / 1000)) return
            try {
                keys.storeServerTrust(ask())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "server trust not refreshed — the held delegations stand", e)
            } finally {
                ended++
            }
        }
    }

    /**
     * [open], and once more when it waited for a server key and asking brought another set of them.
     * Nothing is spent by an open that waits. The set is compared, not the answer: the one that
     * came may be from an ask that ended while [open] ran.
     */
    suspend fun openHoldingTheKey(open: (ServerTrust) -> ReceivingOpenResult): ReceivingOpenResult {
        val before = keys.trust()
        val first = open(before)
        if (!first.awaitingServerKey) return first
        ifDue(ServerTrustNeed.KEY_MISSING)
        val now = keys.trust()
        return if (sameDelegations(before, now)) first else open(now)
    }

    private fun sameDelegations(a: ServerTrust, b: ServerTrust): Boolean =
        a.delegations.size == b.delegations.size &&
            a.delegations.zip(b.delegations).all { (x, y) -> x.contentEquals(y) }

    private companion object {
        const val TAG = "ServerTrustRefresh"
    }
}

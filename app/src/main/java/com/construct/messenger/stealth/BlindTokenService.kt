package com.construct.messenger.stealth

import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.diagnostics.Log
import com.google.protobuf.ByteString
import io.grpc.Status
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import shared.proto.services.v1.AuthServiceOuterClass.IssueTokensRequest
import uniffi.construct_core.PrivacyPassBootstrap
import uniffi.construct_core.PrivacyPassGate
import uniffi.construct_core.PrivacyPassOutcome
import uniffi.construct_core.TokenBatch
import uniffi.construct_core.TokenBatchException
import uniffi.construct_core.TokenIssuance
import uniffi.construct_core.privacyPassBatchSize
import uniffi.construct_core.privacyPassColdFillContinues
import uniffi.construct_core.privacyPassOutcomeOfStatus
import uniffi.construct_core.privacyPassTokenWaitMs

/**
 * Privacy Pass issuance: when to ask the issuer is **the core's** rule (`TokenIssuance`,
 * construct-docs todo 378, B2), the same on iOS and construct-client; here, the `IssueTokens` call
 * and the waiting.
 *
 * A token goes with every sealed envelope that carries no credential, so the wallet is a bank kept
 * toward the core's target, topped up after every spend, paced between successful batches, and held
 * back only when the issuer refuses.
 */
@Singleton
class BlindTokenService @Inject constructor(
    private val grpcClient: GrpcClient,
    private val wallet: TokenWalletService,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val issuance = TokenIssuance()
    @Volatile private var inFlight: Deferred<Unit>? = null

    /** The last issuance attempt, for the diagnostic log. */
    @Volatile var lastOutcome: PrivacyPassOutcome? = null
        private set

    /**
     * At start and on every reconnect: a cold wallet fills toward the bank in as many batches as
     * it has room for, a low one pulls one batch at the usual pace, a banked one nothing.
     */
    suspend fun bootstrapInitialBatch() {
        when (val action = issuance.bootstrap(wallet.balance(), now())) {
            PrivacyPassBootstrap.Skip -> return
            PrivacyPassBootstrap.Bank -> replenish()
            is PrivacyPassBootstrap.ColdStart -> {
                Log.i(TAG, "cold start: up to ${action.batches} batch(es)")
                repeat(action.batches.toInt()) {
                    val before = wallet.balance()
                    val batch = lock.withLock {
                        if (issuance.isInFlight()) return
                        issuance.coldBatch()
                        startLocked(before)
                    }
                    batch.await()
                    if (!privacyPassColdFillContinues(before, wallet.balance())) return
                }
            }
        }
    }

    /** One batch, unless one is running or the gate holds it. Returns when it is done or skipped. */
    suspend fun replenish() {
        val batch = lock.withLock {
            val balance = wallet.balance()
            if (issuance.claim(balance, now()) == PrivacyPassGate.START) startLocked(balance) else null
        }
        batch?.await()
    }

    /**
     * The server just refused an envelope's payment: whatever pacing or back-off is held is stale
     * by definition. The core clears both, and a batch is pulled so the one retry has a token.
     */
    suspend fun forceReplenish() {
        issuance.force()
        replenish()
    }

    /** After a spend: chase the bank without holding up the send. Cheap: the gate decides. */
    fun topUpSoon() {
        scope.launch { runCatching { replenish() } }
    }

    /**
     * Give a send that needs a token the chance of one, for at most the core's wait. A burst that
     * outran the wallet used to step over a batch already in flight and go without. Never waits
     * on a back-off: the issuer already answered.
     */
    suspend fun ensureTokenAvailable(timeoutMs: Long = privacyPassTokenWaitMs()): Boolean {
        if (wallet.balance() > 0u) return true
        val batch = lock.withLock {
            val balance = wallet.balance()
            when (issuance.claim(balance, now())) {
                PrivacyPassGate.START -> startLocked(balance)
                PrivacyPassGate.WAIT_FOR_IN_FLIGHT -> inFlight
                PrivacyPassGate.BLOCKED_BY_BACKOFF, PrivacyPassGate.BLOCKED_BY_PACING, PrivacyPassGate.BANKED -> null
            }
        } ?: return false
        withTimeoutOrNull(timeoutMs) { batch.await() }
        return wallet.balance() > 0u
    }

    /** The core has marked a batch in flight; it ends, whatever happens, with [TokenIssuance.ended]. */
    private fun startLocked(balance: UInt): Deferred<Unit> =
        scope.async { perform(privacyPassBatchSize(balance)) }.also { inFlight = it }

    private suspend fun perform(n: UInt) {
        var outcome: PrivacyPassOutcome = PrivacyPassOutcome.Transport
        try {
            outcome = PrivacyPassOutcome.Issued(issue(n))
            Log.i(TAG, "deposited $outcome (balance=${wallet.balance()})")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            outcome = outcomeOf(e)
            Log.w(TAG, "token issuance failed [$outcome] (non-fatal)", e)
        } finally {
            issuance.ended(outcome, now())
            lastOutcome = outcome
        }
    }

    /** One `IssueTokens` call for [n] points: how many tokens the wallet took. */
    private suspend fun issue(n: UInt): UInt = TokenBatch(n).use { batch ->
        val request = IssueTokensRequest.newBuilder()
            .addAllBlindedPoints(batch.blindedPoints().map(ByteString::copyFrom))
            .build()
        val response = grpcClient.auth.issueTokens(request)
        wallet.deposit(
            batch = batch,
            evaluated = response.evaluatedPointsList.map { it.toByteArray() },
            serverPubkey = response.serverPubkey.toByteArray(),
            dleqProof = response.dleqProof.toByteArray(),
            keyVersion = response.issuerKeyVersion.toUInt(),
        )
    }

    private fun now() = System.currentTimeMillis()

    internal companion object {
        const val TAG = "BlindTokenService"

        /** What a failed issuance was, as the core reads it: its refusal of the answer, or the status. */
        fun outcomeOf(error: Throwable): PrivacyPassOutcome {
            if (error is TokenBatchException) return PrivacyPassOutcome.Rejected
            val status = Status.fromThrowable(error)
            // A failure that carries no status (a reset, a timeout) reads as UNKNOWN here: transport.
            val code = status.code.takeIf { it != Status.Code.UNKNOWN }?.value()?.toUInt()
            return privacyPassOutcomeOfStatus(code, status.description.orEmpty())
        }
    }
}

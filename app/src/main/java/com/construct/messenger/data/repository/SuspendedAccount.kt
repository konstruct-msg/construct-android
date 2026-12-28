package com.construct.messenger.data.repository

import com.construct.messenger.data.local.SessionBlobStore
import com.construct.messenger.diagnostics.Log
import io.grpc.Metadata
import io.grpc.Status
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.construct_core.AccountSuspension
import uniffi.construct_core.OutgoingKind

/**
 * The operator suspended this account: what it may still send, and where the app learns of it.
 *
 * The rule is the core's ([AccountSuspension], construct-rules `account::suspension`), one for
 * every client. The server refuses such an account whatever reaches another person, except a sealed
 * send: it names no account, so this app closes that one itself, in `SendMessageUseCase`
 * (`decisions/a-ban-closes-every-door-that-knows-the-account.md`, todo 467).
 *
 * Two sources, both needed: a refused call (`SuspensionInterceptor`), and `GetTrustStatus` each
 * time the message stream opens. Somebody who only writes in chats already begun is never refused,
 * and nothing but the second lifts a suspension. **Canon:** iOS `SuspendedAccount`.
 */
@Singleton
class SuspendedAccount internal constructor(
    private val store: SessionBlobStore,
    private val scope: CoroutineScope,
) {
    @Inject
    constructor(store: SessionBlobStore) : this(store, CoroutineScope(SupervisorJob() + Dispatchers.IO))

    private val lock = Mutex()
    private var state: AccountSuspension? = null
    private val _isSuspended = MutableStateFlow(false)

    /** Mirrors the rule for the screens. Filled by [load]. */
    val isSuspended: StateFlow<Boolean> = _isSuspended.asStateFlow()

    suspend fun load() {
        lock.withLock { held() }
    }

    suspend fun allows(outgoing: OutgoingKind): Boolean = lock.withLock { held().allows(outgoing) }

    /** A call made with the account's token ended with [status]. Off the caller: gRPC's own thread. */
    fun callEnded(status: Status, trailers: Metadata?) {
        val trailer = trailers?.get(KEY) ?: return
        scope.launch { refused(status, trailer) }
    }

    internal suspend fun refused(status: Status, trailer: String?) = change { it.refused(status.code.value().toUInt(), trailer) }

    /** The message stream opened. A failed call is not an answer: the state stays as it was. */
    suspend fun askServer(level: suspend () -> Int) {
        val answer = try {
            level()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.i(TAG, "account standing not learned: ${Status.fromThrowable(e).code}")
            return
        }
        change { it.trustLevel(answer) }
    }

    private suspend fun change(tell: (AccountSuspension) -> Unit) = lock.withLock {
        val held = held()
        val before = held.suspended()
        tell(held)
        val after = held.suspended()
        if (before == after) return@withLock
        Log.i(TAG, if (after) "account suspended: messages and calls are closed" else "account no longer suspended")
        // Written before it is shown: what the screens do on it may outlive this process.
        runCatching { store.put(STORE_KEY, held.toBytes()) }.onFailure { Log.e(TAG, "$STORE_KEY not saved", it) }
        _isSuspended.value = after
    }

    /** The core's state, read from the store the first time it is needed. */
    private suspend fun held(): AccountSuspension {
        state?.let { return it }
        val kept = try {
            store.get(STORE_KEY)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Not held, or a suspended account would stay open for the life of the process.
            Log.w(TAG, "$STORE_KEY not read", e)
            return AccountSuspension()
        }
        return (kept?.let { AccountSuspension.fromBytes(it) } ?: AccountSuspension()).also {
            state = it
            _isSuspended.value = it.suspended()
        }
    }

    private fun AccountSuspension.suspended() = !allows(OutgoingKind.WORDS)

    companion object {
        private const val TAG = "SuspendedAccount"
        internal const val STORE_KEY = "account-suspension.v1"
        const val METADATA_KEY = "construct-account-refusal"
        private val KEY: Metadata.Key<String> = Metadata.Key.of(METADATA_KEY, Metadata.ASCII_STRING_MARSHALLER)

        /** Whether [error] is the server saying that the account is suspended. Reads the error only. */
        fun isNamedBy(error: Throwable): Boolean {
            val trailer = Status.trailersFromThrowable(error)?.get(KEY) ?: return false
            return AccountSuspension().refused(Status.fromThrowable(error).code.value().toUInt(), trailer)
        }
    }
}

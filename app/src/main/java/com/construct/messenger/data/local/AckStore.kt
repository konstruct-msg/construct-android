package com.construct.messenger.data.local

import com.construct.messenger.diagnostics.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.construct_core.LocalStore

/**
 * Which envelopes are done with — one table in the core's store, asked by its key and mirrored
 * nowhere.
 *
 * The core marks what reaches it, in the same write that keeps the message it opened (todo 428,
 * `decisions/opened-message-is-stored-before-its-key-is-spent.md`): marked means "the core has it",
 * not "this app handled it". This app marks only what never reaches the core — a copy for another
 * device, a retired control type, a DECRYPTION_ERROR. **Canon:** iOS `PersistentACKStore`.
 */
interface AckStore {
    /** Asked before a redelivery is unsealed, and by the cursor. An indexed lookup, about 10 µs. */
    fun isProcessed(messageId: String): Boolean

    suspend fun markProcessed(messageId: String, senderId: String)
}

/** [store]: the opened store, null until it is — and nothing is received until then. */
class CoreAckStore(private val store: () -> LocalStore?) : AckStore {

    /** A store that does not answer has not said "processed": the message goes to the core, which
     * asks the same store and refuses it for now (`StoreUnavailable`). */
    override fun isProcessed(messageId: String): Boolean = try {
        store()?.isProcessed(messageId) ?: false
    } catch (e: Exception) {
        Log.e(TAG, "could not ask about ${messageId.take(8)}…", e)
        false
    }

    override suspend fun markProcessed(messageId: String, senderId: String) {
        withContext(Dispatchers.IO) {
            checkNotNull(store()) { "no store to mark ${messageId.take(8)}… in" }
                .markProcessed(messageId, senderId, System.currentTimeMillis())
        }
    }

    private companion object {
        const val TAG = "AckStore"
    }
}

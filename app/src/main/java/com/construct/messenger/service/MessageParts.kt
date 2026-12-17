package com.construct.messenger.service

import com.construct.messenger.data.local.MessagePartStore
import com.construct.messenger.diagnostics.Log
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import uniffi.construct_core.LocalPartOutcome
import uniffi.construct_core.MessagePart

/**
 * What a decrypted part leaves to handle: a whole message, or nothing yet. The core puts the parts
 * together and keeps the ones that wait; this says in the log what became of them.
 */
@Singleton
class MessageParts @Inject constructor(
    private val store: MessagePartStore,
) {
    private val gaveUp = AtomicBoolean(false)

    /**
     * The message's body when [part] completes it. Null when others are still to come, or when the
     * part is damaged. Either way the envelope that brought it is done with: a part's key is spent,
     * so a second delivery could not be read.
     */
    suspend fun accept(senderId: String, part: MessagePart, nowMs: Long = System.currentTimeMillis()): ByteArray? {
        if (gaveUp.compareAndSet(false, true)) {
            store.giveUp(nowMs).forEach {
                Log.w(TAG, "${it.messageId.take(8)}… from ${it.senderId.take(8)}… given up: ${it.held} of ${it.total} parts came")
            }
        }
        return when (val outcome = store.accept(senderId, part, nowMs)) {
            is LocalPartOutcome.Complete -> outcome.body
            is LocalPartOutcome.Waiting -> {
                Log.i(TAG, "${part.e2eMessageId.take(8)}… part ${part.index} of ${part.total} kept")
                null
            }
            is LocalPartOutcome.Refused -> {
                Log.w(TAG, "${part.e2eMessageId.take(8)}… part ${part.index} of ${part.total} is damaged — dropped")
                null
            }
        }
    }

    private companion object {
        const val TAG = "MessageParts"
    }
}

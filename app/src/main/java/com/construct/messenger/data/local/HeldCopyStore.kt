package com.construct.messenger.data.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.construct_core.LocalHeldFrame
import uniffi.construct_core.LocalStore

/**
 * The copies of our messages the server has not taken yet, as they were encrypted (vault todo 435).
 *
 * A copy whose answer was lost may already be in the recipient's mailbox. The same bytes sent again
 * are the same message there; the message encrypted again is a second one.
 */
interface HeldCopyStore {
    /**
     * Holds [frames], the copy of [messageId] for [deviceId], in place of one held before, and
     * records the id the server will store each frame under. Before the copy is sent: the answer
     * may never come.
     */
    suspend fun hold(messageId: String, deviceId: String, frames: List<ByteArray>, nowMs: Long)

    /** The frames of that copy the server has not taken, in order; empty when none is held. */
    suspend fun held(messageId: String, deviceId: String, nowMs: Long): List<LocalHeldFrame>

    /** The server took frame [index]. */
    suspend fun taken(messageId: String, deviceId: String, index: UInt)
}

/** On the core's `LocalStore`. */
class CoreHeldCopyStore(private val store: LocalStore) : HeldCopyStore {
    override suspend fun hold(messageId: String, deviceId: String, frames: List<ByteArray>, nowMs: Long) =
        withContext(Dispatchers.IO) { store.holdCopy(messageId, deviceId, frames, nowMs) }

    override suspend fun held(messageId: String, deviceId: String, nowMs: Long): List<LocalHeldFrame> =
        withContext(Dispatchers.IO) { store.heldCopy(messageId, deviceId, nowMs) }

    override suspend fun taken(messageId: String, deviceId: String, index: UInt) =
        withContext(Dispatchers.IO) { store.heldFrameTaken(messageId, deviceId, index) }
}

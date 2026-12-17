package com.construct.messenger.data.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.construct_core.LocalLostMessage
import uniffi.construct_core.LocalPartOutcome
import uniffi.construct_core.LocalStore
import uniffi.construct_core.MessagePart

/**
 * Where a message sent in parts waits for the rest of them. The rule — what a part completes, what
 * is damaged, how long a message waits — is the core's since 0.103
 * (construct-docs `decisions/chunk-reassembly-moves-into-the-core.md`).
 */
interface MessagePartStore {
    /** Takes one part; a message sent whole is a part too, and is complete at once. */
    suspend fun accept(senderId: String, part: MessagePart, receivedAtMs: Long): LocalPartOutcome

    /** Drops the messages whose other parts never came, and names them. */
    suspend fun giveUp(nowMs: Long): List<LocalLostMessage>
}

class CoreMessagePartStore(private val store: LocalStore) : MessagePartStore {
    override suspend fun accept(senderId: String, part: MessagePart, receivedAtMs: Long): LocalPartOutcome =
        withContext(Dispatchers.IO) { store.acceptMessagePart(senderId, part, receivedAtMs) }

    override suspend fun giveUp(nowMs: Long): List<LocalLostMessage> =
        withContext(Dispatchers.IO) { store.giveUpMessageParts(nowMs) }
}

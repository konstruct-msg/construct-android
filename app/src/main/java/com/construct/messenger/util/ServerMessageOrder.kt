package com.construct.messenger.util

import uniffi.construct_core.transcriptLocalKey
import uniffi.construct_core.transcriptPendingKey
import uniffi.construct_core.transcriptServerKey

/** Adapts the protobuf Java `long` carrier for the unsigned sequence to the shared rule. */
object ServerMessageOrder {
    fun key(cursor: String): String? = key(0, 0, cursor)

    fun key(serverTimestampMs: Long, sequence: Long, cursor: String? = null): String? =
        transcriptServerKey(serverTimestampMs, sequence.toULong(), cursor)

    fun pending(localMessageId: String, composedAtMs: Long): String =
        transcriptPendingKey(composedAtMs, localMessageId)

    fun local(timestampMs: Long, messageId: String): String =
        transcriptLocalKey(timestampMs, messageId)
}

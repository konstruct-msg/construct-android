package com.construct.messenger.data.local

import kotlinx.coroutines.flow.Flow
import uniffi.construct_core.ReactionDecision
import uniffi.construct_core.ReactionIncoming
import uniffi.construct_core.ReactionRow
import uniffi.construct_core.reactionApply
import uniffi.construct_core.reactionIncoming
import uniffi.construct_core.reactionNormalizeTimestamp
import uniffi.construct_core.reactionTargetId

/**
 * One reactor's emoji on one message. **Canon:** iOS Core Data `Reaction`.
 *
 * Keyed by the target id, never joined to it: a reaction may land before its message (an orphan)
 * and waits up to [ORPHAN_TTL_MS]. Both ids are lowercase — message ids are
 * compared the way iOS compares them (`==[c]`), and the core compares exactly.
 */
data class ReactionRecord(
    val targetMessageId: String,
    val reactorUserId: String,
    val emoji: String,
    /** The last-write-wins clock: the reactor's `timestamp_ms`, or receive time for an old peer. */
    val timestampMs: Long,
    /** When this phone stored it — what the orphan sweep measures. */
    val receivedAtMs: Long,
)

/**
 * Where reactions are kept: the core's `LocalStore` ([CoreReactionStore]), held to
 * [ReactionStoreContract].
 * The rules — who wins, what is dropped — are the core's, applied by [applyDecided] above any store.
 */
interface ReactionStore {
    /** Every reaction on a message of [chatId], oldest first — the order the badges line up in. */
    fun observeChat(chatId: String): Flow<List<ReactionRecord>>

    suspend fun get(targetMessageId: String, reactorUserId: String): ReactionRecord?

    /** Writes [reaction] over the reactor's previous one on that message. */
    suspend fun put(reaction: ReactionRecord)

    suspend fun delete(targetMessageId: String, reactorUserId: String)

    /** Forgets reactions stored at or before [cutoffMs] whose message is not here. */
    suspend fun deleteOrphansBefore(cutoffMs: Long)
}

suspend fun ReactionStore.current(targetMessageId: String, reactorUserId: String): ReactionRow? =
    get(targetMessageId.lowercase(), reactorUserId.lowercase())?.let { ReactionRow(it.emoji, it.timestampMs) }

/**
 * A reaction as it came off the wire. What it means — which action, whether the emoji is one, the
 * clock of a peer from before `timestamp_ms` — is the core's (`reaction_incoming`,
 * `reaction_normalize_timestamp`), the same on iOS and construct-client.
 */
suspend fun ReactionStore.applyIncoming(
    targetMessageId: String,
    reactorUserId: String,
    actionRawValue: Int,
    emoji: String,
    payloadTimestampMs: Long,
    fallbackTimestampMs: Long,
    nowMs: Long,
): ReactionDecision = applyDecided(
    targetMessageId = targetMessageId,
    reactorUserId = reactorUserId,
    incoming = reactionIncoming(actionRawValue, emoji),
    timestampMs = reactionNormalizeTimestamp(payloadTimestampMs, fallbackTimestampMs),
    nowMs = nowMs,
)

/**
 * Applies the core's reaction rule (`reaction_apply`) to the store: the later clock wins, a tie
 * keeps what is there. **Canon:** construct-core `construct-rules::reactions`. Every write sweeps
 * orphans — reactions whose message never arrived — once they are older than [ORPHAN_TTL_MS].
 */
suspend fun ReactionStore.applyDecided(
    targetMessageId: String,
    reactorUserId: String,
    incoming: ReactionIncoming?,
    timestampMs: Long,
    nowMs: Long,
): ReactionDecision {
    // An id the rule refuses is dropped by `reaction_apply` below; the lookup only needs a key.
    val target = reactionTargetId(targetMessageId) ?: targetMessageId.trim().lowercase()
    val reactor = reactorUserId.lowercase()
    val decision = reactionApply(current(target, reactor), incoming, timestampMs, target)
    when (decision) {
        is ReactionDecision.Set -> put(ReactionRecord(target, reactor, decision.emoji, decision.timestampMs, nowMs))
        ReactionDecision.Clear -> delete(target, reactor)
        ReactionDecision.KeepExisting, ReactionDecision.DropInvalid -> Unit
    }
    deleteOrphansBefore(nowMs - ORPHAN_TTL_MS)
    return decision
}

/**
 * The core's `ORPHAN_TTL_MS`, a week. Still a copy: the core answers per reaction
 * (`reaction_evicts_orphan`) while the store sweeps by a cutoff (`expire_reactions`), so the
 * cutoff is computed here until the core gives it.
 */
internal const val ORPHAN_TTL_MS = 7L * 24 * 60 * 60 * 1000

/**
 * Put back what a tap replaced when the wire refused it. Not last-write-wins: the tap being
 * undone carries a later clock than the row it replaced.
 */
suspend fun ReactionStore.restoreLocal(targetMessageId: String, reactorUserId: String, previous: ReactionRow?, nowMs: Long) {
    val target = targetMessageId.lowercase()
    val reactor = reactorUserId.lowercase()
    if (previous != null) {
        put(ReactionRecord(target, reactor, previous.emoji, previous.timestampMs, nowMs))
    } else {
        delete(target, reactor)
    }
}

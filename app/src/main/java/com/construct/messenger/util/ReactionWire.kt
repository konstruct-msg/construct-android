package com.construct.messenger.util

import shared.proto.messaging.v1.Content.MessageContent
import shared.proto.messaging.v1.Content.ReactionAction
import shared.proto.messaging.v1.Content.ReactionMessage
import uniffi.construct_core.ReactionIncoming
import uniffi.construct_core.ReactionSendPlan

/**
 * `MessageContent.reaction` inside a KNST frame. **Canon:** iOS `ReactionWire.encode`.
 *
 * What is sent is the core's [ReactionSendPlan] (`reaction_send_plan`): the target is the
 * reacted-to row's id — the UUID from that message's KNST header, lower-cased — never an envelope
 * id, and `timestamp_ms` is the last-write-wins clock. This only writes it down.
 */
object ReactionWire {
    fun encode(plan: ReactionSendPlan): ByteArray {
        val reaction = ReactionMessage.newBuilder()
            .setTargetMessageId(plan.targetMessageId)
            .setTimestampMs(plan.timestampMs)
        when (val incoming = plan.incoming) {
            is ReactionIncoming.Add -> reaction.setEmoji(incoming.emoji).setAction(ReactionAction.REACTION_ACTION_ADD)
            ReactionIncoming.Remove -> reaction.setEmoji("").setAction(ReactionAction.REACTION_ACTION_REMOVE)
        }
        return MessageContent.newBuilder().setReaction(reaction).build().toByteArray()
    }
}

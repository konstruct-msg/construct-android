package com.construct.messenger.util

import com.construct.messenger.ui.components.EmojiCatalogue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import shared.proto.messaging.v1.Content.MessageContent
import shared.proto.messaging.v1.Content.ReactionAction
import uniffi.construct_core.ReactionIncoming
import uniffi.construct_core.reactionIsValidEmoji
import uniffi.construct_core.reactionLike
import uniffi.construct_core.reactionSendPlan

/**
 * What Android does with the core's reaction rule (construct-core `construct-rules::reactions`,
 * whose own tests are there): writes its plan on the wire, and offers only what it accepts.
 */
class ReactionWireTest {

    @Test fun `the wire carries the core's plan — lower-cased target, action, clock`() {
        val add = reactionSendPlan(" ABC-1 ", null, "🔥", 1234)!!
        val wire = MessageContent.parseFrom(ReactionWire.encode(add)).reaction
        assertEquals("abc-1", wire.targetMessageId)
        assertEquals("🔥", wire.emoji)
        assertEquals(ReactionAction.REACTION_ACTION_ADD, wire.action)
        assertEquals(1234, wire.timestampMs)

        val remove = reactionSendPlan("abc-1", "🔥", "🔥", 1300)!!
        val off = MessageContent.parseFrom(ReactionWire.encode(remove)).reaction
        assertEquals(ReactionAction.REACTION_ACTION_REMOVE, off.action)
        assertEquals("", off.emoji)
        assertEquals(1300, off.timestampMs)
    }

    @Test fun `a received reaction decodes as one, not as a bubble`() {
        val plan = reactionSendPlan("abc-1", null, "😂", 77)!!
        val decoded = IncomingPlaintext.decode(ReactionWire.encode(plan), KnstFrame.TYPE_E2EE_SIGNAL, java.util.UUID.randomUUID().toString())
        assertFalse(decoded.isUserVisible)
        assertEquals(IncomingPlaintext.Reaction("abc-1", 1, "😂", 77), decoded.reaction)
    }

    /** The menu row offers nothing the far side would drop, and its first is the double-tap like. */
    @Test fun `the quick set is reactions the rule accepts, led by the like`() {
        ReactionQuickSet.DEFAULTS.forEach { assertTrue(it, reactionIsValidEmoji(it)) }
        assertEquals(reactionLike(), ReactionQuickSet.DEFAULTS.first())
        assertTrue(reactionSendPlan("m", null, reactionLike(), 1)!!.incoming is ReactionIncoming.Add)
    }

    /**
     * The picker offers an emoji in the form the rule accepts: bare when it draws as emoji by
     * default, with U+FE0F when it is text by default (❤). Mutation: always add U+FE0F, or never
     * — this reddens.
     */
    @Test fun `the picker offers each emoji in the form the rule accepts`() {
        val all = EmojiCatalogue.groups(drawable = { true }).flatMap { it.emoji }
        assertTrue("😀" in all)
        assertFalse("😀️" in all)
        assertTrue("❤️" in all)
        assertFalse("❤" in all)
        all.forEach { assertTrue(it, reactionIsValidEmoji(it)) }
    }
}

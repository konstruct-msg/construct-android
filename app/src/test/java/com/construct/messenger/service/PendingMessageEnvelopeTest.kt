package com.construct.messenger.service

import com.google.protobuf.ByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import shared.proto.core.v1.EnvelopeOuterClass.ContentType
import shared.proto.services.v1.MessagingServiceOuterClass.PendingMessage

/**
 * A message pulled at launch reaches the router as the envelope the stream would have brought.
 *
 * From 2026-08-19 to 2026-12-19 it came with no id, time, type or body: inside `Envelope.Builder.apply`
 * those names are the builder's own, so each field was set to its own empty value (todo 428, 412).
 * Mutation: drop `this@toEnvelope` from any of the four.
 */
class PendingMessageEnvelopeTest {

    private fun pending() = PendingMessage.newBuilder()
        .setMessageId("4279f0a8-3395-4b1e-a2d5-f854a027be67")
        .setTimestamp(1_797_677_766)
        .setContentType(ContentType.CONTENT_TYPE_SENDER_SYNC)

    @Test
    fun `an identified message keeps its id, time, type, sender and body`() {
        val body = byteArrayOf(1, 2, 3)
        val envelope = pending().setSenderId("alice").setEncryptedPayload(ByteString.copyFrom(body)).build().toEnvelope()
        assertEquals("4279f0a8-3395-4b1e-a2d5-f854a027be67", envelope.messageId)
        assertEquals(1_797_677_766, envelope.timestamp)
        assertEquals(ContentType.CONTENT_TYPE_SENDER_SYNC, envelope.contentType)
        assertEquals("alice", envelope.sender.userId)
        assertArrayEquals(body, envelope.encryptedPayload.toByteArray())
    }

    @Test
    fun `a sealed message keeps its id, time and inner, and names no sender`() {
        val inner = byteArrayOf(4, 5, 6)
        val envelope = pending().setSealedInnerData(ByteString.copyFrom(inner)).build().toEnvelope()
        assertEquals("4279f0a8-3395-4b1e-a2d5-f854a027be67", envelope.messageId)
        assertEquals(1_797_677_766, envelope.timestamp)
        assertArrayEquals(inner, envelope.sealedSender.sealedInner.toByteArray())
        assertTrue(!envelope.hasSender())
    }
}

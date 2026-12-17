package com.construct.messenger.util

import com.construct.messenger.data.model.ReplyRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import shared.proto.core.v1.EnvelopeOuterClass.ContentType
import shared.proto.messaging.v1.Content.DeleteMessage
import shared.proto.messaging.v1.Content.DeleteScope
import shared.proto.messaging.v1.Content.MessageContent
import shared.proto.messaging.v1.Content.ReactionAction
import shared.proto.messaging.v1.Content.ReactionMessage
import shared.proto.messaging.v1.Content.TextMessage
import java.util.UUID

class IncomingPlaintextTest {

    /** As the effects read it: the body, type and id the core hands over. */
    private fun decode(body: ByteArray, type: Int = KnstFrame.TYPE_E2EE_SIGNAL, id: UUID = UUID.randomUUID()) =
        IncomingPlaintext.decode(body, type, id.toString())

    @Test
    fun `a text message is its text`() {
        val decoded = decode(MessageContent.newBuilder().setText(TextMessage.newBuilder().setText("keys rotated")).build().toByteArray())
        assertEquals("keys rotated", decoded.text)
        assertTrue(decoded.isUserVisible)
        assertEquals(KnstFrame.TYPE_E2EE_SIGNAL, decoded.knstContentType)
    }

    /** Mutation: keep the nil id — every such message would be stored in one row. */
    @Test
    fun `the nil id is no id`() {
        assertNull(decode(TextWire.encode("hi"), id = UUID(0, 0)).e2eMessageId)
    }

    @Test
    fun `quoted text roundtrips`() {
        val reply = ReplyRef.of("ABCDEF", "hello there")!!
        val payload = TextWire.encode("the answer", reply)
        val content = MessageContent.parseFrom(payload)
        assertEquals("abcdef", content.text.quoted.messageId)
        assertEquals("hello there", content.text.quoted.textPreview)
        assertEquals("", content.text.quoted.senderId)

        val decoded = decode(payload)
        assertEquals("the answer", decoded.text)
        assertEquals("abcdef", decoded.reply?.messageId)
        assertEquals("hello there", decoded.reply?.preview)
        assertNull(decoded.reply?.mediaType)
        assertTrue(decoded.isUserVisible)
    }

    @Test
    fun `a quote of a photo keeps the media type and caps the preview`() {
        val reply = ReplyRef.of("id-1", "x".repeat(250), "MEDIA_TYPE_IMAGE")!!
        assertEquals(ReplyRef.MAX_CHARS, reply.preview.length)
        val decoded = decode(TextWire.encode("nice", reply))
        assertEquals("id-1", decoded.reply?.messageId)
        assertEquals(ReplyRef.MAX_CHARS, decoded.reply?.preview?.length)
        assertEquals("MEDIA_TYPE_IMAGE", decoded.reply?.mediaType)
    }

    /** A voice note that answers a message names it, as a text or an album does. Mutation: drop the voice arm of `mediaQuote` — reddens. */
    @Test
    fun `a voice note keeps its quote`() {
        val voice = shared.proto.messaging.v1.Content.VoiceMessage.newBuilder()
            .setFileUrl("u").setDurationMs(900).setCodec("audio/m4a|m-1|10")
            .setQuoted(TextWire.quoted(ReplyRef.of("Q-1", "", "MEDIA_TYPE_AUDIO")))
        val decoded = decode(MessageContent.newBuilder().setVoice(voice).build().toByteArray())
        assertEquals(ReplyRef.of("q-1", "", "MEDIA_TYPE_AUDIO"), decoded.reply)
    }

    @Test
    fun `an empty quote id is not a reply`() {
        assertNull(ReplyRef.of("  ", "hi"))
    }

    @Test
    fun `a text keeps the sender's id`() {
        val id = UUID.fromString("11111111-1111-4111-8111-111111111111")
        val decoded = decode(TextWire.encode("hi"), id = id)
        assertEquals(id.toString(), decoded.e2eMessageId)
        assertTrue(decoded.isUserVisible)
        assertNull(decoded.edit)
    }

    @Test
    fun `an edit is not a bubble and names its target`() {
        val decoded = decode(EditWire.encode("ABCDEF", "rewritten"))
        assertFalse(decoded.isUserVisible)
        assertEquals("", decoded.text)
        assertEquals("ABCDEF", decoded.edit?.targetMessageId)
        assertEquals("rewritten", decoded.edit?.newText)
        assertNull(decoded.delete)
    }

    @Test
    fun `delete for everyone is applied, delete for self is not`() {
        val everyone = MessageContent.newBuilder()
            .setDelete(
                DeleteMessage.newBuilder()
                    .setTargetMessageId("m-1")
                    .setScope(DeleteScope.DELETE_SCOPE_EVERYONE),
            )
            .build()
            .toByteArray()
        val decoded = decode(everyone)
        assertFalse(decoded.isUserVisible)
        assertEquals("m-1", decoded.delete?.targetMessageId)

        val forSelf = MessageContent.newBuilder()
            .setDelete(
                DeleteMessage.newBuilder()
                    .setTargetMessageId("m-1")
                    .setScope(DeleteScope.DELETE_SCOPE_FOR_SELF),
            )
            .build()
            .toByteArray()
        val ignored = decode(forSelf)
        assertNull(ignored.delete)
        assertFalse(ignored.isUserVisible)
    }

    @Test
    fun `a reaction is not a bubble`() {
        val reaction = MessageContent.newBuilder()
            .setReaction(
                ReactionMessage.newBuilder()
                    .setTargetMessageId("m-1")
                    .setEmoji("❤")
                    .setAction(ReactionAction.REACTION_ACTION_ADD),
            )
            .build()
            .toByteArray()
        val decoded = decode(reaction)
        assertFalse(decoded.isUserVisible)
        assertEquals("", decoded.text)
        assertNull(decoded.edit)
        assertNull(decoded.delete)
    }

    @Test
    fun `a control type is never a bubble, whatever it carries`() {
        val decoded = decode(TextWire.encode("hi"), type = ContentType.CONTENT_TYPE_HEARTBEAT_VALUE)
        assertFalse(decoded.isUserVisible)
        assertEquals(ContentType.CONTENT_TYPE_HEARTBEAT_VALUE, decoded.knstContentType)
    }

    /**
     * iOS resends a message a peer could not read as bare UTF-8, not as MessageContent. Mutation: drop the UTF-8 fallback — the resend is hidden again.
     */
    @Test
    fun `bare utf8 is the text iOS resends`() {
        val id = UUID.randomUUID()
        val decoded = decode("Oo".toByteArray(), id = id)
        assertTrue(decoded.isUserVisible)
        assertEquals("Oo", decoded.text)
        assertEquals(id.toString(), decoded.e2eMessageId)
    }

    /** Bytes that are neither MessageContent nor UTF-8 stay hidden, never shown as mojibake. */
    @Test
    fun `binary that is not text stays hidden`() {
        val decoded = decode(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x07))
        assertFalse(decoded.isUserVisible)
    }
}

package com.construct.messenger.util

import com.construct.messenger.data.local.CoreMessagePartStore
import com.construct.messenger.service.MessageParts
import java.nio.ByteBuffer
import java.util.UUID
import uniffi.construct_core.LocalStore
import uniffi.construct_core.MessagePart

/** A message sent whole, as the core hands it over once decrypted. The nil id is "none was set". */
internal fun wholePart(body: ByteArray, contentType: Int = KnstFrame.TYPE_E2EE_SIGNAL, id: UUID = UUID(0, 0)) =
    MessagePart(contentType.toUByte(), id.toString(), 0u, 1u, body.size.toUInt(), body)

internal fun textPart(text: String, id: UUID = UUID(0, 0)) = wholePart(text.toByteArray(), id = id)

/** [body] in the parts a sender cuts it into. */
internal fun splitParts(body: ByteArray, contentType: Int, id: UUID): List<MessagePart> {
    val shares = (body.indices step KnstFrame.MAX_PAYLOAD).map { body.copyOfRange(it, minOf(it + KnstFrame.MAX_PAYLOAD, body.size)) }
    return shares.mapIndexed { i, share ->
        MessagePart(contentType.toUByte(), id.toString(), i.toUShort(), shares.size.toUShort(), body.size.toUInt(), share)
    }
}

/** The real thing on the core's store, in memory. */
internal fun coreMessageParts(store: LocalStore = LocalStore.inMemory(ByteArray(32) { 1 })) =
    MessageParts(CoreMessagePartStore(store))

/**
 * A frame we sent, read by its layout (`architecture/WIRE_FORMAT.md`): what a send test checks.
 * The app has no reader — it never sees a received frame — and the core exports none.
 * `KnstFrameConformanceTest` holds this one to the shared vectors.
 */
internal class SentFrame(bytes: ByteArray) {
    private val header = ByteBuffer.wrap(bytes, 0, HEADER_SIZE)
    val contentType: Int = bytes[5].toInt() and 0xFF
    val messageId: UUID = UUID(header.getLong(6), header.getLong(14))
    val index: Int = header.getShort(22).toInt() and 0xFFFF
    val total: Int = header.getShort(24).toInt() and 0xFFFF
    val length: Int = header.getInt(26)
    val payload: ByteArray = bytes.copyOfRange(HEADER_SIZE, bytes.size)

    companion object {
        const val HEADER_SIZE = 30
    }
}

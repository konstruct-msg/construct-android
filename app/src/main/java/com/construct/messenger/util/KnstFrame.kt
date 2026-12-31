package com.construct.messenger.util

import java.util.UUID
import uniffi.construct_core.knstEncodeChunks
import uniffi.construct_core.knstFrameWhole

/**
 * KNST wire frame — 30-byte header + payload, written by the core since 0.31
 * (`knst_encode_chunks`, `knst_frame_whole`; TODO 94 step 3a). One writer for iOS, Android and the
 * TUI; the format is fixed by construct-protos `knst_frame.json`. Nothing here reads a frame: the
 * core hands over what is inside it (`MessagePart`, `ControlFrameDecrypted`, `CallSignalDecrypted`).
 *
 * **Canon:** iOS `ChunkedMessageCodec` / `architecture/WIRE_FORMAT.md`.
 * Layout:
 * ```
 * [0..3]   magic "KNST"
 * [4]      version 0x01
 * [5]      content_type   ← inside the ciphertext, server cannot read
 * [6..21]  message_id (16 raw UUID bytes)
 * [22..23] chunk_index BE
 * [24..25] total_chunks BE
 * [26..29] plaintext_length BE
 * ```
 *
 * Until 2026-10-02 this object wrote and read the header itself. [MAX_PAYLOAD] and [MAX_CHUNKS]
 * stay here because callers budget by them; `KnstFrameConformanceTest` holds them to the vectors
 * the core splits by.
 */
object KnstFrame {
    const val MAX_PAYLOAD = 3770

    /** Regular 1:1 body — matches iOS `ChunkedMessageSender.buildPlan` default. */
    const val TYPE_E2EE_SIGNAL = 1

    /** Our own copy to a sibling device: iOS frames `SSR1 ‖ content` with this type. */
    const val TYPE_SENDER_SYNC = 23
    /** A `WebRTCSignal` (`calls/CallSignalWire`). Inside the ciphertext — nothing outside says "call". */
    const val TYPE_CALL_SIGNAL = 12

    /**
     * How far this account has read each chat, to its own other devices only (`ReadMarkers`,
     * construct-docs TODO 153). The envelope outside says SENDER_SYNC like any own copy.
     */
    const val TYPE_READ_SYNC = 30

    /** The account's key from one of its devices to another, and a device asking for it (vault todo 465). */
    const val TYPE_ACCOUNT_KEY = 128
    const val TYPE_ACCOUNT_KEY_REQUEST = 129

    /** Which chats this account joined, between its devices (vault todo 472); not sent by this version. */
    private const val TYPE_CHAT_JOINS = 130

    /**
     * Types that may go only to this account's other devices — never addressed to a contact, and
     * dropped when they come from one. construct-protos `knst_content_types.json` `own_devices_only`.
     */
    fun isOwnDevicesOnly(contentType: Int): Boolean = contentType in OWN_DEVICES_ONLY

    private val OWN_DEVICES_ONLY = setOf(TYPE_SENDER_SYNC, TYPE_READ_SYNC, TYPE_ACCOUNT_KEY, TYPE_ACCOUNT_KEY_REQUEST, TYPE_CHAT_JOINS)

    /** iOS `ChunkedDeliveryConfig.maxChunks`: 256 × 3770 B, a little under 1 MB of plaintext. */
    const val MAX_CHUNKS = 256

    /** One whole frame; refuses a payload over [MAX_PAYLOAD] rather than truncating it. */
    fun pack(payload: ByteArray, contentType: Int, messageId: UUID): ByteArray {
        require(payload.size <= MAX_PAYLOAD) {
            "KNST payload ${payload.size} exceeds $MAX_PAYLOAD — use chunks()"
        }
        return whole(payload, contentType, messageId)
    }

    /**
     * One frame holding [payload] whatever its size — iOS `frameWhole`. For a call signal, which is
     * never sent in parts; a message past [MAX_PAYLOAD] goes as [chunks].
     */
    fun whole(payload: ByteArray, contentType: Int, messageId: UUID): ByteArray =
        checkNotNull(knstFrameWhole(payload, contentType.toUByte(), messageId.toString())) {
            "the core refused a frame for $messageId"
        }

    /**
     * [payload] as frames of at most [MAX_PAYLOAD] bytes each; one frame when it fits, identical
     * to [pack]. Every frame carries the whole length and the same id, so a reader can tell when
     * it holds them all.
     */
    fun chunks(payload: ByteArray, contentType: Int, messageId: UUID): List<ByteArray> =
        requireNotNull(knstEncodeChunks(payload, contentType.toUByte(), messageId.toString())) {
            "KNST payload ${payload.size} needs more than $MAX_CHUNKS chunks"
        }
}

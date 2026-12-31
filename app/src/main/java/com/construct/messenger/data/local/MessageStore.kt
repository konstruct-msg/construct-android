package com.construct.messenger.data.local

import com.construct.messenger.data.model.DeliveryStatus
import com.construct.messenger.util.MediaWire
import com.construct.messenger.util.ServerMessageOrder
import kotlinx.coroutines.flow.Flow
import uniffi.construct_core.LocalMediaKind
import uniffi.construct_core.messageIsClosed

/**
 * One message of a chat, as this device keeps it.
 *
 * Our own type — not the core's `LocalMessage` (TODO 136, the seam).
 */
data class MessageRecord(
    val id: String,
    val chatId: String,
    val text: String,
    val isSentByMe: Boolean,
    val timestampMs: Long,
    val deliveryStatus: DeliveryStatus,
    val replyToId: String? = null,
    /** Wire `text_preview`, already capped at 200 characters. Null when there is no quote. */
    val replyPreview: String? = null,
    /** Proto `MediaType` name (`MEDIA_TYPE_IMAGE`, …). Null for a plain-text quote. */
    val replyMediaType: String? = null,
    /** True after `MessageContent.edit` replaced [text]. A redelivery must not put the old text back. */
    val isEdited: Boolean = false,
    /** `MediaWire.KIND_*` when the message carries media; [mediaPayload] is then its wire message. */
    val mediaType: String? = null,
    /** 0 = regular message; control types are never user-visible. */
    val contentType: Int = 0,
    /** The `MediaAlbumMessage` / `VoiceMessage` bytes as received — keys included, as iOS keeps them. */
    val mediaPayload: ByteArray? = null,
    /**
     * Its place in the server's order ([ServerMessageOrder]): the transcript sorts by it, then by
     * id. Empty on insert means none known — the store puts it at its own time.
     */
    val orderKey: String = "",
    /**
     * What a voice or video note says, transcribed on this device (TODO 116). Never sent: it is
     * this phone's reading, not the message. Null until someone asks for it.
     */
    val transcript: String? = null,
    /** The language whisper heard it in (ISO 639-1). */
    val transcriptLanguage: String? = null,
    /**
     * The account it was exchanged with, when the chat went on from it with another one; null when
     * that is the chat's peer. Nothing about such a message is sent: it would go to the peer, who
     * never had it.
     */
    val pastAccount: String? = null,
    /**
     * The contact who handed it over as a copy (todo 466): they exchanged it with a past account of
     * ours, and only their word says so. Null for a message this account sent or received.
     */
    val copiedFrom: String? = null,
) {
    /** It can only be read, forwarded and deleted here; the rule is the core's, the same on iOS. */
    val isClosed: Boolean get() = messageIsClosed(pastAccount, copiedFrom)

    // ByteArray field: structural equality must be explicit.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MessageRecord) return false
        return id == other.id && chatId == other.chatId && text == other.text && isSentByMe == other.isSentByMe &&
            timestampMs == other.timestampMs && deliveryStatus == other.deliveryStatus && replyToId == other.replyToId &&
            replyPreview == other.replyPreview && replyMediaType == other.replyMediaType && isEdited == other.isEdited &&
            mediaType == other.mediaType && contentType == other.contentType && mediaPayload.contentEquals(other.mediaPayload) &&
            orderKey == other.orderKey && transcript == other.transcript && transcriptLanguage == other.transcriptLanguage &&
            pastAccount == other.pastAccount && copiedFrom == other.copiedFrom
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + chatId.hashCode()
        result = 31 * result + text.hashCode()
        result = 31 * result + timestampMs.hashCode()
        result = 31 * result + deliveryStatus.hashCode()
        result = 31 * result + isEdited.hashCode()
        result = 31 * result + mediaPayload.contentHashCode()
        return result
    }
}

/**
 * How strong a delivery status is as evidence that the message arrived — the core's
 * `delivery::evidence_rank`. A status is written only over one no stronger: a slower writer with a
 * weaker fact is refused (a `SENT` written after the receipt already said `DELIVERED`).
 */
internal fun DeliveryStatus.evidenceRank(): Int = when (this) {
    DeliveryStatus.DELIVERED -> 2
    DeliveryStatus.SENT -> 1
    DeliveryStatus.SENDING, DeliveryStatus.QUEUED, DeliveryStatus.FAILED -> 0
}

/**
 * The messages this device holds — the only way in to their rows (TODO 136, step 1). Ids are
 * compared without case, as iOS compares them (`==[c]`); a write lands on the stored id. Writes
 * change their named fields of one message, as `LocalStore`'s do in the core; a write to a message
 * that does not exist changes nothing.
 *
 * Its chat's row must exist first ([ChatStore]) — the core holds the message to it.
 */
interface MessageStore {
    /** A chat's user-visible messages in the server's order, oldest first. */
    fun observeChat(chatId: String): Flow<List<MessageRecord>>

    suspend fun get(id: String): MessageRecord?

    /** Adds [message] unless one with its id is there. False: it was, and nothing changed. */
    suspend fun insert(message: MessageRecord): Boolean

    /** Written unless the stored status is stronger evidence ([evidenceRank]). False: refused or unchanged. */
    suspend fun setDeliveryStatus(id: String, status: DeliveryStatus): Boolean

    /**
     * The end-to-end receipt of account [peerId] for [messageIds]: our messages to them become
     * delivered. One not here yet — another device of ours wrote it and its copy is on the way —
     * goes in delivered when it is inserted (the core's `record_delivery_receipt`). The ids changed.
     */
    suspend fun recordDeliveryReceipt(peerId: String, messageIds: List<String>): List<String>

    /** New text, marked edited; for media also the wire message that carries the caption. */
    suspend fun edit(id: String, text: String, mediaPayload: ByteArray?)

    /** Its place in the server's order, once the server acknowledged it. False: no message or no change. */
    suspend fun setOrderKey(id: String, orderKey: String): Boolean

    /** The uploaded media, by the ids the store gave it, in place of the staged ones. */
    suspend fun setMedia(id: String, mediaType: String, mediaPayload: ByteArray)

    /** The chat's last user-visible message in the server's order — what its preview shows. */
    suspend fun latestVisible(chatId: String): MessageRecord?

    /** Our own messages in [status], every chat, at most [limit] — the outbox a new process finds (todo 321). */
    suspend fun ownInStatus(status: DeliveryStatus, limit: Int): List<MessageRecord>

    suspend fun delete(id: String)

    /** Every message of the chat. */
    suspend fun deleteChat(chatId: String)

    /** Keep [text] as [id]'s transcript; null clears it. False when there is no such message. */
    suspend fun setTranscript(id: String, text: String?, language: String?, atMs: Long): Boolean

    /**
     * A page of the chat's media of [kinds] (every kind when empty), newest first, from the store's
     * media index (todo 327). [before] is the last item of the previous page, so an album a page
     * cuts continues where it stopped (`chat_media`).
     */
    suspend fun media(chatId: String, kinds: List<LocalMediaKind>, before: ChatMediaItem?, limit: Int): List<ChatMediaItem>

    /**
     * The oldest message the chat's unread count covers: where the "new messages" line stands.
     * Null when nothing is unread, so it is asked before the count is set to zero.
     */
    suspend fun firstUnread(chatId: String): String?

    /**
     * How many messages that raise the unread count stand after [messageId], all of the chat's for
     * null. Null when there is no such message.
     */
    suspend fun incomingAfter(chatId: String, messageId: String?): Int?

    /** Messages of every chat whose text contains [query] as one phrase, newest first. */
    suspend fun search(query: String, limit: Int): List<MessageRecord>

    /** The ids of the chat's messages whose text contains [query], newest first in the transcript's order. */
    suspend fun searchChat(chatId: String, query: String, limit: Int): List<String>
}

/**
 * One item of a chat's media, as the store's index holds it (todo 327): which message, which item
 * of its album, and what kind. What the item looks like is read from the message's body.
 * **Canon:** iOS `ChatMediaItem`.
 */
data class ChatMediaItem(
    val messageId: String,
    val item: Int,
    val mediaId: String,
    val kind: LocalMediaKind,
    /** What the sender declared, not what is on disk. */
    val byteSize: Long,
    val timestampMs: Long,
    val isSentByMe: Boolean,
    val orderKey: String,
)

/** [orderKey], or — when none is known — the key that puts the message at its own time. */
/** [MessageRecord.contentType] of a call's row in its conversation ([com.construct.messenger.calls.CallTranscript]). */
const val CONTENT_TYPE_CALL = 3

/**
 * [MessageRecord.contentType] of a message of a type this version does not know (core
 * `UnsupportedMessage`, 0.106): a row that says so, with no text — the words are the UI's. iOS
 * `MessageContentType.unsupported`, the same number.
 */
const val CONTENT_TYPE_UNSUPPORTED = 4

/**
 * [MessageRecord.contentType] of the line that a contact restored their account
 * ([com.construct.messenger.security.AccountRestoredRow]): no text — the words are the UI's. iOS
 * `MessageContentType.accountRestored`, the same number.
 */
const val CONTENT_TYPE_ACCOUNT_RESTORED = 5

/** Rows the UI says in words of its own: their body is empty, and so a history transfer leaves them out. */
internal fun isWordless(contentType: Int): Boolean =
    contentType == CONTENT_TYPE_UNSUPPORTED || contentType == CONTENT_TYPE_ACCOUNT_RESTORED

/**
 * Whether a row is shown — in the transcript and as the chat list's line: a regular message
 * (control types are never user-visible), a call, a message this version cannot show, or the line
 * of a restored account.
 * **Canon:** iOS `MessageRecord.isListed`.
 */
fun isListedContentType(contentType: Int): Boolean =
    contentType == 0 || contentType == CONTENT_TYPE_CALL || isWordless(contentType)

internal fun MessageRecord.orderKeyOrLocal(): String = orderKey.ifEmpty { ServerMessageOrder.local(timestampMs, id) }

/** Apply an edit to [row]: the text, and for a photo also the caption inside its stored album. */
suspend fun MessageStore.applyEdit(row: MessageRecord, text: String) =
    edit(row.id, text, MediaWire.withCaption(row.mediaType, row.mediaPayload, text))

/**
 * Point the chat at the message its transcript ends with, shown by [previewOf]. An empty transcript
 * clears the preview. The transcript is in the server's order; a sender's clock is not, so the list
 * follows the transcript rather than the newest timestamp — a peer whose clock runs ahead, or a
 * message that reached the server late, otherwise left the list naming one the chat shows higher up.
 */
suspend fun MessageStore.refreshChatPreview(chats: ChatStore, chatId: String, previewOf: suspend (MessageRecord) -> String) {
    val latest = latestVisible(chatId)
    chats.setPreview(chatId, latest?.let { previewOf(it) }, latest?.timestampMs)
}

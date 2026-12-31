package com.construct.messenger.data.model

data class Message(
    val id: String,
    val chatId: String,
    val body: String,
    val isOutgoing: Boolean,
    val timestamp: Long = System.currentTimeMillis(),
    val deliveryStatus: DeliveryStatus = DeliveryStatus.SENT,
    /** Id of the message this one quotes. Null when it is not a reply. */
    val replyToId: String? = null,
    /** Short user-authored preview of the quoted message. Empty when the quote is media. */
    val replyPreview: String? = null,
    /** Proto `MediaType` name when the quote is a photo, voice note, file, or sticker. */
    val replyMediaType: String? = null,
    /** Set when a later `MessageContent.edit` replaced [body]. The timestamp stays the original. */
    val isEdited: Boolean = false,
    /** Photos, videos, files or a voice note; [body] is then the caption, possibly empty. */
    val media: MessageMedia? = null,
    /** One per reactor, oldest first. A reaction is never a row of its own. */
    val reactions: List<MessageReaction> = emptyList(),
    /** What a voice or video note says, read on this device (TODO 116); never sent. */
    val transcript: String? = null,
    /** The call this row stands for (`CallTranscript`); null for a message. */
    val callId: String? = null,
    /** A message of a type this version does not know: the row says so ([CONTENT_TYPE_UNSUPPORTED]). */
    val isUnsupported: Boolean = false,
    /** The line that the contact restored their account ([CONTENT_TYPE_ACCOUNT_RESTORED]). */
    val isAccountRestored: Boolean = false,
    /** Of a past account of the chat, or a copy a contact handed over (`MessageRecord.isClosed`). */
    val isClosed: Boolean = false,
    /** The contact whose copy it is (todo 466); the transcript says so. Null for our own. */
    val copiedFrom: String? = null,
    /** From this message on the chat is with another account of the same person: a line says so above it. */
    val startsNextAccount: Boolean = false,
    /** The last message, and nothing was said with the account the chat is with now: the line stands under it. */
    val endsPastAccount: Boolean = false,
) {
    /**
     * Whether it can be answered, quoted, edited, reacted to or sent again. All of that goes to
     * the chat's peer, and a past account's message with its words is not theirs to get; what a copy
     * says nobody but its giver vouches for.
     */
    val isAnswerable: Boolean get() = !isClosed

    /** The emoji this account has on it, if any — what a repeat tap takes off. */
    val myReaction: String? get() = reactions.firstOrNull { it.isMine }?.emoji

    /**
     * iOS menu rule for Edit: ours, and text or a photo/video caption. Not a file or a voice note —
     * their text is not what the bubble is about, and a voice note has none.
     */
    val isEditable: Boolean
        get() = isAnswerable && isOutgoing && when (val m = media) {
            null -> body.isNotBlank()
            is MessageMedia.Album -> !m.isFiles && !com.construct.messenger.util.MediaWire.isStaged(m)
            is MessageMedia.Voice, is MessageMedia.Sticker -> false
        }
}

data class MessageReaction(val emoji: String, val isMine: Boolean)


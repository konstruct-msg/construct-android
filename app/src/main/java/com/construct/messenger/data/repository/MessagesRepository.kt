package com.construct.messenger.data.repository

import android.net.Uri
import com.construct.messenger.data.model.Message
import com.construct.messenger.data.model.MessageMatch
import com.construct.messenger.data.model.ReplyRef
import com.construct.messenger.domain.usecase.SendOutcome
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Transcript for a 1:1 chat. UI collects [observeContact] and calls [send].
 */
interface MessagesRepository {
    /** This account is suspended by the operator: nothing can be written ([SuspendedAccount]). */
    val isSuspended: StateFlow<Boolean>

    /** This device, as the server names it: what a letter to the operator says. */
    val ownDeviceId: String?

    /** Messages in the `direct:<me>:<contact>` conversation, oldest first. */
    fun observeContact(contactId: String): Flow<List<Message>>

    /** The account the chat of [contactId] went on with; null while [contactId] has a chat of their own, or none. */
    fun observeNextAccount(contactId: String): Flow<String?>

    /**
     * Send [text] to [contactId]. [reply] quotes one message in this chat; the quote
     * travels inside the ciphertext and is stored on the outgoing row.
     */
    suspend fun send(contactId: String, text: String, reply: ReplyRef? = null): SendOutcome

    /**
     * Send the photos at [uris] (picked by the user, readable now) as one album, [caption] its
     * text. The message shows at once and is sent when every photo is uploaded. Videos among
     * them go at [quality].
     */
    suspend fun sendPhotos(
        contactId: String,
        uris: List<Uri>,
        caption: String,
        reply: ReplyRef? = null,
        quality: com.construct.messenger.media.VideoQuality = com.construct.messenger.media.VideoQuality.DEFAULT,
    ): SendOutcome

    /** Send the files at [uris] as one message, [caption] its text. */
    suspend fun sendFiles(contactId: String, uris: List<Uri>, caption: String, reply: ReplyRef? = null): SendOutcome

    /** A received file, ready to hand to another app: a content URI with a read grant to give. */
    suspend fun openable(item: com.construct.messenger.data.model.MediaItem, name: String): Uri

    /** Name and size of a picked file, for the strip — nothing is read. */
    fun describe(uri: Uri): Pair<String, Long>

    /** Send a recorded voice note; [recording] is taken over (and deleted once sealed). */
    suspend fun sendVoice(contactId: String, recording: java.io.File, durationMs: Long, waveform: List<Float>, reply: ReplyRef?): SendOutcome

    /** A recorded video note; its files are deleted once handed over. */
    suspend fun sendVideoNote(contactId: String, take: com.construct.messenger.media.VideoNoteTake, reply: ReplyRef? = null): SendOutcome

    /** [item] decrypted into the phone's gallery (Android 10+). Throws when it could not be. */
    suspend fun saveToGallery(item: com.construct.messenger.data.model.MediaItem)

    /** The decrypted bytes of an item of a message, fetched if they are not here. */
    suspend fun mediaBytes(item: com.construct.messenger.data.model.MediaItem): ByteArray

    /** Keep what [messageId] says, read on this device (TODO 116). Local only: nothing is sent. */
    suspend fun setTranscript(messageId: String, text: String, language: String?)

    /**
     * Replace the text of a message this account sent. The edit travels as
     * `MessageContent.edit` inside the ciphertext. The row changes only after a
     * recipient device accepts a copy.
     */
    suspend fun edit(contactId: String, messageId: String, newText: String): SendOutcome

    /** Send [ref], a sticker from a pack on this phone. Recorded among the recents. */
    suspend fun sendSticker(contactId: String, ref: com.construct.messenger.stickers.StickerReference): SendOutcome

    /**
     * Send [items] to [contactId], one after another in their order, each as an ordinary message
     * of its kind (`ForwardItem`). An item whose bytes are on neither this device nor the server
     * is skipped. How many were skipped.
     */
    suspend fun forward(contactId: String, items: List<com.construct.messenger.data.model.ForwardItem>): Int

    /** Send again one of ours that no device took (iOS Retry). */
    suspend fun retry(contactId: String, messageId: String): SendOutcome

    /**
     * React to [messageId] with [emoji], or take the reaction off when it is the one already set
     * (iOS `localToggle`). Shown at once; put back as it was when no device took it. False when
     * nothing was sent.
     */
    suspend fun react(contactId: String, messageId: String, emoji: String): Boolean

    /**
     * Remove [messageId] from this phone's transcript. iOS delete does not tell
     * the peer, and a `DeleteMessage` Android sent would have no consumer there.
     */
    suspend fun delete(contactId: String, messageId: String)

    /**
     * The chat is on screen: what arrives is read as it lands, so unread goes to zero and its
     * notification is withdrawn. Call on every appearance, not once. Returns the first message
     * that was unread, where the "new messages" line stands; null when nothing was.
     */
    suspend fun chatShown(contactId: String): String?

    /** Off screen (navigated away, or the app went to the background). */
    fun chatHidden(contactId: String)

    /**
     * How many messages came in after [messageId], or in all for null. Null when that message is
     * not here.
     */
    suspend fun incomingAfter(contactId: String, messageId: String?): Int?

    /** Messages of every chat that contain [query], newest first. */
    suspend fun search(query: String, limit: Int): List<MessageMatch>

    /** The ids of the messages with [contactId] that contain [query], newest first. */
    suspend fun searchChat(contactId: String, query: String, limit: Int): List<String>
}

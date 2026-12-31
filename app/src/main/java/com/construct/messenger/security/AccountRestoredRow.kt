package com.construct.messenger.security

import com.construct.messenger.data.local.CONTENT_TYPE_ACCOUNT_RESTORED
import com.construct.messenger.data.local.ChatStore
import com.construct.messenger.data.local.MessageRecord
import com.construct.messenger.data.local.MessageStore
import com.construct.messenger.data.local.refreshChatPreview
import com.construct.messenger.data.model.DeliveryStatus
import com.construct.messenger.service.MediaPreviewText
import com.construct.messenger.service.of
import java.security.MessageDigest
import javax.inject.Inject

/**
 * "Bob restored their account": a calm line in the conversation when a contact's account key was
 * replaced by their recovery phrase. The phrase says it is them, so it is not an alarm; it is said,
 * because somebody may have found the phrase.
 *
 * The row is local, never sent and not in a history transfer: it is what this device checked. It
 * holds no words, and the name is read when it is drawn. **Canon:** iOS `AccountRestoredRow`.
 */
class AccountRestoredRow @Inject constructor(
    private val chats: ChatStore,
    private val messages: MessageStore,
    private val preview: MediaPreviewText,
) {
    /** Written into the chat with [accountId] when there is one; it opens none. False: nothing was added. */
    suspend fun write(accountId: String, publicKey: ByteArray, atMs: Long = System.currentTimeMillis()): Boolean {
        val chat = chats.forPeer(accountId) ?: return false
        val row = MessageRecord(
            id = messageId(accountId, publicKey),
            chatId = chat.id,
            text = "",
            isSentByMe = false,
            timestampMs = atMs,
            deliveryStatus = DeliveryStatus.DELIVERED,
            contentType = CONTENT_TYPE_ACCOUNT_RESTORED,
        )
        if (!messages.insert(row)) return false
        messages.refreshChatPreview(chats, chat.id, preview::of)
        return true
    }

    companion object {
        private const val PREFIX = "restored-"
        private const val KEY_BYTES = 8

        /** One row per key: the same verdict twice adds nothing. */
        fun messageId(accountId: String, publicKey: ByteArray): String {
            val key = MessageDigest.getInstance("SHA-256").digest(publicKey).take(KEY_BYTES).joinToString("") { "%02x".format(it) }
            return "$PREFIX${accountId.lowercase()}-$key"
        }

        /** The account the row [messageId] is about; null for any other row. */
        fun accountOf(messageId: String): String? =
            messageId.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)?.substringBeforeLast('-', "")?.takeIf { it.isNotEmpty() }
    }
}

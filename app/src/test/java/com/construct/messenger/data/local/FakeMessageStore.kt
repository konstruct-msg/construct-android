package com.construct.messenger.data.local

import com.construct.messenger.data.model.DeliveryStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** [MessageStore] in a map, for tests; [MessageStoreContract] holds it to the core store's behaviour. */
internal class FakeMessageStore(
    /** The account a chat is with; a chat it does not know is held to nobody. */
    private val peerOf: suspend (chatId: String) -> String? = { null },
    /** The chat's unread count, which the chat's own store holds. */
    private val unreadOf: suspend (chatId: String) -> Int = { 0 },
) : MessageStore {
    val rows = linkedMapOf<String, MessageRecord>()

    /** Receipts that came before their message: its id to the account that sent the receipt. */
    private val early = mutableSetOf<Pair<String, String>>()

    private suspend fun MessageRecord.wentTo(peerId: String) =
        isSentByMe && peerOf(chatId)?.equals(peerId, ignoreCase = true) != false

    private fun stored(id: String) = rows.keys.firstOrNull { it.equals(id, ignoreCase = true) }

    private fun change(id: String, f: (MessageRecord) -> MessageRecord) {
        stored(id)?.let { key -> rows[key] = f(rows.getValue(key)) }
    }

    override fun observeChat(chatId: String): Flow<List<MessageRecord>> = flow {
        emit(rows.values.filter { it.chatId == chatId && it.contentType == 0 }.sortedWith(compareBy({ it.orderKey }, { it.id })))
    }

    override suspend fun get(id: String): MessageRecord? = stored(id)?.let(rows::get)

    override suspend fun insert(message: MessageRecord): Boolean {
        if (message.id in rows) return false
        val receipted = early.filter { it.first == message.id.lowercase() }
        early.removeAll(receipted.toSet())
        val status = if (receipted.any { message.wentTo(it.second) }) DeliveryStatus.DELIVERED else message.deliveryStatus
        rows[message.id] = message.copy(orderKey = message.orderKeyOrLocal(), deliveryStatus = status)
        return true
    }

    override suspend fun setDeliveryStatus(id: String, status: DeliveryStatus): Boolean {
        val key = stored(id) ?: return false
        val row = rows.getValue(key)
        if (row.deliveryStatus == status || row.deliveryStatus.evidenceRank() > status.evidenceRank()) return false
        rows[key] = row.copy(deliveryStatus = status)
        return true
    }

    override suspend fun recordDeliveryReceipt(peerId: String, messageIds: List<String>): List<String> =
        messageIds.mapNotNull { id ->
            val key = stored(id)
            if (key == null) early += id.lowercase() to peerId
            key?.takeIf { rows.getValue(it).wentTo(peerId) && setDeliveryStatus(it, DeliveryStatus.DELIVERED) }
        }

    override suspend fun edit(id: String, text: String, mediaPayload: ByteArray?) = change(id) {
        it.copy(text = text, isEdited = true, mediaPayload = mediaPayload ?: it.mediaPayload)
    }

    override suspend fun setOrderKey(id: String, orderKey: String): Boolean {
        val key = stored(id) ?: return false
        if (rows.getValue(key).orderKey == orderKey) return false
        rows[key] = rows.getValue(key).copy(orderKey = orderKey)
        return true
    }

    override suspend fun setMedia(id: String, mediaType: String, mediaPayload: ByteArray) =
        change(id) { it.copy(mediaType = mediaType, mediaPayload = mediaPayload) }

    override suspend fun latestVisible(chatId: String): MessageRecord? =
        rows.values.filter { it.chatId == chatId && isListedContentType(it.contentType) }.maxWithOrNull(compareBy({ it.orderKey }, { it.id }))

    override suspend fun ownInStatus(status: DeliveryStatus, limit: Int): List<MessageRecord> =
        rows.values.filter { it.isSentByMe && it.deliveryStatus == status }
            .sortedWith(compareBy({ it.orderKey }, { it.id })).take(limit)

    override suspend fun delete(id: String) {
        stored(id)?.let(rows::remove)
    }

    override suspend fun setTranscript(id: String, text: String?, language: String?, atMs: Long): Boolean {
        val key = stored(id) ?: return false
        rows[key] = rows.getValue(key).copy(transcript = text, transcriptLanguage = language?.takeIf { text != null })
        return true
    }

    /** The fake keeps no media index: what reads it is tested on [CoreMessageStore]. */
    override suspend fun media(
        chatId: String,
        kinds: List<uniffi.construct_core.LocalMediaKind>,
        before: ChatMediaItem?,
        limit: Int,
    ): List<ChatMediaItem> = emptyList()

    private fun listed(chatId: String) = rows.values
        .filter { it.chatId == chatId && isListedContentType(it.contentType) }.sortedWith(compareBy({ it.orderKey }, { it.id }))

    /** The calls it holds all count: whether one was missed is the call log's to say. */
    private fun incoming(chatId: String) = listed(chatId).filter { !it.isSentByMe }

    override suspend fun firstUnread(chatId: String): String? =
        incoming(chatId).takeLast(unreadOf(chatId).coerceAtLeast(0)).firstOrNull()?.id

    override suspend fun incomingAfter(chatId: String, messageId: String?): Int? {
        if (messageId == null) return incoming(chatId).size
        val after = stored(messageId)?.let(rows::getValue) ?: return null
        return incoming(chatId).count { compareValuesBy(it, after, { r -> r.orderKey }, { r -> r.id }) > 0 }
    }

    private fun MessageRecord.answers(query: String) = contentType == 0 && text.contains(query, ignoreCase = true)

    override suspend fun search(query: String, limit: Int): List<MessageRecord> =
        rows.values.filter { it.answers(query) }.sortedByDescending { it.timestampMs }.take(limit)

    override suspend fun searchChat(chatId: String, query: String, limit: Int): List<String> =
        listed(chatId).filter { it.answers(query) }.asReversed().take(limit).map { it.id }

    override suspend fun deleteChat(chatId: String) {
        rows.values.removeAll { it.chatId == chatId }
    }
}

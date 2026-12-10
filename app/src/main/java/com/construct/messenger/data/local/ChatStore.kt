package com.construct.messenger.data.local

import com.construct.messenger.data.model.ChatActivity
import com.construct.messenger.util.ConversationId
import kotlinx.coroutines.flow.Flow

/**
 * A conversation with one peer: its list preview, unread count and pin.
 *
 * Our own type — not the core's `LocalChat` (TODO 136, the seam).
 * [peerId] is the peer's **ServerUserId**; one chat per peer.
 */
data class ChatRecord(
    val id: String,
    val peerId: String,
    /** The list's preview, as the client formatted it. */
    val lastMessageText: String? = null,
    val lastMessageTimeMs: Long? = null,
    val unreadCount: Int = 0,
    val isPinned: Boolean = false,
)

/**
 * The chats this device holds — the only way in to their rows (TODO 136, step 1). Writes change
 * their named fields of one chat, as `LocalStore`'s do in the core: the preview and the unread
 * count are written by every arriving message, from whichever coroutine received it, and a read,
 * a change and a write back would lose one of two. A write to a chat that does not exist changes
 * nothing.
 *
 * A chat's peer must have a contact row first ([ContactStore.ensure]) — the core holds the chat to
 * it.
 */
interface ChatStore {
    /** The chats list: pinned first, then most recent. */
    fun observeAll(): Flow<List<ChatRecord>>

    /** Each chat with its count of user-visible messages — how active each contact is (Synapses). */
    fun observeActivity(): Flow<List<ChatActivity>>

    suspend fun get(id: String): ChatRecord?

    /** The persisted chat, regardless of the shape of its local id. */
    suspend fun forPeer(peerId: String): ChatRecord?

    /** Follows the local id through creation, deletion and replacement, not preview changes. */
    fun observeIdForPeer(peerId: String): Flow<String?>

    /** Adds [chat] unless its id or peer already has a chat. False leaves the held row unchanged. */
    suspend fun insert(chat: ChatRecord): Boolean

    /** Sets the preview whatever it was — after a deletion; both null when no message is left. */
    suspend fun setPreview(id: String, text: String?, timeMs: Long?)

    suspend fun incrementUnread(id: String)

    suspend fun setUnread(id: String, count: Int)

    suspend fun setPinned(id: String, pinned: Boolean)

    /** The chat row. Its messages are the messages domain's (the core takes them with it). */
    suspend fun delete(id: String)
}

/**
 * The chat with [peerId], created empty when there is none — before its first message is stored,
 * which the core holds to it. `refreshChatPreview` then sets its preview.
 */
suspend fun ChatStore.ensure(id: String, peerId: String) {
    insert(ChatRecord(id, peerId))
}

/** The local chat to append to, after ensuring its contact exists. Only a fresh row gets a new id. */
suspend fun ChatStore.ensureForPeer(ownId: String, peerId: String): String {
    forPeer(peerId)?.let { return it.id }
    val newId = ConversationId.direct(ownId, peerId)
    if (insert(ChatRecord(newId, peerId))) return newId
    // A concurrent import or receive may have created a chat under another id.
    return checkNotNull(forPeer(peerId)) { "local chat could not be created or found" }.id
}

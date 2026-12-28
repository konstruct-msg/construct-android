package com.construct.messenger.data.local

import com.construct.messenger.data.model.ChatActivity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** [ChatStore] in a map, for tests; [ChatStoreContract] holds it to the core store's behaviour. */
internal class FakeChatStore : ChatStore {
    val rows = linkedMapOf<String, ChatRecord>()

    private fun change(id: String, f: (ChatRecord) -> ChatRecord) {
        rows[id]?.let { rows[id] = f(it) }
    }

    override fun observeAll(): Flow<List<ChatRecord>> = flow {
        emit(rows.values.sortedWith(compareByDescending<ChatRecord> { it.isPinned }.thenByDescending { it.lastMessageTimeMs ?: Long.MIN_VALUE }))
    }

    override fun observeActivity(): Flow<List<ChatActivity>> = flow { emit(emptyList()) }
    override suspend fun get(id: String): ChatRecord? = rows[id]
    override suspend fun forPeer(peerId: String): ChatRecord? = rows.values.firstOrNull { it.peerId == peerId }

    // No chat here goes on with another account: that is the core's, and is tested on its store.
    override suspend fun ofAccount(accountId: String): ChatRecord? = forPeer(accountId)
    override fun observeOfAccount(accountId: String): Flow<AccountChat?> =
        flow { emit(forPeer(accountId)?.let { AccountChat(it, emptyList()) }) }
    override fun observeLeftAccounts(): Flow<Set<String>> = flow { emit(emptySet()) }
    override suspend fun continuations(id: String): List<ChatContinuation> = emptyList()
    override suspend fun continueWith(id: String, accountId: String, atMs: Long): Boolean = error("on the core's store only")
    override suspend fun separate(id: String, pastAccount: String): List<String>? = error("on the core's store only")
    override suspend fun removeCopy(id: String, fromAccount: String): List<String> = error("on the core's store only")

    override fun observeIdForPeer(peerId: String): Flow<String?> = flow { emit(forPeer(peerId)?.id) }

    override suspend fun insert(chat: ChatRecord): Boolean {
        if (chat.id in rows || forPeer(chat.peerId) != null) return false
        rows[chat.id] = chat
        return true
    }

    override suspend fun setPreview(id: String, text: String?, timeMs: Long?) =
        change(id) { it.copy(lastMessageText = text, lastMessageTimeMs = timeMs) }

    override suspend fun incrementUnread(id: String) = change(id) { it.copy(unreadCount = it.unreadCount + 1) }
    override suspend fun setUnread(id: String, count: Int) = change(id) { it.copy(unreadCount = count) }
    override suspend fun setPinned(id: String, pinned: Boolean) = change(id) { it.copy(isPinned = pinned) }
    override suspend fun delete(id: String) { rows.remove(id) }
}

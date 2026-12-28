package com.construct.messenger.domain.usecase

import com.construct.messenger.data.local.ChatStore
import com.construct.messenger.data.local.ContactRecord
import com.construct.messenger.data.local.ContactStore
import com.construct.messenger.data.local.MessageStore
import com.construct.messenger.data.local.refreshChatPreview
import com.construct.messenger.data.local.resolvedName
import com.construct.messenger.data.repository.StorageRepository
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.service.MediaPreviewText
import com.construct.messenger.service.of
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import uniffi.construct_core.chatContinuationOffer

/**
 * Somebody lost the phone and the recovery phrase and made a new account; the old chat goes on with
 * it, and can be taken apart again (todo 459). The store does both; the core says what a contact's
 * card offers (`chat_continuation_offer`). Only the person holding this phone starts it: the app
 * never suggests it, because "it's me, I have a new account" is what a stranger writes too
 * (vault `decisions/a-chat-continues-with-a-new-account.md`). **Canon:** iOS `ChatContinuation`.
 */
@Singleton
class ChatContinuationUseCase @Inject constructor(
    private val chats: ChatStore,
    private val contacts: ContactStore,
    private val messages: MessageStore,
    private val files: StorageRepository,
    private val mediaPreview: MediaPreviewText,
) {
    /** What the card of one account can do. */
    data class Offer(
        val chatId: String,
        val canContinue: Boolean,
        val past: List<Past>,
        /** The name of whom the chat is with now, when that is another account. */
        val continuesWith: String?,
        /** The chat holds messages of a past account of theirs, and is with them: it can be handed over (todo 466). */
        val canShare: Boolean = false,
        /** What contacts handed over into this chat. */
        val copies: List<Copy> = emptyList(),
    )

    /** A copy the card can take out, and who gave it. */
    data class Copy(val fromAccount: String, val name: String, val messages: Int, val firstMs: Long, val lastMs: Long)

    /** A past account the card can take out. [name] is null when its contact was deleted. */
    data class Past(val accountId: String, val name: String?, val untilMs: Long)

    /** A contact the chat can go on with. Two accounts of one person often carry one name: the day tells them apart. */
    data class Candidate(val accountId: String, val name: String, val avatar: ByteArray?, val addedAtMs: Long?) {
        // ByteArray field: structural equality must be explicit.
        override fun equals(other: Any?): Boolean = other is Candidate && accountId == other.accountId &&
            name == other.name && avatar.contentEquals(other.avatar) && addedAtMs == other.addedAtMs

        override fun hashCode(): Int = accountId.hashCode()
    }

    /** Null while there is no chat: nothing to go on with. */
    fun observe(accountId: String): Flow<Offer?> =
        combine(chats.observeOfAccount(accountId), contacts.observeAll()) { held, people ->
            if (held == null) return@combine null
            val byId = people.associateBy(ContactRecord::id)
            val offer = chatContinuationOffer(accountId, held.chat.peerId, held.past.map { it.accountId })
            Offer(
                chatId = held.chat.id,
                canContinue = offer.canContinue,
                past = held.past.filter { it.accountId in offer.separable }
                    .map { Past(it.accountId, byId[it.accountId]?.resolvedName(it.accountId), it.continuedAtMs) },
                continuesWith = offer.continuesWith?.let { byId[it].resolvedName(it) },
                canShare = held.past.isNotEmpty() && held.chat.peerId == accountId,
                copies = held.copies.map { Copy(it.fromAccount, byId[it.fromAccount].resolvedName(it.fromAccount), it.messages, it.firstMs, it.lastMs) },
            )
        }.distinctUntilChanged()

    /** Contacts already added the usual way, by their QR code; not a blocked one. */
    fun candidates(insteadOf: String): Flow<List<Candidate>> = contacts.observeContacts().map { people ->
        people.filter { it.id != insteadOf }.map { Candidate(it.id, it.resolvedName(it.id), it.avatarData, it.addedAtMs) }
    }

    suspend fun continueWith(chatId: String, accountId: String): Boolean {
        val done = chats.continueWith(chatId, accountId, System.currentTimeMillis())
        Log.i(TAG, "chat ${chatId.takeLast(8)} goes on with ${accountId.take(8)}…: $done")
        return done
    }

    /** Takes [pastAccount] out into a chat of its own, and both chats show their last message. */
    suspend fun separate(chatId: String, pastAccount: String): Boolean {
        val both = chats.separate(chatId, pastAccount)
        Log.i(TAG, "chat ${chatId.takeLast(8)} separated from ${pastAccount.take(8)}…: ${both != null}")
        both?.forEach { messages.refreshChatPreview(chats, it, mediaPreview::of) }
        return both != null
    }

    /** Takes out everything [fromAccount] handed over, its files included, and the chat shows its last message. */
    suspend fun removeCopy(chatId: String, fromAccount: String) {
        val media = chats.removeCopy(chatId, fromAccount)
        messages.refreshChatPreview(chats, chatId, mediaPreview::of)
        files.deleteFiles(media)
        Log.i(TAG, "copy of ${fromAccount.take(8)}… removed from ${chatId.takeLast(8)}, ${media.size} files")
    }

    private companion object {
        const val TAG = "ChatContinuation"
    }
}

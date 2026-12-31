package com.construct.messenger.data.repository

import android.net.Uri
import com.construct.messenger.data.local.ChatPresence
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.ChatContinuation
import com.construct.messenger.data.local.ChatStore
import com.construct.messenger.data.local.MessageStore
import com.construct.messenger.data.local.MessageRecord
import com.construct.messenger.util.MediaWire
import com.construct.messenger.data.local.isListedContentType
import com.construct.messenger.data.local.refreshChatPreview
import com.construct.messenger.service.of
import com.construct.messenger.data.model.DeliveryStatus
import com.construct.messenger.data.model.ForwardItem
import com.construct.messenger.diagnostics.Log
import kotlinx.coroutines.CancellationException
import com.construct.messenger.data.model.MatchExcerpt
import com.construct.messenger.data.model.Message
import com.construct.messenger.data.model.MessageMatch
import com.construct.messenger.data.model.ReplyRef
import com.construct.messenger.domain.usecase.SendContactCardUseCase
import com.construct.messenger.domain.usecase.SendMediaUseCase
import com.construct.messenger.domain.usecase.SendMessageUseCase
import com.construct.messenger.domain.usecase.SendOutcome
import com.construct.messenger.service.IncomingAlerts
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import com.construct.messenger.data.local.ReactionStore
import com.construct.messenger.data.local.applyDecided
import com.construct.messenger.data.local.current
import com.construct.messenger.data.local.restoreLocal
import com.construct.messenger.data.model.MessageReaction
import com.construct.messenger.util.ReactionWire
import uniffi.construct_core.LocalMessagePlace
import uniffi.construct_core.OutgoingKind
import uniffi.construct_core.TranscriptAccountLines
import uniffi.construct_core.reactionSendPlan
import uniffi.construct_core.reactionTargetId
import uniffi.construct_core.transcriptAccountLines

@Singleton
class MessagesRepositoryImpl @Inject constructor(
    private val messages: MessageStore,
    private val keystoreManager: KeystoreManager,
    private val sendMessage: SendMessageUseCase,
    private val chats: ChatStore,
    private val presence: ChatPresence,
    private val alerts: IncomingAlerts,
    private val sendContactCard: SendContactCardUseCase,
    private val receipts: com.construct.messenger.service.DeliveryReceipts,
    private val sendMedia: SendMediaUseCase,
    private val media: MediaRepository,
    private val pickedFiles: com.construct.messenger.media.PickedFiles,
    private val reactions: ReactionStore,
    private val stickers: com.construct.messenger.stickers.StickerStore,
    private val readSync: com.construct.messenger.readsync.ReadSyncOutbox,
    private val mediaPreview: com.construct.messenger.service.MediaPreviewText,
    private val suspended: SuspendedAccount,
    queuedAhead: QueuedAhead,
) : MessagesRepository {

    override val isSuspended: StateFlow<Boolean> = suspended.isSuspended

    override val ownDeviceId: String? get() = keystoreManager.getDeviceId()

    /**
     * Why nothing can be written, or null when it can. The send path refuses a suspended account
     * too; asked here, it leaves no message in the chat that was never going to go.
     */
    private suspend fun refusal(): SendOutcome.Failed? =
        if (suspended.allows(OutgoingKind.WORDS)) null else SendOutcome.Failed("", SendMessageUseCase.SUSPENDED)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override fun observeContact(contactId: String): Flow<List<Message>> {
        val me = keystoreManager.getUserId()?.lowercase() ?: return emptyFlow()
        return chats.observeIdForPeer(contactId).flatMapLatest { chatId ->
            if (chatId == null) return@flatMapLatest flowOf(emptyList())
            combine(messages.observeChat(chatId), reactions.observeChat(chatId)) { rows, reacted ->
                val byTarget = reacted.groupBy { it.targetMessageId }
                // Read with the rows, so the line and the messages it divides change together.
                val lines = accountLines(rows, chats.continuations(chatId))
                rows.mapIndexed { index, row ->
                    row.toModel().copy(
                        startsNextAccount = index.toUInt() in lines.beforeRows,
                        endsPastAccount = lines.atEnd && index == rows.lastIndex,
                        reactions = byTarget[row.id.lowercase()].orEmpty()
                            .map { MessageReaction(it.emoji, isMine = it.reactorUserId == me) },
                    )
                }
            }
        }
    }

    override fun observeNextAccount(contactId: String): Flow<String?> =
        chats.observeOfAccount(contactId).map { held -> held?.chat?.peerId?.takeUnless { it == contactId } }.distinctUntilChanged()

    /** What goes beside a message of ours: the receipts its person is owed, and our card if it was never handed over. */
    private suspend fun afterSent(contactId: String) {
        receipts.goWith(contactId)
        runCatching { sendContactCard.sendIfOwed(contactId) }
    }

    override suspend fun sendSticker(contactId: String, ref: com.construct.messenger.stickers.StickerReference): SendOutcome {
        refusal()?.let { return it }
        stickers.recordUsed(ref)
        val outcome = lanes.inOrder(contactId, ChatSendLanes.Lane.TEXT) { sendMessage.sendSticker(contactId, ref, it) }
        if (outcome is SendOutcome.Sent) afterSent(contactId)
        return outcome
    }

    /**
     * In order and one at a time: each waits for the one before it, uploads included, so a text
     * never overtakes the photo forwarded before it (iOS sends them as their uploads finish).
     * On the repository's scope: leaving the chat must not cut a forward short.
     */
    override suspend fun forward(contactId: String, items: List<ForwardItem>): Int =
        scope.async {
            refusal()?.let { return@async items.size }
            var skipped = 0
            for (item in items) {
                when (item) {
                    is ForwardItem.Text -> send(contactId, item.text, null)
                    is ForwardItem.Sticker -> sendSticker(contactId, item.ref)
                    is ForwardItem.Album -> {
                        val plain = try {
                            item.items.map { media.bytes(it) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // All or nothing: an album sent half would be another message.
                            Log.w(TAG, "forward: an album item is gone — skipped", e)
                            skipped++
                            continue
                        }
                        lanes.inOrder(contactId, ChatSendLanes.Lane.MEDIA) { sendMedia.forward(contactId, item.items, plain, item.caption, turn = it) }
                    }
                    is ForwardItem.Voice -> {
                        val audio = try {
                            media.bytes(item.audio)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "forward: a voice note is gone — skipped", e)
                            skipped++
                            continue
                        }
                        lanes.inOrder(contactId, ChatSendLanes.Lane.MEDIA) { turn ->
                            sendMedia.voice(contactId, audio, item.audio.durationMs ?: 0, item.waveform.map { it / 255f }, turn = turn)
                        }
                    }
                }
            }
            skipped
        }.await()

    override suspend fun setTranscript(messageId: String, text: String, language: String?) {
        messages.setTranscript(messageId, text, language, System.currentTimeMillis())
    }

    /** Behind what is already on its way to the person, as a send written now: Signal's retry is a new job at the end of the queue. */
    override suspend fun retry(contactId: String, messageId: String): SendOutcome =
        scope.async {
            refusal()?.let { return@async it }
            val lane = ChatSendLanes.Lane.of(messages.get(messageId)?.mediaType)
            retrying += messageId.lowercase()
            try {
                lanes.inOrder(contactId, lane) { sendMedia.retry(contactId, messageId, it) }
            } finally {
                retrying -= messageId.lowercase()
            }
        }.await()

    /**
     * The sends a previous process left on their way (todo 321): their rows are SENDING, and
     * nothing of that process is left to finish them — the wait for a turn lived in its memory.
     * iOS fails such a row at launch and its retry fetch sends it again (`StuckSend`,
     * `MessageQueueManager.resetStuckSendingMessages`); Signal keeps the job and runs it on. Here
     * each goes again as a retry, through its lane: every place is taken first, in the transcript
     * order, then they leave side by side. One that cannot be sent again (a voice note whose upload
     * never finished) stays FAILED, where the person sees it.
     *
     * Once a process, at its first connect. A row this process is sending is not one: a send
     * written now is later than [startedAtMs], a retry is in [retrying].
     */
    suspend fun resumeOrphanedSends() {
        if (!resumed.compareAndSet(false, true)) return
        val orphans = messages.ownInStatus(DeliveryStatus.SENDING, ORPHANS_AT_ONCE)
            .filter { it.contentType == 0 && it.timestampMs < startedAtMs && it.id.lowercase() !in retrying }
        if (orphans.isEmpty()) return
        Log.i(TAG, "resuming ${orphans.size} send(s) a previous process left")
        val resumes = orphans.mapNotNull { row ->
            val peer = chats.get(row.chatId)?.peerId ?: return@mapNotNull null
            // FAILED first: a resume is a retry, and a retry is of a message no device took.
            messages.setDeliveryStatus(row.id, DeliveryStatus.FAILED)
            Triple(peer, row.id, lanes.place(peer, ChatSendLanes.Lane.of(row.mediaType)))
        }
        resumes.map { (peer, id, place) ->
            scope.async {
                retrying += id.lowercase()
                try {
                    place.run { sendMedia.retry(peer, id, it) }
                } finally {
                    retrying -= id.lowercase()
                }
            }
        }.awaitAll()
    }

    override suspend fun react(contactId: String, messageId: String, emoji: String): Boolean {
        if (refusal() != null) return false
        val myId = keystoreManager.getUserId() ?: return false
        val target = reactionTargetId(messageId) ?: return false
        val nowMs = System.currentTimeMillis()
        val previous = reactions.current(target, myId)
        // What the tap means — on, off, or nothing for a non-emoji — is the core's (`reaction_send_plan`).
        val plan = reactionSendPlan(target, previous?.emoji, emoji, nowMs) ?: return false
        reactions.applyDecided(plan.targetMessageId, myId, plan.incoming, plan.timestampMs, nowMs)
        // Off the chat's scope: leaving the screen must not leave a reaction half sent.
        val outcome = scope.async { sendMessage.react(contactId, ReactionWire.encode(plan)) }.await()
        if (outcome is SendOutcome.Failed) {
            reactions.restoreLocal(plan.targetMessageId, myId, previous, nowMs)
            return false
        }
        return true
    }

    /**
     * On a scope of its own, as photos are: the composer is cleared at once, so leaving the chat
     * right after a send is the ordinary case, and must not leave the bubble SENDING for good.
     */
    override suspend fun send(contactId: String, text: String, reply: ReplyRef?): SendOutcome =
        scope.async {
            refusal()?.let { return@async it }
            val outcome = lanes.inOrder(contactId, ChatSendLanes.Lane.TEXT) { sendMessage(contactId, text, reply, it) }
            // The first time we write to a device, it gets our card too (the other trigger is
            // hearing from it). After the message, so a control envelope never delays the bubble.
            if (outcome is SendOutcome.Sent) {
                afterSent(contactId)
            }
            outcome
        }.await()

    /** On a scope of its own: leaving the chat must not cancel an upload half done. */
    override suspend fun sendPhotos(
        contactId: String,
        uris: List<Uri>,
        caption: String,
        reply: ReplyRef?,
        quality: com.construct.messenger.media.VideoQuality,
    ): SendOutcome =
        scope.async {
            refusal()?.let { return@async it }
            val outcome = lanes.inOrder(contactId, ChatSendLanes.Lane.MEDIA) { sendMedia.photos(contactId, uris, caption, reply, quality, it) }
            if (outcome is SendOutcome.Sent) {
                afterSent(contactId)
            }
            outcome
        }.await()

    override suspend fun sendVoice(contactId: String, recording: java.io.File, durationMs: Long, waveform: List<Float>, reply: ReplyRef?): SendOutcome =
        scope.async { refusal() ?: lanes.inOrder(contactId, ChatSendLanes.Lane.MEDIA) { sendMedia.voice(contactId, recording, durationMs, waveform, reply, it) } }.await()

    override suspend fun sendVideoNote(contactId: String, take: com.construct.messenger.media.VideoNoteTake, reply: ReplyRef?): SendOutcome =
        scope.async { refusal() ?: lanes.inOrder(contactId, ChatSendLanes.Lane.MEDIA) { sendMedia.videoNote(contactId, take, reply, it) } }.await()

    override suspend fun sendFiles(contactId: String, uris: List<Uri>, caption: String, reply: ReplyRef?): SendOutcome =
        scope.async { refusal() ?: lanes.inOrder(contactId, ChatSendLanes.Lane.MEDIA) { sendMedia.files(contactId, uris, caption, reply, it) } }.await()

    override suspend fun openable(item: com.construct.messenger.data.model.MediaItem, name: String): Uri = media.openable(item, name)

    override fun describe(uri: Uri): Pair<String, Long> = pickedFiles.describe(uri)

    override suspend fun saveToGallery(item: com.construct.messenger.data.model.MediaItem) = media.saveToGallery(item)

    override suspend fun mediaBytes(item: com.construct.messenger.data.model.MediaItem): ByteArray = media.bytes(item)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Sends to one person go one at a time, in the order written (todo 321). */
    private val lanes = ChatSendLanes(queuedAhead)

    /** When this process began: a SENDING row written before it is a previous process's ([resumeOrphanedSends]). */
    private val startedAtMs = System.currentTimeMillis()
    private val retrying: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val resumed = java.util.concurrent.atomic.AtomicBoolean(false)

    override suspend fun edit(contactId: String, messageId: String, newText: String): SendOutcome =
        scope.async { refusal() ?: sendMessage.edit(contactId, messageId, newText) }.await()

    override suspend fun delete(contactId: String, messageId: String) {
        if (keystoreManager.getUserId() == null) return
        val chatId = chats.forPeer(contactId)?.id ?: return
        val row = messages.get(messageId) ?: return
        if (row.chatId != chatId) return
        messages.delete(row.id)
        messages.refreshChatPreview(chats, chatId, mediaPreview::of)
    }

    override suspend fun chatShown(contactId: String): String? {
        // Presence first: a message landing between these two lines is then not counted, and a
        // chatHidden that comes while the store is read is not undone by a late "shown".
        presence.shown(contactId)
        val chat = if (keystoreManager.getUserId() != null) chats.forPeer(contactId) else null
        val firstUnread = chat?.let { messages.firstUnread(it.id) }
        chat?.let { chats.setUnread(it.id, 0) }
        alerts.clear(contactId)
        // Read here: the account's other devices learn it, batched (TODO 153).
        readSync.noteRead(contactId)
        return firstUnread
    }

    override fun chatHidden(contactId: String) = presence.hidden(contactId)

    override suspend fun incomingAfter(contactId: String, messageId: String?): Int? =
        chats.forPeer(contactId)?.let { messages.incomingAfter(it.id, messageId) }

    override suspend fun search(query: String, limit: Int): List<MessageMatch> {
        val me = keystoreManager.getUserId() ?: return emptyList()
        // One lookup per chat, not per message; our own account is no peer, so its chat is left out.
        val peers = mutableMapOf<String, String?>()
        return messages.search(query, limit).filter { isListedContentType(it.contentType) }.mapNotNull { row ->
            val peer = peers.getOrPut(row.chatId) { chats.get(row.chatId)?.peerId?.takeUnless { it.equals(me, ignoreCase = true) } }
            peer?.let { MessageMatch(row.id, it, row.timestampMs, MatchExcerpt.of(row.text, query)) }
        }
    }

    override suspend fun searchChat(contactId: String, query: String, limit: Int): List<String> =
        chats.forPeer(contactId)?.let { messages.searchChat(it.id, query, limit) }.orEmpty()

    private companion object {
        const val TAG = "MessagesRepository"

        /** More than a person leaves unsent; the rest go at the next process's start. */
        const val ORPHANS_AT_ONCE = 500
    }
}

/** Where the core puts the "new account" lines among [rows], which are the whole chat. */
private fun accountLines(rows: List<MessageRecord>, past: List<ChatContinuation>): TranscriptAccountLines =
    if (past.isEmpty()) {
        TranscriptAccountLines(emptyList(), false)
    } else {
        transcriptAccountLines(rows.map { LocalMessagePlace(it.id, it.orderKey) }, past.map { it.starts }, endsWithChat = true)
    }

private fun MessageRecord.toModel(): Message = Message(
    id = id,
    chatId = chatId,
    body = text,
    isOutgoing = isSentByMe,
    timestamp = timestampMs,
    deliveryStatus = deliveryStatus,
    replyToId = replyToId,
    replyPreview = replyPreview,
    replyMediaType = replyMediaType,
    isEdited = isEdited,
    media = MediaWire.decode(mediaType, mediaPayload),
    transcript = transcript,
    callId = if (contentType == com.construct.messenger.data.local.CONTENT_TYPE_CALL) {
        com.construct.messenger.calls.CallTranscript.callId(id)
    } else {
        null
    },
    isUnsupported = contentType == com.construct.messenger.data.local.CONTENT_TYPE_UNSUPPORTED,
    isAccountRestored = contentType == com.construct.messenger.data.local.CONTENT_TYPE_ACCOUNT_RESTORED,
    isClosed = isClosed,
    copiedFrom = copiedFrom,
)

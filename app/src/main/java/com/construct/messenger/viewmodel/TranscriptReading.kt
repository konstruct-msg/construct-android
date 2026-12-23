package com.construct.messenger.viewmodel

import com.construct.messenger.data.model.Message
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Where the transcript is to go: asked here, carried out by whoever owns the list. */
sealed interface TranscriptJump {
    val messageId: String

    /** To the "new messages" line, which stands above [messageId]. */
    data class ToLine(
        override val messageId: String,
        /** The chat came back on screen: a reader who was in its history stays there. */
        val onlyIfFollowing: Boolean,
    ) : TranscriptJump

    /** To [messageId], pointed out for a moment — together with [from], the reply that was tapped. */
    data class ToMessage(
        override val messageId: String,
        /** The chat opens there, so there is no way to it to show. */
        val opening: Boolean = false,
        val from: String? = null,
    ) : TranscriptJump
}

/**
 * How far one chat has been read: where its "new messages" line stands, how many new messages wait
 * below what has been on screen, and where the transcript is to go.
 *
 * What counts as new is the core's (`first_unread`, `incoming_after`); this holds the reader's
 * place, which is always a message that came in — ours are not news to the one who wrote them, and
 * an unsent one stands at the end whatever arrives after it.
 */
class TranscriptReading(
    private val scope: CoroutineScope,
    /** The chat's messages; nothing until they are loaded. */
    private val messages: Flow<List<Message>>,
    private val incomingAfter: suspend (messageId: String?) -> Int?,
) {
    private val _placed = MutableStateFlow(false)

    /** Whether it is known where the chat opens; the transcript is not drawn before. */
    val placed: StateFlow<Boolean> = _placed.asStateFlow()

    private val _unreadLine = MutableStateFlow<String?>(null)

    /** The message the "new messages" line stands above. */
    val unreadLine: StateFlow<String?> = _unreadLine.asStateFlow()

    private val _jump = MutableStateFlow<TranscriptJump?>(null)
    val jump: StateFlow<TranscriptJump?> = _jump.asStateFlow()

    /** The lowest incoming message that has been on screen; null when none has. */
    private val seen = MutableStateFlow<String?>(null)
    private var rows: List<Message> = emptyList()

    /** New messages below what has been on screen: the number on the "down" button. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val newBelow: StateFlow<Int> = combine(messages, seen, placed) { _, id, known -> id to known }
        .mapLatest { (id, known) -> if (known) incomingAfter(id) ?: 0 else 0 }
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), 0)

    init {
        scope.launch {
            messages.collect { now ->
                seen.value = carried(seen.value, rows, now)
                rows = now
            }
        }
    }

    /**
     * The chat is on screen. [firstUnread] is what the store said before the count went to zero;
     * [focus] is a message the chat was opened for, which goes before the line.
     */
    suspend fun shown(firstUnread: String?, focus: String?) {
        val loaded = messages.first()
        val opening = !_placed.value
        if (opening) {
            val line = loaded.indexOfFirst { it.id == firstUnread }
            seen.value = lastIncoming(if (line < 0) loaded.lastIndex else line - 1, loaded)
        }
        // Nothing new since the last time: the line stays where it was.
        if (firstUnread != null) _unreadLine.value = firstUnread
        _jump.value = when {
            focus != null -> TranscriptJump.ToMessage(focus, opening)
            firstUnread != null -> TranscriptJump.ToLine(firstUnread, onlyIfFollowing = !opening)
            else -> _jump.value
        }
        _placed.value = true
    }

    /** The message [id] is on screen, and everything above it has been or was passed over. */
    fun noteSeen(id: String) {
        if (!_placed.value) return
        val now = lastIncoming(rows.indexOfFirst { it.id == id }, rows) ?: return
        val before = seen.value
        if (before == null || rows.indexOfFirst { it.id == before } < rows.indexOfFirst { it.id == now }) seen.value = now
    }

    /** Whoever answers has read what was new. */
    fun answered() {
        _unreadLine.value = null
    }

    fun show(messageId: String, from: String? = null) {
        _jump.value = TranscriptJump.ToMessage(messageId, from = from)
    }

    /** [jump] was carried out. Another asked for meanwhile stays. */
    fun arrived(jump: TranscriptJump) {
        _jump.compareAndSet(jump, null)
    }

    companion object {
        /** The incoming message at [index] of [rows] or nearest above it. */
        internal fun lastIncoming(index: Int, rows: List<Message>): String? =
            (index downTo 0).firstOrNull { !rows[it].isOutgoing }?.let { rows[it].id }

        /** The reader's place after a change of the rows: a deleted one passes to the one above it. */
        internal fun carried(seen: String?, before: List<Message>, after: List<Message>): String? {
            if (seen == null || after.any { it.id == seen }) return seen
            val left = after.mapTo(HashSet()) { it.id }
            val at = before.indexOfFirst { it.id == seen }
            return (at downTo 0).firstOrNull { !before[it].isOutgoing && before[it].id in left }?.let { before[it].id }
        }
    }
}

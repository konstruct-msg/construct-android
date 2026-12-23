package com.construct.messenger.viewmodel

import com.construct.messenger.diagnostics.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A search open in one chat. */
data class ChatSearch(
    val query: String = "",
    /** The messages that answer [answered], newest first. */
    val hits: List<String> = emptyList(),
    /** The match the reader is on. */
    val position: Int = 0,
    /** What [hits] answers; null before the first answer. */
    val answered: String? = null,
) {
    val current: String? get() = hits.getOrNull(position)
    val canGoOlder: Boolean get() = position + 1 < hits.size
    val canGoNewer: Boolean get() = position > 0
}

/**
 * Search in one chat, over all of it: the store's index answers, and the transcript goes to the
 * match, so it is read with what was said around it.
 */
class TranscriptSearch(
    private val scope: CoroutineScope,
    private val find: suspend (query: String, limit: Int) -> List<String>,
    private val show: (messageId: String) -> Unit,
) {
    private val _state = MutableStateFlow<ChatSearch?>(null)

    /** Null while search is closed. */
    val state: StateFlow<ChatSearch?> = _state.asStateFlow()

    private var asking: Job? = null

    fun open() {
        _state.compareAndSet(null, ChatSearch())
    }

    fun close() {
        asking?.cancel()
        _state.value = null
    }

    /** Ask the store once typing has paused. */
    fun type(text: String) {
        if (_state.value == null) return
        asking?.cancel()
        val query = text.trim()
        if (query.isEmpty()) {
            _state.value = ChatSearch(query = text)
            return
        }
        _state.update { it?.copy(query = text) }
        asking = scope.launch {
            delay(SEARCH_PAUSE_MS)
            val hits = answerOrNothing { find(query, LIMIT) }
            _state.update { it?.copy(hits = hits, position = 0, answered = query) }
            showCurrent()
        }
    }

    fun older() = step(1) { it.canGoOlder }

    fun newer() = step(-1) { it.canGoNewer }

    private fun step(by: Int, can: (ChatSearch) -> Boolean) {
        val now = _state.value?.takeIf(can) ?: return
        _state.value = now.copy(position = now.position + by)
        showCurrent()
    }

    private fun showCurrent() {
        _state.value?.current?.let(show)
    }

    companion object {
        const val LIMIT = 500
    }
}

/** Typing pauses this long before the store is asked. */
internal const val SEARCH_PAUSE_MS = 250L

/** A search the store refused finds nothing; the reader can type on. */
internal suspend fun <T> answerOrNothing(ask: suspend () -> List<T>): List<T> = try {
    ask()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Log.e("Search", "a search over messages failed", e)
    emptyList()
}

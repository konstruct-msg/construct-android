package com.construct.messenger.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.construct.messenger.data.local.Note
import com.construct.messenger.data.model.ChatSummary
import com.construct.messenger.data.model.MessageMatch
import com.construct.messenger.data.repository.ChatsRepository
import com.construct.messenger.data.repository.ConnectionRepository
import com.construct.messenger.data.repository.MailboxGap
import com.construct.messenger.data.repository.MailboxGapNotice
import com.construct.messenger.data.repository.MessagesRepository
import com.construct.messenger.data.repository.NotesRepository
import com.construct.messenger.domain.usecase.ContactActionsUseCase
import com.construct.messenger.media.ChatOnScreen
import com.construct.messenger.ui.components.ConnectionStatus
import com.construct.messenger.ui.screens.chats.ChatsListEntry
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import javax.inject.Inject

data class MainUiState(
    val chats: List<ChatSummary> = emptyList(),
    val suggestedContactId: String = "",
    val connection: ConnectionStatus = ConnectionStatus.UNKNOWN,
)

/** What a search over every chat found, and the [query] it answers; empty when there is none. */
data class MessageMatches(val query: String = "", val rows: List<MessageMatch> = emptyList())

@HiltViewModel
class MainViewModel @Inject constructor(
    private val chatsRepository: ChatsRepository,
    connectionRepository: ConnectionRepository,
    private val contactActions: ContactActionsUseCase,
    private val mailboxGapNotice: MailboxGapNotice,
    notes: NotesRepository,
    private val messages: MessagesRepository,
    private val chatOnScreen: ChatOnScreen,
) : ViewModel() {
    private val searched = MutableStateFlow("")

    /** The messages that answer the search over the list; the last answer stands until the next. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val matches: StateFlow<MessageMatches> = searched.transformLatest { query ->
        if (query.isNotEmpty()) {
            delay(SEARCH_PAUSE_MS)
            emit(MessageMatches(query, answerOrNothing { messages.search(query, MATCHES) }))
        } else {
            emit(MessageMatches())
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MessageMatches())

    fun search(text: String) {
        searched.value = text.trim()
    }

    /** The chat of [match] is about to open: at the message. */
    fun opening(match: MessageMatch) = chatOnScreen.requestFocus(match.contactId, match.messageId)

    /** The newest note, for the chat list's Notes row ([ChatsListEntry.merged]); null when none. */
    val newestNote: StateFlow<Note?> = notes.observe(NOTES_PAGE)
        .map(ChatsListEntry::newestOf)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Messages the server trimmed before this device collected them (TODO 79); null when none. */
    val mailboxGap: StateFlow<MailboxGap.Interval?> = mailboxGapNotice.interval

    init {
        viewModelScope.launch { mailboxGapNotice.load() }
    }

    fun dismissMailboxGap() {
        viewModelScope.launch { mailboxGapNotice.dismiss() }
    }

    val uiState: StateFlow<MainUiState> = combine(chatsRepository.chats, connectionRepository.status) { chats, connection ->
            MainUiState(
                chats = chats,
                suggestedContactId = chatsRepository.suggestedContactId(),
                connection = connection,
            )
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = MainUiState(
                chats = chatsRepository.chats.value,
                suggestedContactId = chatsRepository.suggestedContactId()
            )
        )

    // The row's swipe actions — iOS `ChatsListView.swipeActions`.
    fun togglePin(chat: ChatSummary) {
        viewModelScope.launch { chatsRepository.setPinned(chat.contactId, !chat.isPinned) }
    }

    fun toggleUnread(chat: ChatSummary) {
        viewModelScope.launch { chatsRepository.setUnread(chat.contactId, chat.unreadCount == 0) }
    }

    fun deleteChat(chat: ChatSummary) {
        viewModelScope.launch { contactActions.deleteChat(chat.contactId) }
    }

    private companion object {
        /** Pinned notes come first; a page this long reaches the first unpinned one. */
        const val NOTES_PAGE = 20

        /** The newest messages a search lists; a narrower query finds the older ones. */
        const val MATCHES = 50
    }
}

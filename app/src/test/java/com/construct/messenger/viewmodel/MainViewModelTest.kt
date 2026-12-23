package com.construct.messenger.viewmodel

import com.construct.messenger.data.mock.MockChatsRepository
import com.construct.messenger.test.MainDispatcherRule
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn

class MainViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val connected = object : com.construct.messenger.data.repository.ConnectionRepository {
        override val status = kotlinx.coroutines.flow.MutableStateFlow(com.construct.messenger.ui.components.ConnectionStatus.CONNECTED)
        override val lastHeartbeatAt = kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
    }

    @Test
    fun exposesMockStreamList() = runTest {
        val viewModel = MainViewModel(
            MockChatsRepository(),
            connected,
            org.mockito.kotlin.mock(),
            com.construct.messenger.data.repository.MailboxGapNotice(com.construct.messenger.data.local.FakeSessionBlobStore()),
            org.mockito.kotlin.mock<com.construct.messenger.data.repository.NotesRepository> {
                on { observe(org.mockito.kotlin.any<Int>()) } doReturn kotlinx.coroutines.flow.flowOf(emptyList())
            },
            org.mockito.kotlin.mock(),
            com.construct.messenger.media.ChatOnScreen(),
        )

        assertTrue(viewModel.uiState.value.chats.isNotEmpty())
        assertEquals("test_contact", viewModel.uiState.value.suggestedContactId)
    }

    /** One question per pause, and the last answer stays on screen until the next (454). */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aSearchOverTheListAsksForMessagesOnceTypingPauses() = runTest {
        val asked = mutableListOf<String>()
        val messages = org.mockito.kotlin.mock<com.construct.messenger.data.repository.MessagesRepository> {
            onBlocking { search(org.mockito.kotlin.any(), org.mockito.kotlin.any()) } doAnswer { call ->
                val query = call.getArgument<String>(0)
                asked += query
                listOf(com.construct.messenger.data.model.MessageMatch("id of $query", "kim", 1, query))
            }
        }
        val screen = com.construct.messenger.media.ChatOnScreen()
        val viewModel = MainViewModel(
            MockChatsRepository(), connected, org.mockito.kotlin.mock(),
            com.construct.messenger.data.repository.MailboxGapNotice(com.construct.messenger.data.local.FakeSessionBlobStore()),
            org.mockito.kotlin.mock { on { observe(org.mockito.kotlin.any<Int>()) } doReturn kotlinx.coroutines.flow.flowOf(emptyList()) },
            messages, screen,
        )
        backgroundScope.launch { viewModel.matches.collect {} }
        viewModel.search("ke")
        advanceTimeBy(SEARCH_PAUSE_MS - 1)
        viewModel.search(" keys ")
        advanceUntilIdle()
        assertEquals(listOf("keys"), asked)
        assertEquals("keys", viewModel.matches.value.query)
        viewModel.search("keysx")
        runCurrent()
        assertEquals("keys", viewModel.matches.value.query)

        viewModel.opening(viewModel.matches.value.rows.single())
        assertEquals("id of keys", screen.takeFocus("kim"))

        viewModel.search("")
        advanceUntilIdle()
        assertEquals(MessageMatches(), viewModel.matches.value)
        assertEquals(listOf("keys"), asked)
    }
}

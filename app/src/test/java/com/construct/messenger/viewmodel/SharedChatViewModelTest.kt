package com.construct.messenger.viewmodel

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.construct.messenger.R
import com.construct.messenger.data.local.ChatRecord
import com.construct.messenger.data.local.ChatStore
import com.construct.messenger.data.local.ContactStore
import com.construct.messenger.data.repository.HistoryTransferRepository
import com.construct.messenger.data.repository.HistoryTransferState
import com.construct.messenger.history.HistoryTransferFailure
import com.construct.messenger.security.CoreTestDevice
import com.construct.messenger.ui.navigation.Screen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.construct_core.SharedChatSize
import uniffi.construct_core.readTakeChatQr

/** What the screen of a shared chat asks for, on either side (todo 466). Each test names its mutation. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SharedChatViewModelTest {
    private val transfer = MutableStateFlow<HistoryTransferState>(HistoryTransferState.Idle)
    private val size = SharedChatSize(3uL, 1, 2, 1uL, 9uL)
    private val transfers: HistoryTransferRepository = mock {
        on { state } doReturn transfer
        onBlocking { sharedSize("chat") } doReturn size
        onBlocking { takeCode() } doReturn "our code"
    }
    private val chats: ChatStore = mock { onBlocking { forPeer(KIM) } doReturn ChatRecord("chat", KIM) }
    private val contacts: ContactStore = mock { on { observe(any()) } doReturn flowOf(null) }
    private val theirs = CoreTestDevice.create()
    private val theirCode: String = theirs.core.takeChatQr()

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun screen(giving: Boolean) = SharedChatViewModel(
        SavedStateHandle(mapOf(Screen.SharedChat.CONTACT to KIM, Screen.SharedChat.GIVING to giving)), transfers, chats, contacts,
    )

    private fun failed(why: HistoryTransferFailure, giving: Boolean) {
        transfer.value = HistoryTransferState.Failed(giving, why, nearby = true)
    }

    /** She sees how much before she scans, and the files go only if she says so. Mutations: start by itself; send the files unasked. */
    @Test
    fun givingStartsWithACode() {
        val vm = screen(giving = true)
        assertEquals(size, vm.uiState.value.size)
        verify(transfers, never()).shareChat(any(), any(), any())
        vm.startScan()
        vm.onScanned(theirCode)
        verify(transfers).shareChat(eq(KIM), eq(false), argThat { deviceId == theirs.id })
        verify(transfers, never()).takeChat(any(), any())

        vm.setWithMedia(true)
        vm.startScan()
        vm.onScanned(theirCode)
        verify(transfers).shareChat(eq(KIM), eq(true), any())
    }

    /** Mutations: pass any text on; keep the camera open; the camera reads one code twice. */
    @Test
    fun anotherCodeStartsNothing() {
        val vm = screen(giving = true)
        vm.startScan()
        vm.onScanned("konstruct://check?id=1&fp=2")
        assertTrue(vm.uiState.value.notACode)
        assertFalse(vm.uiState.value.scanning)
        verify(transfers, never()).shareChat(any(), any(), any())
        vm.startScan()
        assertFalse(vm.uiState.value.notACode)
        repeat(2) { vm.onScanned(theirCode) }
        verify(transfers, times(1)).shareChat(any(), any(), any())
    }

    /** After a break the scanned code is still good; one that is not theirs is scanned again. Mutation: the same for both. */
    @Test
    fun aBrokenHandoverStartsOverWithoutAScan() {
        val vm = screen(giving = true)
        vm.startScan()
        vm.onScanned(theirCode)
        clearInvocations(transfers)
        failed(HistoryTransferFailure.CONNECTION_LOST, giving = true)
        vm.again()
        verify(transfers).shareChat(eq(KIM), eq(false), argThat { secret.contentEquals(readTakeChatQr(theirCode)!!.secret) })

        clearInvocations(transfers)
        failed(HistoryTransferFailure.NOT_THEIR_CODE, giving = true)
        vm.again()
        verify(transfers).dismiss()
        verify(transfers, never()).shareChat(any(), any(), any())
    }

    /** He listens as soon as the code is up, and keeps the code through a break: it may be scanned already. Mutation: a new code each time. */
    @Test
    fun takingShowsOneCode() {
        val vm = screen(giving = false)
        assertEquals("our code", vm.uiState.value.code)
        verify(transfers).takeChat(KIM, "our code")
        failed(HistoryTransferFailure.CONNECTION_LOST, giving = false)
        vm.again()
        verify(transfers, times(2)).takeChat(KIM, "our code")
        verifyBlocking(transfers, times(1)) { takeCode() }
        verify(transfers, never()).shareChat(any(), any(), any())
    }

    /** A no is told and closes the screen; a yes stays to show it come. Mutation: close on either. */
    @Test
    fun hisWordIsPassedOn() {
        val vm = screen(giving = false)
        vm.answer(true)
        verify(transfers).answer(true)
        assertFalse(vm.uiState.value.refused)
        vm.answer(false)
        verify(transfers).answer(false)
        assertTrue(vm.uiState.value.refused)
    }

    /** Gone with the screen: a wait, or a question nobody will answer. Mutation: leave it. */
    @Test
    fun leavingEndsTheWait() {
        val store = ViewModelStore()
        store.put("shared", screen(giving = false))
        store.clear()
        verify(transfers).stopWaiting()
    }

    /** No code to show, or nothing to measure: the screen says so and does not spin. Mutation: leave `loaded` unset. */
    @Test
    fun aFailureToStartIsSaid() {
        val broken: HistoryTransferRepository = mock {
            on { state } doReturn transfer
            onBlocking { takeCode() } doAnswerThrow IllegalStateException("no keys")
        }
        val vm = SharedChatViewModel(
            SavedStateHandle(mapOf(Screen.SharedChat.CONTACT to KIM, Screen.SharedChat.GIVING to false)), broken, chats, contacts,
        )
        assertTrue(vm.uiState.value.loaded)
        assertNull(vm.uiState.value.code)
        verify(broken, never()).takeChat(any(), any())
    }

    /** The two sides read one refusal differently. Mutation: one text for both. */
    @Test
    fun aRefusalIsToldFromWhereOneStands() {
        val why = HistoryTransferFailure.NOT_VERIFIED
        assertEquals(R.string.shared_chat_failed_other_keys, SharedChatViewModel.textOf(why, giving = true))
        assertEquals(R.string.shared_chat_failed_not_from_them, SharedChatViewModel.textOf(why, giving = false))
        assertEquals(R.string.history_failed_not_understood, SharedChatViewModel.textOf(HistoryTransferFailure.DAMAGED, giving = false))
    }

    private infix fun <T> org.mockito.stubbing.OngoingStubbing<T>.doAnswerThrow(e: Exception) = thenAnswer { throw e }

    private companion object {
        const val KIM = "b0b00000-0000-4000-8000-000000000003"
    }
}

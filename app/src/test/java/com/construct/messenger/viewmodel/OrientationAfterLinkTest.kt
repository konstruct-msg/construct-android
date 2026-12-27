package com.construct.messenger.viewmodel

import com.construct.messenger.data.mock.MockAuthRepository
import com.construct.messenger.data.mock.MockOrientationStore
import com.construct.messenger.data.repository.AuthRepository
import com.construct.messenger.test.MainDispatcherRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import uniffi.construct_core.DeviceJoinEnd
import uniffi.construct_core.deviceLinkOfferQr
import uniffi.construct_core.newDeviceLinkSecret

/**
 * An account that came by a link or its phrase goes straight to its chats, and the next start must
 * not greet it with the guide for a new account (Redmi, 2026-12-27).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OrientationAfterLinkTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val orientation = MockOrientationStore()

    private fun joining(end: DeviceJoinEnd?): AuthRepository = mock {
        onBlocking { submitJoinRequest() } doReturn ("qr" to "device")
        onBlocking { awaitJoin(any()) } doReturn end
    }

    @Test
    fun aDeviceThatShowedItsQrHasNoGuide() = runTest {
        val viewModel = JoinAccountViewModel(joining(null), orientation)
        viewModel.showJoinRequest()
        advanceUntilIdle()
        assertEquals(true, viewModel.uiState.value.linked)
        assertEquals(true, orientation.completed.first())
    }

    @Test
    fun aDeviceThatWasNotLetInKeepsIt() = runTest {
        val viewModel = JoinAccountViewModel(joining(DeviceJoinEnd.REJECTED), orientation)
        viewModel.showJoinRequest()
        advanceUntilIdle()
        assertNotNull(viewModel.uiState.value.error)
        assertEquals(false, orientation.completed.first())
    }

    @Test
    fun aDeviceThatScannedTheQrHasNoGuide() = runTest {
        val viewModel = JoinAccountViewModel(mock(), orientation)
        viewModel.onScanned(deviceLinkOfferQr("token", null, newDeviceLinkSecret()))
        advanceUntilIdle()
        assertEquals(true, viewModel.uiState.value.linked)
        assertEquals(true, orientation.completed.first())
    }

    @Test
    fun aRestoredAccountHasNoGuide() = runTest {
        val viewModel = RestoreAccountViewModel(MockAuthRepository(), orientation)
        viewModel.submit()
        advanceUntilIdle()
        assertEquals(true, viewModel.uiState.value.done)
        assertEquals(true, orientation.completed.first())
    }
}

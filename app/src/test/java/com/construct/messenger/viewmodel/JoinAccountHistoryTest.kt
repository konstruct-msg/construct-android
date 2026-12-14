package com.construct.messenger.viewmodel

import android.net.Uri
import com.construct.messenger.data.model.AuthState
import com.construct.messenger.data.model.ConfirmedDeviceLink
import com.construct.messenger.data.repository.AuthRepository
import com.construct.messenger.data.repository.HistoryImportCounts
import com.construct.messenger.data.repository.HistoryImportLink
import com.construct.messenger.data.repository.HistoryImportOutcome
import com.construct.messenger.data.repository.HistoryImportRefusal
import com.construct.messenger.data.repository.HistoryImportRepository
import com.construct.messenger.test.MainDispatcherRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever
import uniffi.construct_core.deviceLinkOfferQr

@OptIn(ExperimentalCoroutinesApi::class)
class JoinAccountHistoryTest {
    @get:Rule val mainDispatcherRule = MainDispatcherRule(StandardTestDispatcher())

    private val authState = MutableStateFlow(AuthState())
    private val auth: AuthRepository = mock<AuthRepository>().also { whenever(it.authState).thenReturn(authState) }
    private val history: HistoryImportRepository = mock()
    private val uri: Uri = mock()
    private val linked = ConfirmedDeviceLink("account-from-confirm", "device-from-confirm")
    private val pin = ByteArray(32) { 7 }
    private val counts = HistoryImportCounts(1u, 0u, 0u, 0u, 0u)
    private val model = JoinAccountViewModel(auth, history)

    @Test
    fun aFileAndItsRetryUseTheSuccessfulLinksPinAndExposePartialFailure() = runTest {
        whenever(history.enabled).thenReturn(true)
        whenever(auth.linkDevice(any())).thenReturn(linked)
        val refused = HistoryImportOutcome.Failed(HistoryImportRefusal.INCOMPLETE, counts)
        val complete = HistoryImportOutcome.Complete(counts.copy(messagesAdded = 0u, messagesKept = 1u))
        whenever(history.importDocument(any(), eq(uri))).thenReturn(refused, complete)

        model.onScanned(qr(pin))
        runCurrent()
        assertEquals(HistoryImportPage.ChooseFile, model.uiState.value.history)
        assertFalse(model.uiState.value.linked)
        model.onHistoryDocument(null) // dismissed picker
        assertEquals(HistoryImportPage.ChooseFile, model.uiState.value.history)
        model.onHistoryDocument(uri)
        assertEquals(HistoryImportPage.ConfirmFile, model.uiState.value.history)
        verify(history, org.mockito.kotlin.never()).importDocument(any(), any())
        model.confirmHistory()
        model.onHistoryDocument(uri) // callback repeated while a run is active
        model.finishHistory()
        assertEquals(HistoryImportPage.Reading, model.uiState.value.history)
        runCurrent()
        assertEquals(HistoryImportPage.Finished(refused), model.uiState.value.history)
        assertFalse(model.uiState.value.linked)
        model.onHistoryDocument(uri)
        model.confirmHistory()
        runCurrent()
        assertEquals(HistoryImportPage.Finished(complete), model.uiState.value.history)
        model.finishHistory()
        model.onHistoryDocument(uri) // stale callback after leaving
        assertTrue(model.uiState.value.linked)
        assertNull(model.uiState.value.history)
        argumentCaptor<HistoryImportLink>().also { captured ->
            verify(history, times(2)).importDocument(captured.capture(), eq(uri))
            captured.allValues.forEach {
                assertEquals(linked, it.device)
                assertArrayEquals(pin, it.fingerprint)
            }
        }
    }

    @Test
    fun changingTheSelectedFileDoesNotImportTheFirstOne() = runTest {
        whenever(history.enabled).thenReturn(true)
        whenever(auth.linkDevice(any())).thenReturn(linked)
        val another: Uri = mock()
        val complete = HistoryImportOutcome.Complete(counts)
        whenever(history.importDocument(any(), eq(another))).thenReturn(complete)
        model.onScanned(qr(pin))
        runCurrent()
        model.onHistoryDocument(uri)
        model.chooseAnotherHistoryDocument()
        model.confirmHistory()
        verify(history, org.mockito.kotlin.never()).importDocument(any(), any())
        assertEquals(HistoryImportPage.ChooseFile, model.uiState.value.history)
        model.onHistoryDocument(another)
        model.confirmHistory()
        runCurrent()
        assertEquals(HistoryImportPage.Finished(complete), model.uiState.value.history)
        verify(history).importDocument(any(), eq(another))
    }

    @Test
    fun anOfferWithoutAPinCanLinkButCannotPickAFile() = runTest {
        whenever(history.enabled).thenReturn(true)
        whenever(auth.linkDevice(any())).thenReturn(linked)
        model.onScanned(qr(null))
        runCurrent()
        assertEquals(HistoryImportPage.Unavailable, model.uiState.value.history)
        model.onHistoryDocument(uri)
        runCurrent()
        verify(history).enabled
        verifyNoMoreInteractions(history)
        model.finishHistory()
        assertTrue(model.uiState.value.linked)
    }

    @Test
    fun flowBDoesNotAcquireAFingerprintOrImport() = runTest {
        whenever(history.enabled).thenReturn(true)
        whenever(auth.submitJoinRequest()).thenReturn("request-qr" to "device")
        whenever(auth.awaitJoin("device")).thenReturn(null)
        model.showJoinRequest()
        runCurrent()
        assertEquals(HistoryImportPage.Unavailable, model.uiState.value.history)
        model.onHistoryDocument(uri)
        runCurrent()
        verify(history).enabled
        verifyNoMoreInteractions(history)
        model.finishHistory()
        assertTrue(model.uiState.value.linked)
    }

    @Test
    fun ordinaryBuildsGoToChatsWithoutOfferingImport() = runTest {
        whenever(history.enabled).thenReturn(false)
        whenever(auth.linkDevice(any())).thenReturn(linked)
        model.onScanned(qr(pin))
        runCurrent()
        assertNull(model.uiState.value.history)
        assertTrue(model.uiState.value.linked)
    }

    @Test
    fun aRecreatedRouteWithoutItsPinDoesNotRelinkTheAccount() = runTest {
        authState.value = AuthState(isInitialized = true, deviceId = linked.deviceId)
        val recreated = JoinAccountViewModel(auth, history)
        assertTrue(recreated.uiState.value.linked)
        assertNull(recreated.uiState.value.history)
        recreated.onScanned(qr(pin))
        runCurrent()
        verify(auth, org.mockito.kotlin.never()).linkDevice(any())
    }

    private fun qr(fingerprint: ByteArray?) = deviceLinkOfferQr("test-token", fingerprint, ByteArray(32) { 9 })
}

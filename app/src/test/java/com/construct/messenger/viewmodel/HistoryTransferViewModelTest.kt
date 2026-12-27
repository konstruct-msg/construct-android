package com.construct.messenger.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.construct.messenger.R
import com.construct.messenger.data.model.LinkedDevice
import com.construct.messenger.data.repository.DeviceCodeAnswer
import com.construct.messenger.data.repository.DeviceCodeRepository
import com.construct.messenger.data.repository.DevicesRepository
import com.construct.messenger.data.repository.HistoryTransferRepository
import com.construct.messenger.data.repository.HistoryTransferState
import com.construct.messenger.devicelink.DeviceCertificateIssuer
import com.construct.messenger.history.HistoryTransferFailure
import com.construct.messenger.ui.navigation.Screen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.wheneverBlocking
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the transfer screen asks for, and when the link screen offers it. Each test names its mutation. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HistoryTransferViewModelTest {
    private val transfer = MutableStateFlow<HistoryTransferState>(HistoryTransferState.Idle)
    private val transfers: HistoryTransferRepository = mock { on { state } doReturn transfer }
    private val devices: DevicesRepository = mock()
    private val codes: DeviceCodeRepository = mock()
    private val file: Uri = Uri.parse("content://documents/1")

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun device(id: String, current: Boolean = false) = LinkedDevice(id, id, null, 0, isCurrent = current, isPrimary = current)

    private fun sending(vararg listed: LinkedDevice, chosen: String = ""): HistoryTransferViewModel {
        wheneverBlocking { devices.list() }.thenReturn(listed.toList())
        return HistoryTransferViewModel(
            SavedStateHandle(mapOf(Screen.HistoryTransfer.SENDING to true, Screen.HistoryTransfer.DEVICE to chosen)), devices, transfers, codes,
        )
    }

    /**
     * The one other device is chosen by itself; of two the person chooses, and until then nothing
     * is sent. Mutations: choose the first of many; list this device too.
     */
    @Test
    fun theOnlyOtherDeviceIsChosen() {
        sending(device("me", current = true), device("b")).saveTo(file)
        verify(transfers).send("b", file)

        val many = sending(device("me", current = true), device("c"), device("d"))
        assertNull(many.uiState.value.chosen)
        many.saveTo(file)
        verify(transfers, never()).send("c", file)
        many.choose("d")
        many.saveTo(null)
        verify(transfers, never()).send("d", file)
        many.saveTo(file)
        verify(transfers).send("d", file)
    }

    /** The device just linked comes chosen; one that has left the account does not. Mutation: keep any id given. */
    @Test
    fun aDeviceGivenByTheLinkIsChosenWhileItIsListed() {
        assertEquals("c", sending(device("b"), device("c"), chosen = "c").uiState.value.chosen)
        assertNull(sending(device("b"), device("c"), chosen = "gone").uiState.value.chosen)
    }

    /** A picked file waits for a yes. Mutation: receive on pick. */
    @Test
    fun aPickedFileIsReadOnlyAfterAYes() {
        val receiving = HistoryTransferViewModel(SavedStateHandle(), devices, transfers, codes)
        receiving.picked(file)
        verify(transfers, never()).receive(any())
        receiving.receivePicked()
        verify(transfers).receive(file)
        assertNull(receiving.uiState.value.picked)
    }

    /**
     * The device without the history listens as soon as the screen opens, and stops with it; the one
     * that has it waits for a press. Mutations: listen on the sending side; leave the wait running.
     */
    @Test
    fun theReceivingSideListensAtOnce() {
        val receiving = HistoryTransferViewModel(SavedStateHandle(), devices, transfers, codes)
        verify(transfers).receiveNearby()
        val store = ViewModelStore().apply { put("vm", receiving) }
        verify(transfers, never()).stopWaiting()
        store.clear()
        verify(transfers).stopWaiting()

        val sending = sending(device("me", current = true), device("b"))
        verify(transfers).receiveNearby()
        verify(transfers, never()).sendNearby(any())
        sending.sendNearby()
        verify(transfers).sendNearby("b")
    }

    private fun refused(sending: Boolean, nearby: Boolean) {
        transfer.value = HistoryTransferState.Failed(sending, HistoryTransferFailure.NOT_VERIFIED, nearby = nearby)
    }

    /**
     * What was refused starts over once the code is read, whichever side and way it was; a file being
     * written has no place any more. Mutations: start nothing; start over after any answer.
     */
    @Test
    fun theRefusedTransferStartsOverAfterTheCode() {
        wheneverBlocking { codes.check("code") }.thenReturn(DeviceCodeAnswer.KNOWN)
        wheneverBlocking { codes.check("own") }.thenReturn(DeviceCodeAnswer.THIS_DEVICE)

        val receiving = HistoryTransferViewModel(SavedStateHandle(), devices, transfers, codes)
        refused(sending = false, nearby = true)
        receiving.onScanned("own")
        assertEquals(HistoryTransferViewModel.errorOf(DeviceCodeAnswer.THIS_DEVICE), receiving.uiState.value.codeError)
        verify(transfers).receiveNearby()
        receiving.dismissCodeError()
        receiving.onScanned("code")
        assertNull(receiving.uiState.value.codeError)
        verify(transfers, times(2)).receiveNearby()

        receiving.picked(file)
        receiving.receivePicked()
        refused(sending = false, nearby = false)
        receiving.onScanned("code")
        verify(transfers, times(2)).receive(file)

        val sending = sending(device("me", current = true), device("b"))
        refused(sending = true, nearby = true)
        sending.onScanned("code")
        verify(transfers).sendNearby("b")
        refused(sending = true, nearby = false)
        clearInvocations(transfers)
        sending.onScanned("code")
        verify(transfers).dismiss()
    }

    /** The server did not answer: that is said, and nothing starts. Mutation: read a failure as a yes. */
    @Test
    fun aCodeThatCouldNotBeCheckedStartsNothing() {
        wheneverBlocking { codes.check(any()) }.thenThrow(IllegalStateException("offline"))
        val receiving = HistoryTransferViewModel(SavedStateHandle(), devices, transfers, codes)
        refused(sending = false, nearby = true)
        receiving.onScanned("code")
        assertEquals(R.string.history_failed_network, receiving.uiState.value.codeError)
        verify(transfers).receiveNearby()
    }

    /** The link screen offers the history to the device it linked, not to one from before. Mutation: do not skip the held one. */
    @Test
    fun aLinkOffersTheHistoryToItsOwnDevice() = runTest {
        val vouched = MutableStateFlow<String?>("earlier")
        val issuer: DeviceCertificateIssuer = mock { on { lastVouched } doReturn vouched }
        val link = DeviceLinkViewModel(devices, mock(), issuer)
        assertNull(link.uiState.value.confirmed)
        vouched.value = "new"
        assertEquals("new", link.uiState.value.confirmed)
    }
}

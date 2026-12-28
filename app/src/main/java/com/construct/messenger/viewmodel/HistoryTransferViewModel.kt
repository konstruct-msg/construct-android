package com.construct.messenger.viewmodel

import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.construct.messenger.R
import com.construct.messenger.data.model.LinkedDevice
import com.construct.messenger.data.repository.DeviceCodeAnswer
import com.construct.messenger.data.repository.DeviceCodeRepository
import com.construct.messenger.data.repository.DevicesRepository
import com.construct.messenger.data.repository.HistoryTransferRepository
import com.construct.messenger.data.repository.HistoryTransferState
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.history.HistoryTransferFailure
import com.construct.messenger.ui.navigation.Screen
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class HistoryTransferUiState(
    val sending: Boolean,
    /** This device has just joined the account: leaving the screen is "skip", not "back". */
    val justLinked: Boolean = false,
    /** Sending: the account's other devices, and the one chosen; null until chosen. */
    val devices: List<LinkedDevice> = emptyList(),
    val chosen: String? = null,
    val loading: Boolean = false,
    @StringRes val loadError: Int? = null,
    /** Receiving: the file picked, until the person confirms it. */
    val picked: Uri? = null,
    /** The camera is up for the other device's code; then the server is asked about it. */
    val scanning: Boolean = false,
    val checking: Boolean = false,
    @StringRes val codeError: Int? = null,
    val transfer: HistoryTransferState = HistoryTransferState.Idle,
)

/** Settings → Linked devices → Transfer chat history, on either side of it. */
@HiltViewModel
class HistoryTransferViewModel @Inject constructor(
    arguments: SavedStateHandle,
    private val devices: DevicesRepository,
    private val transfers: HistoryTransferRepository,
    private val codes: DeviceCodeRepository,
) : ViewModel() {
    /** The file last read, for when its source becomes known. */
    private var file: Uri? = null

    private val local = MutableStateFlow(
        HistoryTransferUiState(
            sending = arguments[Screen.HistoryTransfer.SENDING] ?: false,
            justLinked = arguments[Screen.HistoryTransfer.JUST_LINKED] ?: false,
            chosen = arguments.get<String>(Screen.HistoryTransfer.DEVICE)?.ifEmpty { null },
        ),
    )
    val uiState: StateFlow<HistoryTransferUiState> = combine(local, transfers.state) { mine, transfer ->
        mine.copy(transfer = transfer)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, local.value.copy(transfer = transfers.state.value))

    init {
        // An outcome nobody has dismissed belongs to the transfer before this one.
        transfers.dismiss()
        // Whether the history moves is decided on the device that has it; this one listens at once.
        if (local.value.sending) loadDevices() else transfers.receiveNearby()
    }

    override fun onCleared() = transfers.stopWaiting()

    fun loadDevices() {
        local.update { it.copy(loading = true, loadError = null) }
        viewModelScope.launch {
            try {
                val others = devices.list().filterNot { it.isCurrent }
                local.update { s ->
                    s.copy(
                        loading = false,
                        devices = others,
                        chosen = s.chosen?.takeIf { id -> others.any { it.id == id } } ?: others.singleOrNull()?.id,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("HistoryTransfer", "device list failed", e)
                local.update { it.copy(loading = false, loadError = R.string.devices_load_failed) }
            }
        }
    }

    fun choose(deviceId: String) = local.update { it.copy(chosen = deviceId) }

    fun sendNearby() {
        transfers.sendNearby(local.value.chosen ?: return)
    }

    fun receiveNearby() = transfers.receiveNearby()

    /** [place] is null when the person left the file picker. */
    fun saveTo(place: Uri?) {
        val device = local.value.chosen ?: return
        if (place != null) transfers.send(device, place)
    }

    fun picked(file: Uri?) = local.update { it.copy(picked = file) }

    fun receivePicked() {
        val picked = local.value.picked ?: return
        local.update { it.copy(picked = null) }
        file = picked
        transfers.receive(picked)
    }

    fun startScan() = local.update { it.copy(scanning = true) }

    fun stopScan() = local.update { it.copy(scanning = false) }

    fun dismissCodeError() = local.update { it.copy(codeError = null) }

    /** The other device's code. Once its keys are held, the transfer it was refused in starts over. */
    fun onScanned(text: String) {
        if (local.value.checking) return
        local.update { it.copy(scanning = false, checking = true) }
        viewModelScope.launch {
            val error = try {
                errorOf(codes.check(text))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("HistoryTransfer", "the code was not checked", e)
                R.string.history_failed_network
            }
            local.update { it.copy(checking = false, codeError = error) }
            if (error == null) startOver()
        }
    }

    private fun startOver() {
        val refused = transfers.state.value as? HistoryTransferState.Failed ?: return
        val read = file
        when {
            refused.nearby && refused.sending -> sendNearby()
            refused.nearby -> receiveNearby()
            !refused.sending && read != null -> transfers.receive(read)
            // The file it was writing is gone: the person says again where to.
            else -> dismiss()
        }
    }

    fun cancel() = transfers.cancel()

    fun dismiss() = transfers.dismiss()

    companion object {
        /** What the person reads about the code; null when the device is known now. */
        @StringRes
        fun errorOf(answer: DeviceCodeAnswer): Int? = when (answer) {
            DeviceCodeAnswer.KNOWN -> null
            DeviceCodeAnswer.THIS_DEVICE -> R.string.device_code_this_device
            DeviceCodeAnswer.NOT_LISTED -> R.string.device_code_not_listed
            DeviceCodeAnswer.OTHER_KEYS -> R.string.device_code_other_keys
            DeviceCodeAnswer.NOT_A_CODE -> R.string.device_code_not_a_code
        }

        /** What the person reads when a transfer stops. [nearby]: there is no file to speak of. */
        @StringRes
        fun textOf(failure: HistoryTransferFailure, nearby: Boolean = false): Int = when (failure) {
            HistoryTransferFailure.DAMAGED -> if (nearby) R.string.history_failed_not_understood else R.string.history_failed_damaged
            HistoryTransferFailure.STALE -> if (nearby) R.string.history_failed_not_understood else R.string.history_failed_stale
            HistoryTransferFailure.OTHER_ACCOUNT -> R.string.history_failed_other_account
            HistoryTransferFailure.NOT_VERIFIED -> R.string.history_failed_not_verified
            // A shared chat's own two (`SharedChatViewModel.textOf`): the account's history never ends in them.
            HistoryTransferFailure.NOT_THEIR_CODE, HistoryTransferFailure.DEVICE_GONE -> R.string.history_failed_device_gone
            HistoryTransferFailure.NOTHING_TO_SHARE -> R.string.history_failed_unknown
            HistoryTransferFailure.DEVICE_NOT_READY -> R.string.history_failed_device_not_ready
            HistoryTransferFailure.THIS_DEVICE_NOT_READY -> R.string.history_failed_this_device_not_ready
            HistoryTransferFailure.STORAGE -> R.string.history_failed_storage
            HistoryTransferFailure.PLACE -> R.string.history_failed_place
            HistoryTransferFailure.CONNECTION_LOST -> R.string.history_failed_connection_lost
            HistoryTransferFailure.NO_LOCAL_NETWORK -> R.string.history_failed_no_local_network
            HistoryTransferFailure.NETWORK -> R.string.history_failed_network
            HistoryTransferFailure.UNKNOWN -> R.string.history_failed_unknown
        }
    }
}

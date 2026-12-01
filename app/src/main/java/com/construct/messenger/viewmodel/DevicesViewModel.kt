package com.construct.messenger.viewmodel

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.construct.messenger.R
import com.construct.messenger.data.model.LinkedDevice
import com.construct.messenger.data.repository.AuthRepository
import com.construct.messenger.data.repository.DevicesRepository
import com.construct.messenger.diagnostics.Log
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class DevicesUiState(
    val devices: List<LinkedDevice> = emptyList(),
    val loading: Boolean = false,
    /** What failed, as a string resource; shown once and cleared by [DevicesViewModel.dismissError]. */
    @StringRes val error: Int? = null,
    /** Devices "sign out of all others" could not take out, by label; shown once, then cleared. */
    val notSignedOut: List<String> = emptyList(),
    val signingOut: Boolean = false,
) {
    val current: LinkedDevice? get() = devices.firstOrNull { it.isCurrent }
    val others: List<LinkedDevice> get() = devices.filterNot { it.isCurrent }

    /**
     * Whether this device may take the others out: only the primary may, as the server holds it
     * (`RevokeDevice` from a linked device is `PERMISSION_DENIED`; vault
     * decisions/access-renews-by-device-signature п. 5). A list without this device says no.
     */
    val removesOthers: Boolean get() = current?.isPrimary == true
}

/**
 * Settings → Linked devices.
 *
 * **Canon:** iOS `DevicesView` — list, sign out of this device, and on the primary device only:
 * remove one, sign out of all the others. Removing the others is one `RevokeDevice` each, as on
 * iOS.
 */
@HiltViewModel
class DevicesViewModel @Inject constructor(
    private val devicesRepository: DevicesRepository,
    private val authRepository: AuthRepository,
) : ViewModel() {
    private val state = MutableStateFlow(DevicesUiState())
    val uiState: StateFlow<DevicesUiState> = state.asStateFlow()

    private val events = MutableSharedFlow<AccountEvent>(extraBufferCapacity = 1)
    val eventsFlow: SharedFlow<AccountEvent> = events.asSharedFlow()

    init {
        refresh()
    }

    fun refresh() {
        state.update { it.copy(loading = true) }
        viewModelScope.launch {
            val result = attempt(R.string.devices_load_failed) { devicesRepository.list() }
            state.update { it.copy(loading = false, devices = result ?: it.devices) }
        }
    }

    fun revoke(device: LinkedDevice) {
        viewModelScope.launch {
            if (attempt(R.string.devices_revoke_failed) { devicesRepository.revoke(device.id) } != null) refresh()
        }
    }

    /**
     * "Sign out of all devices but this one": each one taken out in turn. One that stays is named
     * to the person — a silent partial sign-out reads as done.
     */
    fun revokeOthers() {
        if (!state.value.removesOthers) return
        viewModelScope.launch {
            val stayed = state.value.others.filterNot { device ->
                runCatching { devicesRepository.revoke(device.id) }
                    .onFailure {
                        if (it is CancellationException) throw it
                        Log.w(TAG, "revoke ${device.shortId} failed", it)
                    }
                    .isSuccess
            }
            refresh()
            if (stayed.isNotEmpty()) state.update { s -> s.copy(notSignedOut = stayed.map { it.name ?: it.shortId }) }
        }
    }

    /** This device only; the others are taken out by the primary ([revokeOthers]). */
    fun signOut() {
        if (state.value.signingOut) return
        state.update { it.copy(signingOut = true) }
        viewModelScope.launch {
            authRepository.logout()
            events.emit(AccountEvent.SignedOut)
        }
    }

    fun dismissError() = state.update { it.copy(error = null, notSignedOut = emptyList()) }

    /** Runs [block]; a failure is logged, becomes [DevicesUiState.error] and a null result. */
    private suspend fun <T> attempt(@StringRes error: Int, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "device request failed", e)
        state.update { it.copy(error = error) }
        null
    }

    private companion object {
        const val TAG = "DevicesViewModel"
    }
}

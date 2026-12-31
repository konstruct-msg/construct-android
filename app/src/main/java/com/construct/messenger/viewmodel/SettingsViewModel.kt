package com.construct.messenger.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.construct.messenger.data.repository.AccountRepository
import com.construct.messenger.data.repository.ConnectionRepository
import com.construct.messenger.data.repository.DevicesRepository
import com.construct.messenger.data.repository.OwnAccount
import com.construct.messenger.ui.components.ConnectionStatus
import com.construct.messenger.veil.VeilConfigImporter
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class SettingsUiState(
    val account: OwnAccount? = null,
    val connection: ConnectionStatus = ConnectionStatus.UNKNOWN,
    /** Something about the account's devices waits for the person. */
    val devicesNeedPerson: Boolean = false,
)

/** Settings root: who you are and whether the stream is up. Actions live on the sub-screens. */
@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val accountRepository: AccountRepository,
    connectionRepository: ConnectionRepository,
    private val veilConfig: VeilConfigImporter,
    devices: DevicesRepository,
) : ViewModel() {
    val uiState: StateFlow<SettingsUiState> =
        combine(accountRepository.account, connectionRepository.status, devices.accountKey) { account, connection, key ->
            SettingsUiState(account, connection, devicesNeedPerson = key?.needsPerson == true)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    /** On every appearance: an alias changed on the Account screen shows on return. */
    fun refresh() {
        viewModelScope.launch { accountRepository.refresh() }
    }

    /** The hidden paste under the version row; returns the message saying how it went. */
    fun importConfig(text: String): Int = VeilConfigImporter.messageOf(veilConfig.redeem(text))
}

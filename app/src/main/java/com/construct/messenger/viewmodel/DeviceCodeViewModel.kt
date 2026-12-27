package com.construct.messenger.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.construct.messenger.data.repository.DeviceCodeRepository
import com.construct.messenger.diagnostics.Log
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** [code] is null until it is made; [failed]: this device has no keys to show yet. */
data class DeviceCodeUiState(val code: String? = null, val failed: Boolean = false)

/** Settings → Linked devices → Code of this device. */
@HiltViewModel
class DeviceCodeViewModel @Inject constructor(codes: DeviceCodeRepository) : ViewModel() {
    private val state = MutableStateFlow(DeviceCodeUiState())
    val uiState: StateFlow<DeviceCodeUiState> = state.asStateFlow()

    init {
        viewModelScope.launch {
            try {
                val code = codes.code()
                state.update { it.copy(code = code) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("DeviceCode", "no code to show", e)
                state.update { it.copy(failed = true) }
            }
        }
    }
}

package com.construct.messenger.viewmodel

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.construct.messenger.R
import com.construct.messenger.data.model.LinkedDevice
import com.construct.messenger.data.repository.DevicesRepository
import com.construct.messenger.devicelink.AccountKeyState
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.domain.usecase.normalizePhrase
import com.construct.messenger.recovery.ConfirmFailure
import com.construct.messenger.recovery.HeldPhrase
import com.construct.messenger.recovery.RecoveryPhraseVault
import com.construct.messenger.recovery.RecoveryRepository
import com.construct.messenger.ui.UserError
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.crypto.Cipher
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uniffi.construct_core.CryptoException

/** Where the recovery phrase is, for a new account key to be made by it. */
enum class PhraseSource {
    /** Written down by the person: typed here. */
    TYPED,

    /** Made for them and not copied yet: opened behind the screen lock. */
    HELD,

    /** The account has none. */
    NONE,
}

data class DeviceLostUiState(
    /** Null until the list is read. */
    val devices: List<LinkedDevice>? = null,
    val accountKey: AccountKeyState? = null,
    /** Null until it is known. */
    val source: PhraseSource? = null,
    val marked: Set<String> = emptySet(),
    val phrase: String = "",
    val working: Boolean = false,
    val done: Boolean = false,
    /** The list or the phrase's status could not be read: nothing is offered until they are. */
    val unavailable: Boolean = false,
    @StringRes val error: Int? = null,
) {
    val others: List<LinkedDevice> get() = devices.orEmpty().filterNot { it.isCurrent }

    /** Why it cannot be among those that stay: the new key would have to vouch for it. */
    fun concern(device: LinkedDevice): DeviceConcern? = DeviceConcern.of(device.id, accountKey)

    fun isGone(device: LinkedDevice): Boolean = concern(device) != null || device.id in marked

    val takesDevicesOff: Boolean get() = others.any(::isGone)

    /** This device among them. */
    val staying: Set<String>
        get() = devices.orEmpty().filter { it.isCurrent || !isGone(it) }.mapTo(HashSet()) { it.id }

    val canSubmit: Boolean
        get() = !working && (source == PhraseSource.HELD || source == PhraseSource.TYPED && phrase.isNotBlank())
}

/**
 * A device of the account was lost or stolen: the person marks it and gives the twelve words, and
 * the account gets a new key that the marked devices have no part in. With no other device listed
 * it is the phrase alone: the account was recovered, or its key went with a device already off.
 *
 * `decisions/the-account-key-is-made-passed-and-replaced.md` §6. **Canon:** iOS `DeviceLostModel`.
 */
@HiltViewModel
class DeviceLostViewModel @Inject constructor(
    private val devices: DevicesRepository,
    private val recovery: RecoveryRepository,
    private val vault: RecoveryPhraseVault,
) : ViewModel() {
    private val state = MutableStateFlow(DeviceLostUiState())
    val uiState: StateFlow<DeviceLostUiState> = state.asStateFlow()
    private var loading: Job? = null

    init {
        viewModelScope.launch { devices.accountKey.collect { key -> state.update { it.copy(accountKey = key) } } }
    }

    /** On every return to the screen, until everything is known: the phrase may have been set up meanwhile. */
    fun load() {
        val known = state.value
        if (known.devices != null && known.source != null && known.source != PhraseSource.NONE) return
        if (loading?.isActive == true) return
        state.update { it.copy(unavailable = false) }
        loading = viewModelScope.launch {
            try {
                val source = source()
                val listed = known.devices ?: devices.list()
                state.update { it.copy(devices = listed, source = source, marked = if (known.devices == null) firstMarked(listed) else it.marked) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "devices or phrase status not read", e)
                state.update { it.copy(unavailable = true) }
            }
        }
    }

    private suspend fun source(): PhraseSource = when {
        recovery.userId()?.let(vault::held) == HeldPhrase.HELD -> PhraseSource.HELD
        // An address here means the phrase was set, whatever the server can be asked now.
        recovery.hasOwnAddress() || recovery.status().isSetup -> PhraseSource.TYPED
        else -> PhraseSource.NONE
    }

    /**
     * With one other device there is nothing to choose: it is the one that is gone. It can be
     * unmarked, for one that was taken off the list before.
     */
    private fun firstMarked(listed: List<LinkedDevice>): Set<String> =
        listed.filterNot { it.isCurrent }.singleOrNull()?.let { setOf(it.id) }.orEmpty()

    fun mark(device: LinkedDevice, gone: Boolean) = state.update {
        if (it.working || it.concern(device) != null) it
        else it.copy(marked = if (gone) it.marked + device.id else it.marked - device.id)
    }

    fun setPhrase(value: String) = state.update { it.copy(phrase = value, error = null) }

    fun submitTyped() = submit(state.value.phrase)

    /** How the held phrase opens now. */
    fun unlock(): RecoveryPhraseVault.Unlock = vault.unlock()

    /** The authenticated [cipher] opened the phrase: use it. */
    fun submitHeld(cipher: Cipher) {
        val phrase = recovery.userId()?.let { vault.open(cipher, it) }
        if (phrase == null) unlockFailed() else submit(phrase)
    }

    fun unlockFailed() = state.update { it.copy(error = R.string.recovery_backup_unlock_failed) }

    /** The key it was sealed with is gone: only a copy the person has will do. */
    fun heldLost() = state.update { it.copy(source = PhraseSource.TYPED, error = R.string.recovery_backup_lost_title) }

    private fun submit(typed: String) {
        val chosen = state.value
        if (chosen.working || chosen.devices == null) return
        state.update { it.copy(working = true, error = null) }
        viewModelScope.launch {
            val failure = replace(typed, chosen.staying)
            state.update {
                if (failure == null) it.copy(working = false, done = true, phrase = "") else it.copy(working = false, error = failure)
            }
        }
    }

    /** What to say when it was not done; null when it was. */
    @StringRes
    private suspend fun replace(typed: String, staying: Set<String>): Int? = try {
        when (recovery.check(typed)) {
            ConfirmFailure.INVALID_PHRASE -> R.string.recovery_confirm_invalid_phrase
            ConfirmFailure.OTHER_ACCOUNT -> R.string.recovery_confirm_other_account
            ConfirmFailure.NOT_SET_UP -> R.string.recovery_confirm_failed
            null -> {
                devices.replaceAccountKey(normalizePhrase(typed), staying)
                null
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: CryptoException) {
        // The words are this account's by now, so what the core refuses is a device.
        Log.w(TAG, "the core refused", e)
        R.string.device_lost_refused
    } catch (e: Exception) {
        Log.w(TAG, "the account's key was not replaced", e)
        UserError.from(e).text
    }

    private companion object {
        const val TAG = "DeviceLost"
    }
}

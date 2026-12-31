package com.construct.messenger.viewmodel

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.construct.messenger.crypto.AccountKeyCrypto
import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.local.ContactStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.PeerDeviceRegistry
import com.construct.messenger.data.local.resolvedName
import com.construct.messenger.devicelink.AccountKeyListing
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.security.ContactKeySource
import com.construct.messenger.security.PeerDeviceVetting
import com.construct.messenger.service.SessionManager
import com.construct.messenger.util.IdentityFingerprint
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uniffi.construct_core.contactAccountCode

/** One of their devices and the number for it with this device. [number] null: the core declined. */
data class DeviceSafetyNumber(val fingerprint: String, val number: String?)

/** What is on the screen to compare. */
sealed interface SafetyNumbers {
    data object Loading : SafetyNumbers

    /** The accounts' keys. [own] null: this device does not hold our account's key yet. */
    data class Accounts(val own: String?, val theirs: String) : SafetyNumbers

    /** Their account has no key; [loaded] is false when the server did not answer: there may be one. */
    data class Devices(val devices: List<DeviceSafetyNumber>, val loaded: Boolean) : SafetyNumbers
}

/** What became of the comparison. */
enum class SafetyCheck {
    NOT, WORKING, FAILED, MATCHED,

    /** The key is taken, and a device of theirs is not spoken for by it. */
    MATCHED_DEVICE_LEFT,
    ;

    val isMatched: Boolean get() = this == MATCHED || this == MATCHED_DEVICE_LEFT
}

data class SafetyNumberUiState(
    val contactName: String = "",
    val numbers: SafetyNumbers = SafetyNumbers.Loading,
    val check: SafetyCheck = SafetyCheck.NOT,
)

/** Where [SafetyNumberViewModel] gets what the server lists and whose numbers are whose. */
interface SafetyNumberSource {
    suspend fun listing(contactId: String): AccountKeyListing

    /** Null: this device does not hold our account's key yet. */
    fun own(): String?
}

class LiveSafetyNumberSource @Inject constructor(
    private val sessions: SessionManager,
    private val keys: ContactKeySource,
    private val keystore: KeystoreManager,
    private val accountKey: AccountKeyCrypto,
) : SafetyNumberSource {
    override suspend fun listing(contactId: String): AccountKeyListing = AccountKeyListing.fetch(
        bundles = { sessions.contactAccountBundles(contactId) },
        key = { keys.accountKey(contactId) },
    )

    override fun own(): String? = keystore.getUserId()?.let(accountKey::ownCode)
}

/**
 * Safety numbers with a contact: the numbers of their account's key beside ours, or, while their
 * account has no key, one per device of theirs this device knows, since a session is between two
 * devices and a substituted key is a substituted device. **Canon:** iOS `SafetyNumberModel`.
 */
@HiltViewModel
class SafetyNumberViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val cryptoManager: CryptoManager,
    private val keystoreManager: KeystoreManager,
    private val registry: PeerDeviceRegistry,
    private val contacts: ContactStore,
    private val source: SafetyNumberSource,
    private val vetting: PeerDeviceVetting,
) : ViewModel() {
    private val contactId: String = requireNotNull(savedStateHandle.get<String>("contactId"))
    private val state = MutableStateFlow(SafetyNumberUiState())
    val uiState: StateFlow<SafetyNumberUiState> = state.asStateFlow()

    /**
     * The key whose numbers are on the screen: what the person compares is what is taken, whatever
     * the server lists by then.
     */
    private var shown: AccountKeyListing? = null
    private var loading: Job? = null

    init {
        load()
    }

    fun load() {
        if (loading?.isActive == true) return
        shown = null
        state.update { it.copy(numbers = SafetyNumbers.Loading, check = SafetyCheck.NOT) }
        loading = viewModelScope.launch {
            val name = contacts.get(contactId).resolvedName(contactId)
            state.update { it.copy(contactName = name) }
            val numbers = accounts()
            state.update { it.copy(numbers = numbers) }
        }
    }

    private suspend fun accounts(): SafetyNumbers = try {
        val listing = source.listing(contactId)
        val key = listing.key
        if (key == null) {
            SafetyNumbers.Devices(devices(), loaded = true)
        } else {
            val theirs = checkNotNull(contactAccountCode(contactId, key)) { "no code for their key" }
            shown = listing
            SafetyNumbers.Accounts(own(), theirs)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.i(TAG, "safety numbers of ${contactId.take(8)}… not loaded: ${e.message}")
        SafetyNumbers.Devices(devices(), loaded = false)
    }

    private fun own(): String? = try {
        source.own()
    } catch (e: Exception) {
        Log.e(TAG, "our own numbers not read: ${e.message}", e)
        null
    }

    private suspend fun devices(): List<DeviceSafetyNumber> {
        val mine = keystoreManager.getDeviceId()
        // A contact added before the registry knew devices has one key on their row; resolving
        // records it, so the list below is never empty only for that reason.
        if (registry.knownDevices(contactId).isEmpty()) registry.resolveDeviceId(contactId)
        return registry.knownDevices(contactId).map { device ->
            DeviceSafetyNumber(
                fingerprint = IdentityFingerprint.short(device.identityPublic).orEmpty(),
                number = mine?.let { cryptoManager.safetyNumber(it, device.deviceId) },
            )
        }
    }

    /** The person compared the numbers on the screen and says they match. */
    fun numbersMatch() {
        val listing = shown ?: return
        val numbers = state.value.numbers as? SafetyNumbers.Accounts ?: return
        if (state.value.check == SafetyCheck.WORKING) return
        state.update { it.copy(check = SafetyCheck.WORKING) }
        viewModelScope.launch {
            val outcome = try {
                if (vetting.check(contactId, listing, numbers.theirs)) SafetyCheck.MATCHED_DEVICE_LEFT else SafetyCheck.MATCHED
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "the check of ${contactId.take(8)}… not taken: ${e.message}", e)
                SafetyCheck.FAILED
            }
            state.update { it.copy(check = outcome) }
        }
    }

    private companion object {
        const val TAG = "SafetyNumber"
    }
}

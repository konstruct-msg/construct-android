package com.construct.messenger.viewmodel

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.construct.messenger.R
import com.construct.messenger.data.local.ChatStore
import com.construct.messenger.data.local.ContactStore
import com.construct.messenger.data.local.resolvedName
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
import uniffi.construct_core.SharedChatSize
import uniffi.construct_core.TakeChatCode
import uniffi.construct_core.readTakeChatQr

data class SharedChatUiState(
    /** We kept the chat and hand it over; otherwise we lost our account and take it. */
    val giving: Boolean,
    /** What we call the contact. */
    val name: String = "",
    /** Giving: what there is to hand over. */
    val size: SharedChatSize? = null,
    val withMedia: Boolean = false,
    val scanning: Boolean = false,
    /** What was scanned is not a code of this kind. */
    val notACode: Boolean = false,
    /** Taking: our code, for them to scan. */
    val code: String? = null,
    /** The [size] or the [code] was asked for; without it, there is none. */
    val loaded: Boolean = false,
    val transfer: HistoryTransferState = HistoryTransferState.Idle,
    /** The person said no to what was offered: nothing is left to do here. */
    val refused: Boolean = false,
)

/** A contact's card → hand the chat over, or receive it (todo 466). */
@HiltViewModel
class SharedChatViewModel @Inject constructor(
    arguments: SavedStateHandle,
    private val transfers: HistoryTransferRepository,
    private val chats: ChatStore,
    contacts: ContactStore,
) : ViewModel() {
    private val contact: String = requireNotNull(arguments.get<String>(Screen.SharedChat.CONTACT))

    /** The code read off their screen: a transfer that broke starts over without another scan. */
    private var theirs: TakeChatCode? = null

    private val local = MutableStateFlow(SharedChatUiState(giving = arguments[Screen.SharedChat.GIVING] ?: false))
    val uiState: StateFlow<SharedChatUiState> = combine(local, transfers.state, contacts.observe(contact)) { mine, transfer, person ->
        mine.copy(transfer = transfer, name = person.resolvedName(contact))
    }.stateIn(viewModelScope, SharingStarted.Eagerly, local.value)

    init {
        transfers.dismiss()
        if (local.value.giving) measure() else take()
    }

    override fun onCleared() = transfers.stopWaiting()

    private fun measure() = attempt("the chat was not measured") {
        val size = chats.forPeer(contact)?.let { transfers.sharedSize(it.id) }
        local.update { it.copy(size = size, loaded = true) }
    }

    /** One code for as long as the screen is open: they may have scanned it already. */
    private fun take() = attempt("no code to show") {
        val code = local.value.code ?: transfers.takeCode().also { made -> local.update { it.copy(code = made) } }
        transfers.takeChat(contact, code)
    }

    private fun attempt(what: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("SharedChat", what, e)
                // The screen then offers nothing: neither a size nor a code.
                local.update { it.copy(loaded = true) }
            }
        }
    }

    fun setWithMedia(on: Boolean) = local.update { it.copy(withMedia = on) }

    fun startScan() = local.update { it.copy(scanning = true, notACode = false) }

    fun stopScan() = local.update { it.copy(scanning = false) }

    fun onScanned(text: String) {
        if (!local.value.scanning) return
        val code = readTakeChatQr(text)
        local.update { it.copy(scanning = false, notACode = code == null) }
        theirs = code ?: return
        transfers.shareChat(contact, local.value.withMedia, code)
    }

    fun answer(take: Boolean) {
        if (!take) local.update { it.copy(refused = true) }
        transfers.answer(take)
    }

    /** After a break. A code that is not theirs is scanned again; any other is still good on both sides. */
    fun again() {
        val failed = transfers.state.value as? HistoryTransferState.Failed ?: return
        val code = theirs
        when {
            !local.value.giving -> take()
            code == null || failed.failure == HistoryTransferFailure.NOT_THEIR_CODE -> transfers.dismiss()
            else -> transfers.shareChat(contact, local.value.withMedia, code)
        }
    }

    fun cancel() = transfers.cancel()

    fun dismiss() = transfers.dismiss()

    companion object {
        /** What the person reads when it stops. Each of them may take their contact's name. */
        fun textOf(failure: HistoryTransferFailure, giving: Boolean): Int = when (failure) {
            HistoryTransferFailure.NOT_THEIR_CODE -> R.string.shared_chat_failed_not_theirs
            HistoryTransferFailure.NOTHING_TO_SHARE -> R.string.shared_chat_nothing
            HistoryTransferFailure.NOT_VERIFIED ->
                if (giving) R.string.shared_chat_failed_other_keys else R.string.shared_chat_failed_not_from_them
            HistoryTransferFailure.DEVICE_GONE, HistoryTransferFailure.OTHER_ACCOUNT -> R.string.shared_chat_failed_not_from_them
            else -> HistoryTransferViewModel.textOf(failure, nearby = true)
        }
    }
}

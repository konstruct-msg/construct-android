package com.construct.messenger.viewmodel

import com.construct.messenger.R
import com.construct.messenger.data.model.LinkedDevice
import com.construct.messenger.data.repository.DevicesRepository
import com.construct.messenger.devicelink.AccountKeyState
import com.construct.messenger.recovery.ConfirmFailure
import com.construct.messenger.recovery.HeldPhrase
import com.construct.messenger.recovery.RecoveryPhraseVault
import com.construct.messenger.recovery.RecoveryRepository
import com.construct.messenger.recovery.RecoveryStatus
import com.construct.messenger.test.MainDispatcherRule
import io.grpc.Status
import javax.crypto.Cipher
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import org.mockito.kotlin.wheneverBlocking
import uniffi.construct_core.AccountKeyStanding
import uniffi.construct_core.CryptoException

/** "Device lost or stolen": who stays, what is refused, and the words on their way. **Canon:** iOS `DeviceLostModelTests`. */
class DeviceLostViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val accountKey = MutableStateFlow<AccountKeyState?>(null)
    private val devices: DevicesRepository = mock { on { accountKey } doReturn accountKey }
    private val recovery: RecoveryRepository = mock {
        on { userId() } doReturn "account"
        on { hasOwnAddress() } doReturn true
    }
    private val vault: RecoveryPhraseVault = mock { on { held(any()) } doReturn HeldPhrase.NONE }

    private fun device(id: String, current: Boolean = false) = LinkedDevice(id, id, null, 0, isCurrent = current, isPrimary = false)
    private val phone = device("phone")
    private val mac = device("mac")

    private fun opened(vararg others: LinkedDevice): DeviceLostViewModel {
        wheneverBlocking { devices.list() }.thenReturn(listOf(device("me", current = true)) + others)
        return DeviceLostViewModel(devices, recovery, vault).also { it.load() }
    }

    private val DeviceLostViewModel.ui get() = uiState.value

    /** Mutations: this device left out; a marked device stays; one that cannot be vouched for stays. */
    @Test
    fun whoStays() {
        val stranger = device("stranger")
        val model = opened(phone, mac, stranger, device("old"))
        accountKey.value = AccountKeyState(AccountKeyStanding.HELD, unknown = setOf("stranger"), outdated = setOf("old"))
        assertEquals("nobody is marked for the person", setOf("me", "phone", "mac"), model.ui.staying)
        assertTrue("the last two go in any case", model.ui.takesDevicesOff)
        model.mark(phone, gone = true)
        model.mark(stranger, gone = false)
        assertEquals(setOf("me", "mac"), model.ui.staying)
        model.mark(phone, gone = false)
        assertEquals(setOf("me", "phone", "mac"), model.ui.staying)
    }

    /** Mutation: the only other device is not marked, or cannot be unmarked. */
    @Test
    fun theOnlyOtherDeviceIsTheOneThatIsGone() {
        val model = opened(phone)
        assertEquals(setOf("me"), model.ui.staying)
        model.mark(phone, gone = false)
        assertEquals(setOf("me", "phone"), model.ui.staying)
        assertFalse(model.ui.takesDevicesOff)
        model.load()
        assertEquals("a return to the screen changes no mark", setOf("me", "phone"), model.ui.staying)
    }

    /** Mutations: the words as typed go on; the words stay on the screen. */
    @Test
    fun theWordsReplaceTheKey() {
        val model = opened(phone, mac)
        model.mark(phone, gone = true)
        assertFalse(model.ui.canSubmit)
        model.setPhrase("  Twelve \n Words ")
        assertTrue(model.ui.canSubmit)
        model.submitTyped()
        verifyBlocking(devices) { replaceAccountKey("twelve words", setOf("me", "mac")) }
        assertTrue(model.ui.done)
        assertEquals("", model.ui.phrase)
    }

    /** Mutation: carry on after words that are not this account's. */
    @Test
    fun otherWordsReplaceNothing() {
        wheneverBlocking { recovery.check(any()) }.thenReturn(ConfirmFailure.OTHER_ACCOUNT)
        val model = opened(phone)
        model.setPhrase("words")
        model.submitTyped()
        verifyBlocking(devices, never()) { replaceAccountKey(any(), any()) }
        assertEquals(R.string.recovery_confirm_other_account, model.ui.error)
        assertFalse(model.ui.done)
    }

    /**
     * The core refuses a device, the server the rest; each in words the person can act on, and it can
     * be tried again. Mutations: a failure reads as done; the core's refusal as a lost connection.
     */
    @Test
    fun aRefusalIsSaid() {
        val model = opened(phone)
        fun answers(error: Throwable?) {
            wheneverBlocking { devices.replaceAccountKey(any(), any()) }.thenAnswer { error?.let { throw it } }
            model.setPhrase("words")
            model.submitTyped()
        }
        answers(CryptoException.OperationFailed("a device nothing says is ours cannot stay"))
        assertEquals(R.string.device_lost_refused, model.ui.error)
        answers(Status.UNAVAILABLE.asException())
        assertEquals(R.string.error_no_connection, model.ui.error)
        assertFalse(model.ui.done)
        answers(null)
        assertNull(model.ui.error)
        assertTrue(model.ui.done)
    }

    /**
     * Where the words are. Mutations: a phrase still held here is asked for; an account without one
     * is asked for it; what was set up meanwhile is not seen on return, or takes the marks with it.
     */
    @Test
    fun whereThePhraseIs() {
        whenever(vault.held("account")).thenReturn(HeldPhrase.HELD)
        assertEquals(PhraseSource.HELD, opened(phone).ui.source)

        whenever(vault.held("account")).thenReturn(HeldPhrase.LOST)
        whenever(recovery.hasOwnAddress()).thenReturn(false)
        wheneverBlocking { recovery.status() }.thenReturn(RecoveryStatus(isSetup = false, fingerprint = null))
        val model = opened(phone)
        assertEquals(PhraseSource.NONE, model.ui.source)
        model.setPhrase("words")
        assertFalse(model.ui.canSubmit)
        model.mark(phone, gone = false)
        whenever(recovery.hasOwnAddress()).thenReturn(true)
        model.load()
        assertEquals(PhraseSource.TYPED, model.ui.source)
        assertEquals("what the person marked stays", setOf("me", "phone"), model.ui.staying)
    }

    /** Not read is not "no devices". Mutation: an unread list is an empty one. */
    @Test
    fun anUnreadListOffersNothing() {
        val model = opened(phone)
        assertFalse(model.ui.unavailable)
        wheneverBlocking { devices.list() }.thenAnswer { throw Status.UNAVAILABLE.asException() }
        val offline = DeviceLostViewModel(devices, recovery, vault).also { it.load() }
        assertTrue(offline.ui.unavailable)
        assertNull(offline.ui.devices)
        offline.setPhrase("words")
        offline.submitTyped()
        verifyBlocking(devices, never()) { replaceAccountKey(any(), any()) }
    }

    /** The phrase held here is used as it opens. Mutation: a phrase that did not open reads as done. */
    @Test
    fun theHeldPhraseIsUsed() {
        whenever(vault.held("account")).thenReturn(HeldPhrase.HELD)
        val model = opened(phone)
        assertTrue(model.ui.canSubmit)
        val cipher: Cipher = mock()
        model.submitHeld(cipher)
        assertEquals(R.string.recovery_backup_unlock_failed, model.ui.error)
        whenever(vault.open(cipher, "account")).thenReturn("held words")
        model.submitHeld(cipher)
        verifyBlocking(devices) { replaceAccountKey("held words", setOf("me")) }
        assertTrue(model.ui.done)
    }
}

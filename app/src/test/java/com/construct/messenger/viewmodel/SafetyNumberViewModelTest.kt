package com.construct.messenger.viewmodel

import androidx.lifecycle.SavedStateHandle
import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.local.FakeContactStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.PeerDeviceRecord
import com.construct.messenger.data.local.PeerDeviceRegistry
import com.construct.messenger.devicelink.AccountKeyListing
import com.construct.messenger.security.CoreTestDevice
import com.construct.messenger.security.PeerDeviceVetting
import com.construct.messenger.test.MainDispatcherRule
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.wheneverBlocking
import uniffi.construct_core.OfferedAccountKey
import uniffi.construct_core.contactAccountCode

/** Safety numbers of a contact: whose are shown, and what the person's word takes. **Canon:** iOS `ContactAccountKeyTests`. */
class SafetyNumberViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val key = OfferedAccountKey(1u, ByteArray(1984) { 3 }, root = null)
    private val withKey = AccountKeyListing(emptyList(), key, emptyMap())
    private val keyless = AccountKeyListing(emptyList(), null, emptyMap())

    private val device = CoreTestDevice.create()
    private val registry: PeerDeviceRegistry = mock {
        onBlocking { knownDevices(PEER) } doReturn listOf(PeerDeviceRecord(device.id, PEER, device.bundle.identityPublic, 0))
    }
    private val crypto: CryptoManager = mock { on { safetyNumber("mine", device.id) } doReturn "11111 22222" }
    private val keystore: KeystoreManager = mock { on { getDeviceId() } doReturn "mine" }

    /** What was taken: the listing and the numbers; each answer in turn. */
    private val taken = mutableListOf<Pair<AccountKeyListing, String>>()
    private val answers = ArrayDeque<Any>()
    private val vetting: PeerDeviceVetting = mock<PeerDeviceVetting>().also {
        wheneverBlocking { it.check(any(), any(), any()) }.thenAnswer { call ->
            taken += call.getArgument<AccountKeyListing>(1) to call.getArgument(2)
            when (val answer = answers.removeFirst()) {
                is Throwable -> throw answer
                else -> answer
            }
        }
    }

    private class Source(var own: () -> String? = { "own" }, var listing: suspend () -> AccountKeyListing) : SafetyNumberSource {
        override suspend fun listing(contactId: String) = listing.invoke()
        override fun own() = own.invoke()
    }

    private fun model(source: Source) = SafetyNumberViewModel(
        SavedStateHandle(mapOf("contactId" to PEER)), crypto, keystore, registry, FakeContactStore(), source, vetting,
    )

    private val SafetyNumberViewModel.ui get() = uiState.value

    /**
     * What is taken is the key whose numbers were on the screen. Mutations: the button works before
     * the numbers are there; a refusal reads as a match; a device left out is not said.
     */
    @Test
    fun theScreenTakesTheKeyItShows() {
        val gate = CompletableDeferred<AccountKeyListing>()
        val model = model(Source { gate.await() })
        assertEquals(SafetyNumbers.Loading, model.ui.numbers)
        model.numbersMatch()
        assertEquals(emptyList<Any>(), taken)
        assertEquals(SafetyCheck.NOT, model.ui.check)

        gate.complete(withKey)
        val theirs = contactAccountCode(PEER, key)!!
        assertEquals(SafetyNumbers.Accounts(own = "own", theirs = theirs), model.ui.numbers)
        answers.addAll(listOf(IllegalStateException("refused"), true, false))
        model.numbersMatch()
        assertEquals(SafetyCheck.FAILED, model.ui.check)
        model.numbersMatch()
        assertEquals(SafetyCheck.MATCHED_DEVICE_LEFT, model.ui.check)
        model.numbersMatch()
        assertEquals(SafetyCheck.MATCHED, model.ui.check)
        assertEquals(List(3) { withKey to theirs }, taken)
    }

    /**
     * No key and no answer are told apart, and the numbers of the devices are there in both.
     * Mutations: a failure reads as no key; no devices without an answer.
     */
    @Test
    fun withoutAKeyTheDevicesNumbersAreShown() {
        val devices = model(Source { keyless }).ui.numbers as SafetyNumbers.Devices
        assertTrue(devices.loaded)
        assertEquals("11111 22222", devices.devices.single().number)

        val source = Source { throw java.io.IOException("offline") }
        val offline = model(source)
        assertEquals(devices.copy(loaded = false), offline.ui.numbers)
        offline.numbersMatch()
        assertEquals(emptyList<Any>(), taken)
        source.listing = { withKey }
        offline.load()
        assertTrue(offline.ui.numbers is SafetyNumbers.Accounts)
    }

    /** Our own key missing here does not hide theirs. Mutation: a failure of ours is a failure of the whole. */
    @Test
    fun theirNumbersAreShownWithoutOurs() {
        val model = model(Source(own = { throw IllegalStateException("record") }) { withKey })
        val numbers = model.ui.numbers as SafetyNumbers.Accounts
        assertNull(numbers.own)
    }

    private companion object {
        const val PEER = CoreTestDevice.ACCOUNT
    }
}

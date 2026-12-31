package com.construct.messenger.security

import com.construct.messenger.data.local.ChatPresence
import com.construct.messenger.data.local.ContactRecord
import com.construct.messenger.data.local.FakeContactStore
import com.construct.messenger.data.model.ContactTrustAlert
import com.construct.messenger.data.model.KtStatus
import com.construct.messenger.data.model.SecurityNotice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The warning itself: what stands, what covers it, what puts it away. **Canon:** iOS `ContactAccountKeyTests`, `KeyChangeUX`. */
@OptIn(ExperimentalCoroutinesApi::class)
class SecurityNoticesTest {
    private val contacts = FakeContactStore().also { it.rows[PEER] = ContactRecord(id = PEER, isContact = true) }
    private val presence = ChatPresence()
    private val notices = SecurityNotices(contacts, presence)
    private val row get() = contacts.rows.getValue(PEER)
    private val alert get() = ContactTrustAlert.of(SecurityNotice.of(row.securityNotice), KtStatus.of(row.ktStatus))

    private fun CoroutineScope.heard(): List<SecurityNotice> = mutableListOf<SecurityNotices.Announcement>().let { all ->
        launch(UnconfinedTestDispatcher()) { notices.announced.toList(all) }
        object : AbstractList<SecurityNotice>() {
            override val size get() = all.size
            override fun get(index: Int) = all[index].notice
        }
    }

    /**
     * Mutations: "I've checked" clears it; hiding clears it; another event covers it; a hidden one
     * does not come back.
     */
    @Test
    fun theWarningAboutTheKeyGoesOnlyWithTheComparison() = runTest {
        assertTrue(notices.raise(PEER, SecurityNotice.ACCOUNT_KEY_REPLACED))
        assertEquals(ContactTrustAlert.ACCOUNT_KEY_REPLACED, alert)
        assertTrue(alert!!.isInChat)
        notices.acknowledge(PEER)
        assertTrue(notices.raise(PEER, SecurityNotice.UNVOUCHED_DEVICE))
        assertEquals(ContactTrustAlert.ACCOUNT_KEY_REPLACED, alert)

        notices.hideInChat(PEER)
        assertEquals(ContactTrustAlert.ACCOUNT_KEY_HIDDEN, alert)
        assertFalse(alert!!.isInChat)
        notices.acknowledge(PEER)
        assertEquals(ContactTrustAlert.ACCOUNT_KEY_HIDDEN, alert)

        assertTrue(notices.raise(PEER, SecurityNotice.ADDRESS_CHANGED))
        assertEquals(ContactTrustAlert.ACCOUNT_KEY_REPLACED, alert)

        notices.accountKeySettled(PEER, deviceUnvouched = false)
        assertNull(alert)
    }

    /** The phrase answers for the key, not for a device or an address. Mutation: whatever stands is cleared. */
    @Test
    fun theirPhraseClearsOnlyTheWarningAboutTheKey() = runTest {
        notices.raise(PEER, SecurityNotice.ADDRESS_CHANGED)
        contacts.setKtStatus(PEER, KtStatus.FAILED.code)
        notices.accountKeySettled(PEER, deviceUnvouched = false, onlyKeyNotice = true)
        assertEquals(ContactTrustAlert.ADDRESS_CHANGED, alert)
        notices.hideInChat(PEER)
        assertEquals("nothing but the key's is put away", ContactTrustAlert.ADDRESS_CHANGED, alert)
        notices.raise(PEER, SecurityNotice.ACCOUNT_KEY_REPLACED)
        notices.accountKeySettled(PEER, deviceUnvouched = false, onlyKeyNotice = true)
        assertEquals("the proof is another matter", ContactTrustAlert.VERIFICATION_FAILED, alert)
        notices.accountKeySettled(PEER, deviceUnvouched = true)
        assertEquals(ContactTrustAlert.UNVOUCHED_DEVICE, alert)
        assertEquals(KtStatus.UNVERIFIED.code, row.ktStatus)
    }

    /** Mutations: nobody to warn reads as warned; what stands is said again; the open chat is told twice. */
    @Test
    fun whatIsSaidOutsideTheChat() = runTest {
        val heard = backgroundScope.heard()
        assertFalse(notices.raise("nobody", SecurityNotice.ACCOUNT_KEY_REPLACED))
        assertFalse(notices.raise(PEER, SecurityNotice.NONE))
        notices.raise(PEER, SecurityNotice.ACCOUNT_KEY_REPLACED)
        notices.raise(PEER, SecurityNotice.UNVOUCHED_DEVICE)
        assertEquals(listOf(SecurityNotice.ACCOUNT_KEY_REPLACED), heard.toList())
        presence.shown(PEER)
        notices.raise(PEER, SecurityNotice.ACCOUNT_KEY_REPLACED)
        assertEquals(listOf(SecurityNotice.ACCOUNT_KEY_REPLACED), heard.toList())
    }

    private companion object {
        const val PEER = CoreTestDevice.ACCOUNT
    }
}

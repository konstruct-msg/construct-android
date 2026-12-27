package com.construct.messenger.data.repository

import com.construct.messenger.data.local.ContactRecord
import com.construct.messenger.data.local.FakeContactStore
import com.construct.messenger.data.local.InMemoryAtRiskSessionStore
import com.construct.messenger.data.local.PeerDeviceRecord
import com.construct.messenger.data.local.PeerDeviceRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * A contact is at risk while every device of theirs is marked, and stops being so when the mark goes
 * (todo/282). Mutations, one at a time: read the device ids instead of the accounts, or never
 * map the flag — the first reddens.
 */
class ContactSessionAtRiskTest {
    private val store = FakeContactStore()
    private val atRisk = InMemoryAtRiskSessionStore()
    private val peerDevices: PeerDeviceRegistry = mock()
    private val repo = ContactsRepositoryImpl(
        store, mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), peerDevices, atRisk,
    )

    private suspend fun accountHas(account: String, vararg devices: String) {
        whenever(peerDevices.knownDevices(account)).thenReturn(devices.map { PeerDeviceRecord(it, account, byteArrayOf(1), 0) })
    }

    @Test
    fun `a marked device makes its account at risk, and no other`() = runTest {
        store.upsert(ContactRecord(id = "alice", isContact = true))
        store.upsert(ContactRecord(id = "bob", isContact = true))
        accountHas("alice", DEVICE)
        atRisk.mark(DEVICE, "alice")

        val flagged = repo.contacts.first().associate { it.userId to it.sessionAtRisk }

        assertEquals(mapOf("alice" to true, "bob" to false), flagged)
    }

    @Test
    fun `the flag goes when the mark does`() = runTest {
        store.upsert(ContactRecord(id = "alice", isContact = true))
        accountHas("alice", DEVICE)
        atRisk.mark(DEVICE, "alice")
        atRisk.clear(DEVICE)

        assertEquals(false, repo.contacts.first().single().sessionAtRisk)
    }

    /**
     * The notice says the contact has been away. On the OnePlus of 2026-12-27 it stood for days over a
     * chat whose two devices were both writing. Mutation: ask for any marked device, not all.
     */
    @Test
    fun `a contact who writes from another device is not away`() = runTest {
        store.upsert(ContactRecord(id = "alice", isContact = true))
        accountHas("alice", DEVICE, OTHER)
        atRisk.mark(DEVICE, "alice")
        assertEquals(false, repo.contacts.first().single().sessionAtRisk)

        atRisk.mark(OTHER, "alice")
        assertEquals(true, repo.contacts.first().single().sessionAtRisk)
    }

    /**
     * A device that left the account never writes again, so its mark would never end.
     * Mutation: read the marks without the account's devices.
     */
    @Test
    fun `the mark of a device that left the account says nothing`() = runTest {
        store.upsert(ContactRecord(id = "alice", isContact = true))
        atRisk.mark(DEVICE, "alice")

        accountHas("alice", OTHER)
        assertEquals(false, repo.contacts.first().single().sessionAtRisk)

        accountHas("alice")
        assertEquals(false, repo.contacts.first().single().sessionAtRisk)
    }

    private companion object {
        const val OTHER = "44444444444444444444444444444444"
        const val DEVICE = "33333333333333333333333333333333"
    }
}

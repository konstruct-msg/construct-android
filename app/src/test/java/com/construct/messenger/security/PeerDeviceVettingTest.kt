package com.construct.messenger.security

import com.construct.messenger.data.model.SecurityNotice
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.construct_core.OfferedPeerDevice

/**
 * The receiving side of device certificates (`decisions/devices-of-an-account-sign-each-other.md`),
 * through the real core: which devices of a contact's account raise the alarm while the account has
 * no key. The verdicts are the core's and tested there; what can go wrong here is the mapping — a
 * field taken from the wrong place, and the alarm is silently never raised.
 * **Canon:** iOS `DeviceCertificateLinkTests`.
 */
class PeerDeviceVettingTest {

    private fun device() = CoreTestDevice.create()

    private fun bench(body: suspend ContactVettingBench.() -> Unit) = runTest { ContactVettingBench(this).body() }

    /**
     * A contact with a trusted phone links a Mac (vouched) and the server adds a device of its own:
     * the Mac is settled, the server's is an alarm.
     */
    @Test
    fun onlyTheDeviceNobodyVouchedForRaisesTheAlarm() = bench {
        val (phone, mac, rogue) = Triple(device(), device(), device())
        answer(phone.served())
        answer(phone.served(), mac.served(phone.vouch(mac)))
        assertEquals(SecurityNotice.NONE, notice())
        answer(phone.served(), mac.served(phone.vouch(mac)), rogue.served())
        assertEquals(SecurityNotice.UNVOUCHED_DEVICE, notice())
    }

    /** An honest link is silent. Mutation: drop the certificate in `offered` — the Mac alarms. */
    @Test
    fun aDeviceLinkedByATrustedOneIsSilent() = bench {
        val (phone, mac) = device() to device()
        answer(phone.served())
        answer(phone.served(), mac.served(phone.vouch(mac)))
        assertEquals(SecurityNotice.NONE, notice())
        assertEquals(setOf(phone.id, mac.id), registry.trusted(PEER)!!.toSet())
    }

    /** Nothing of theirs trusted yet: trusted on first use, no alarm. */
    @Test
    fun anAccountSeenForTheFirstTimeIsSilent() = bench {
        answer(device().served(), device().served())
        assertEquals(SecurityNotice.NONE, notice())
    }

    /** A bundle without the hybrid key or its binding is not offered; the certificate is carried as served. */
    @Test
    fun whatTheCoreIsHanded() {
        val d = device()
        assertTrue(PeerDeviceVetting.offered(listOf(d.served().copy(bundle = d.bundle.copy(hybridIdentitySignature = null)))).isEmpty())
        assertTrue(PeerDeviceVetting.offered(listOf(d.served().copy(bundle = d.bundle.copy(hybridIdentityKey = ByteArray(0))))).isEmpty())
        val offered: OfferedPeerDevice = PeerDeviceVetting.offered(listOf(d.served(byteArrayOf(1, 2)))).single()
        assertEquals(d.id, offered.deviceId)
        assertArrayEquals(byteArrayOf(1, 2), offered.certificate)
        assertArrayEquals(d.bundle.verifyingKey, offered.keys.verifyingKey)
        assertArrayEquals(d.bundle.identityPublic, offered.keys.identityPublic)
    }

    private companion object {
        const val PEER = CoreTestDevice.ACCOUNT
    }
}

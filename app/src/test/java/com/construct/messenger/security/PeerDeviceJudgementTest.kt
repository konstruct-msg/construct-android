package com.construct.messenger.security

import com.construct.messenger.data.local.ContactRecord
import com.construct.messenger.data.local.ContactStore
import com.construct.messenger.data.local.PeerDeviceRecord
import com.construct.messenger.data.model.SecurityNotice
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import uniffi.construct_core.PeerDeviceVerdict

/**
 * `todo/268`: a device seen is not a device judged. Real core, real keys, and the order
 * `SessionManager.fetchBundles` uses (`SessionManagerTest` holds it to that order). Each way
 * a device can reach the registry without a verdict must still raise the alarm on the next answer.
 * **Canon:** iOS `DeviceCertificateLinkTests`.
 */
class PeerDeviceJudgementTest {
    private val phone = CoreTestDevice.create()
    private val mac = CoreTestDevice.create()
    private val rogue = CoreTestDevice.create()

    private fun bench(body: suspend ContactVettingBench.() -> Unit) = runTest { ContactVettingBench(this).body() }

    private fun ContactVettingBench.assertAlarm() = assertEquals(SecurityNotice.UNVOUCHED_DEVICE, notice())

    private fun ContactVettingBench.assertNoAlarm() = assertEquals(SecurityNotice.NONE, notice())

    private fun CoreTestDevice.withoutHybridKey() = served().copy(bundle = bundle.copy(hybridIdentityKey = null))

    /** The control: the path that always worked. */
    @Test
    fun aDeviceFirstSeenInAFullAnswerRaisesTheAlarm() = bench {
        answer(phone.served())
        answer(phone.served(), rogue.served())
        assertAlarm()
    }

    /** Seen on the 263 stand. Mutation: `trusted` reads every row again — it is pinned, no alarm. */
    @Test
    fun aDeviceFirstServedWithoutItsHybridKeyRaisesTheAlarmOnceItHasOne() = bench {
        answer(phone.served())
        answer(phone.served(), rogue.withoutHybridKey())
        assertNoAlarm()
        answer(phone.served(), rogue.served())
        assertAlarm()
    }

    /** `SessionManager.recordOpenedDevice`, `fetchPeerBundleData` and `fetchIdentityKey` all do this. */
    @Test
    fun aDeviceFirstSeenOutsideAFullAnswerRaisesTheAlarm() = bench {
        answer(phone.served())
        registry.record(PEER, rogue.id, rogue.bundle.identityPublic)
        answer(phone.served(), rogue.served())
        assertAlarm()
    }

    /** Mutation: mark before the core's answer — the device is settled with no verdict. */
    @Test
    fun aDeviceAnsweredWhileTheCoreWasDownRaisesTheAlarmOnceItIsUp() = bench {
        answer(phone.served())
        coreUp = false
        answer(phone.served(), rogue.served())
        assertNoAlarm()
        coreUp = true
        answer(phone.served(), rogue.served())
        assertAlarm()
    }

    /** The honest version of the same: a linked device that wrote first is vouched for, and stays silent. */
    @Test
    fun aLinkedDeviceThatWroteFirstIsSilentAndJudged() = bench {
        answer(phone.served())
        registry.record(PEER, mac.id, mac.bundle.identityPublic)
        answer(phone.served(), mac.served(phone.vouch(mac)))
        assertNoAlarm()
        // A set: the rows tie on first-seen and the ids are random, so the order is not stable.
        assertEquals(setOf(phone.id, mac.id), registry.trusted(PEER)!!.toSet())
    }

    /** The alarm is once. Mutation: `markJudged` writes nothing — it fires again after being read. */
    @Test
    fun aDeviceAlarmedAboutIsNotAlarmedAboutAgain() = bench {
        answer(phone.served())
        answer(phone.served(), rogue.served())
        assertAlarm()
        contacts.setSecurityNotice(PEER, SecurityNotice.NONE.code)
        answer(phone.served(), rogue.served())
        assertNoAlarm()
    }

    /** An alarm that could not be raised is owed. Mutation: mark before raising — it is lost. */
    @Test
    fun anAlarmThatCouldNotBeRaisedIsRaisedAgain() = bench {
        answer(phone.served())
        val broken = mock<ContactStore> {
            onBlocking { get(any()) } doAnswer { ContactRecord(id = PEER, isContact = true) }
            onBlocking { setSecurityNotice(any(), any()) } doAnswer { throw java.io.IOException("store") }
        }
        answer(phone.served(), rogue.served(), with = vetting(store = broken))
        assertFalse(rogue.id in judged.judged)
        answer(phone.served(), rogue.served())
        assertAlarm()
    }

    /**
     * Every judged device retired, and what is left has no verdict: this must not read as a first
     * meeting, or a server passes any device by showing it once without its keys.
     * Mutation: drop `formerlyTrusted` from `trusted` — first meeting, no alarm.
     */
    @Test
    fun aDeviceLeftAfterEveryJudgedOneRetiredIsNoFirstMeeting() = bench {
        answer(phone.served())
        answer(rogue.withoutHybridKey(), active = listOf(rogue.id))
        assertEquals(listOf(rogue.id), rows.forAccount(PEER).map { it.deviceId })
        answer(rogue.served(), active = listOf(rogue.id))
        assertAlarm()
    }

    /** The same with no row left at all, and the contact's key overwritten by the answer that emptied it. */
    @Test
    fun aKeyTheEmptyingAnswerBroughtIsNoRoot() = bench {
        answer(phone.served())
        answer(rogue.withoutHybridKey(), active = listOf(mac.id))
        assertEquals(emptyList<PeerDeviceRecord>(), rows.forAccount(PEER))
        answer(rogue.served())
        assertAlarm()
    }

    /** Mutation: `retire` keeps the mark — it comes back pinned. */
    @Test
    fun aRetiredDeviceIsJudgedAgainIfItComesBack() = bench {
        answer(phone.served(), mac.served(phone.vouch(mac)))
        answer(phone.served(), active = listOf(phone.id))
        answer(phone.served(), mac.served(), active = listOf(phone.id, mac.id))
        assertAlarm()
    }

    /** A verified invite's device is the root. Mutation: no mark in `pinInvited` — a first meeting, no alarm. */
    @Test
    fun anInvitesDeviceIsWhatTheOthersAreJudgedAgainst() = bench {
        registry.pinInvited(PEER, phone.bundle.identityPublic)
        answer(phone.served(), rogue.served())
        assertAlarm()
    }

    /** A contact with a key and no row yet: its key's device. Mutation: drop `resolveDeviceId` from `trusted`. */
    @Test
    fun anAccountWithNoRowsKeepsItsPinnedDevice() = bench {
        contacts.rememberIdentity(PEER, phone.bundle.identityPublic)
        assertEquals(listOf(phone.id), registry.trusted(PEER))
        answer(phone.served(), rogue.served())
        assertAlarm()
    }

    /** The same contact after a send wrote its row. Mutation: no mark in `resolveDeviceId` — a first meeting. */
    @Test
    fun aPinnedKeyResolvedBeforeTheFirstAnswerStaysTheRoot() = bench {
        contacts.rememberIdentity(PEER, phone.bundle.identityPublic)
        registry.resolveDeviceId(PEER)
        answer(phone.served(), rogue.served())
        assertAlarm()
    }

    @Test
    fun nothingTrustedAndNothingBeforeIsAFirstMeeting() = bench {
        answer(phone.served(), mac.served())
        assertNoAlarm()
        assertEquals(setOf(phone.id, mac.id), registry.trusted(PEER)!!.toSet())
    }

    /** Null is not empty. Mutation: return an empty list — a first meeting, and the rogue is accepted. */
    @Test
    fun aFailedReadJudgesNothing() = bench {
        answer(phone.served())
        judged.failing = true
        assertNull(registry.trusted(PEER))
        judged.failing = false
    }

    /** Delivery does not depend on the marks. Mutation: let the seed's failure out of `record` — the row is lost. */
    @Test
    fun aDeviceIsRecordedEvenWhenTheMarksFail() = bench {
        judged.failing = true
        registry.record(PEER, phone.id, phone.bundle.identityPublic)
        assertEquals(listOf(phone.id), rows.forAccount(PEER).map { it.deviceId })
    }

    /** An update must not turn every contact into a first meeting. Mutation: the seed marks nothing. */
    @Test
    fun theSeedMarksTheRowsThatWereThere() = bench {
        rows.record(PeerDeviceRecord(phone.id, PEER, phone.bundle.identityPublic, 1))
        answer(phone.served(), rogue.served())
        assertAlarm()
    }

    /** Mutation: `seedIfDue` always runs — every row reads as judged on the next read. */
    @Test
    fun theSeedRunsOnce() = bench {
        answer(phone.served())
        registry.record(PEER, rogue.id, rogue.bundle.identityPublic)
        assertEquals(listOf(phone.id), registry.trusted(PEER))
    }

    /** The first thing after the update may be a write. Mutation: no seed in `record` — the new row reads as old. */
    @Test
    fun aRowWrittenBeforeTheFirstReadIsNotTakenForAnOldOne() = bench {
        rows.record(PeerDeviceRecord(phone.id, PEER, phone.bundle.identityPublic, 1))
        registry.record(PEER, rogue.id, rogue.bundle.identityPublic)
        assertEquals(listOf(phone.id), registry.trusted(PEER))
    }

    /** What is known could not be written: the next answer warns again. Mutation: marked all the same — the device is pinned. */
    @Test
    fun aVerdictThatCouldNotBeKeptIsHadAgain() = bench {
        answer(phone.served())
        blobs.writesFail = true
        answer(phone.served(), rogue.served())
        assertFalse(rogue.id in judged.judged)
        contacts.setSecurityNotice(PEER, SecurityNotice.NONE.code)
        blobs.writesFail = false
        answer(phone.served(), rogue.served())
        assertAlarm()
    }

    /** What is known could not be read: nothing is judged. Mutation: read as nothing known — a first meeting, all is accepted. */
    @Test
    fun aRecordThatDoesNotReadJudgesNothing() = bench {
        blobs.readsFail = true
        answer(phone.served())
        assertEquals(emptySet<String>(), judged.judged)
    }

    /** Mutations: `KeyChanged` or `Invalid` settles; an alarm nobody saw does. */
    @Test
    fun whatAVerdictSettles() {
        val ids = listOf("pinned", "first", "vouched", "unvouched", "changed", "invalid")
        val verdicts = listOf(
            PeerDeviceVerdict.Pinned, PeerDeviceVerdict.FirstOfAccount, PeerDeviceVerdict.Vouched("pinned"),
            PeerDeviceVerdict.Unvouched, PeerDeviceVerdict.KeyChanged, PeerDeviceVerdict.Invalid,
        )
        assertEquals(ids.take(4), PeerDeviceVetting.settled(ids, verdicts, alarmsShown = true))
        assertEquals(ids.take(3), PeerDeviceVetting.settled(ids, verdicts, alarmsShown = false))
    }

    private companion object {
        const val PEER = CoreTestDevice.ACCOUNT
    }
}

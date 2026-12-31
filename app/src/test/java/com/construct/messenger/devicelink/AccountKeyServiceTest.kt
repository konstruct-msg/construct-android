package com.construct.messenger.devicelink

import com.construct.messenger.devicelink.AccountKeyTestBench.Companion.ACCOUNT
import com.construct.messenger.security.CoreTestDevice
import com.construct.messenger.viewmodel.DeviceConcern
import com.google.protobuf.ByteString
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import shared.proto.core.v1.Crypto
import shared.proto.services.v1.KeyServiceOuterClass.GetAccountKeyResponse
import uniffi.construct_core.AccountKeyStanding
import uniffi.construct_core.OfferedAccountKey
import uniffi.construct_core.generateMnemonic
import uniffi.construct_core.recoveryPublicKey

/**
 * The account's key between devices of one account (vault todo 465). Real cores decide and sign; the
 * server is a stand-in. **Canon:** iOS `AccountKeyServiceTests`.
 */
class AccountKeyServiceTest {
    private fun bench(body: suspend AccountKeyTestBench.(TestScope) -> Unit) = runTest { AccountKeyTestBench(this).body(this) }

    // ── Made and handed over ────────────────────────────────────────────────

    /**
     * The first device makes the key and signs the other; the other asks, gets it with the address,
     * and signs it back. Mutations: no listing after an upload; the address not kept; no request.
     */
    @Test
    fun `one key comes to both devices`() = bench {
        val first = add()
        first.address = ByteArray(32) { 9 }
        val second = add(linkedBy = first, knows = listOf(first))

        first.refresh()
        assertEquals(AccountKeyStanding.HELD, first.standing)
        assertEquals(1u, server.key?.generation)
        assertNotNull("signed without its app doing anything", server.signatures[second.id]?.byAccount)

        second.refresh()
        assertEquals(AccountKeyStanding.WAITING, second.standing)
        assertEquals(listOf(AccountKeyService.Letter.REQUEST, AccountKeyService.Letter.KEY), deliver().map { it.kind })
        assertEquals(AccountKeyStanding.HELD, second.standing)
        assertArrayEquals(first.address, second.address)
        assertNotNull(server.signatures[second.id]?.overAccount)
        assertEquals(1, server.uploads.map { ByteString.copyFrom(it.second.publicKey) }.toSet().size)
    }

    /** An address known from the words is not replaced by one that came with the key. */
    @Test
    fun `an address known already stays`() = bench {
        val first = add()
        first.address = ByteArray(32) { 9 }
        val second = add(linkedBy = first, knows = listOf(first))
        second.address = ByteArray(32) { 7 }

        first.refresh()
        second.refresh()
        deliver()
        assertEquals(AccountKeyStanding.HELD, second.standing)
        assertArrayEquals(ByteArray(32) { 7 }, second.address)
    }

    /**
     * A device just linked asks before the one that let it in has vouched for it. The request is
     * answered once it has, with nobody asking twice. Mutation: a request not answered is dropped.
     */
    @Test
    fun `a request waits until the device is vouched for`() = bench {
        val first = add()
        first.refresh()
        val second = add(knows = listOf(first))

        second.refresh()
        deliver()
        assertEquals(AccountKeyStanding.WAITING, second.standing)
        assertEquals(setOf(second.id), first.state?.unknown)
        assertEquals(true, first.state?.needsPerson)

        server.bundles[1] = second.device.served(first.vouchFor(second.device))
        first.refresh()
        deliver()
        assertEquals(AccountKeyStanding.HELD, second.standing)
        assertTrue(first.service.requests.isEmpty())
    }

    /** The answer did not go out: it is owed still. Mutation: the request is let go whatever came of the send. */
    @Test
    fun `an answer that did not go out is owed`() = bench {
        val first = add()
        first.refresh()
        val second = add(linkedBy = first, knows = listOf(first))
        second.refresh()

        first.letterboxWorks = false
        deliver()
        assertEquals(setOf(second.id), first.service.requests.keys)

        first.letterboxWorks = true
        first.refresh()
        deliver()
        assertEquals(AccountKeyStanding.HELD, second.standing)
    }

    /** Two devices that both have none, and the one that has it is off. Mutation: a request received asks in turn. */
    @Test
    fun `devices without the key do not ask each other for ever`() = bench {
        val first = add()
        first.refresh()
        val second = add(linkedBy = first, knows = listOf(first))
        val third = add(linkedBy = first, knows = listOf(first))
        first.refresh()
        phones.remove(first.id)

        second.refresh()
        assertEquals(setOf(first.id, third.id), post.map { it.to }.toSet())
        assertEquals(2, deliver().size)
        assertEquals(AccountKeyStanding.WAITING, third.standing)
    }

    // ── What the server says meanwhile ──────────────────────────────────────

    /** Both devices make the first key at once: the later one takes the other's. Mutation: ALREADY_EXISTS ends the pass. */
    @Test
    fun `the key that came first is the account's`() = bench {
        val first = add()
        val second = add(linkedBy = first, knows = listOf(first))
        server.meanwhile = { first.refresh() }

        second.refresh()
        assertEquals(AccountKeyStanding.WAITING, second.standing)
        assertEquals(listOf(first.id), server.uploads.map { it.first })
        deliver()
        assertEquals(AccountKeyStanding.HELD, second.standing)
    }

    /** The account was left while the server was answering: nothing is said of it. Mutation: not looked at again. */
    @Test
    fun `an answer for an account left is dropped`() = bench {
        val first = add()
        server.meanwhile = { first.signedIn = null }
        first.refresh()
        assertNull(first.state)
    }

    /** Letters to one account are not answered in another. Mutation: what waits is not dropped with the account. */
    @Test
    fun `what waits belongs to its account`() = bench { test ->
        val first = add()
        // Listed here too: a request of a device that is not would be let go for that.
        val second = add(linkedBy = first)
        first.signedIn = null
        first.service.receiveRequest(byteArrayOf(1), second.id, "another-account")
        test.runCurrent()
        assertEquals(1, first.service.requests.size)
        first.signedIn = ACCOUNT
        first.refresh()
        assertTrue(first.service.requests.isEmpty())
    }

    /** Asked while a pass is under way: another pass follows it. Mutation: it is let go. */
    @Test
    fun `what is asked during a pass is not lost`() = bench {
        val phrase = generateMnemonic(12u)
        val first = add()
        first.address = recoveryPublicKey(phrase).copyOf(32)
        server.meanwhile = {
            first.service.sign(phrase)
            yield()
        }
        first.refresh()
        assertNotNull(server.key?.root)
    }

    // ── What the person is told ─────────────────────────────────────────────

    /** A device nobody vouches for keeps the first key from being made; a code settles it. */
    @Test
    fun `an unknown device is named`() = bench {
        val first = add()
        val stranger = add()
        first.refresh()
        assertEquals(AccountKeyState(AccountKeyStanding.NEEDS_CHECK, unknown = setOf(stranger.id)), first.state)
        assertNull(server.key)

        first.pins = stranger.device.fingerprint
        first.refresh()
        assertEquals(AccountKeyStanding.HELD, first.standing)
        assertEquals(false, first.state?.needsPerson)
    }

    /**
     * A device with an old app is listed without a hybrid key: named as such, and the key is made
     * without it. Mutation: the listing leaves such a device out.
     */
    @Test
    fun `a device with an old app is named`() = bench {
        val first = add()
        val old = CoreTestDevice.create()
        server.bundles += old.served().let {
            it.copy(bundle = it.bundle.copy(hybridIdentityKey = null, hybridIdentitySignature = null))
        }
        first.refresh()
        assertEquals(AccountKeyState(AccountKeyStanding.HELD, outdated = setOf(old.id)), first.state)
        assertEquals(false, first.state?.needsPerson)
    }

    /** The server lists a key this device never saw in place of the one it holds. Mutation: `needsPerson` leaves it out. */
    @Test
    fun `a key nobody speaks for is disputed`() = bench {
        val first = add()
        first.refresh()
        server.key = OfferedAccountKey(1u, CoreTestDevice.create().bundle.hybridIdentityKey!!, null)
        first.refresh()
        assertEquals(true, first.state?.isDisputed)
        assertEquals(true, first.state?.needsPerson)
    }

    @Test
    fun `a list names each concern once`() {
        val state = AccountKeyState(AccountKeyStanding.HELD, unknown = setOf("a", "b"), outdated = setOf("c"))
        assertEquals(DeviceConcern.UNVERIFIED, DeviceConcern.of("a", state))
        assertEquals(DeviceConcern.OUTDATED, DeviceConcern.of("c", state))
        assertNull(DeviceConcern.of("d", state))
        assertNull(DeviceConcern.of("a", null))
        assertEquals(listOf(DeviceConcern.UNVERIFIED, DeviceConcern.OUTDATED), DeviceConcern.among(listOf("c", "a", "b"), state))
        assertEquals(emptyList<DeviceConcern>(), DeviceConcern.among(listOf("d"), state))
    }

    // ── The words ───────────────────────────────────────────────────────────

    /** Mutation: the phrase is not used, or is used before the key is the account's. */
    @Test
    fun `the words sign the key when at hand`() = bench {
        val phrase = generateMnemonic(12u)
        val first = add()
        first.address = recoveryPublicKey(phrase).copyOf(32)
        first.service.sign(phrase).join()
        assertEquals(AccountKeyStanding.HELD, first.standing)
        assertArrayEquals(first.address, server.key?.root?.recoveryPublic?.copyOf(32))

        val before = server.uploads.size
        first.service.sign(phrase).join()
        assertEquals("the server has it already", before, server.uploads.size)
    }

    // ── The listing ─────────────────────────────────────────────────────────

    /**
     * Devices listed with one key are not read beside another. Mutation: the two answers are taken
     * as they come.
     */
    @Test
    fun `devices and key are of one state`() = runTest {
        val key = GetAccountKeyResponse.newBuilder().setKey(Crypto.AccountKey.newBuilder().setGeneration(2)).build()
        val named = listOf(1u, 2u).map { AccountBundles(emptyList(), NamedAccountKey(it, ByteString.EMPTY)) }.iterator()
        val listing = AccountKeyListing.fetch(bundles = { named.next() }, key = { key })
        assertEquals(2u, listing.key?.generation)

        val never = runCatching {
            AccountKeyListing.fetch(bundles = { AccountBundles(emptyList(), null) }, key = { key })
        }
        assertTrue(never.exceptionOrNull() is AccountKeyListing.ChangesWhileRead)
    }
}

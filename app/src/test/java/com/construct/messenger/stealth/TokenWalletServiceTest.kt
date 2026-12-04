package com.construct.messenger.stealth

import com.construct.messenger.data.local.FakeSessionBlobStore
import java.util.Base64
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.construct_core.generateEphemeralKeypair

/** The wallet is the core's; here, where it is kept and the one read of the earlier JSON. */
class TokenWalletServiceTest {

    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
    private fun record(n: Int) = """{"n":"${b64(ByteArray(32) { n.toByte() })}","t":"${b64(ByteArray(32) { (n + 100).toByte() })}"}"""

    /** Mutations that redden it: token before nonce; a short record kept; a bad record stops the rest. */
    @Test
    fun `the earlier json packs as nonce then token, whole records only`() {
        val packed = TokenWalletService.packEarlier(
            """[${record(1)},{"n":"${b64(ByteArray(31))}","t":"${b64(ByteArray(32))}"},{"n":"!"},${record(2)}]""",
        )
        assertEquals(128, packed.size)
        assertArrayEquals(ByteArray(32) { 1 }, packed.copyOfRange(0, 32))
        assertArrayEquals(ByteArray(32) { 101 }, packed.copyOfRange(32, 64))
        assertArrayEquals(ByteArray(32) { 2 }, packed.copyOfRange(64, 96))
        assertEquals(0, TokenWalletService.packEarlier("not json").size)
    }

    /**
     * The earlier tokens are read once, into the core's CFE, and never again. Mutations that
     * redden it: not saved after the import; the earlier JSON asked for although CFE is kept.
     */
    @Test
    fun `the earlier wallet is read once into the core's format`() = runTest {
        val store = FakeSessionBlobStore()
        var asked = 0
        val first = TokenWalletService(store) { asked++; "[${record(1)},${record(2)}]" }
        assertEquals(2u, first.balance())
        assertNotNull(store.rows[TokenWalletService.KEY])

        val again = TokenWalletService(store) { asked++; "[${record(3)}]" }
        assertEquals(2u, again.balance())
        assertEquals(1, asked)
    }

    /**
     * A spend hands out the token sealed, and the wallet kept after it holds one fewer. Mutations
     * that redden it: not saved after a spend; the raw token handed out.
     */
    @Test
    fun `a spend hands out a sealed token and is kept`() = runTest {
        val store = FakeSessionBlobStore()
        val wallet = TokenWalletService(store) { "[${record(1)},${record(2)}]" }
        val serverKey = generateEphemeralKeypair().publicKey

        val spent = wallet.spend(serverKey)!!
        assertArrayEquals(ByteArray(32) { 1 }, spent.nonce)
        assertFalse("sealed, not the token", spent.sealedToken.contentEquals(ByteArray(32) { 101 }))
        assertTrue(spent.sealedToken.size > 32)
        assertEquals(1u, TokenWalletService(store) { null }.balance())
    }

    /** A key the core cannot seal to keeps the token and fails nothing. Mutation: let the throw out. */
    @Test
    fun `a token that cannot be sealed is kept`() = runTest {
        val store = FakeSessionBlobStore()
        val wallet = TokenWalletService(store) { "[${record(1)}]" }
        assertNull(wallet.spend(ByteArray(5)))
        assertEquals(1u, wallet.balance())
    }

    @Test
    fun `an empty wallet spends nothing`() = runTest {
        val wallet = TokenWalletService(FakeSessionBlobStore()) { null }
        assertNull(wallet.spend(ByteArray(32) { 9 }))
    }

    /** Rule 11: the earlier format is read until 2027-03-01. On that day this reddens: remove the read. */
    @Test
    fun `the earlier wallet read has not outlived its date`() {
        assertEquals(1_803_859_200_000L, TokenWalletService.EARLIER_READ_UNTIL_MS)
        assertTrue(
            "2027-03-01: remove TokenWalletService.takeEarlierJson and packEarlier, and this test",
            System.currentTimeMillis() < TokenWalletService.EARLIER_READ_UNTIL_MS,
        )
    }
}

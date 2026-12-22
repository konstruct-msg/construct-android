package com.construct.messenger.crypto

import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.domain.usecase.resumeSavedDevice
import com.construct.messenger.security.CoreTestDevice
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import uniffi.construct_core.CryptoException

/** Before login only the key record, after it one core (418), through the real core. */
class CryptoManagerPhasesTest {

    /** Mutations: `loadOrCreate` drops the record it was given; `exportPrivateKeys` makes another. */
    @Test
    fun theKeysOfBeforeLoginAreTheKeysOfAfter() {
        val crypto = CryptoManager()
        val bundle = crypto.loadOrCreate()
        val record = crypto.exportPrivateKeys()
        val signed = crypto.signWithDeviceKey("m".toByteArray())

        crypto.setLocalUserId(CoreTestDevice.ACCOUNT)

        assertArrayEquals(record, crypto.exportPrivateKeys())
        // Ed25519 is deterministic: the same key over the same bytes is the same signature.
        assertArrayEquals(signed, crypto.signWithDeviceKey("m".toByteArray()))
        assertArrayEquals(bundle.signedPrekeyPublic, crypto.currentSignedPrekeyPublic())
        assertEquals(crypto.deriveDeviceId(bundle), crypto.currentDeviceId())
    }

    /** Mutation: hold the record before the core has read it — the held keys are lost. */
    @Test
    fun aRecordTheCoreCannotReadLeavesTheHeldOne() {
        val crypto = CryptoManager().apply { loadOrCreate() }
        val held = crypto.exportPrivateKeys()
        assertThrows(CryptoException::class.java) { crypto.loadOrCreate(ByteArray(40)) }
        assertArrayEquals(held, crypto.exportPrivateKeys())
    }

    /** A session taken before login was in a core that login threw away. Mutation: answer with an empty list. */
    @Test
    fun thereAreNoSessionsBeforeLogin() {
        val crypto = CryptoManager().apply { loadOrCreate() }
        assertThrows(IllegalStateException::class.java) { crypto.getAllSessionContactIds() }
        assertThrows(IllegalStateException::class.java) { crypto.generateOneTimePrekeys(1) }
    }

    /** Mutation: `resumeSavedDevice` passes no one-time keys. */
    @Test
    fun aSavedDeviceComesBackWithItsOneTimeKeys() {
        val before = CryptoManager().apply { loadOrCreate(); setLocalUserId(CoreTestDevice.ACCOUNT) }
        before.generateOneTimePrekeys(3)
        val saved = before.exportOneTimePrekeys()
        val keystore: KeystoreManager = mock<KeystoreManager>().also { whenever(it.getOneTimePrekeys()).thenReturn(saved) }

        val after = CryptoManager().apply { loadOrCreate(before.exportPrivateKeys()) }
        resumeSavedDevice(after, keystore, CoreTestDevice.ACCOUNT)

        // The core writes them in no fixed order, so the bytes after the CFE header (which has a
        // checksum) are compared as a set of the same bytes.
        assertEquals(saved.drop(16).sorted(), after.exportOneTimePrekeys().drop(16).sorted())
        assertFalse(after.oneTimePrekeysLost)
        verify(keystore, never()).clearOneTimePrekeys()
    }

    /** Dropped, so the next start-up check replaces the server's pool. Mutations: keep the blob; do not tell. */
    @Test
    fun oneTimeKeysThatDoNotImportAreDropped() {
        val keystore: KeystoreManager = mock<KeystoreManager>().also { whenever(it.getOneTimePrekeys()).thenReturn(ByteArray(40)) }
        val crypto = CryptoManager().apply { loadOrCreate() }
        resumeSavedDevice(crypto, keystore, CoreTestDevice.ACCOUNT)
        assertTrue(crypto.isMessagingReady)
        verify(keystore).clearOneTimePrekeys()
    }
}

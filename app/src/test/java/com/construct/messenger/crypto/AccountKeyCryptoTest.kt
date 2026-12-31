package com.construct.messenger.crypto

import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.devicelink.AccountKeyListing
import com.construct.messenger.security.CoreTestDevice.Companion.ACCOUNT
import com.construct.messenger.service.SessionManager.PeerBundle
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import uniffi.construct_core.AccountKeyStanding
import uniffi.construct_core.BinaryKeyBundle
import uniffi.construct_core.OfferedAccountKey

/** The record of the account's key on this device. **Canon:** iOS `AccountKeyRecordTests`. */
class AccountKeyCryptoTest {
    private val records = HashMap<String, ByteArray>()
    private var saves = true
    private val keystore: KeystoreManager = mock<KeystoreManager>().also { k ->
        whenever(k.accountKeyring(any())).thenAnswer { records[it.getArgument<String>(0)] }
        whenever(k.saveAccountKeyring(any(), any())).thenAnswer {
            if (saves) records[it.getArgument(0)] = it.getArgument(1)
            saves
        }
    }

    private class Device(savedKeys: ByteArray? = null) {
        val crypto = CryptoManager()
        val fields = crypto.loadOrCreate(savedKeys)
        val id: String

        init {
            crypto.setLocalUserId(ACCOUNT)
            id = crypto.currentDeviceId()!!
        }

        fun listed(): PeerBundle {
            val hybrid = crypto.ensureHybridIdentityPublicKey()
            return PeerBundle(
                ACCOUNT, id, fields.identityPublic,
                bundle = BinaryKeyBundle(
                    identityPublic = fields.identityPublic, signedPrekeyPublic = fields.signedPrekeyPublic,
                    signature = fields.signature, verifyingKey = fields.verifyingKey, suiteId = fields.suiteId,
                    oneTimePrekeyPublic = null, oneTimePrekeyId = null, spkUploadedAt = 0uL, spkRotationEpoch = 0u,
                    kyberSpkUploadedAt = 0uL, kyberSpkRotationEpoch = 0u, kyberPreKeyPublic = null,
                    kyberOneTimePrekeyPublic = null, kyberOneTimePrekeyId = null,
                    hybridIdentityKey = hybrid, hybridIdentitySignature = crypto.signHybridIdentityBinding(hybrid),
                ),
            )
        }
    }

    private fun Device.listing(key: OfferedAccountKey? = null) =
        AccountKeyListing(listOf(listed()), key, emptyMap()).own(ACCOUNT, null, null)

    /** Mutation: the record is not read by a new core — the next start would be left waiting for the key it has. */
    @Test
    fun `the key made is held after a restart`() {
        val device = Device()
        val made = AccountKeyCrypto(device.crypto, keystore).step(device.listing())
        val upload = made.upload!!
        assertArrayEquals(made.keyring, records[ACCOUNT])

        val again = Device(device.crypto.exportPrivateKeys())
        assertEquals(device.id, again.id)
        val step = AccountKeyCrypto(again.crypto, keystore)
            .step(again.listing(OfferedAccountKey(upload.generation, upload.publicKey, upload.root)))
        assertTrue("the same key: ${step.standing}", step.standing == AccountKeyStanding.HELD || step.standing == AccountKeyStanding.MADE)
        assertNotNull(step.upload)
        assertArrayEquals(upload.publicKey, step.upload!!.publicKey)
    }

    /** Not on disk, not published: nobody but the words could replace it. Mutation: the answer of the save is not read. */
    @Test
    fun `a key that was not saved is not given out`() {
        saves = false
        val device = Device()
        assertTrue(runCatching { AccountKeyCrypto(device.crypto, keystore).step(device.listing()) }.isFailure)
    }

    /** A record that does not read is not a missing one. Mutation: go on without it — a second key is made. */
    @Test
    fun `a broken record makes no second key`() {
        records[ACCOUNT] = byteArrayOf(1, 2, 3)
        val device = Device()
        val crypto = AccountKeyCrypto(device.crypto, keystore)
        repeat(2) { assertTrue(runCatching { crypto.step(device.listing()) }.isFailure) }
        assertArrayEquals(byteArrayOf(1, 2, 3), records[ACCOUNT])
    }

    /** One core reads one account's record. Mutation: drop the check — the key of one account signs another's devices. */
    @Test
    fun `the core that read one account's key serves no other`() {
        val device = Device()
        val crypto = AccountKeyCrypto(device.crypto, keystore)
        crypto.step(device.listing())
        val other = device.listing().copy(accountId = "e7a4e3d2-0000-4000-8000-000000000002")
        assertTrue(runCatching { crypto.step(other) }.isFailure)
        assertEquals(setOf(ACCOUNT), records.keys)
    }
}

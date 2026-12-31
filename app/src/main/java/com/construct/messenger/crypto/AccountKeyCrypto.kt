package com.construct.messenger.crypto

import com.construct.messenger.data.local.KeystoreManager
import javax.inject.Inject
import javax.inject.Singleton
import uniffi.construct_core.AccountKeyStep
import uniffi.construct_core.AccountKeyTaken
import uniffi.construct_core.AccountKeyUpload
import uniffi.construct_core.OrchestratorCore
import uniffi.construct_core.OwnAccountListing

/**
 * The account's key on this device: the core decides and holds it, this class keeps its record.
 * `decisions/the-account-key-is-made-passed-and-replaced.md`. **Canon:** iOS
 * `CryptoManager+AccountKey`.
 *
 * What changed the keyring is on disk by the time a call returns: a key the server took and no
 * device kept can be replaced only by the twelve words.
 */
@Singleton
class AccountKeyCrypto @Inject constructor(
    private val cryptoManager: CryptoManager,
    private val keystoreManager: KeystoreManager,
) {
    /** The core that has read the record, and whose record it was. Touched under the core's lock. */
    private var readBy: OrchestratorCore? = null
    private var readFor: String? = null

    /** What this device does about the account's key now. */
    fun step(account: OwnAccountListing): AccountKeyStep = withKeyring(account.accountId) { core ->
        core.accountKeyStep(account).also { keep(it.keyring, account.accountId) }
    }

    /** The key a device of ours handed over. */
    fun take(account: OwnAccountListing, fromDeviceId: String, body: ByteArray): AccountKeyTaken =
        withKeyring(account.accountId) { core ->
            core.takeAccountKey(account, fromDeviceId, body).also { keep(it.keyring, account.accountId) }
        }

    /** The key for [toDeviceId], which asked for it; null when it is not to be given. */
    fun answer(account: OwnAccountListing, toDeviceId: String, request: ByteArray): ByteArray? =
        withKeyring(account.accountId) { it.answerAccountKeyRequest(account, toDeviceId, request) }

    /** The phrase over the key; null when the server has it already. */
    fun sign(account: OwnAccountListing, phrase: String): AccountKeyUpload? =
        withKeyring(account.accountId) { it.signAccountKeyWithPhrase(account, phrase) }

    /**
     * The next key by the twelve words, for [staying] of the devices listed. The record is written
     * before the upload is given out: a key the server took and nobody held would need the words again.
     */
    fun replace(account: OwnAccountListing, phrase: String, staying: List<String>): AccountKeyUpload =
        withKeyring(account.accountId) { core ->
            core.replaceAccountKey(account, phrase, staying).also { keep(it.keyring, account.accountId) }.upload
        }

    /** The numbers of our account's key, for a contact to compare; null while this device does not hold it. */
    fun ownCode(accountId: String): String? = withKeyring(accountId) { it.ownAccountCode(accountId) }

    /**
     * The core once it has read this account's record. Read on first use and not when the core is
     * built: nothing at a start needs it. A record that does not read throws, here or from the
     * core: without it the core would make a second key, or ask for one it has.
     */
    private fun <T> withKeyring(accountId: String, body: (OrchestratorCore) -> T): T = cryptoManager.withOrchestrator { core ->
        if (readBy !== core) {
            keystoreManager.accountKeyring(accountId)?.let(core::importAccountKeyring)
            readBy = core
            readFor = accountId
        }
        check(readFor == accountId) { "the core holds another account's key" }
        body(core)
    }

    private fun keep(keyring: ByteArray, accountId: String) =
        check(keystoreManager.saveAccountKeyring(accountId, keyring)) { "the account's key was not saved" }
}

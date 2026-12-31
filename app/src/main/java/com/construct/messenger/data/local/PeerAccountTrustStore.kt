package com.construct.messenger.data.local

import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the core knows about a contact's account key: its record, one per contact, in the core's
 * store. Nothing in it is secret, and this app reads nothing in it. **Canon:** iOS `PeerAccountTrust`.
 */
@Singleton
class PeerAccountTrustStore @Inject constructor(private val blobs: SessionBlobStore) {
    /**
     * Null: nothing is known. A read that fails throws: to the core, nothing known is a first
     * meeting, and any key would pass.
     */
    suspend fun known(accountId: String): ByteArray? = blobs.get(KNOWN + accountId)

    suspend fun keep(accountId: String, known: ByteArray) = blobs.put(KNOWN + accountId, known)

    /**
     * The server named a key for the account and then did not give it. Kept over a relaunch: a
     * server that never gives it may put the verdict off once, not at every launch.
     */
    suspend fun keyIsOwed(accountId: String): Boolean = blobs.get(OWED + accountId) != null

    suspend fun setKeyOwed(accountId: String, owed: Boolean) =
        if (owed) blobs.put(OWED + accountId, byteArrayOf(1)) else blobs.remove(OWED + accountId)

    private companion object {
        const val KNOWN = "peer-account-trust:known:"
        const val OWED = "peer-account-trust:key-owed:"
    }
}

package com.construct.messenger.security

import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.local.ChatPresence
import com.construct.messenger.data.local.ContactRecord
import com.construct.messenger.data.local.ContactStore
import com.construct.messenger.data.local.FakeChatStore
import com.construct.messenger.data.local.FakeContactStore
import com.construct.messenger.data.local.FakeJudgedDeviceStore
import com.construct.messenger.data.local.FakeMessageStore
import com.construct.messenger.data.local.FakePeerDeviceStore
import com.construct.messenger.data.local.FakeSessionBlobStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.PeerAccountTrustStore
import com.construct.messenger.data.local.PeerDeviceRegistry
import com.construct.messenger.data.local.SessionBlobStore
import com.construct.messenger.data.model.SecurityNotice
import com.construct.messenger.devicelink.NamedAccountKey
import com.construct.messenger.service.MediaPreviewText
import com.construct.messenger.service.SessionManager.PeerBundle
import com.construct.messenger.util.MediaWire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import shared.proto.services.v1.KeyServiceOuterClass.GetAccountKeyResponse
import uniffi.construct_core.deriveDeviceId

/**
 * Our side of a contact's account: the real core and the real rules over stores in memory, in the
 * order `SessionManager.fetchBundles` uses (`SessionManagerTest` holds it to that order).
 */
internal class ContactVettingBench(private val test: TestScope) {
    val me: CoreTestDevice = CoreTestDevice.create()
    val contacts = FakeContactStore().also { it.rows[PEER] = ContactRecord(id = PEER, isContact = true) }
    val rows = FakePeerDeviceStore()
    val judged = FakeJudgedDeviceStore()
    val chats = FakeChatStore()
    val messages = FakeMessageStore()
    val blobs = FailingBlobs()
    val trust = PeerAccountTrustStore(blobs)
    var coreUp = true
    var ourAccount = "14f28d31-0000-4000-8000-00000000000a"
    private val crypto: CryptoManager = mock<CryptoManager>().also {
        whenever(it.deriveDeviceIdFromIdentity(any())).thenAnswer { c -> deriveDeviceId(c.getArgument(0)) }
        whenever(it.judgeContactAccount(any())).thenAnswer { c ->
            if (coreUp) me.core.judgeContactAccount(c.getArgument(0)) else null
        }
    }
    private val keystore: KeystoreManager = mock<KeystoreManager>().also { whenever(it.getUserId()).thenAnswer { ourAccount } }
    val registry = PeerDeviceRegistry(rows, contacts, crypto, judged)
    val preview = object : MediaPreviewText {
        override fun of(media: MediaWire.Stored) = "media"
        override suspend fun accountRestored(accountId: String) = "restored $accountId"
    }
    val restoredRow = AccountRestoredRow(chats, messages, preview)

    fun vetting(
        store: ContactStore = contacts,
        keys: ContactKeySource = ContactKeySource { GetAccountKeyResponse.getDefaultInstance() },
    ) = PeerDeviceVetting(
        crypto, keystore, store, SecurityNotices(store, ChatPresence()), registry, trust, keys, restoredRow,
        CoroutineScope(SupervisorJob() + StandardTestDispatcher(test.testScheduler)),
    )

    private val plain = vetting()

    /** What `SessionManager.fetchBundles` does with a full answer. */
    suspend fun begin(bundles: List<PeerBundle>, active: List<String>, named: NamedAccountKey?, with: PeerDeviceVetting): Job? {
        val trustedBefore = registry.trusted(PEER)
        registry.recordAll(PEER, bundles.map { PeerDeviceRegistry.PeerDevice(it.deviceId, it.identityPublic) }, active)
        bundles.forEach { contacts.rememberIdentity(PEER, it.identityPublic) }
        return trustedBefore?.let { with.vet(PEER, bundles, named, it) }
    }

    /** An answer for an account that has no key. */
    suspend fun answer(vararg bundles: PeerBundle, active: List<String> = emptyList(), with: PeerDeviceVetting = plain) {
        begin(bundles.toList(), active, named = null, with = with)?.join()
    }

    fun notice(): SecurityNotice = SecurityNotice.of(contacts.rows.getValue(PEER).securityNotice)

    companion object {
        const val PEER = CoreTestDevice.ACCOUNT
    }
}

/** What is known of contacts, in memory; reads or writes fail while set to. */
internal class FailingBlobs(private val held: SessionBlobStore = FakeSessionBlobStore()) : SessionBlobStore by held {
    var readsFail = false
    var writesFail = false

    override suspend fun get(key: String): ByteArray? = if (readsFail) throw java.io.IOException("store unavailable") else held.get(key)

    override suspend fun put(key: String, bytes: ByteArray) {
        if (writesFail) throw java.io.IOException("store unavailable")
        held.put(key, bytes)
    }
}

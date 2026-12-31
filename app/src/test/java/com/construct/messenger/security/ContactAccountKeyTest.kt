package com.construct.messenger.security

import com.construct.messenger.data.local.CONTENT_TYPE_ACCOUNT_RESTORED
import com.construct.messenger.data.local.ChatRecord
import com.construct.messenger.data.local.ContactRecord
import com.construct.messenger.data.local.ContactStore
import com.construct.messenger.data.model.SecurityNotice
import com.construct.messenger.devicelink.AccountKeyListing
import com.construct.messenger.devicelink.AccountSignatures
import com.construct.messenger.devicelink.NamedAccountKey
import com.google.protobuf.ByteString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import shared.proto.core.v1.Crypto
import shared.proto.services.v1.KeyServiceOuterClass.AccountKeyMember
import shared.proto.services.v1.KeyServiceOuterClass.GetAccountKeyResponse
import uniffi.construct_core.AccountKeyUpload
import uniffi.construct_core.DeviceLinkEvidence
import uniffi.construct_core.OfferedAccountKey
import uniffi.construct_core.OwnAccountListing
import uniffi.construct_core.contactAccountCode
import uniffi.construct_core.generateMnemonic
import uniffi.construct_core.recoveryPublicKey

/**
 * A contact's account key on our side (vault todo 465). Real cores make, sign, replace and judge the
 * key; the server is a stand-in that may list what it likes. **Canon:** iOS `ContactAccountKeyTests`.
 */
class ContactAccountKeyTest {
    /** What the server lists for the contact; the core of its first device makes and replaces the key. */
    private class Account(vararg first: CoreTestDevice, val address: ByteArray? = null) {
        val devices = first.toMutableList()
        private val certificates = HashMap<String, ByteArray>()
        var key: OfferedAccountKey? = null
        private val signatures = HashMap<String, AccountSignatures>()
        var asked = 0
        var givesKey = true

        /** Held until it is completed, when there is one. */
        var gate: CompletableDeferred<Unit>? = null

        val bundles get() = devices.map { it.served(certificates[it.id]) }
        val listing get() = AccountKeyListing(bundles, key, signatures.toMap())
        private val own: OwnAccountListing get() = listing.own(PEER, address, pins = null)

        private fun take(upload: AccountKeyUpload, from: CoreTestDevice) {
            key = OfferedAccountKey(upload.generation, upload.publicKey, upload.root ?: key?.root)
            upload.devices.forEach { signatures[it.deviceId] = AccountSignatures(it.signature, signatures[it.deviceId]?.overAccount) }
            upload.membership?.let { signatures[from.id] = AccountSignatures(signatures[from.id]?.byAccount, it) }
        }

        /** The first device makes the key, or signs who has come since. */
        fun sign(phrase: String? = null) {
            val first = devices.first()
            first.core.accountKeyStep(own).upload?.let { take(it, first) }
            if (phrase == null) return
            // The key is the account's once the device has read it back.
            first.core.accountKeyStep(own)
            take(first.core.signAccountKeyWithPhrase(own, phrase)!!, first)
        }

        /** The person came back on [device] with nothing but the words. */
        fun restore(device: CoreTestDevice, phrase: String) {
            devices.clear()
            devices += device
            signatures.clear()
            take(device.core.replaceAccountKey(own, phrase, listOf(device.id)).upload, device)
        }

        /** A second device, vouched for by the first. */
        fun link(): CoreTestDevice = CoreTestDevice.create().also { new ->
            certificates[new.id] = devices.first().core.issueDeviceCertificate(
                PeerDeviceVetting.subjectKeys(new.served())!!, DeviceLinkEvidence.QrFingerprint(new.fingerprint),
            )
            devices += new
        }

        val named get() = key?.let { NamedAccountKey(it.generation, ByteString.copyFrom(it.publicKey, 0, 32)) }

        suspend fun answer(): GetAccountKeyResponse {
            asked++
            gate?.await()
            if (!givesKey) throw java.io.IOException("not given")
            val made = key ?: return GetAccountKeyResponse.getDefaultInstance()
            return GetAccountKeyResponse.newBuilder().apply {
                key = Crypto.AccountKey.newBuilder().apply {
                    generation = made.generation.toInt()
                    publicKey = ByteString.copyFrom(made.publicKey)
                    made.root?.let {
                        root = Crypto.AccountKeyRoot.newBuilder()
                            .setRecoveryPublic(ByteString.copyFrom(it.recoveryPublic))
                            .setSignature(ByteString.copyFrom(it.signature)).build()
                    }
                }.build()
                signatures.forEach { (id, said) ->
                    addDevices(
                        AccountKeyMember.newBuilder().setDeviceId(id).apply {
                            said.byAccount?.let { signedByAccount = ByteString.copyFrom(it) }
                            said.overAccount?.let { signsAccount = ByteString.copyFrom(it) }
                        },
                    )
                }
            }.build()
        }

        val numbers get() = contactAccountCode(PEER, key!!)!!
    }

    /** One vetting for a test, over what the server lists now, and every warning it stored. */
    private class Bench(val base: ContactVettingBench) {
        val raised = mutableListOf<SecurityNotice>()
        private val recording = object : ContactStore by base.contacts {
            override suspend fun setSecurityNotice(id: String, notice: Int) {
                base.contacts.setSecurityNotice(id, notice)
                if (notice != SecurityNotice.NONE.code) raised += SecurityNotice.of(notice)
            }
        }
        private lateinit var serving: Account
        val vetting = base.vetting(store = recording, keys = { serving.answer() })

        suspend fun forgetWhatIsKnown() = base.blobs.withPrefix("").keys.forEach { base.blobs.remove(it) }

        suspend fun begin(account: Account, named: NamedAccountKey? = account.named, active: List<String> = account.devices.map { it.id }) =
            base.begin(account.bundles, active, named, vetting.also { serving = account })

        suspend fun see(account: Account, named: NamedAccountKey? = account.named) = begin(account, named)?.join()

        suspend fun check(account: Account, code: String = account.numbers) = vetting.check(PEER, account.listing, code)

        fun notice() = base.notice()
        fun forgetContact() = base.contacts.rows.remove(PEER)
        fun addContact() { base.contacts.rows[PEER] = ContactRecord(id = PEER, isContact = true) }

        suspend fun openChat(): String {
            base.chats.insert(ChatRecord("chat", PEER))
            return "chat"
        }

        /**
         * The contact with a key we took, and the same account as a server that lies lists it: a
         * device of its own and a key that device made.
         */
        suspend fun knownAndFalse(): Pair<Account, Account> {
            val real = Account(CoreTestDevice.create()).apply { sign() }
            see(real)
            assertEquals(emptyList<SecurityNotice>(), raised)
            return real to Account(CoreTestDevice.create()).apply { sign() }
        }

        /** A contact whose address we hold and whose phrase signed their key. */
        suspend fun withPhrase(phrase: String): Account {
            val address = address(phrase)
            base.contacts.setAccountAddress(PEER, address)
            return Account(CoreTestDevice.create(), address = address).apply { sign(phrase) }
        }
    }

    private fun bench(body: suspend Bench.() -> Unit) = runTest { Bench(ContactVettingBench(this)).body() }

    // ── One alarm ───────────────────────────────────────────────────────────

    /** Mutations: the device's alarm wins; the key is not handed to the core; what is known is not kept. */
    @Test
    fun `a false key raises one alarm, about the key`() = bench {
        val (_, rogue) = knownAndFalse()
        see(rogue)
        see(rogue)
        assertEquals(listOf(SecurityNotice.ACCOUNT_KEY_REPLACED), raised)
        assertEquals(SecurityNotice.ACCOUNT_KEY_REPLACED, notice())
    }

    /** Signed by the key, linked by the first. */
    @Test
    fun `an honest new device raises nothing`() = bench {
        val account = Account(CoreTestDevice.create()).apply { sign() }
        see(account)
        account.link()
        account.sign()
        see(account)
        assertEquals(emptyList<SecurityNotice>(), raised)
        assertEquals(account.devices.map { it.id }.toSet(), base.registry.trusted(PEER)!!.toSet())
    }

    /**
     * Nobody to warn yet: it is said once there is. A device, not a key: a refused key is looked at
     * each time anyway. Mutation: what is known is kept whether or not the alarm was shown.
     */
    @Test
    fun `an alarm with nobody to warn is owed`() = bench {
        val account = Account(CoreTestDevice.create())
        see(account)
        val trusted = base.registry.trusted(PEER)!!
        val rogue = CoreTestDevice.create()
        account.devices += rogue
        forgetContact()
        vetting.vet(PEER, account.bundles, named = null, trustedBefore = trusted).join()
        assertEquals(emptyList<SecurityNotice>(), raised)
        assertFalse(rogue.id in base.judged.judged)
        addContact()
        see(account)
        assertEquals(listOf(SecurityNotice.UNVOUCHED_DEVICE), raised)
    }

    /**
     * The core has warned about this key; the contact, deleted and added again, has lost the warning.
     * Mutations: the row is not looked at; a refused key settles the answer.
     */
    @Test
    fun `the warning comes back with the contact`() = bench {
        val (_, rogue) = knownAndFalse()
        see(rogue)
        forgetContact()
        addContact()
        assertEquals(SecurityNotice.NONE, notice())
        see(rogue)
        assertEquals(SecurityNotice.ACCOUNT_KEY_REPLACED, notice())
        SecurityNotices(base.contacts, com.construct.messenger.data.local.ChatPresence()).hideInChat(PEER)
        see(rogue)
        assertEquals("put away by the person, and nothing new since", SecurityNotice.ACCOUNT_KEY_HIDDEN, notice())
    }

    /**
     * A key nobody spoke for at first is taken once the phrase does, in the same run of the app.
     * Mutation: an unproven key settles the answer.
     */
    @Test
    fun `a key is looked at again until something speaks for it`() = bench {
        val phrase = generateMnemonic(12u)
        val address = address(phrase)
        base.contacts.setAccountAddress(PEER, address)
        val account = Account(CoreTestDevice.create(), address = address).apply { sign() }
        see(account)
        account.sign(phrase)
        see(account)
        assertEquals(2, account.asked)
        val rogue = Account(CoreTestDevice.create()).apply { sign() }
        see(rogue)
        assertEquals("the first key is held", listOf(SecurityNotice.ACCOUNT_KEY_REPLACED), raised)
    }

    // ── A key that is named and not given ───────────────────────────────────

    /** Mutations: judged at once without it; never judged without it; the mark is not cleared. */
    @Test
    fun `a server that withholds the key puts the verdict off once`() = bench {
        val (real, rogue) = knownAndFalse()
        rogue.givesKey = false
        see(rogue)
        assertEquals("one lost answer", emptyList<SecurityNotice>(), raised)
        assertEquals(2, rogue.asked)
        see(rogue)
        assertEquals(listOf(SecurityNotice.UNVOUCHED_DEVICE), raised)

        assertTrue(base.trust.keyIsOwed(PEER))
        real.link()
        real.sign()
        see(real)
        assertFalse(base.trust.keyIsOwed(PEER))
    }

    /** A key of another generation than the devices were listed under is not theirs to be read with. Mutation: the generation is not compared. */
    @Test
    fun `a key of another moment is not judged`() = bench {
        val (real, _) = knownAndFalse()
        see(real, NamedAccountKey(2u, ByteString.copyFrom(ByteArray(32) { 1 })))
        assertTrue(base.trust.keyIsOwed(PEER))
    }

    /**
     * Kilobytes a device: not asked for again while nothing has changed, and asked for once
     * something has, or what was known is gone. Mutations: never settled; the devices, or what is
     * known, left out of the comparison.
     */
    @Test
    fun `the key is read once for the same answer`() = bench {
        val account = Account(CoreTestDevice.create()).apply { sign() }
        see(account)
        see(account)
        assertEquals(1, account.asked)

        account.link()
        see(account)
        assertEquals(2, account.asked)

        forgetWhatIsKnown()
        see(account)
        assertEquals(3, account.asked)

        // The numbers were compared since: what is known is not what that verdict left.
        check(account)
        see(account)
        assertEquals(4, account.asked)
    }

    /**
     * Two answers at once, both read while nothing was trusted. The later verdict is not a second
     * first meeting: a server would hold back the key of one to have its own device accepted.
     * Mutation: only what was trusted when the answer came is trusted.
     */
    @Test
    fun `an answer held back is not a second first meeting`() = runTest {
        with(Bench(ContactVettingBench(this))) {
            val honest = Account(CoreTestDevice.create())
            val held = Account(honest.devices.single(), CoreTestDevice.create())
            held.key = OfferedAccountKey(1u, ByteArray(1984) { 3 }, root = null)
            held.gate = CompletableDeferred()
            val late = begin(held)
            runCurrent()
            assertEquals("it is asking for the key", 1, held.asked)
            see(honest)
            assertEquals(listOf(honest.devices.single().id), base.registry.trusted(PEER))
            held.gate!!.complete(Unit)
            late?.join()
            assertEquals(listOf(SecurityNotice.UNVOUCHED_DEVICE), raised)
        }
    }

    /** Our own account is not a contact. Mutation: no such question. */
    @Test
    fun `our own account is not judged`() = bench {
        val account = Account(CoreTestDevice.create()).apply { sign() }
        base.ourAccount = PEER.uppercase()
        see(account)
        assertEquals(0, account.asked)
        assertEquals(emptySet<String>(), base.judged.judged)
    }

    // ── Restored by the words ───────────────────────────────────────────────

    /**
     * A calm row in the chat, once, and no alarm; a warning about the key goes. Mutations: no row;
     * the warning stays; the chat list says nothing.
     */
    @Test
    fun `an account restored by its phrase is a calm line`() = bench {
        val phrase = generateMnemonic(12u)
        val chat = openChat()
        val account = withPhrase(phrase)
        see(account)
        val rogue = Account(CoreTestDevice.create()).apply { sign() }
        see(rogue)
        assertEquals(SecurityNotice.ACCOUNT_KEY_REPLACED, notice())

        account.restore(CoreTestDevice.create(), phrase)
        see(account)
        assertEquals("the false key's, and none for the restored account", listOf(SecurityNotice.ACCOUNT_KEY_REPLACED), raised)
        assertEquals(SecurityNotice.NONE, notice())
        assertEquals(listOf(account.devices.single().id), base.registry.trusted(PEER))

        val row = base.messages.rows.values.single()
        assertEquals(AccountRestoredRow.messageId(PEER, account.key!!.publicKey), row.id)
        assertEquals(PEER, AccountRestoredRow.accountOf(row.id))
        assertEquals(CONTENT_TYPE_ACCOUNT_RESTORED, row.contentType)
        assertFalse(row.isSentByMe)
        assertEquals("", row.text)
        assertEquals(chat, row.chatId)
        assertEquals("restored $PEER", base.chats.rows.getValue(chat).lastMessageText)
        assertEquals(0, base.chats.rows.getValue(chat).unreadCount)
        assertFalse("once for a key", base.restoredRow.write(PEER, account.key!!.publicKey))
    }

    /** The restored account's line does not hide a device its key does not speak for. Mutation: the line is written after the alarm is raised. */
    @Test
    fun `a device beside a restored account is still an alarm`() = bench {
        val phrase = generateMnemonic(12u)
        val account = withPhrase(phrase)
        see(account)
        see(Account(CoreTestDevice.create()).apply { sign() })
        assertEquals(SecurityNotice.ACCOUNT_KEY_REPLACED, notice())

        account.restore(CoreTestDevice.create(), phrase)
        account.devices += CoreTestDevice.create()
        see(account)
        assertEquals(SecurityNotice.UNVOUCHED_DEVICE, notice())
    }

    /** With no chat there is nowhere to say it, and none is opened for it. */
    @Test
    fun `no chat is opened for the line`() = bench {
        assertFalse(base.restoredRow.write(PEER, byteArrayOf(1)))
        assertTrue(base.chats.rows.isEmpty())
        assertTrue(base.messages.rows.isEmpty())
    }

    @Test
    fun `no other row is about a restored account`() {
        assertNull(AccountRestoredRow.accountOf("call-1"))
        assertNull(AccountRestoredRow.accountOf("restored-"))
        assertNotNull(AccountRestoredRow.accountOf("restored-a-b"))
    }

    // ── The numbers are compared ────────────────────────────────────────────

    /** Mutations: the notice stays; the key is not kept; the listing is not judged again. */
    @Test
    fun `compared numbers take the new key`() = bench {
        val (real, changed) = knownAndFalse()
        see(changed)
        assertFalse(check(changed))
        assertEquals(SecurityNotice.NONE, notice())
        see(changed)
        assertEquals("it is theirs now", listOf(SecurityNotice.ACCOUNT_KEY_REPLACED), raised)
        see(real)
        assertEquals("and the old one is not", List(2) { SecurityNotice.ACCOUNT_KEY_REPLACED }, raised)
    }

    /** Mutation: whatever the devices are, the warning goes. */
    @Test
    fun `a device the checked key does not speak for stays a warning`() = bench {
        val (_, changed) = knownAndFalse()
        changed.devices += CoreTestDevice.create()
        see(changed)
        assertTrue(check(changed))
        assertEquals(SecurityNotice.UNVOUCHED_DEVICE, notice())
    }

    @Test
    fun `other numbers take nothing`() = bench {
        val (real, changed) = knownAndFalse()
        see(changed)
        assertTrue("another key's numbers", runCatching { check(changed, real.numbers) }.isFailure)
        assertEquals(SecurityNotice.ACCOUNT_KEY_REPLACED, notice())
        see(real)
        assertEquals("the old key is still theirs", listOf(SecurityNotice.ACCOUNT_KEY_REPLACED), raised)
    }

    /** Nothing is taken on what cannot be read. Mutation: a failed read is an empty list. */
    @Test
    fun `numbers are not taken while the trusted devices cannot be read`() = bench {
        val (_, changed) = knownAndFalse()
        base.judged.failing = true
        assertTrue(runCatching { check(changed) }.isFailure)
        base.judged.failing = false
        see(changed)
        assertEquals(listOf(SecurityNotice.ACCOUNT_KEY_REPLACED), raised)
    }

    private companion object {
        const val PEER = CoreTestDevice.ACCOUNT

        fun address(phrase: String) = recoveryPublicKey(phrase).copyOf(32)
    }
}

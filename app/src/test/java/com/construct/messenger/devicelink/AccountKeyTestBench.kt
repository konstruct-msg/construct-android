package com.construct.messenger.devicelink

import com.construct.messenger.security.CoreTestDevice
import com.construct.messenger.security.PeerDeviceVetting
import com.construct.messenger.service.SessionManager.PeerBundle
import io.grpc.Status
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertTrue
import uniffi.construct_core.AccountKeyStanding
import uniffi.construct_core.AccountKeyUpload
import uniffi.construct_core.DeviceLinkEvidence
import uniffi.construct_core.OfferedAccountKey
import uniffi.construct_core.OwnAccountListing

/** Keeps what the real server keeps for an account's key, and refuses what it refuses. */
internal class AccountKeyTestServer {
    val bundles = mutableListOf<PeerBundle>()
    var key: OfferedAccountKey? = null
    val signatures = HashMap<String, AccountSignatures>()
    val uploads = mutableListOf<Pair<String, AccountKeyUpload>>()

    /** Runs once, before the next upload is looked at. */
    var meanwhile: (suspend () -> Unit)? = null

    fun listing() = AccountKeyListing(bundles.toList(), key, signatures.toMap())

    suspend fun publish(upload: AccountKeyUpload, from: String) {
        meanwhile?.let { meanwhile = null; it() }
        val held = key
        if (held != null && !held.publicKey.contentEquals(upload.publicKey)) throw Status.ALREADY_EXISTS.asException()
        uploads += from to upload
        key = OfferedAccountKey(upload.generation, upload.publicKey, upload.root ?: held?.root)
        upload.devices.forEach { signatures[it.deviceId] = AccountSignatures(it.signature, signatures[it.deviceId]?.overAccount) }
        upload.membership?.let { signatures[from] = AccountSignatures(signatures[from]?.byAccount, it) }
    }
}

/** Devices of one account with real cores, the letters between them, and the server they share. */
internal class AccountKeyTestBench(private val test: TestScope) {
    class Letter(val kind: AccountKeyService.Letter, val body: ByteArray, val from: String, val to: String)

    val server = AccountKeyTestServer()
    val phones = HashMap<String, Phone>()
    val post = ArrayDeque<Letter>()

    inner class Phone(val device: CoreTestDevice, scope: CoroutineScope) : AccountKeyService.Dependencies {
        val id get() = device.id
        var address: ByteArray? = null
        var pins: ByteArray? = null
        var signedIn: String? = ACCOUNT
        var letterboxWorks = true
        val service = AccountKeyService(this, scope)
        val state get() = service.state.value
        val standing: AccountKeyStanding? get() = state?.standing

        suspend fun refresh() = service.refresh().join()

        override fun currentAccount() = signedIn
        override suspend fun fetch(accountId: String) = server.listing()
        override fun step(account: OwnAccountListing) = device.core.accountKeyStep(account)
        override fun take(account: OwnAccountListing, fromDeviceId: String, body: ByteArray) =
            device.core.takeAccountKey(account, fromDeviceId, body)
        override fun answer(account: OwnAccountListing, toDeviceId: String, request: ByteArray) =
            device.core.answerAccountKeyRequest(account, toDeviceId, request)
        override fun sign(account: OwnAccountListing, phrase: String) = device.core.signAccountKeyWithPhrase(account, phrase)
        override suspend fun publish(upload: AccountKeyUpload) = server.publish(upload, id)
        override suspend fun send(letter: AccountKeyService.Letter, body: ByteArray, devices: Set<String>): Boolean {
            if (!letterboxWorks) return false
            devices.sorted().forEach { post += Letter(letter, body, id, it) }
            return true
        }
        override fun address() = address
        override fun rememberAddress(address: ByteArray) { this.address = address }
        override suspend fun pins() = pins
    }

    /** A device the server lists; [linkedBy] vouches for it, and [knows] are those a code named to it. */
    fun add(linkedBy: Phone? = null, knows: List<Phone> = emptyList()): Phone {
        val device = CoreTestDevice.create()
        server.bundles += device.served(linkedBy?.vouchFor(device))
        return Phone(device, test.backgroundScope).also { phone ->
            phone.pins = if (knows.isEmpty()) null else knows.fold(ByteArray(0)) { all, one -> all + one.device.fingerprint }
            phones[device.id] = phone
        }
    }

    fun Phone.vouchFor(other: CoreTestDevice): ByteArray =
        device.core.issueDeviceCertificate(
            PeerDeviceVetting.subjectKeys(other.served())!!, DeviceLinkEvidence.QrFingerprint(other.fingerprint),
        )

    /** Hands every letter over (`runCurrent`: `advanceUntilIdle` leaves the background scope alone), those written meanwhile too. Fails when they do not end. */
    fun deliver(limit: Int = 10): List<Letter> {
        val delivered = mutableListOf<Letter>()
        while (post.isNotEmpty()) {
            assertTrue("the devices keep writing to each other", delivered.size < limit)
            val letter = post.removeFirst()
            delivered += letter
            val to = phones[letter.to]?.service ?: continue
            when (letter.kind) {
                AccountKeyService.Letter.KEY -> to.receiveKey(letter.body, letter.from, ACCOUNT)
                AccountKeyService.Letter.REQUEST -> to.receiveRequest(letter.body, letter.from, ACCOUNT)
            }
            test.runCurrent()
        }
        return delivered
    }

    companion object {
        const val ACCOUNT = CoreTestDevice.ACCOUNT
    }
}

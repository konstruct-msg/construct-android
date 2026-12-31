package com.construct.messenger.devicelink

import com.construct.messenger.crypto.AccountKeyCrypto
import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.local.HistoryPinStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.domain.usecase.SendMessageUseCase
import com.construct.messenger.service.SessionManager
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.grpc.Status
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import shared.proto.services.v1.AuthServiceOuterClass.PublishAccountKeyRequest
import shared.proto.services.v1.KeyServiceOuterClass.GetAccountKeyRequest
import uniffi.construct_core.AccountKeyStanding
import uniffi.construct_core.AccountKeyStep
import uniffi.construct_core.AccountKeyTaken
import uniffi.construct_core.AccountKeyUpload
import uniffi.construct_core.OwnAccountListing

/** The two letters devices of one account write to each other about its key. */
interface AccountKeyMail {
    /** A device of ours handed the key over (content type 128). */
    fun receiveKey(body: ByteArray, fromDeviceId: String, accountId: String)

    /** A device of ours asks for it (129). */
    fun receiveRequest(body: ByteArray, fromDeviceId: String, accountId: String)

    companion object {
        val NONE = object : AccountKeyMail {
            override fun receiveKey(body: ByteArray, fromDeviceId: String, accountId: String) = Unit
            override fun receiveRequest(body: ByteArray, fromDeviceId: String, accountId: String) = Unit
        }
    }
}

/** What the last listing said of the account's key, for the person to act on. */
data class AccountKeyState(
    val standing: AccountKeyStanding,
    /** Nothing says these are ours: their code is to be compared, or they are to be taken off. */
    val unknown: Set<String> = emptySet(),
    /** The app there is too old to hold the key. */
    val outdated: Set<String> = emptySet(),
) {
    /** The server names another key than the one held here, and nobody speaks for it. */
    val isDisputed: Boolean get() = standing == AccountKeyStanding.DISPUTED

    val needsPerson: Boolean get() = isDisputed || unknown.isNotEmpty()
}

/**
 * The account's one key, on every device of the account: made, published, asked for, handed over.
 * `decisions/the-account-key-is-made-passed-and-replaced.md`. **Canon:** iOS `AccountKeyService`.
 *
 * The core decides everything from what the server lists now; this class fetches the listing, asks
 * the core, and carries out its answer. A step that was lost is made again from the next listing, so
 * nothing here is kept between launches and nothing is retried by a timer.
 *
 * [scope] runs one thing at a time: every field below is touched on it alone.
 */
@Singleton
class AccountKeyService internal constructor(
    private val d: Dependencies,
    private val scope: CoroutineScope,
) : AccountKeyMail {

    interface Dependencies {
        fun currentAccount(): String?
        suspend fun fetch(accountId: String): AccountKeyListing
        fun step(account: OwnAccountListing): AccountKeyStep
        fun take(account: OwnAccountListing, fromDeviceId: String, body: ByteArray): AccountKeyTaken
        fun answer(account: OwnAccountListing, toDeviceId: String, request: ByteArray): ByteArray?
        fun sign(account: OwnAccountListing, phrase: String): AccountKeyUpload?
        suspend fun publish(upload: AccountKeyUpload)

        /** True when every device named got it. */
        suspend fun send(letter: Letter, body: ByteArray, devices: Set<String>): Boolean
        fun address(): ByteArray?
        fun rememberAddress(address: ByteArray)
        suspend fun pins(): ByteArray?
    }

    enum class Letter { KEY, REQUEST }

    @Inject constructor(live: LiveAccountKeyDependencies) :
        this(live, CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1)))

    private val stateFlow = MutableStateFlow<AccountKeyState?>(null)

    /** Null until the first listing is read. */
    val state: StateFlow<AccountKeyState?> = stateFlow.asStateFlow()

    /**
     * The key as devices of ours handed it over, and their requests for it, by device. A request
     * stays until it is answered: a device just linked asks before this one has vouched for it.
     */
    private val handed = LinkedHashMap<String, ByteArray>()
    internal val requests = LinkedHashMap<String, ByteArray>()
    private var phrase: String? = null

    private var account: String? = null
    private var running: Job? = null
    private var wanted = false
    private var asks = false

    private class AccountLeft : Exception("the account was left meanwhile")

    // ── What starts it ──────────────────────────────────────────────────────

    /**
     * Read the listing and do what is left to do: at launch, once a device is known to be ours, and
     * when the person looks at the list. The job ends when nothing more is wanted.
     */
    fun refresh(): Job = start { asks = true }

    override fun receiveKey(body: ByteArray, fromDeviceId: String, accountId: String) {
        start {
            enter(accountId)
            handed[fromDeviceId] = body
        }
    }

    /**
     * Answered without asking anybody in turn: two devices that both have none would ask each other
     * for ever.
     */
    override fun receiveRequest(body: ByteArray, fromDeviceId: String, accountId: String) {
        start {
            enter(accountId)
            requests[fromDeviceId] = body
        }
    }

    /**
     * The twelve words are at hand: they sign the key, so that contacts who know our address take a
     * later one by them. Held for one pass and no longer; nobody is asked for the words for this.
     */
    fun sign(phrase: String): Job = start { this.phrase = phrase }

    // ── One pass at a time ──────────────────────────────────────────────────

    private fun enter(accountId: String) {
        if (account == accountId) return
        account = accountId
        stateFlow.value = null
        handed.clear()
        requests.clear()
    }

    /** Notes [what] is asked, and makes passes until nothing is; one that comes meanwhile waits for them. */
    private fun start(what: () -> Unit): Job = scope.launch {
        what()
        wanted = true
        running?.let { it.join(); return@launch }
        running = coroutineContext[Job]
        try {
            while (wanted) {
                wanted = false
                pass()
            }
        } finally {
            running = null
        }
    }

    private suspend fun pass() {
        val asking = asks
        val words = phrase
        asks = false
        phrase = null
        val current = d.currentAccount()?.takeIf { it.isNotEmpty() } ?: return
        enter(current)
        try {
            pass(current, asking, words)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "not settled", e)
        }
    }

    private suspend fun pass(accountId: String, asking: Boolean, words: String?) {
        var listing = takeHanded(list(accountId))
        var step = d.step(listing)
        var uploads = 0
        while (uploads < MAX_UPLOADS) {
            val upload = step.upload ?: break
            uploads++
            try {
                d.publish(upload)
            } catch (e: Exception) {
                if (!listingMovedOn(e)) throw e
                Log.i(TAG, "the account changed meanwhile — read again")
            }
            listing = list(accountId)
            step = d.step(listing)
        }
        stateFlow.value = AccountKeyState(step.standing, step.unknown.toSet(), step.outdated.toSet())
        Log.i(
            TAG,
            "${step.standing} generation=${listing.key?.generation ?: 0} devices=${listing.devices.size} " +
                "unknown=[${short(step.unknown)}] outdated=[${short(step.outdated)}] uploads=$uploads",
        )
        val request = step.request
        if (asking && request != null && step.ask.isNotEmpty()) {
            val sent = d.send(Letter.REQUEST, request, step.ask.toSet())
            Log.i(TAG, "asked [${short(step.ask)}] sent=$sent")
        }
        answerRequests(listing)
        if (words != null && step.standing == AccountKeyStanding.HELD) {
            d.sign(listing, words)?.let {
                d.publish(it)
                Log.i(TAG, "signed by the phrase")
            }
        }
    }

    private suspend fun list(accountId: String): OwnAccountListing {
        val listing = d.fetch(accountId)
        val pins = d.pins()
        // Left while the server was answering: the core that is up may be another account's by now.
        if (d.currentAccount() != accountId) throw AccountLeft()
        return listing.own(accountId, d.address(), pins)
    }

    private fun takeHanded(read: OwnAccountListing): OwnAccountListing {
        var listing = read
        for ((device, body) in handed.toMap()) {
            handed.remove(device)
            try {
                val taken = d.take(listing, device, body)
                Log.i(TAG, "taken from ${device.take(8)}…")
                val address = taken.address
                if (listing.address == null && address != null) {
                    d.rememberAddress(address)
                    listing = listing.copy(address = address)
                }
            } catch (e: Exception) {
                Log.e(TAG, "from ${device.take(8)}… not taken", e)
            }
        }
        return listing
    }

    private suspend fun answerRequests(listing: OwnAccountListing) {
        for ((device, request) in requests.toMap()) {
            if (listing.devices.none { it.device.deviceId == device }) {
                requests.remove(device)
                continue
            }
            try {
                val body = d.answer(listing, device, request)
                if (body == null) {
                    Log.i(TAG, "${device.take(8)}… asked, not answered yet")
                    continue
                }
                val sent = d.send(Letter.KEY, body, setOf(device))
                Log.i(TAG, "handed to ${device.take(8)}… sent=$sent")
                // One that came while this went out is another request.
                if (sent && requests[device] === request) requests.remove(device)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "${device.take(8)}… not answered", e)
            }
        }
    }

    private companion object {
        const val TAG = "AccountKey"

        /** A first key needs one upload, a device linked while it went out another. */
        const val MAX_UPLOADS = 4

        /**
         * Another device's key came first, or a device was taken off: what the server lists now says
         * what to do. Anything else is a failure, and the next pass starts over.
         */
        fun listingMovedOn(e: Exception): Boolean =
            Status.fromThrowable(e).code.let { it == Status.Code.ALREADY_EXISTS || it == Status.Code.FAILED_PRECONDITION }

        fun short(devices: List<String>): String = devices.joinToString(",") { it.take(8) }
    }
}

class LiveAccountKeyDependencies @Inject constructor(
    private val keystore: KeystoreManager,
    private val sessions: SessionManager,
    private val grpc: GrpcClient,
    private val crypto: AccountKeyCrypto,
    private val pins: HistoryPinStore,
    // Lazy: the send path reaches back into what receives.
    private val sendMessage: dagger.Lazy<SendMessageUseCase>,
) : AccountKeyService.Dependencies {
    override fun currentAccount(): String? = keystore.getUserId()

    override suspend fun fetch(accountId: String): AccountKeyListing = AccountKeyListing.fetch(
        bundles = { sessions.ownAccountBundles(accountId) },
        key = { grpc.sealedKey.getAccountKey(GetAccountKeyRequest.newBuilder().setUserId(accountId).build()) },
    )

    override fun step(account: OwnAccountListing) = crypto.step(account)
    override fun take(account: OwnAccountListing, fromDeviceId: String, body: ByteArray) = crypto.take(account, fromDeviceId, body)
    override fun answer(account: OwnAccountListing, toDeviceId: String, request: ByteArray) = crypto.answer(account, toDeviceId, request)
    override fun sign(account: OwnAccountListing, phrase: String) = crypto.sign(account, phrase)

    override suspend fun publish(upload: AccountKeyUpload) {
        grpc.device.publishAccountKey(PublishAccountKeyRequest.newBuilder().setUpload(upload.toWire()).build())
    }

    override suspend fun send(letter: AccountKeyService.Letter, body: ByteArray, devices: Set<String>): Boolean =
        sendMessage.get().sendAccountKeyLetter(letter, body, devices)

    override fun address(): ByteArray? = keystore.getOwnAccountAddress()
    override fun rememberAddress(address: ByteArray) = keystore.saveOwnAccountAddress(address)
    override suspend fun pins(): ByteArray? = pins.current()
}

@Module
@InstallIn(SingletonComponent::class)
abstract class AccountKeyModule {
    @Binds
    abstract fun bindMail(service: AccountKeyService): AccountKeyMail
}

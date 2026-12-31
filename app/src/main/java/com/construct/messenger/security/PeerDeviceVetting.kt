package com.construct.messenger.security

import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.local.ContactStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.PeerAccountTrustStore
import com.construct.messenger.data.local.PeerDeviceRegistry
import com.construct.messenger.data.model.SecurityNotice
import com.construct.messenger.devicelink.AccountKeyListing
import com.construct.messenger.devicelink.NamedAccountKey
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.invite.AccountAddress
import com.construct.messenger.service.SessionManager.PeerBundle
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import shared.proto.services.v1.KeyServiceOuterClass.GetAccountKeyRequest
import shared.proto.services.v1.KeyServiceOuterClass.GetAccountKeyResponse
import uniffi.construct_core.AccountKeyVerdict
import uniffi.construct_core.ContactAccountListing
import uniffi.construct_core.ContactAlarm
import uniffi.construct_core.ContactJudgement
import uniffi.construct_core.DeviceCertKeys
import uniffi.construct_core.OfferedPeerDevice
import uniffi.construct_core.PeerDeviceVerdict
import uniffi.construct_core.takeCheckedContactKey

/** Reads the key of a contact's account and what it and its devices say of each other. */
fun interface ContactKeySource {
    suspend fun accountKey(accountId: String): GetAccountKeyResponse
}

/** Without a token: one would name who is about to write to whom (BF-1), as with the bundles. */
class SealedContactKeySource @Inject constructor(private val grpc: GrpcClient) : ContactKeySource {
    override suspend fun accountKey(accountId: String): GetAccountKeyResponse =
        grpc.sealedKey.getAccountKey(GetAccountKeyRequest.newBuilder().setUserId(accountId).build())
}

/**
 * Is a contact's account key theirs, and does it, or a device we already trust, speak for every
 * device of the account? `decisions/devices-of-an-account-sign-each-other.md`,
 * `decisions/the-account-key-is-made-passed-and-replaced.md`.
 *
 * The verdict is the core's (`judgeContactAccount`), the same on every client, so this only brings
 * it what the server lists and what was known, and shows what comes back. Only the alarm: a device
 * nobody speaks for still receives copies (owner, 2026-10-23), and the conversation goes on.
 * **Canon:** iOS `PeerDeviceVetting`.
 */
@Singleton
class PeerDeviceVetting internal constructor(
    private val cryptoManager: CryptoManager,
    private val keystore: KeystoreManager,
    private val contacts: ContactStore,
    private val notices: SecurityNotices,
    private val registry: PeerDeviceRegistry,
    private val trust: PeerAccountTrustStore,
    private val keys: ContactKeySource,
    private val restoredRow: AccountRestoredRow,
    private val scope: CoroutineScope,
) {
    @Inject
    constructor(
        cryptoManager: CryptoManager,
        keystore: KeystoreManager,
        contacts: ContactStore,
        notices: SecurityNotices,
        registry: PeerDeviceRegistry,
        trust: PeerAccountTrustStore,
        keys: ContactKeySource,
        restoredRow: AccountRestoredRow,
    ) : this(
        cryptoManager, keystore, contacts, notices, registry, trust, keys, restoredRow,
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
    )

    /**
     * Verdicts one at a time: each reads what the last one kept, and one begun before the person
     * compared the numbers must not write over that.
     */
    private val turn = Mutex()

    /** What the server offered at a verdict that left nothing owed, and what it left known. */
    private class Settled(val offer: String, val known: ByteArray)

    private val settledOffers = ConcurrentHashMap<String, Settled>()

    /**
     * Judge a full answer for [accountId], which names [named] as its key, against the devices
     * trusted **before** it was recorded — after, every device it names is in the registry.
     *
     * Only a full answer: one narrowed to some device ids may leave out the device that signed the
     * others. Only a contact's: our own account is never the subject of a warning.
     *
     * Beside the caller, which is often a message on its way: the account's key is one more request.
     */
    fun vet(accountId: String, bundles: List<PeerBundle>, named: NamedAccountKey?, trustedBefore: List<String>): Job =
        scope.launch {
            try {
                if (!isOurs(accountId)) look(accountId, bundles, named, trustedBefore)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "PEER_ACCOUNT_TRUST_FAIL for ${short(accountId)}, not judged: ${e.message}", e)
            }
        }

    private fun isOurs(accountId: String) = accountId.equals(keystore.getUserId(), ignoreCase = true)

    private suspend fun look(accountId: String, bundles: List<PeerBundle>, named: NamedAccountKey?, trustedBefore: List<String>) {
        val offered = offered(bundles)
        if (offered.isEmpty()) return
        val offer = offerDigest(named, offered)
        var answer = GetAccountKeyResponse.getDefaultInstance()
        if (named != null) {
            // Asked for only when there is something in it to learn: it is kilobytes a device.
            if (isSettled(accountId, offer)) return
            val given = accountKey(accountId, named)
            when {
                given != null -> {
                    answer = given
                    trust.setKeyOwed(accountId, false)
                }
                // Without the key an honest recovery reads as a stranger's device, so one lost
                // answer judges nothing. The next one judges without it.
                !trust.keyIsOwed(accountId) -> {
                    trust.setKeyOwed(accountId, true)
                    Log.i(TAG, "account_key of ${short(accountId)} was named and not given — judged on the next answer")
                    return
                }
                else -> Log.e(TAG, "account_key of ${short(accountId)} is still not given — judged without it")
            }
        }
        val listing = AccountKeyListing(bundles, answer)
        turn.withLock {
            val known = judge(accountId, listing, trustedBefore) ?: return
            if (named == null || listing.key != null) settledOffers[accountId] = Settled(offer, known)
        }
    }

    /** Nothing changed since the verdict: the same offer, and what is known still what it left. */
    private suspend fun isSettled(accountId: String, offer: String): Boolean {
        val was = settledOffers[accountId] ?: return false
        return was.offer == offer && was.known.contentEquals(trust.known(accountId))
    }

    /**
     * The key [named] beside the devices, or null when it does not come: a key replaced in between
     * took devices off with it, and is not judged with the old list.
     */
    private suspend fun accountKey(accountId: String, named: NamedAccountKey): GetAccountKeyResponse? {
        repeat(READS) {
            try {
                val answer = keys.accountKey(accountId)
                if (answer.hasKey() && answer.key.generation.toUInt() == named.generation) return answer
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i(TAG, "account_key of ${short(accountId)} not read: ${e.message}")
            }
        }
        return null
    }

    /** Judge, show, keep, in that order; what is known now, or null when something is owed. */
    private suspend fun judge(accountId: String, listing: AccountKeyListing, trustedBefore: List<String>): ByteArray? {
        val devices = listing.judgedDevices
        val deviceIds = devices.map { it.device.deviceId }
        // An answer judged while this one waited may have settled a device. Without it a first
        // meeting would be had twice, and the second would take whatever came with it.
        val trustedNow = registry.trusted(accountId) ?: return null
        // Core down: no verdict and no mark, so these devices are judged on a later answer.
        val judgement = cryptoManager.judgeContactAccount(
            ContactAccountListing(
                accountId = accountId, address = address(accountId), key = listing.key, devices = devices,
                trustedDeviceIds = (trustedBefore + trustedNow).distinct().sorted(), known = trust.known(accountId),
            ),
        ) ?: return null
        log(accountId, judgement, deviceIds)

        // First: it takes back a warning about the key, and one about a device may follow.
        val key = listing.key
        if (judgement.key == AccountKeyVerdict.Restored && key != null) restored(accountId, key.publicKey)
        val shown = show(accountId, judgement) && keep(accountId, judgement.known)
        val settled = settled(deviceIds, judgement.devices, alarmsShown = shown)
        registry.markJudged(settled)
        // A key nobody spoke for may get its word later, under the same name; a refused one is
        // looked at each time, for its warning to stand.
        val nothingOwed = shown && settled.size == deviceIds.size &&
            judgement.key != AccountKeyVerdict.Unproven && judgement.key != AccountKeyVerdict.Replaced
        return judgement.known.takeIf { nothingOwed }
    }

    private suspend fun restored(accountId: String, publicKey: ByteArray) = quietly("the restored account of ${short(accountId)} not said") {
        notices.accountKeySettled(accountId, deviceUnvouched = false, onlyKeyNotice = true)
        restoredRow.write(accountId, publicKey)
    }

    /** Whether nothing is left to be said: false when there is nobody to warn yet, or the warning was not stored. */
    private suspend fun show(accountId: String, judgement: ContactJudgement): Boolean {
        val standing = contacts.get(accountId)?.let { SecurityNotice.of(it.securityNotice) }
        val notice = notice(judgement, standing) ?: return true
        return quietly("the warning about ${short(accountId)} not raised") { notices.raise(accountId, notice) } == true
    }

    /**
     * Warned again rather than never: the record is what says a device was warned about, and
     * without it the mark that follows would make that device a trusted one.
     */
    private suspend fun keep(accountId: String, known: ByteArray): Boolean =
        quietly("what is known of ${short(accountId)} not kept") { trust.keep(accountId, known); true } == true

    private suspend fun <T> quietly(what: String, body: suspend () -> T): T? = try {
        body()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "$what: ${e.message}", e)
        null
    }

    private suspend fun address(accountId: String): ByteArray? =
        contacts.get(accountId)?.accountAddress?.takeIf { it.size == AccountAddress.LENGTH }

    // ── The numbers were compared ───────────────────────────────────────────

    /**
     * The person compared [code], the numbers of [listing]'s key, with what the contact reads off
     * their own screen. The key is the contact's from now on, and only the devices it speaks for
     * are. Returns whether one is left that it does not speak for; throws when nothing was taken.
     */
    suspend fun check(accountId: String, listing: AccountKeyListing, code: String): Boolean = turn.withLock {
        val key = checkNotNull(listing.key) { "no key was compared" }
        val trusted = checkNotNull(registry.trusted(accountId)) { "the trusted devices cannot be read" }
        val devices = listing.judgedDevices
        val checked = takeCheckedContactKey(trust.known(accountId), accountId, key, code)
        val judgement = checkNotNull(
            cryptoManager.judgeContactAccount(
                ContactAccountListing(
                    accountId = accountId, address = address(accountId), key = key, devices = devices,
                    trustedDeviceIds = trusted, known = checked,
                ),
            ),
        ) { "the core is not up" }
        trust.keep(accountId, judgement.known)
        registry.markJudged(settled(devices.map { it.device.deviceId }, judgement.devices, alarmsShown = true))
        val left = PeerDeviceVerdict.Unvouched in judgement.devices
        Log.i(TAG, "account_key of ${short(accountId)} checked by its numbers, device left out: $left")
        notices.accountKeySettled(accountId, deviceUnvouched = left)
        left
    }

    private fun log(accountId: String, judgement: ContactJudgement, deviceIds: List<String>) {
        val account = short(accountId)
        deviceIds.zip(judgement.devices).forEach { (deviceId, verdict) ->
            when (verdict) {
                PeerDeviceVerdict.KeyChanged -> Log.e(TAG, "device=${short(deviceId)} of $account presents another hybrid key")
                PeerDeviceVerdict.Invalid -> Log.e(TAG, "device=${short(deviceId)} of $account bundle does not hold together")
                PeerDeviceVerdict.Unvouched -> Log.e(TAG, "UNVOUCHED ${short(deviceId)} of $account")
                else -> Unit
            }
        }
        when (val key = judgement.key) {
            null, AccountKeyVerdict.Held -> Unit
            AccountKeyVerdict.Replaced -> Log.e(TAG, "account_key REPLACED of $account, not taken")
            AccountKeyVerdict.Malformed, AccountKeyVerdict.Outdated, AccountKeyVerdict.Unproven ->
                Log.e(TAG, "account_key of $account not taken: ${key.javaClass.simpleName}")
            else -> Log.i(TAG, "account_key of $account taken: ${key.javaClass.simpleName}")
        }
    }

    companion object {
        private const val TAG = "PeerDeviceVetting"
        private const val READS = 2

        private fun short(id: String) = id.take(8) + "…"

        /**
         * The devices of an answer the core should judge: those whose bundle carries the hybrid
         * key and its binding. A device without them cannot open a session with anyone (the core
         * requires PQ), so it can receive nothing yet. It stays unjudged, and the answer that
         * brings its keys judges it.
         */
        fun offered(bundles: List<PeerBundle>): List<OfferedPeerDevice> = bundles.mapNotNull { entry ->
            subjectKeys(entry)?.let { OfferedPeerDevice(entry.deviceId, it, entry.deviceCertificate) }
        }

        fun subjectKeys(entry: PeerBundle): DeviceCertKeys? {
            val b = entry.bundle
            val hybrid = b.hybridIdentityKey?.takeIf { it.isNotEmpty() } ?: return null
            val binding = b.hybridIdentitySignature?.takeIf { it.isNotEmpty() } ?: return null
            return DeviceCertKeys(b.identityPublic, b.verifyingKey, hybrid, binding)
        }

        /**
         * The devices this round of verdicts settles. `KeyChanged` and `Invalid` settle nothing, and
         * an alarm nobody could raise is owed: the contact's row may not exist yet.
         */
        fun settled(deviceIds: List<String>, verdicts: List<PeerDeviceVerdict>, alarmsShown: Boolean): List<String> =
            deviceIds.zip(verdicts).filter { (_, verdict) ->
                when (verdict) {
                    PeerDeviceVerdict.Pinned, PeerDeviceVerdict.FirstOfAccount, is PeerDeviceVerdict.Vouched -> true
                    PeerDeviceVerdict.Unvouched -> alarmsShown
                    PeerDeviceVerdict.KeyChanged, PeerDeviceVerdict.Invalid -> false
                }
            }.map { it.first }

        /**
         * The one warning for all the alarms of an answer. The devices a false key brings with it
         * are part of its story, and comparing the numbers judges them again ([check]).
         *
         * [standing]: what the contact's row says now, null without one. The core warns once about
         * a refused key, and the warning can be gone with the contact, deleted and added again,
         * while the key is still refused.
         */
        fun notice(judgement: ContactJudgement, standing: SecurityNotice?): SecurityNotice? {
            val isLost = judgement.key == AccountKeyVerdict.Replaced && standing?.isAboutAccountKey == false
            return when {
                isLost || ContactAlarm.AccountKey in judgement.alarms -> SecurityNotice.ACCOUNT_KEY_REPLACED
                judgement.alarms.isEmpty() -> null
                else -> SecurityNotice.UNVOUCHED_DEVICE
            }
        }

        /** What tells an answer already judged from a new one. The core's types compare byte arrays by reference. */
        fun offerDigest(named: NamedAccountKey?, offered: List<OfferedPeerDevice>): String {
            val digest = MessageDigest.getInstance("SHA-256")
            fun add(bytes: ByteArray?) {
                digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes?.size ?: -1).array())
                bytes?.let(digest::update)
            }
            add(named?.generation?.toString()?.toByteArray())
            add(named?.fingerprint?.toByteArray())
            offered.forEach { device ->
                add(device.deviceId.toByteArray())
                add(device.keys.identityPublic)
                add(device.keys.verifyingKey)
                add(device.keys.hybridPublic)
                add(device.keys.hybridBinding)
                add(device.certificate)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

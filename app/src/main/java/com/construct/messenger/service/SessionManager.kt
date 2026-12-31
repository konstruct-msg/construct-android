package com.construct.messenger.service

import com.construct.messenger.diagnostics.Log
import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.local.ContactStore
import com.construct.messenger.data.local.PeerDeviceRegistry
import com.construct.messenger.devicelink.AccountBundles
import com.construct.messenger.devicelink.NamedAccountKey
import com.construct.messenger.security.PeerDeviceVetting
import com.construct.messenger.data.model.IdentityIds
import shared.proto.core.v1.Crypto.CryptoSuite
import shared.proto.services.v1.KeyServiceOuterClass.GetIdentityKeyRequest
import shared.proto.services.v1.KeyServiceOuterClass.GetPreKeyBundleRequest
import shared.proto.services.v1.KeyServiceOuterClass.GetPreKeyBundlesRequest
import shared.proto.services.v1.KeyServiceOuterClass.PreKeyBundle
import uniffi.construct_core.BinaryKeyBundle
import uniffi.construct_core.SenderCertificate
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Orchestrates the Double-Ratchet session lifecycle: fetches pre-key bundles over gRPC
 * and hands them to [CryptoManager] to establish/advance sessions.
 *
 * **Canon:** `docs/IMPLEMENTATION_PLAN.md` → Phase 3.2 "Session Lifecycle".
 * States: NONE -> INITIALIZING -> ACTIVE -> HEALING -> NONE — healing (Phase 3.3) is not
 * implemented here yet.
 */
@Singleton
class SessionManager @Inject constructor(
    private val cryptoManager: CryptoManager,
    private val grpcClient: GrpcClient,
    private val contacts: ContactStore,
    private val peerDeviceRegistry: PeerDeviceRegistry,
    private val contactKt: com.construct.messenger.security.ContactKt,
    private val vetting: PeerDeviceVetting,
    private val atRisk: com.construct.messenger.data.local.AtRiskSessionStore,
    /** Where an open is asked for: the core's machine, through [CfeTimerBridge.needSession]. Lazy — the bridge answers opens with this class. */
    private val opens: dagger.Lazy<CfeTimerBridge>,
) {

    suspend fun hasSession(contactId: String): Boolean {
        val deviceId = peerDeviceRegistry.resolveDeviceId(contactId) ?: return false
        return cryptoManager.hasSession(deviceId)
    }

    data class SessionPeer(
        val accountId: String,
        val deviceId: String,
        val identityPublic: ByteArray,
    )

    /**
     * Ensure a live Double-Ratchet session exists with the device [contactId] pins.
     *
     * @return the peer's X25519 identity public key (needed for sealed sender).
     *   GetPreKeyBundle is destructive (consumes an OTPK) — never call it just
     *   to read the identity key when a session already exists.
     *
     * A device the registry does not know yet is learned first from the non-destructive answer
     * ([discoverPeerDevices]): an open is asked for by device, and a bundle fetched before the
     * device is known would spend a one-time prekey before the core could say «already opening».
     */
    suspend fun ensureSession(contactId: String): SessionPeer {
        val deviceId = peerDeviceRegistry.resolveDeviceId(contactId)
            ?: run {
                discoverPeerDevices(contactId)
                peerDeviceRegistry.resolveDeviceId(contactId)
            }
            ?: error("no device known for ${contactId.take(8)}…")
        openForSend(deviceId)
        val identity = peerDeviceRegistry.identityForDevice(deviceId)
            ?: contacts.get(contactId)?.identityPublic
            ?: error("missing identity key for ${contactId.take(8)}…")
        return SessionPeer(
            accountId = peerDeviceRegistry.accountIdForDevice(deviceId) ?: contactId,
            deviceId = deviceId,
            identityPublic = identity,
        )
    }

    /**
     * A send to [deviceId] needs a session: held, or opened now through the core's machine
     * (`SessionNeeded`, construct-core 0.77, todo 305). The machine grants one open per device;
     * a send that comes while that open runs is told to wait ([OpenInFlight]), and its copy waits
     * in the outbox until the open is answered ([CfeTimerBridge.answerOpenSession]).
     *
     * Until 2026-11-20 this checked `hasSession`, fetched a bundle and called `init_session`
     * itself: two sends at once both fetched — two one-time prekeys — and the second init was
     * refused ("Session already exists"), its message FAILED (stand 304).
     */
    private suspend fun openForSend(deviceId: String) {
        if (cryptoManager.hasSession(deviceId)) return
        when (opens.get().needSession(deviceId)) {
            CfeTimerBridge.SessionNeed.HELD, CfeTimerBridge.SessionNeed.OPENED -> Unit
            CfeTimerBridge.SessionNeed.WAITING -> throw OpenInFlight(deviceId)
            CfeTimerBridge.SessionNeed.NOT_OPENED -> error("no session opened with ${deviceId.take(8)}…")
        }
    }

    /** The core is opening a session with [deviceId] for another send: this one waits for it. */
    class OpenInFlight(val deviceId: String) :
        IllegalStateException("a session with ${deviceId.take(8)}… is being opened")

    /**
     * Whether the bundle for an open with [deviceId] should carry one of the peer's one-time
     * prekeys. The core decides (`opens_without_one_time_prekey`, 0.64): after the peer said it does
     * not hold the one our last handshake named, the next open goes without, and the core drops it
     * at the open whatever the bundle carries. Asking first only saves the peer's key on the
     * server. Until 2026-11-08 Android kept that mark itself, per device (todo/282). An unknown
     * device has no mark.
     */
    private fun consumesOneTimePrekey(deviceId: String?): Boolean =
        deviceId == null || !cryptoManager.opensWithoutOneTimePrekey(deviceId)

    /** Ensure a session with one explicitly selected device from a multi-device account. */
    suspend fun ensureSessionForDevice(accountOrDeviceId: String, deviceId: String): SessionPeer {
        require(IdentityIds.isCryptoDeviceId(deviceId)) { "invalid peer CryptoDeviceId" }
        val accountId = accountFor(accountOrDeviceId)
        openForSend(deviceId)
        // The open recorded it (`fetchPeerBundleData`), and so did the answer that named the device.
        val identity = peerDeviceRegistry.identityForDevice(deviceId)
            ?: error("missing identity key for ${deviceId.take(8)}…")
        return SessionPeer(accountId, deviceId, identity)
    }

    /**
     * Fetch a peer prekey bundle. [consumeOtpk] must be true only for X3DH init
     * (initiator or responder). Invite verify uses false.
     */
    suspend fun fetchPeerBundle(contactId: String, consumeOtpk: Boolean): BinaryKeyBundle {
        return fetchPeerBundleData(contactId, consumeOtpk).bundle
    }

    suspend fun fetchPeerBundleData(
        contactId: String,
        consumeOtpk: Boolean,
        deviceId: String? = null,
    ): PeerBundle {
        val accountId = accountFor(contactId)
        val request = GetPreKeyBundleRequest.newBuilder()
            .setUserId(accountId)
            .setConsumeOneTimePrekey(consumeOtpk)
        deviceId?.takeIf(IdentityIds::isCryptoDeviceId)?.let(request::setDeviceId)
        val response = grpcClient.sealedKey.getPreKeyBundle(request.build())
        val identity = response.bundle.identityKey.toByteArray()
        val derivedDeviceId = cryptoManager.deriveDeviceIdFromIdentity(identity)
        require(IdentityIds.isCryptoDeviceId(derivedDeviceId)) { "invalid peer CryptoDeviceId" }
        if (response.deviceId.isNotEmpty() && response.deviceId != derivedDeviceId) {
            error("peer device id does not match identity key")
        }
        peerDeviceRegistry.record(accountId, derivedDeviceId, identity)
        rememberIdentity(accountId, identity)
        contactKt.judge(accountId, response)
        return PeerBundle(
            accountId = accountId,
            deviceId = derivedDeviceId,
            identityPublic = identity,
            bundle = response.bundle.toBinaryKeyBundle(response.verifyingKey.toByteArray()),
        )
    }

    /** Refresh the account -> all active device mappings without consuming OTPKs. */
    suspend fun discoverPeerDevices(contactId: String): List<PeerDeviceRegistry.PeerDevice> {
        return discoverPeerBundles(contactId).map { bundle ->
            PeerDeviceRegistry.PeerDevice(bundle.deviceId, bundle.identityPublic)
        }
    }

    /** Fetch every active device bundle without consuming an OTPK. Used by fan-out and receive init. */
    suspend fun discoverPeerBundles(
        contactId: String,
        rememberAsContact: Boolean = true,
    ): List<PeerBundle> = fetchBundles(contactId, rememberAsContact).devices

    private suspend fun fetchBundles(contactId: String, rememberAsContact: Boolean): AccountBundles {
        val accountId = accountFor(contactId)
        val response = grpcClient.sealedKey.getPreKeyBundles(
            GetPreKeyBundlesRequest.newBuilder()
                .setUserId(accountId)
                .setConsumeOneTimePrekey(false)
                .build(),
        )
        val bundles = response.bundlesList.mapNotNull { entry ->
            val identity = entry.bundle.identityKey.toByteArray()
            if (identity.isEmpty()) return@mapNotNull null
            val derived = cryptoManager.deriveDeviceIdFromIdentity(identity)
            if (!IdentityIds.isCryptoDeviceId(derived)) return@mapNotNull null
            if (entry.deviceId.isNotEmpty() && entry.deviceId != derived) {
                Log.w(TAG, "ignoring mismatched device bundle ${entry.deviceId.take(8)}…")
                return@mapNotNull null
            }
            PeerBundle(
                accountId = accountId,
                deviceId = derived,
                identityPublic = identity,
                platform = entry.platformValue,
                bundle = entry.bundle.toBinaryKeyBundle(entry.verifyingKey.toByteArray()),
                deviceCertificate = if (entry.hasDeviceCertificate()) entry.deviceCertificate.toByteArray() else null,
            )
        }
        // Read before the answer is recorded: once it is, every device it names is known and none
        // could be judged as new (`PeerDeviceVetting`). Our own account is never judged.
        val trustedBefore = if (rememberAsContact) peerDeviceRegistry.trusted(accountId) else null
        peerDeviceRegistry.recordAll(
            accountId,
            bundles.map { PeerDeviceRegistry.PeerDevice(it.deviceId, it.identityPublic) },
            response.activeDevicesList,
        )
        val accountKey = if (response.hasAccountKey()) NamedAccountKey(response.accountKey) else null
        if (rememberAsContact) {
            bundles.forEach { rememberIdentity(accountId, it.identityPublic) }
            if (trustedBefore != null) vetting.vet(accountId, bundles, accountKey, trustedBefore)
        }
        return AccountBundles(bundles, accountKey)
    }

    /** Own devices are fetched through the same server answer but are not contacts in the store. */
    /**
     * Devices of [contactId] this device already knows about, without asking the key server.
     *
     * The local half of a peer's device set. A send to someone we already hold sessions with must
     * not wait on the key server — and must not spend a request on it — so the registry answers
     * first and [discoverPeerBundles] only corrects it. The registry is a cache of server answers,
     * not a trust root: every row got in through `accepts`, which re-derives the device id from
     * the identity key it was advertised with.
     */
    suspend fun knownPeerDevices(contactId: String): List<SessionPeer> {
        val accountId = accountFor(contactId)
        return peerDeviceRegistry.knownDevices(accountId).map {
            SessionPeer(
                accountId = it.accountId,
                deviceId = it.deviceId,
                identityPublic = it.identityPublic,
            )
        }
    }

    /**
     * The devices of [contactId] a receipt or our contact card goes to: every known one with a
     * session (the core's `plan_control`). Not [resolveTarget]: that names one device, and a frame
     * handed to one device of two never reaches the one that wrote (todo 422).
     */
    suspend fun controlTargets(contactId: String): List<SessionPeer> {
        val known = knownPeerDevices(contactId)
        val planned = cryptoManager.planControl(known.map { it.deviceId })
        return planned.mapNotNull { id -> known.firstOrNull { it.deviceId == id } }
    }

    suspend fun discoverOwnDeviceBundles(accountId: String): List<PeerBundle> =
        discoverPeerBundles(accountId, rememberAsContact = false)

    /** Our own devices with the account key the answer names (`AccountKeyListing`). */
    suspend fun ownAccountBundles(accountId: String): AccountBundles = fetchBundles(accountId, rememberAsContact = false)

    /** A contact's devices with the account key the answer names, recorded and judged as any full answer is. */
    suspend fun contactAccountBundles(accountId: String): AccountBundles = fetchBundles(accountId, rememberAsContact = true)

    private suspend fun accountFor(contactId: String): String =
        if (IdentityIds.isCryptoDeviceId(contactId)) {
            peerDeviceRegistry.accountIdForDevice(contactId)
                ?: error("no account mapping for peer device ${contactId.take(8)}…")
        } else {
            contactId
        }

    suspend fun resolveDeviceId(accountOrDeviceId: String): String? =
        peerDeviceRegistry.resolveDeviceId(accountOrDeviceId)

    suspend fun accountIdForDevice(deviceId: String): String? =
        peerDeviceRegistry.accountIdForDevice(deviceId)

    suspend fun knownDeviceIds(accountId: String): List<String> =
        peerDeviceRegistry.knownDevices(accountId).map { it.deviceId }

    suspend fun resolveTarget(accountOrDeviceId: String): SessionPeer? {
        val deviceId = peerDeviceRegistry.resolveDeviceId(accountOrDeviceId) ?: return null
        val accountId = peerDeviceRegistry.accountIdForDevice(deviceId) ?: return null
        val identity = peerDeviceRegistry.identityForDevice(deviceId) ?: return null
        return SessionPeer(accountId, deviceId, identity)
    }

    /** Non-destructive identity key for sealed-sender when we did not init the session. */
    suspend fun fetchIdentityKey(contactId: String): ByteArray? {
        val stored = if (IdentityIds.isCryptoDeviceId(contactId)) {
            peerDeviceRegistry.identityForDevice(contactId)
        } else {
            contacts.get(contactId)?.identityPublic
        }
        if (stored != null && stored.isNotEmpty()) return stored
        val accountId = if (IdentityIds.isCryptoDeviceId(contactId)) {
            peerDeviceRegistry.accountIdForDevice(contactId) ?: return null
        } else {
            contactId
        }
        return runCatching {
            val response = grpcClient.key.getIdentityKey(
                GetIdentityKeyRequest.newBuilder().setUserId(accountId).build(),
            )
            val key = response.identityKey.toByteArray()
            if (key.isEmpty()) return@runCatching stored
            val deviceId = cryptoManager.deriveDeviceIdFromIdentity(key)
            if (IdentityIds.isCryptoDeviceId(deviceId)) {
                peerDeviceRegistry.record(accountId, deviceId, key)
            }
            rememberIdentity(accountId, key)
            key
        }.getOrNull() ?: stored
    }

    /**
     * The bundle that answers the core's `OpenSession` for [deviceId] — fetched, and checked to be
     * that device's. Nothing is opened here: [CfeTimerBridge.answerOpenSession] hands the bundle to
     * the core as an event, and the core's answer carries the save and the drained queue. A stale
     * signed prekey is the core's to judge there too (0.77): with no session held and the peer
     * away longer than a rotation takes it opens at risk (`SessionOpenedAtRisk`), otherwise it
     * refuses — the rule Android ran here itself until then (`decisions/stale-peer-reachability.md`).
     *
     * Asks [consumesOneTimePrekey] like every other open.
     */
    suspend fun bundleForOpenSession(deviceId: String): BinaryKeyBundle {
        require(IdentityIds.isCryptoDeviceId(deviceId)) { "invalid peer CryptoDeviceId" }
        val accountId = peerDeviceRegistry.accountIdForDevice(deviceId)
            ?: error("no account mapping for peer device ${deviceId.take(8)}…")
        val fetched = fetchPeerBundleData(accountId, consumeOtpk = consumesOneTimePrekey(deviceId), deviceId = deviceId)
        check(fetched.deviceId == deviceId) { "pre-key bundle resolved to a different peer device" }
        return fetched.bundle
    }

    /** A session with [deviceId] was opened from a fresh bundle, ours or theirs: it is not at risk. */
    suspend fun openedCleanly(deviceId: String) {
        atRisk.clear(deviceId)
    }

    /**
     * The core opened a session with [deviceId] from a stale bundle (`SessionOpenedAtRisk`): no
     * session was held and the peer has been away longer than a rotation takes. Marked under its
     * account until the peer is heard from ([heardFrom]).
     */
    suspend fun openedAtRisk(deviceId: String) {
        val account = peerDeviceRegistry.accountIdForDevice(deviceId) ?: run {
            Log.w(TAG, "session with ${deviceId.take(8)}… opened at risk, no account to mark it under")
            return
        }
        Log.w(TAG, "SESSION_STATE[stale_spk_degraded_init]: ${deviceId.take(8)}… — opened at risk")
        atRisk.mark(deviceId, account)
    }

    /**
     * [deviceId] wrote to us and the core read it. A session opened at risk stops being so: the
     * reply carries the peer's new ratchet key, and our next message ratchets on it, past the stale
     * prekey. The event iOS does not use — it re-keys on a 1 h cooldown when the peer's prekey
     * looks fresh (todo/282).
     */
    suspend fun heardFrom(deviceId: String) {
        atRisk.clear(deviceId)
    }

    private suspend fun rememberIdentity(contactId: String, identity: ByteArray) {
        contacts.rememberIdentity(contactId, identity)
    }

    /**
     * Record the device a receiving session just opened with, and its key, from the certificate
     * it opened from. The sealed replies need them at once (`session_ready` right after a first
     * contact), and the bundle fetch that used to record them on the way no longer happens — iOS
     * found the gap on the stand as `IK_MISS[no_row]` (2026-09-27). Sound only after the open:
     * the core opened with this key because the server's signature on it checked out.
     */
    suspend fun recordOpenedDevice(certificate: SenderCertificate) {
        peerDeviceRegistry.record(certificate.userId, certificate.deviceId, certificate.identityKey)
    }

    /**
     * Each stored session into the core, one at a time; returns the devices whose blob it refused.
     * One refusal must not cost the rest — the loop used to stop at the first throw. A refused
     * blob is unusable for good (corrupt, another device's, or a format the core no longer reads:
     * since 0.24.0 every suite-3 session, since 0.26.0 every session without envelope keys —
     * `SESSION_PREDATES_ENVELOPE`), and the device simply has no session: the next send opens
     * one. Each conversation renews once with a handshake. **Canon:** iOS `restoreSessionFromArchive`, which deletes it.
     */
    fun importSessions(sessions: Map<String, ByteArray>): List<String> =
        sessions.mapNotNull { (contactId, bytes) ->
            try {
                cryptoManager.importSessionBytes(contactId, bytes)
                null
            } catch (e: Exception) {
                Log.e(TAG, "session for ${contactId.take(12)}… not restored (unusable — dropped): ${e.message}")
                contactId
            }
        }

    data class PeerBundle(
        val accountId: String,
        val deviceId: String,
        val identityPublic: ByteArray,
        val platform: Int = 0,
        val bundle: BinaryKeyBundle,
        /** Another device of the account vouching for this one (`DevicePreKeyBundle.device_certificate`). */
        val deviceCertificate: ByteArray? = null,
    )

    private companion object {
        const val TAG = "SessionManager"
    }
}

/// Proto `CryptoSuite` enum → the core's SuiteID (`suite_id.rs`): 1 = CLASSIC
/// (X25519+ChaCha20), 2 = PQ_HYBRID. Mirrors iOS `KeyServiceClient.parseSuiteId` — see
/// construct-docs decision `crypto-suite-extensibility.md`. The raw proto value is NOT the core id
/// (proto classic = 10 → core would reject it as InvalidSuiteId). Suite 4 (PQ_RATCHET) is never
/// produced from a bundle: PQXDH v2 cores open every session on it.
private fun PreKeyBundle.coreSuiteId(): UShort = when (cryptoSuite) {
    CryptoSuite.CRYPTO_SUITE_CLASSIC_X25519_CHACHA20 -> 1u
    // The core has no AES-256 provider — classic, not the ML-KEM hybrid (2).
    CryptoSuite.CRYPTO_SUITE_CLASSIC_X25519_AES256 -> 1u
    CryptoSuite.CRYPTO_SUITE_HYBRID_KYBER768_X25519,
    CryptoSuite.CRYPTO_SUITE_HYBRID_KYBER1024_X25519,
    -> 2u
    else -> 1u
}

/**
 * The served bundle as the core reads it. Under PQXDH v2 the initiator refuses (`PQ_REQUIRED`)
 * unless every Kyber field it checks arrives: the key, its id, its signed `created_at`, both
 * signatures, and the hybrid identity with its binding. A field dropped here does not show up as
 * a wrong value — it shows up as "peer not post-quantum" for every peer — so an absent proto field
 * maps to null, never to an empty or zero value the core would try to verify.
 */
internal fun PreKeyBundle.toBinaryKeyBundle(verifyingKey: ByteArray): BinaryKeyBundle = BinaryKeyBundle(
    identityPublic = identityKey.toByteArray(),
    signedPrekeyPublic = signedPreKey.toByteArray(),
    signature = signedPreKeySignature.toByteArray(),
    verifyingKey = verifyingKey,
    suiteId = coreSuiteId(),
    oneTimePrekeyPublic = if (hasOneTimePreKey()) oneTimePreKey.toByteArray() else null,
    oneTimePrekeyId = if (hasOneTimePreKeyId()) oneTimePreKeyId.toUInt() else null,
    spkUploadedAt = spkUploadedAt.toULong(),
    spkRotationEpoch = spkRotationEpoch.toUInt(),
    kyberSpkUploadedAt = if (hasKyberSpkUploadedAt()) kyberSpkUploadedAt.toULong() else 0uL,
    kyberSpkRotationEpoch = if (hasKyberSpkRotationEpoch()) kyberSpkRotationEpoch.toUInt() else 0u,
    kyberPreKeyPublic = if (hasKyberPreKey()) kyberPreKey.toByteArray() else null,
    kyberPreKeyId = if (hasKyberPreKeyId()) kyberPreKeyId.toUInt() else null,
    kyberPreKeyCreatedAt = if (hasKyberPreKeyCreatedAt()) kyberPreKeyCreatedAt.toULong() else null,
    kyberPreKeySignature = if (hasKyberPreKeySignature()) kyberPreKeySignature.toByteArray() else null,
    kyberPreKeyHybridSignature =
        if (hasKyberPreKeyHybridSignature()) kyberPreKeyHybridSignature.toByteArray() else null,
    kyberOneTimePrekeyPublic = if (hasKyberOneTimePreKey()) kyberOneTimePreKey.toByteArray() else null,
    kyberOneTimePrekeyId = if (hasKyberOneTimePreKeyId()) kyberOneTimePreKeyId.toUInt() else null,
    kyberOneTimePrekeyCreatedAt =
        if (hasKyberOneTimePreKeyCreatedAt()) kyberOneTimePreKeyCreatedAt.toULong() else null,
    kyberOneTimePrekeySignature =
        if (hasKyberOneTimePreKeySignature()) kyberOneTimePreKeySignature.toByteArray() else null,
    kyberOneTimePrekeyHybridSignature =
        if (hasKyberOneTimePreKeyHybridSignature()) kyberOneTimePreKeyHybridSignature.toByteArray() else null,
    hybridIdentityKey = if (hasHybridIdentityKey()) hybridIdentityKey.toByteArray() else null,
    hybridIdentitySignature =
        if (hasHybridIdentitySignature()) hybridIdentitySignature.toByteArray() else null,
)


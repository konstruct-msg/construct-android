package com.construct.messenger.crypto

import com.construct.messenger.data.local.OrchestratorStateSource
import com.construct.messenger.service.OrchestratorGateway
import uniffi.construct_core.BinaryKeyBundle
import uniffi.construct_core.CfeAction
import uniffi.construct_core.CfeIncomingEvent
import uniffi.construct_core.DeliveryTarget
import uniffi.construct_core.DeviceCertKeys
import uniffi.construct_core.DeviceCheck
import uniffi.construct_core.DeviceCheckCode
import uniffi.construct_core.DeviceLinkEvidence
import uniffi.construct_core.HistoryContents
import uniffi.construct_core.HistoryExport
import uniffi.construct_core.HistoryImport
import uniffi.construct_core.HistoryMediaElsewhere
import uniffi.construct_core.HistoryTarget
import uniffi.construct_core.Invite
import uniffi.construct_core.InviteUse
import uniffi.construct_core.KtInclusionProof
import uniffi.construct_core.KtSignedTreeHead
import uniffi.construct_core.KtVerdicts
import uniffi.construct_core.KyberPrekeyUpload
import uniffi.construct_core.LocalStore
import uniffi.construct_core.OfferedPeerDevice
import uniffi.construct_core.OrchestratorCore
import uniffi.construct_core.OtpkPair
import uniffi.construct_core.PeerDeviceVerdict
import uniffi.construct_core.PowProgressCallback
import uniffi.construct_core.PowSolution
import uniffi.construct_core.ReceivingOpenResult
import uniffi.construct_core.RecoverySigned
import uniffi.construct_core.RegistrationBundleFields
import uniffi.construct_core.SenderCertificate
import uniffi.construct_core.SpkRotation
import uniffi.construct_core.computePow
import uniffi.construct_core.computePowWithProgress
import uniffi.construct_core.computeSafetyNumber
import uniffi.construct_core.createOrchestratorCoreFromKeys
import uniffi.construct_core.deriveDeviceId
import uniffi.construct_core.generateMnemonic
import uniffi.construct_core.generatePrivateKeys
import uniffi.construct_core.historyQrFingerprint
import uniffi.construct_core.planSend as planSendTargets
import uniffi.construct_core.registrationBundleFieldsFromKeys
import uniffi.construct_core.sealToDeviceKey as sealToDeviceKeyCore
import uniffi.construct_core.signBundleDataWithKeys
import uniffi.construct_core.validateMnemonic
import com.construct.messenger.data.model.IdentityIds
import javax.inject.Inject
import javax.inject.Singleton

/**
 * App-level wrapper over the UniFFI core. Implements [OrchestratorGateway] so
 * [com.construct.messenger.service.MessageProcessor] can drive CFE events.
 *
 * ## One core (mirrors iOS `CryptoManager`, `API_CRYPTO_GUIDE.md` §2.3)
 *
 *  - Before login there is no core, only the **key record** [loadOrCreate] made or was given: the
 *    bytes [exportPrivateKeys] returns. The core's stateless functions read the public bundle out
 *    of it and sign with it, which is all a registration, a recovery, a link or a sign-in needs.
 *  - [setLocalUserId] builds the **orchestrator** ([OrchestratorCore]) from the record once the
 *    server user id is known. Sessions, prekeys and messages exist only there; asked for them
 *    earlier, this class throws. Until 2026-12-22 a second core held the keys before login and
 *    answered for sessions too — a store whose contents were dropped at login.
 *
 * **Threading:** every native core call is serialized under [coreLock] (decision doc
 * §"single-thread core access").
 *
 * **Binary pipeline (mandatory):** session/key bytes cross the FFI as raw bytes
 * (CFE — 16-byte header + MessagePack), never JSON/base64. See AGENTS.md.
 */
@Singleton
class CryptoManager @Inject constructor() : OrchestratorGateway, OrchestratorStateSource {

    private val coreLock = Any()

    /** Local OS-share storage only. These APIs neither open a session nor advance a ratchet. */
    val incomingSourceByteLimit: Long get() = uniffi.construct_core.mediaMaxPlaintextLen().toLong()

    fun sealIncomingSource(bytes: ByteArray): com.construct.messenger.media.MediaCrypto.Sealed = synchronized(coreLock) {
        uniffi.construct_core.sealMedia(bytes).let {
            com.construct.messenger.media.MediaCrypto.Sealed(it.key, it.blob, it.sha256)
        }
    }

    fun openIncomingSource(key: ByteArray, blob: ByteArray): ByteArray = synchronized(coreLock) {
        uniffi.construct_core.openMedia(key, blob)
    }

    fun exportIncomingShare(draft: com.construct.messenger.data.model.IncomingShare): ByteArray = synchronized(coreLock) {
        uniffi.construct_core.shareDraftEncode(uniffi.construct_core.ShareDraft(
            id = draft.id,
            text = draft.text,
            items = draft.items.map { uniffi.construct_core.ShareDraftItem(it.id, it.name, it.mime, it.key, it.size.toULong()) },
            contactId = draft.contactId,
            stage = uniffi.construct_core.ShareDraftStage.valueOf(draft.stage.name),
        ))
    }

    fun importIncomingShare(bytes: ByteArray): com.construct.messenger.data.model.IncomingShare = synchronized(coreLock) {
        uniffi.construct_core.shareDraftDecode(bytes).let { kept ->
            com.construct.messenger.data.model.IncomingShare(
                kept.id, kept.text,
                kept.items.map { com.construct.messenger.data.model.SharedSource(it.id, it.name, it.mime, it.size.toLong(), it.key) },
                kept.contactId,
                com.construct.messenger.data.model.IncomingShareStage.valueOf(kept.stage.name),
            )
        }
    }

    @Volatile
    private var keyRecord: ByteArray? = null // from loadOrCreate until the orchestrator holds the keys

    @Volatile
    private var orchestrator: OrchestratorCore? = null

    /** Account id is an app/network concern; this is the id the core must receive. */
    @Volatile
    private var localDeviceId: String? = null

    @Volatile
    private var localIdentityPublic: ByteArray? = null

    /** Set when the persisted Kyber prekeys would not import into the orchestrator. Cleared by
     * [KyberPrekeyService][com.construct.messenger.crypto.KyberPrekeyService] once a replace-all
     * has reached the server. */
    @Volatile
    var kyberPrekeysLost: Boolean = false

    /** The same for the classic one-time prekeys handed to the last [setLocalUserId]. */
    @Volatile
    var oneTimePrekeysLost: Boolean = false
        private set

    /** True once [setLocalUserId] has built the orchestrator — the receive path
     * (CFE `handleEvent`) is only available after this. */
    val isMessagingReady: Boolean
        get() = orchestrator != null

    private fun requireKeyRecord(): ByteArray =
        keyRecord ?: error("CryptoManager not initialized — call loadOrCreate() first")

    /** Makes fresh device keys (new identity) or takes exported ones; a record the core cannot
     * read throws and leaves what was held. */
    fun loadOrCreate(savedPrivateKeys: ByteArray? = null): RegistrationBundleFields = synchronized(coreLock) {
        val record = savedPrivateKeys ?: generatePrivateKeys()
        val bundle = registrationBundleFieldsFromKeys(record)
        keyRecord = record
        localIdentityPublic = bundle.identityPublic
        localDeviceId = deriveDeviceId(bundle).also { derived ->
            check(IdentityIds.isCryptoDeviceId(derived)) {
                "construct-core returned invalid local CryptoDeviceId"
            }
        }
        bundle
    }

    /**
     * Promote to the orchestrator once the server-assigned account [userId] is known.
     * The account is retained by the app; only this device's derived CryptoDeviceId crosses
     * into the session core. Both sides of the ratchet AD therefore name devices.
     * Idempotent: updates the id on an existing orchestrator.
     *
     * [savedOneTimePrekeys] and [savedKyberPrekeys] are the core's prekey stores as last persisted
     * ([exportOneTimePrekeys], [exportKyberPrekeys], kept by `KeystoreManager`); a device coming
     * back passes both (`resumeSavedDevice`), a new one has none. They are imported before the
     * orchestrator is published, so no responder init can run against a core that has not got its
     * secrets back. When one will not import, [oneTimePrekeysLost] or [kyberPrekeysLost] is set:
     * the server still serves keys whose secrets are gone, and they have to be replaced.
     */
    fun setLocalUserId(
        userId: String,
        savedOneTimePrekeys: ByteArray? = null,
        savedKyberPrekeys: ByteArray? = null,
    ) = synchronized(coreLock) {
        require(userId.isNotEmpty()) { "server account id must not be empty" }
        val deviceId = localDeviceId ?: run {
            deriveDeviceId(registrationBundleFieldsFromKeys(requireKeyRecord())).also { localDeviceId = it }
        }
        check(IdentityIds.isCryptoDeviceId(deviceId)) { "invalid local CryptoDeviceId" }
        orchestrator?.let {
            it.setLocalUserId(deviceId)
            return@synchronized
        }
        val orch = createOrchestratorCoreFromKeys(requireKeyRecord(), deviceId)
        oneTimePrekeysLost = savedOneTimePrekeys != null &&
            runCatching { orch.importOneTimePrekeys(savedOneTimePrekeys) }.isFailure
        if (savedKyberPrekeys != null && savedKyberPrekeys.isNotEmpty()) {
            kyberPrekeysLost = runCatching { orch.importKyberPrekeys(savedKyberPrekeys) }.isFailure
        }
        orchestrator = orch
        keyRecord = null
    }

    /** Device-space identity currently bound into OrchestratorCore. */
    fun currentDeviceId(): String? = synchronized(coreLock) { localDeviceId }

    /** Public half used for device-copy routing and peer registry validation. */
    fun currentIdentityPublic(): ByteArray? = synchronized(coreLock) { localIdentityPublic?.copyOf() }

    // ── OrchestratorGateway (CFE receive path) ──────────────────────────────

    override fun handleEvent(event: CfeIncomingEvent): List<CfeAction> = synchronized(coreLock) {
        (orchestrator ?: error("orchestrator not ready — setLocalUserId first")).handleEvent(event)
    }

    /** The orchestrator that already keeps its opened messages in the store. */
    private var keeping: OrchestratorCore? = null

    /**
     * From now on the core writes every message it opens into [store] before it gives out the
     * session with the key spent, and answers for itself what was processed (todo 428). Before the
     * first event, and once per orchestrator: the runtime starts again within a process, and a
     * second call would drop an answer still waiting for the disk.
     */
    fun keepOpenedIn(store: LocalStore) = synchronized(coreLock) {
        val orch = requireOrchestrator()
        if (keeping === orch) return@synchronized
        orch.keepOpenedIn(store)
        keeping = orch
    }

    /** What the opened message [messageId] (the envelope's id) asked for is written: the core lets it go. */
    fun openedHandled(messageId: String) = synchronized(coreLock) { requireOrchestrator().openedHandled(messageId) }

    // ── Registration / identity ─────────────────────────────────────────────

    fun exportPrivateKeys(): ByteArray = synchronized(coreLock) {
        orchestrator?.exportPrivateKeys() ?: requireKeyRecord().copyOf()
    }

    fun generateOneTimePrekeys(count: Int): List<OtpkPair> = synchronized(coreLock) {
        requireOrchestrator().generateOneTimePrekeys(count.toUInt())
    }

    /**
     * Every OTPK private the core holds (CFE binary). Persisted after each generation and
     * consumption — the core keeps them in memory only, and a restart without them leaves
     * the server handing out public halves this device can no longer answer.
     * **Canon:** iOS `OtpkReplenishmentService.persistOtpks`.
     */
    fun exportOneTimePrekeys(): ByteArray = synchronized(coreLock) {
        requireOrchestrator().exportOneTimePrekeys()
    }

    /**
     * Opens a box sealed to this device's X25519 identity key — an inbound sender certificate —
     * inside the core. Until 2026-09-29 the identity secret was read out for this on every
     * sealed message. Throws when the box is sealed to another key.
     */
    fun openSealedToDevice(sealedBox: ByteArray): ByteArray = synchronized(coreLock) {
        requireOrchestrator().openSealedToDevice(sealedBox)
    }

    /**
     * Seals [plaintext] to a device's X25519 identity key — this device's description for one
     * sibling (iOS `DeviceMetadataService.seal`). The counterpart of [openSealedToDevice]; it uses
     * no secret of ours, so no core state is involved. Throws on a key of the wrong shape.
     */
    fun sealToDeviceKey(plaintext: ByteArray, deviceIdentityPublic: ByteArray): ByteArray =
        sealToDeviceKeyCore(plaintext, deviceIdentityPublic)

    // ── Sessions / messages (orchestrator once logged in) ───────────────────

    // A send opens no session here: it asks the core's machine (`SessionNeeded`, 0.77, todo 305),
    // and the core opens inside its answer to `OpenSession` — a stale bundle included, at risk.

    /**
     * One verdict per [offered] device of a peer's account, in order — the core's, the same on
     * every client (`decisions/devices-of-an-account-sign-each-other.md`). [trustedDeviceIds]:
     * the devices of that account this client trusted before the answer. Null before login: only
     * the orchestrator holds the hybrid keys those devices were pinned with.
     */
    fun judgePeerDevices(trustedDeviceIds: List<String>, offered: List<OfferedPeerDevice>): List<PeerDeviceVerdict>? =
        synchronized(coreLock) { orchestrator?.judgePeerDevices(trustedDeviceIds, offered) }

    /**
     * On the account's device: vouch for [subject], a device being linked to this account. The
     * core refuses ([uniffi.construct_core.DeviceCertException.EvidenceMismatch]) unless
     * [evidence] — what the link QR showed — names exactly these keys. **Canon:** iOS
     * `CryptoManager.issueDeviceCertificate`.
     */
    fun issueDeviceCertificate(subject: DeviceCertKeys, evidence: DeviceLinkEvidence): ByteArray = synchronized(coreLock) {
        val orch = requireOrchestrator()
        // The core signs only with a hybrid key it holds; every registered device published one.
        orch.ensureHybridSignatureKey()
        orch.issueDeviceCertificate(subject, evidence)
    }

    /**
     * Receive a history transfer into [store]. [mediaKey] seals the files it brings; [downloads] is
     * the cache of the server's blobs, never written.
     */
    fun historyImport(store: LocalStore, account: ByteArray, fromFile: Boolean, pins: ByteArray?, mediaKey: ByteArray, downloads: String, nowMs: Long): HistoryImport =
        synchronized(coreLock) { requireOrchestrator().historyImport(store, account, fromFile, pins, mediaKey, downloads, nowMs) }

    /** Send [store]'s history to [target], one of this account's devices. [elsewhere]: files only the app can read. */
    fun historyExport(
        store: LocalStore, account: ByteArray, toFile: Boolean, contents: HistoryContents, target: HistoryTarget,
        mediaKey: ByteArray, downloads: String, elsewhere: List<HistoryMediaElsewhere>,
    ): HistoryExport = synchronized(coreLock) {
        requireOrchestrator().historyExport(store, account, toFile, contents, target, mediaKey, downloads, elsewhere)
    }

    /** On the account's device: that it read the code [secret] came in. The new device learns who let it in. */
    fun deviceLinkKeyProof(secret: ByteArray): ByteArray = synchronized(coreLock) {
        val orch = requireOrchestrator()
        orch.ensureHybridSignatureKey()
        orch.deviceLinkKeyProof(secret)
    }

    /** The code a contact who kept our chat scans to hand it over; a new secret in every one. */
    fun takeChatQr(): String = synchronized(coreLock) {
        val orch = requireOrchestrator()
        orch.ensureHybridSignatureKey()
        orch.takeChatQr()
    }

    /** Receive into [store] the chat [fromAccount] hands over: they scanned our [code]. */
    fun historyTakeChat(
        store: LocalStore, account: ByteArray, fromAccount: String, code: String,
        mediaKey: ByteArray, downloads: String, nowMs: Long,
    ): HistoryImport = synchronized(coreLock) {
        requireOrchestrator().historyTakeChat(store, account, fromAccount, code, mediaKey, downloads, nowMs)
    }

    /**
     * Hand over what [chatId] exchanged with past accounts of the person it is with now. [target] is the
     * device whose code was scanned, and [codeSecret] the secret in that code.
     */
    fun historyShareChat(
        store: LocalStore, account: ByteArray, chatId: String, withMedia: Boolean, target: HistoryTarget,
        codeSecret: ByteArray, mediaKey: ByteArray, downloads: String, elsewhere: List<HistoryMediaElsewhere>,
    ): HistoryExport = synchronized(coreLock) {
        requireOrchestrator().historyShareChat(store, account, chatId, withMedia, target, codeSecret, mediaKey, downloads, elsewhere)
    }

    /** What a device about to be linked shows of its keys. [privateKeys] must be saved before any of it is shown. */
    class LinkIdentity(
        val deviceId: String,
        val identityPublic: ByteArray,
        val hybridPublic: ByteArray,
        /** Flow A: the answer to the secret in the account device's QR; null without one. */
        val keyProof: ByteArray?,
        val privateKeys: ByteArray,
    ) {
        /** `history_qr_fingerprint(identity, hybrid)` — the `fp` of this device's flow B QR. */
        val fingerprint: ByteArray get() = historyQrFingerprint(identityPublic, hybridPublic)
    }

    /**
     * On the new device, after [loadOrCreate] and before any QR is shown or scanned: make the
     * hybrid identity key, and answer the account device's QR secret. **Canon:** iOS
     * `CryptoManager.prepareLinkIdentity`.
     *
     * The account device vouches for exactly the keys the QR names, the hybrid one included, so it
     * must exist before the link — until device certificates it was made after, on the orchestrator.
     * Nothing it needs depends on the account, so a throwaway orchestrator is built from the
     * held key record, and its export becomes the held record: [setLocalUserId] then
     * builds the real orchestrator with this key, and `KyberPrekeyService` publishes it, not a new
     * one. The caller saves [LinkIdentity.privateKeys] first — a key only in memory would come back
     * different after a restart, and the certificate would name a key this device cannot prove.
     */
    fun prepareLinkIdentity(linkSecret: ByteArray?): LinkIdentity = synchronized(coreLock) {
        check(orchestrator == null) { "a linked device prepares its keys before it has an account" }
        val deviceId = localDeviceId ?: error("no device id — loadOrCreate() first")
        val throwaway = createOrchestratorCoreFromKeys(requireKeyRecord(), deviceId)
        try {
            val hybrid = throwaway.ensureHybridSignatureKey()
            val keys = throwaway.exportPrivateKeys()
            val proof = linkSecret?.let { throwaway.deviceLinkKeyProof(it) }
            keyRecord = keys
            LinkIdentity(deviceId, throwaway.getRegistrationBundleFields().identityPublic, hybrid, proof, keys)
        } finally {
            throwaway.close()
        }
    }

    /** `history_qr_fingerprint` of this device's identity and hybrid keys — the `fp` of a link QR. */
    fun linkFingerprint(): ByteArray = synchronized(coreLock) {
        val orch = requireOrchestrator()
        historyQrFingerprint(orch.getRegistrationBundleFields().identityPublic, orch.ensureHybridSignatureKey())
    }

    /** This device's code: what another device of the account scans to know it. */
    fun deviceCheckQr(): String = synchronized(coreLock) {
        val orch = requireOrchestrator()
        orch.ensureHybridSignatureKey()
        orch.deviceCheckQr()
    }

    /**
     * [code], read off another device's screen, against [account], the devices the server lists for
     * ours. [pins] is what this device holds already.
     */
    fun checkOwnDevice(code: DeviceCheckCode, account: List<OfferedPeerDevice>, pins: ByteArray?): DeviceCheck =
        synchronized(coreLock) { requireOrchestrator().checkOwnDevice(code, account, pins) }

    /**
     * Open a receiving session from what the core holds queued for [device]: each queued message
     * opens with the key its sender certificate names, once the core has checked the server's
     * signature against [trustedServerKeys]. Nothing is fetched
     * (`decisions/first-message-opens-without-the-server.md`).
     *
     * The keys are handed over before every open rather than once: the fetched key can arrive or
     * rotate while the app runs, and a stale copy in the core would refuse certificates the app
     * accepts. When the open burned a Kyber one-time key, [ReceivingOpenResult.kyberPrekeys]
     * carries the store without it — persist it before anything else.
     */
    /**
     * Hand the core the server keys a sender certificate is checked against. [openReceiving] does
     * this itself; a message no held state reads needs it too — the core seals a decryption error
     * only to a writer whose certificate it can check, and with no keys it answers nothing.
     */
    fun setServerTrust(trust: ServerTrust) = synchronized(coreLock) {
        orchestrator?.let { handOver(it, trust) }
        Unit
    }

    fun openReceiving(device: String, trust: ServerTrust): ReceivingOpenResult =
        synchronized(coreLock) {
            val core = orchestrator ?: error("orchestrator not ready — setLocalUserId first")
            handOver(core, trust)
            core.openReceiving(device)
        }

    /**
     * The core's verdicts on a bundle's KT proofs, against the server keys and delegations in
     * [trust]; null when there is no core to ask. **Canon:** iOS `CryptoManager.verifyKtProofs`.
     */
    fun verifyKtProofs(
        deviceId: String,
        identityKey: ByteArray,
        identityProof: KtInclusionProof,
        hybridIdentityKey: ByteArray?,
        hybridProof: KtInclusionProof?,
        treeHead: KtSignedTreeHead?,
        trust: ServerTrust,
    ): KtVerdicts? = synchronized(coreLock) {
        val core = orchestrator ?: return null
        handOver(core, trust)
        core.verifyKtProofs(deviceId, identityKey, identityProof, hybridIdentityKey, hybridProof, treeHead)
    }

    /**
     * The Ed25519 key, then the delegations of the server's hybrid keys. The core keeps only
     * delegations a root pinned in its build signed, so where they came from does not matter, and
     * one it already holds is kept once. **Canon:** iOS `CryptoManager.handOverTrustedServerKeys`.
     */
    private fun handOver(core: OrchestratorCore, trust: ServerTrust) {
        core.setTrustedServerKeys(trust.keys)
        core.admitServerDelegations(trust.delegations)
    }

    /**
     * [wirePayload], just encrypted for [deviceId], sealed as a session envelope — or `null` when
     * it must go with a certificate: the session's first flight (the peer has no session to find
     * a tag in yet), or a session made before the envelope. The core decides
     * (`decisions/sealed-envelope-keyed-by-the-session.md`). **Canon:** iOS `CryptoManager.sealEnvelope`.
     */
    fun sealEnvelope(deviceId: String, wirePayload: ByteArray): ByteArray? = synchronized(coreLock) {
        orchestrator?.sealEnvelope(deviceId, wirePayload)
    }

    /** Open a sealed delivery (`SealedInner`) and return who wrote it and what it carries. The
     * route and the certificate verdict are the core's; the verdict needs the server keys, so
     * [trust] is handed over first, as every verdict does. **Canon:** iOS
     * `CryptoManager.openSealed`. */
    fun openSealed(sealedInner: ByteArray, trust: ServerTrust): uniffi.construct_core.OpenedSealed =
        synchronized(coreLock) {
            val core = requireOrchestrator()
            handOver(core, trust)
            core.openSealed(sealedInner)
        }

    /**
     * Seal a first flight — a wire payload written on a session [deviceId] has not answered yet —
     * whole, with the sender [certificate], under the handshake's hybrid key
     * (`decisions/first-flight-sealed-whole.md`). `null` when the payload is not a first flight:
     * it goes with a certificate. Throws for a first flight that cannot be sealed, which must not
     * go any other way — its header names the sender. **Canon:** iOS `CryptoManager.sealFirstFlight`.
     */
    fun sealFirstFlight(
        deviceId: String,
        recipientIdentity: ByteArray,
        wirePayload: ByteArray,
        certificate: ByteArray,
    ): ByteArray? = synchronized(coreLock) {
        requireOrchestrator().sealFirstFlight(deviceId, recipientIdentity, wirePayload, certificate)
    }

    /** How late messages have arrived since start (PQR-4); `null` before the core is up. */
    fun reorderStats(): uniffi.construct_core.ReorderStats? = synchronized(coreLock) {
        orchestrator?.reorderStats()
    }

    fun sessionHealth(contactId: String): uniffi.construct_core.SessionHealthReport? = synchronized(coreLock) {
        orchestrator?.getSessionHealth(contactId)
    }

    fun exportSessionBytes(contactId: String): ByteArray = synchronized(coreLock) {
        requireOrchestrator().exportSession(contactId)
    }

    fun importSessionBytes(contactId: String, bytes: ByteArray): String = synchronized(coreLock) {
        requireOrchestrator().importSession(contactId, bytes)
    }

    fun getAllSessionContactIds(): List<String> = synchronized(coreLock) {
        requireOrchestrator().getAllSessionContactIds()
    }

    /**
     * [plaintext] encrypted on the session with [deviceId], as the bare wire payload — what an ICE
     * candidate travels as (iOS `encryptMessage(_:forDevice:)` → `encryptToWire`). Advances the
     * sending chain: the caller persists the session before the ciphertext leaves.
     */
    fun encryptToWire(deviceId: String, plaintext: ByteArray): ByteArray = synchronized(coreLock) {
        (orchestrator ?: error("orchestrator not ready")).encryptToWire(deviceId, plaintext)
    }

    /** A wire payload from [deviceId], opened on its session (iOS `decryptCallSignal`). Persist after. */
    fun decryptWirePayload(deviceId: String, wirePayload: ByteArray): ByteArray = synchronized(coreLock) {
        (orchestrator ?: error("orchestrator not ready")).decryptWirePayload(deviceId, wirePayload).plaintext
    }

    fun hasSession(contactId: String): Boolean = synchronized(coreLock) {
        orchestrator?.hasSession(contactId) ?: false
    }

    /**
     * Which of one person's [deviceIds] a frame that opens no session goes to (a delivery receipt,
     * a contact card) — the core's `plan_control`. Pass the whole set, never one device of it.
     */
    fun planControl(deviceIds: List<String>): List<String> = synchronized(coreLock) {
        orchestrator?.planControl(deviceIds) ?: emptyList()
    }

    /**
     * Whether the next open with [deviceId] goes without a one-time prekey: the peer said it does
     * not hold the one our last handshake named (`SessionRetired`). The core remembers it and drops
     * both one-time keys at the open either way (core 0.64); this is asked before the fetch so as
     * not to spend one of the peer's on the server for nothing.
     */
    fun opensWithoutOneTimePrekey(deviceId: String): Boolean = synchronized(coreLock) {
        orchestrator?.opensWithoutOneTimePrekey(deviceId) ?: false
    }

    /** The negotiated suite of the session with [deviceId] (1 classic, 3 PQ ratchet), 0 for none. */
    fun sessionSuiteId(deviceId: String): Int = synchronized(coreLock) {
        orchestrator?.getSessionSuiteId(deviceId)?.toInt() ?: 0
    }

    /** Core-owned multi-device delivery plan; account→device translation stays in the app. */
    fun planSend(
        recipientDeviceIds: List<String>,
        ownDeviceIds: List<String>,
        ourDeviceId: String,
        recipientIsSelf: Boolean,
    ): List<DeliveryTarget> = planSendTargets(
        recipientDeviceIds,
        ownDeviceIds,
        ourDeviceId,
        recipientIsSelf,
    )

    /**
     * Retire our current state with [deviceId] — the person reset the session. The core keeps it
     * as a previous state (what the peer still sends on it decrypts) and the next send opens a
     * new one; nothing is sent now. Returns the save to execute, empty when nothing was current.
     * Replaced END_SESSION's `planTeardown` on 2026-09-27.
     */
    fun retireSession(deviceId: String): List<CfeAction> = synchronized(coreLock) {
        orchestrator?.retireSession(deviceId) ?: emptyList()
    }

    fun deviceCopyTag(
        baseMessageId: String,
        targetDeviceId: String,
        peerIdentityPublic: ByteArray,
    ): String = synchronized(coreLock) {
        requireOrchestrator().deviceCopyTag(baseMessageId, targetDeviceId, peerIdentityPublic)
    }

    /** Whether [tag] was written for this device by the device behind [peerIdentityPublic]. The
     * core derives this device's id from its own key; a caller cannot pass the wrong one. */
    fun deviceCopyTagMatches(
        tag: String,
        baseMessageId: String,
        peerIdentityPublic: ByteArray,
    ): Boolean = synchronized(coreLock) {
        requireOrchestrator().deviceCopyTagMatches(tag, baseMessageId, peerIdentityPublic)
    }

    /** CFE coordination snapshots; callers persist the returned bytes in typed slots. */
    fun exportOrchestratorState(): ByteArray = synchronized(coreLock) {
        (orchestrator ?: error("orchestrator not ready — setLocalUserId first"))
            .exportOrchestratorState()
            
    }

    override fun snapshot(): ByteArray? = synchronized(coreLock) {
        runCatching { orchestrator?.exportOrchestratorState() }
            .onFailure { com.construct.messenger.diagnostics.Log.e("CryptoManager", "orchestrator state export failed", it) }
            .getOrNull()
    }

    fun importOrchestratorState(bytes: ByteArray) = synchronized(coreLock) {
        (orchestrator ?: error("orchestrator not ready — setLocalUserId first"))
            .importOrchestratorState(bytes)
    }

    // ── Kyber prekeys (ML-KEM-1024, PQXDH v2) ───────────────────────────────
    //
    // The core generates, signs and holds every Kyber key; the seeds never leave it, and the
    // responder init decapsulates inside it. The app persists the store and carries the public
    // halves to the server — `KyberPrekeyService`.

    /** [body] with the core, under the lock every call takes. For [AccountKeyCrypto]. */
    internal fun <T> withOrchestrator(body: (OrchestratorCore) -> T): T = synchronized(coreLock) { body(requireOrchestrator()) }

    private fun requireOrchestrator(): OrchestratorCore =
        orchestrator ?: error("orchestrator not ready — setLocalUserId first")

    /** The store as one CFE blob (seeds included) — for `KeystoreManager`, never for a log. */
    fun exportKyberPrekeys(): ByteArray = synchronized(coreLock) {
        requireOrchestrator().exportKyberPrekeys()
    }

    /** One-time Kyber keys, each signed by the core over its `created_at` (Ed25519 and hybrid).
     * The hybrid identity must exist ([ensureHybridIdentityPublicKey]). */
    fun generateKyberOneTimePrekeys(count: Int): List<KyberPrekeyUpload> = synchronized(coreLock) {
        requireOrchestrator().generateKyberOneTimePrekeys(count.toUInt())
    }

    fun kyberOneTimePrekeyCount(): Int = synchronized(coreLock) {
        orchestrator?.kyberOneTimePrekeyCount()?.toInt() ?: 0
    }

    /** The committed Kyber SPK as the server should hold it, or null before the first commit. */
    fun currentKyberSpkUpload(): KyberPrekeyUpload? = synchronized(coreLock) {
        requireOrchestrator().currentKyberSpkUpload()
    }

    /** Start a Kyber SPK rotation: a new pending key, signed. Calling it again while one is
     * pending returns the same key, so a retried upload sends what the server may already hold. */
    fun beginKyberSpkRotation(): KyberPrekeyUpload = synchronized(coreLock) {
        requireOrchestrator().beginKyberSpkRotation()
    }

    /** The server confirmed the pending key: it becomes current, the old one is kept 14 days. */
    fun commitKyberSpkRotation(): Boolean = synchronized(coreLock) {
        requireOrchestrator().commitKyberSpkRotation()
    }

    /** The server refused the pending key (it stored nothing): forget it. */
    fun rollbackKyberSpkRotation() = synchronized(coreLock) {
        requireOrchestrator().rollbackKyberSpkRotation()
    }

    /**
     * The hybrid identity key (Ed25519 + ML-DSA-65) that signs every Kyber key, created on first
     * use. It lives in the private-key record: after the first call the caller must persist
     * [exportPrivateKeys] before anything the key signed reaches the server, or a restart comes
     * back with a different key than the one peers pinned.
     */
    fun ensureHybridIdentityPublicKey(): ByteArray = synchronized(coreLock) {
        requireOrchestrator().ensureHybridSignatureKey()
    }

    /** Ed25519 signature binding [hybridPublic] to this device's identity (bundle field 21). */
    fun signHybridIdentityBinding(hybridPublic: ByteArray): ByteArray = synchronized(coreLock) {
        val orch = requireOrchestrator()
        orch.signBundleData(orch.buildHybridIdentityBindMessage(hybridPublic))
    }

    /** Hybrid signature over the classic SPK's X3DH sign-message (suite 0x01). */
    fun signClassicSpkHybrid(spkPublic: ByteArray): ByteArray = synchronized(coreLock) {
        requireOrchestrator().signHybridPrekey(CLASSIC_SUITE, spkPublic)
    }

    /** The classic SPK the core currently holds (public half). */
    fun currentSignedPrekeyPublic(): ByteArray = synchronized(coreLock) {
        requireOrchestrator().getRegistrationBundleFields().signedPrekeyPublic
    }

    /** Drop all Rust-owned state for a contact, not only its hot ratchet blob. */
    fun forgetContactState(contactId: String) = synchronized(coreLock) {
        (orchestrator ?: error("orchestrator not ready — setLocalUserId first"))
            .forgetContactState(contactId)
    }

    /**
     * The weekly change of both signed prekeys: what to upload. Save [exportPrivateKeys] and
     * [exportKyberPrekeys] before sending. Until [commitSpkRotation] it returns the same keys.
     */
    fun beginSpkRotation(): SpkRotation = synchronized(coreLock) { requireOrchestrator().beginSpkRotation() }

    /** The server took the keys under these ids: they are current. False when they were not pending. */
    fun commitSpkRotation(classicKeyId: UInt, kyberKeyId: UInt): Boolean = synchronized(coreLock) {
        requireOrchestrator().commitSpkRotation(classicKeyId, kyberKeyId)
    }

    companion object {
        private const val CLASSIC_SUITE: UByte = 0x01u
    }

    // ── Stateless helpers (free functions / no core state) ──────────────────

    fun generateMnemonic(wordCount: Int): String = generateMnemonic(wordCount.toUByte())

    /**
     * The hybrid recovery key (Ed25519 32 ‖ ML-DSA-65 1952) [mnemonic] determines. Its Ed25519
     * half is the account's address, unchanged from the Ed25519-only key (todo 222). No private
     * key leaves the core.
     */
    fun recoveryPublicKey(mnemonic: String): ByteArray = uniffi.construct_core.recoveryPublicKey(mnemonic)

    /** The recovery key signing its setup on [accountId] — also the upgrade of an Ed25519 key. */
    fun signRecoverySetup(mnemonic: String, accountId: String, timestamp: Long): RecoverySigned =
        uniffi.construct_core.signRecoverySetup(mnemonic, accountId, timestamp)

    /** The recovery key handing its account to the device [deviceId] with these keys. */
    fun signRecoveryClaim(
        mnemonic: String,
        timestamp: Long,
        deviceId: String,
        verifyingKey: ByteArray,
        identityPublic: ByteArray,
    ): RecoverySigned = uniffi.construct_core.signRecoveryClaim(mnemonic, timestamp, deviceId, verifyingKey, identityPublic)

    fun isValidMnemonic(mnemonic: String): Boolean = validateMnemonic(mnemonic)

    fun computePow(challenge: String, difficulty: Int): PowSolution =
        computePow(challenge, difficulty.toUInt())

    /** As [computePow], but reports estimated progress (0f..1f) while the nonce search runs. */
    fun computePow(challenge: String, difficulty: Int, onProgress: (Float) -> Unit): PowSolution =
        computePowWithProgress(
            challenge,
            difficulty.toUInt(),
            object : PowProgressCallback {
                override fun onProgress(currentNonce: ULong, attempts: ULong, estimatedProgress: Float) {
                    onProgress(estimatedProgress)
                }
            },
        )

    /** Deterministic device id derived from this identity's public key — matches iOS `deriveDeviceId`. */
    fun deriveDeviceId(bundle: RegistrationBundleFields): String = deriveDeviceId(bundle.identityPublic)

    fun deriveDeviceIdFromIdentity(identityPublic: ByteArray): String =
        deriveDeviceId(identityPublic)

    /**
     * The 60-digit number two people compare for one pair of devices, computed by the core so
     * both clients print the same. `null` when the core cannot read an id: there is no partial
     * safety number, and a number made from nothing would match for everyone.
     */
    fun safetyNumber(myDeviceId: String, theirDeviceId: String): String? =
        computeSafetyNumber(myDeviceId, theirDeviceId)

    /** A fresh invite from this device, signed and checked inside the core. */
    fun mintInvite(userId: String, server: String, accountAddress: ByteArray, use: InviteUse, nowS: Long): Invite =
        synchronized(coreLock) { requireOrchestrator().mintInvite(userId, server, accountAddress, use, nowS) }

    /**
     * Ed25519-signs [message] with this device's signing key, inside the core: the device auth
     * challenge (`device_sign_in_message`). Until 2026-09-29 the key was read out
     * with `getSigningKeyBytes` and signed through the recovery function. Before login the
     * held key record signs (`signBundleDataWithKeys` is the same plain Ed25519 under its first
     * use's name).
     */
    fun signWithDeviceKey(message: ByteArray): ByteArray = synchronized(coreLock) {
        orchestrator?.signWithDeviceKey(message) ?: signBundleDataWithKeys(requireKeyRecord(), message)
    }

    fun close() = synchronized(coreLock) {
        orchestrator?.close()
        orchestrator = null
        keeping = null
        keyRecord = null
        localDeviceId = null
        localIdentityPublic = null
        kyberPrekeysLost = false
        oneTimePrekeysLost = false
    }
}


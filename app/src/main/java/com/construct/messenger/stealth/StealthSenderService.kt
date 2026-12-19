package com.construct.messenger.stealth

import com.construct.messenger.crypto.ServerTrust
import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.auth.AuthSessionManager
import com.construct.messenger.data.local.PeerDeviceRegistry
import com.construct.messenger.invite.AccountAddress
import com.construct.messenger.invite.AccountAddressBook
import com.google.protobuf.ByteString
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import shared.proto.core.v1.EnvelopeOuterClass.ContentType
import shared.proto.core.v1.EnvelopeOuterClass.SealedInner
import shared.proto.services.v1.AuthServiceOuterClass.GetSenderCertificateRequest
import uniffi.construct_core.EnvelopeKind
import uniffi.construct_core.OpenedSealed
import uniffi.construct_core.PrivacyPassPayment
import uniffi.construct_core.privacyPassPayment
import uniffi.construct_core.sealedCopyName
import uniffi.construct_core.sealedSealSenderCert
import uniffi.construct_core.accountAddressRecipient

/**
 * ConstructSEALED — sealed sender (hides sender identity from the server).
 * Mirrors iOS `StealthSenderService`, with all crypto delegated to
 * construct-core FFI (Phase 5: one implementation, one test suite):
 *
 *  - send: [buildSealedInner] — on an established session, the core's session envelope
 *    ([sessionEnvelope]); a first flight sealed whole with our certificate ([firstFlight]);
 *    otherwise seal our SenderCertificate to the recipient's X25519 identity key. Then the real content type and its payment: the recipient's credential, or a Privacy Pass token the core sealed to
 *    the server key;
 *  - receive: [resolveSender] — a session envelope names its writer by the session pair its tag
 *    matches; otherwise unseal and hand the certificate on, unchecked. The core checks the server
 *    signature where it matters — when the certificate opens a session — and the ratchet
 *    authenticates every message on a session that already exists.
 *
 * The session envelope: `decisions/sealed-envelope-keyed-by-the-session.md` (core 0.26.0). The
 * first flight: `decisions/first-flight-sealed-whole.md` (core 0.27).
 */
@Singleton
class StealthSenderService @Inject constructor(
    @ApplicationContext context: Context,
    private val grpcClient: GrpcClient,
    private val authSession: AuthSessionManager,
    private val cryptoManager: CryptoManager,
    private val serverKeys: ServerKeysProvider,
    private val wallet: TokenWalletService,
    private val blindTokens: BlindTokenService,
    private val units: SpendUnits,
    private val addressBook: AccountAddressBook,
    private val intake: IntakeCredentials,
    private val peerDevices: PeerDeviceRegistry,
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_FILE_NAME, Context.MODE_PRIVATE)

    /** Resolved sender identity + the real content type and E2EE payload carried
     * inside SealedInner (the outer envelope's payload is empty for sealed sends).
     * [senderCertificate] is what a first message opens its session from — out of the certificate
     * box, or out of a first flight sealed whole with its wire payload. A session envelope
     * carries none: [envelopeSession] is the session whose tag matched, and [envelopeDevice] the
     * device it is with — the writer. */
    data class ResolvedSender(
        val senderId: String,
        val contentType: ContentType,
        val encryptedPayload: ByteArray,
        val senderCertificate: uniffi.construct_core.SenderCertificate? = null,
        val envelopeSession: String? = null,
        val envelopeDevice: String? = null,
    ) {
        /** The device that wrote the message, as its certificate or its session names it. */
        val senderDeviceId: String get() = senderCertificate?.deviceId ?: envelopeDevice.orEmpty()
    }

    // ── Sender certificate (from identity-service, 24h TTL) ────────────────

    /** Returns cached cert bytes, or fetches a fresh one (5-min expiry leeway). */
    suspend fun getSenderCertificate(): ByteArray {
        loadCachedCert()?.let { return it }
        val response = authSession.withAuthRetry {
            grpcClient.auth.getSenderCertificate(
                GetSenderCertificateRequest.getDefaultInstance(),
            )
        }
        val cert = response.certificate.toByteArray()
        prefs.edit()
            .putString(KEY_CERT, Base64.encodeToString(cert, Base64.NO_WRAP))
            .putLong(KEY_CERT_EXPIRY, response.expiresAt)
            .apply()
        return cert
    }

    /** Call on logout / identity change. */
    fun clearCertCache() {
        prefs.edit().remove(KEY_CERT).remove(KEY_CERT_EXPIRY).apply()
    }

    private fun loadCachedCert(): ByteArray? {
        val expiry = prefs.getLong(KEY_CERT_EXPIRY, 0L)
        if (System.currentTimeMillis() / 1000 >= expiry - CERT_EXPIRY_LEEWAY_S) return null
        return prefs.getString(KEY_CERT, null)?.let { Base64.decode(it, Base64.NO_WRAP) }
    }

    // ── Send path ───────────────────────────────────────────────────────────

    /**
     * Builds SealedInner proto bytes for a sealed send. SealedInner is plaintext to the relay, so
     * [contentType] is limited to [SealedEnvelopeType]; the real type rides in KNST byte 5.
     * Caller checks [StealthPolicy.shouldUseSealedSender] first.
     *
     * With [sessionEnvelope] the inner carries it and nothing else of the message: no certificate
     * box, no `encrypted_payload` — the wire payload is inside it, and the session names the
     * writer. No certificate is fetched for it. [firstFlight] replaces both the same way: the
     * certificate and the wire payload are inside it.
     */
    suspend fun buildSealedInner(
        recipientUserId: String,
        recipientIdentityKey: ByteArray,
        encryptedPayload: ByteArray,
        contentType: SealedEnvelopeType,
        /** The server refused this envelope's payment once: pay with a token this time (see [SealedSend]). */
        afterPaymentRefusal: Boolean = false,
        /** A session envelope the core sealed ([sessionEnvelope], or a DECRYPTION_ERROR it built). */
        sessionEnvelope: ByteArray? = null,
        /** A first flight the core sealed whole ([firstFlight]). */
        firstFlight: ByteArray? = null,
        /** The logical message this envelope is a frame of ([SpendUnits]); `null` pays alone. */
        spendUnit: String? = null,
    ): ByteArray {
        // Named by the bytes it carries, so a copy sent again after a lost answer is the same message
        // to the server (vault `decisions/a-sealed-copy-has-one-id-known-before-it-is-sent.md`). By
        // what was encrypted, not by the envelope around it, which is sealed anew each time; only a
        // DECRYPTION_ERROR the core sealed arrives as an envelope and nothing else.
        val deliveryTag = sealedCopyName(
            if (encryptedPayload.isEmpty() && sessionEnvelope != null) sessionEnvelope else encryptedPayload,
        ).deliveryTag
        val builder = SealedInner.newBuilder()
            // By their address when this device knows it, by the server's id otherwise. Only this
            // field: the token below stays keyed by the account id, because the server resolves
            // the address to that id before it checks anything else.
            .setRecipientUserId(
                accountAddressRecipient(recipientUserId, addressBook.of(recipientUserId)),
            )
            .setContentType(contentType.proto)
            .setDeliveryTag(ByteString.copyFrom(deliveryTag))
            // The one device this envelope is for, derived from the very key it is sealed to — not
            // passed in or looked up, the two ways it could disagree with the ciphertext. Empty is
            // the field's "every active device": until 2026-10-16 every copy Android sealed for a
            // peer's second device also landed in the first one's mailbox, which could not open it
            // (TODO 161). **Canon:** iOS `buildSealedInner` (`recipientDevice`).
            .setRecipientDevice(cryptoManager.deriveDeviceIdFromIdentity(recipientIdentityKey))
        if (sessionEnvelope != null) {
            builder.setSessionEnvelope(ByteString.copyFrom(sessionEnvelope))
        } else if (firstFlight != null) {
            builder.setFirstFlight(ByteString.copyFrom(firstFlight))
        } else {
            builder.setSenderCertCiphertext(ByteString.copyFrom(sealedSealSenderCert(getSenderCertificate(), recipientIdentityKey)))
            builder.setEncryptedPayload(ByteString.copyFrom(encryptedPayload))
        }

        // A credential the recipient issued, instead of a token. Keyed by the account id, not
        // the address above: the server resolves the address to that id before it checks it.
        val intakeTag = intake.sealedTag(recipientUserId)
        // The refused envelope carried the credential only if there was one to carry — the tag is
        // the same for the recipient all epoch. A refused token says nothing of their key.
        if (afterPaymentRefusal && intakeTag != null) intake.noteRejected(recipientUserId)
        val unit = spendUnit?.let { units.unit(recipientUserId, it) }
        // What it pays with is the core's rule (construct-docs todo 378, B2).
        when (privacyPassPayment(intakeTag != null, unit?.second == true, afterPaymentRefusal)) {
            PrivacyPassPayment.CREDENTIAL -> builder.setIntakeTagSealed(ByteString.copyFrom(intakeTag!!))
            PrivacyPassPayment.COVERED -> builder.setTokenSpendId(ByteString.copyFrom(unit!!.first))
            PrivacyPassPayment.TOKEN -> {
                unit?.let { builder.setTokenSpendId(ByteString.copyFrom(it.first)) }
                // Sealed to the server or not at all: a token in the clear is anyone's to spend
                // who reads the relay's traffic. Until core 0.89 Android sent it so.
                val serverKey = serverKeys.tokenEncryptionKey()
                val spent = if (serverKey != null && blindTokens.ensureTokenAvailable()) wallet.spend(serverKey) else null
                if (spent != null) {
                    builder.setTokenNonce(ByteString.copyFrom(spent.nonce))
                    builder.setTokenBytes(ByteString.copyFrom(spent.sealedToken))
                    if (spendUnit != null) units.paid(recipientUserId, spendUnit)
                } else {
                    // Delivered under warn; refused under enforce, and then paid and retried once.
                    val why = if (serverKey == null) "no server token key" else "wallet empty [${blindTokens.lastOutcome}]"
                    Log.w(TAG, "sealed envelope without a token — $why")
                }
                blindTokens.topUpSoon()
            }
        }

        return builder.build().toByteArray()
    }

    /**
     * [wirePayload], a ratchet message to the device [recipientIdentityKey] names, as a session
     * envelope — `null` when it goes with a certificate (a first flight, or a session older than
     * the envelope). **Canon:** iOS `StealthSenderService.buildSealedInner` (the static bridge).
     */
    fun sessionEnvelope(recipientIdentityKey: ByteArray, wirePayload: ByteArray): ByteArray? {
        val device = runCatching { cryptoManager.deriveDeviceIdFromIdentity(recipientIdentityKey) }.getOrNull()
            ?: return null
        return runCatching { cryptoManager.sealEnvelope(device, wirePayload) }
            .onFailure { Log.w(TAG, "session envelope for ${device.take(8)}… not sealed — certificate path", it) }
            .getOrNull()
    }

    /**
     * [wirePayload] as a first flight sealed whole with our certificate, to the device
     * [recipientIdentityKey] names — `null` when it is not a first flight and goes with a
     * certificate. Its PQXDH header carries our ML-KEM identity key, the same on every first
     * flight, and beside a certificate box it let the server tie that key to the account (FF-1).
     * Throws [FirstFlightNotSealed] for a first flight the core cannot seal: that one is not sent at all.
     * **Canon:** iOS `StealthSenderService.buildSealedInner` (the static bridge).
     */
    suspend fun firstFlight(recipientIdentityKey: ByteArray, wirePayload: ByteArray): ByteArray? {
        val device = cryptoManager.deriveDeviceIdFromIdentity(recipientIdentityKey)
        val certificate = getSenderCertificate()
        return runCatching { cryptoManager.sealFirstFlight(device, recipientIdentityKey, wirePayload, certificate) }
            .getOrElse { throw FirstFlightNotSealed(it) }
            ?.also { Log.d(TAG, "first flight to ${device.take(8)}… sealed whole (${it.size}B)") }
    }

    // ── Receive path ────────────────────────────────────────────────────────

    /**
     * Unseals SealedInner bytes and returns the sender, the real content type and the
     * certificate, or null when the box does not open (caller drops the message with a log).
     *
     * The route is the core's (`open_sealed`, construct-docs TODO 140): Kotlin no longer reads
     * `SealedInner` fields or branches on them. Nothing here refuses a certificate — the one
     * decision a certificate carries, whether it may open a session, is the core's
     * (`SenderCertificate::identity_for_opening`), with one rule on both platforms:
     * `decisions/first-message-opens-without-the-server.md`.
     */
    suspend fun resolveSender(sealedInnerBytes: ByteArray): ResolvedSender? {
        return try {
            when (val opened = cryptoManager.openSealed(sealedInnerBytes, serverTrust())) {
                is OpenedSealed.SessionEnvelope -> {
                    val account = peerDevices.accountIdForDevice(opened.writerDevice) ?: run {
                        Log.e(TAG, "envelope writer ${opened.writerDevice.take(8)}… is in no known account")
                        return null
                    }
                    if (opened.retired) {
                        Log.i(TAG, "envelope from ${opened.writerDevice.take(8)}… on a session no longer held — the core answers it")
                    } else {
                        Log.d(TAG, "envelope from ${opened.writerDevice.take(8)}… kind=${opened.kind}")
                    }
                    ResolvedSender(
                        senderId = account,
                        contentType = contentTypeOfEnvelope(opened.kind),
                        encryptedPayload = opened.body,
                        envelopeSession = opened.sessionId,
                        envelopeDevice = opened.writerDevice,
                    )
                }
                is OpenedSealed.FirstFlight -> {
                    Log.d(TAG, "first flight opened (${opened.firstFlightPayload.size}B)")
                    ResolvedSender(
                        senderId = opened.writerAccount,
                        contentType = sealedContentType(opened.contentType),
                        encryptedPayload = opened.firstFlightPayload,
                        senderCertificate = opened.certificate,
                    )
                }
                is OpenedSealed.CertSealed -> ResolvedSender(
                    senderId = opened.writerAccount,
                    contentType = sealedContentType(opened.contentType),
                    encryptedPayload = opened.encryptedPayload,
                    senderCertificate = opened.certificate,
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "unseal failed", e)
            null
        }
    }

    /** What a sender certificate is judged by — handed to the core before each open, since the
     * fetched key and the delegations can arrive or rotate while the app runs. */
    fun serverTrust(): ServerTrust = serverKeys.trust()

    private companion object {
        const val TAG = "StealthSender"
        const val PREFS_FILE_NAME = "stealth_sender_prefs"
        const val KEY_CERT = "sender_cert"
        const val KEY_CERT_EXPIRY = "sender_cert_expiry"
        const val CERT_EXPIRY_LEEWAY_S = 300L
    }
}

/**
 * The core cannot seal this first flight: the session it was written on is no longer the one held
 * with the device. These bytes can never go; the message is encrypted again.
 */
class FirstFlightNotSealed(cause: Throwable) : Exception(cause.message, cause)

/**
 * A DECRYPTION_ERROR is labelled from the envelope; what a ratchet body is, is known only once it
 * has decrypted.
 */
internal fun contentTypeOfEnvelope(kind: EnvelopeKind): ContentType = when (kind) {
    EnvelopeKind.DECRYPTION_ERROR -> ContentType.CONTENT_TYPE_DECRYPTION_ERROR
    EnvelopeKind.RATCHET -> ContentType.CONTENT_TYPE_UNSPECIFIED
}

/** The core returns `SealedInner.content_type` as a byte; a value this build does not know reads
 * as UNSPECIFIED, not a guess. **Canon:** iOS keeps the byte and routes via
 * `ContentTypeRouting.kind(for:)`, which answers UNKNOWN for anything it does not know. */
internal fun sealedContentType(value: UByte): ContentType =
    ContentType.forNumber(value.toInt()) ?: ContentType.CONTENT_TYPE_UNSPECIFIED

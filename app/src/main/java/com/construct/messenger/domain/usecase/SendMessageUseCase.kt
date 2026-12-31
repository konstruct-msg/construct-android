package com.construct.messenger.domain.usecase

import com.construct.messenger.util.ServerMessageOrder
import com.construct.messenger.devicelink.AccountKeyService
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.api.MessagingService
import com.construct.messenger.data.api.SendFailureReading
import com.construct.messenger.data.repository.SuspendedAccount
import com.construct.messenger.data.local.HeldCopyStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.SessionStateStore
import com.construct.messenger.data.local.ChatStore
import com.construct.messenger.data.local.ensure
import com.construct.messenger.data.local.ensureForPeer
import com.construct.messenger.data.local.MessageStore
import com.construct.messenger.data.local.MessageRecord
import com.construct.messenger.data.local.ContactStore
import com.construct.messenger.data.model.DeliveryStatus
import com.construct.messenger.data.model.ReplyRef
import com.construct.messenger.service.MediaPreviewText
import com.construct.messenger.service.of
import com.construct.messenger.service.OrchestratorGateway
import com.construct.messenger.service.DeviceSetAnswers
import com.construct.messenger.service.OwedCopies
import com.construct.messenger.service.ServerMessageIds
import com.construct.messenger.service.SessionManager
import com.construct.messenger.stealth.FirstFlightNotSealed
import com.construct.messenger.stealth.OwnDeviceCopy
import com.construct.messenger.stealth.StealthPolicy
import com.construct.messenger.stealth.SealedEnvelopeType
import com.construct.messenger.stealth.SealedSend
import com.construct.messenger.stealth.StealthSenderService
import com.construct.messenger.data.local.refreshChatPreview
import com.construct.messenger.data.local.applyEdit
import com.construct.messenger.util.EditWire
import com.construct.messenger.util.KnstFrame
import com.construct.messenger.util.MediaWire
import com.construct.messenger.util.TextWire
import com.construct.messenger.util.SenderSyncRouting
import java.util.UUID
import kotlin.random.Random
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import shared.proto.core.v1.EnvelopeOuterClass
import shared.proto.core.v1.EnvelopeOuterClass.ContentType
import uniffi.construct_core.CfeAction
import uniffi.construct_core.CfeIncomingEvent
import uniffi.construct_core.DeliveryAudience
import uniffi.construct_core.DeliveryTarget
import uniffi.construct_core.LocalHeldFrame
import uniffi.construct_core.OutgoingKind

sealed interface SendOutcome {
    data class Sent(val messageId: String) : SendOutcome
    data class Failed(val messageId: String, val reason: String) : SendOutcome
    /** No device has it yet: its copies wait in the outbox for a session the core is opening (todo 305). */
    data class Queued(val messageId: String) : SendOutcome
}

/**
 * 1:1 text send — one copy per device of the recipient, and no privileged one.
 *
 * **Canon:** iOS `OutboundMessagePipeline.sendToRecipientDevices` (`construct-messenger@4a74c013`).
 *
 * 1. Optimistic stored row (SENDING).
 * 2. `MessageContent` proto → KNST frame (type in byte 5). A reply is a `QuotedMessage`
 *    on that text — id and a 200-character preview — and is not a field of the envelope.
 * 3. Ensure a Double-Ratchet session with the pinned device (prekey fetch is destructive — only
 *    if missing). This is establishment, not addressing: the set below is what the send reaches.
 * 4. The recipient's device set — the registry, corrected by the directory — handed to the core's
 *    `plan_send` with nothing marked as already covered.
 * 5. Per device: CFE `OutgoingMessage` → `SendEncryptedMessage`. The session blob is persisted
 *    **before** the unary send (sender-state-durability-before-send).
 * 6. Per device: sealed to *that* device's identity key, named `<base>-fd-<tag>`, retried shortly on
 *    a retryable refusal that names no time. Fail closed — never identified-downgrade when stealth
 *    is on.
 * 7. The row's status is a fold: SENT once any copy is accepted, FAILED when none is.
 */
/** What [SendMessageUseCase.resend] or [SendMessageUseCase.sendOwed] did: [FAILED] is worth another try, [NOT_OURS] is not. */
enum class ResendOutcome { SENT, NOT_OURS, FAILED }

class SendMessageUseCase @Inject constructor(
    private val keystoreManager: KeystoreManager,
    private val sessionManager: SessionManager,
    private val orchestrator: OrchestratorGateway,
    private val cryptoManager: CryptoManager,
    private val messagingService: MessagingService,
    private val stealthPolicy: StealthPolicy,
    private val stealthSender: StealthSenderService,
    private val sealedSend: SealedSend,
    private val messages: MessageStore,
    private val chats: ChatStore,
    private val contacts: ContactStore,
    private val sessionStateStore: SessionStateStore,
    private val serverMessageIds: ServerMessageIds,
    private val heldCopies: HeldCopyStore,
    private val mediaPreview: MediaPreviewText,
    private val owedCopies: OwedCopies,
    private val suspended: SuspendedAccount,
    private val deviceSets: DeviceSetAnswers = DeviceSetAnswers(),
) {
    suspend operator fun invoke(contactId: String, text: String, reply: ReplyRef? = null, turn: SendTurn = SendTurn.NOW): SendOutcome {
        val body = text.trim()
        require(body.isNotEmpty()) { "empty message" }

        val myId = keystoreManager.getUserId()
            ?: return SendOutcome.Failed("", "not authenticated")
        if (isOurs(contactId, myId)) return SendOutcome.Failed("", OWN_ACCOUNT)
        require(cryptoManager.isMessagingReady) { "orchestrator not ready" }

        val messageId = UUID.randomUUID().toString().lowercase()
        val timestampMs = System.currentTimeMillis()
        persistOutgoing(myId, contactId, messageId, body, timestampMs, DeliveryStatus.SENDING, reply)
        return turn.go { deliver(myId, contactId, messageId, timestampMs, TextWire.encode(body, reply)) }
    }

    /**
     * A call signal (iOS `CallManager.sendCallSignalProto`): [frame] — a `WebRTCSignal` in a type-12
     * KNST frame — through the core's `OutgoingCallSignal` to the peer's **pinned** device, then
     * the same send as a message: sealed while stealth is on and never sent identified then, the
     * same retries. To the pinned device only, as on iOS: a person's second device does not ring
     * (`decisions/a-peer-is-a-set-of-devices.md` — that is a decision of its own).
     *
     * True when the server took it. No row is written: a signal is not a message. Whether a
     * suspended account may call is asked where a call starts (`CallManager`); one already up goes on.
     */
    suspend fun sendCallSignal(peerAccountId: String, deviceId: String, messageId: String, frame: ByteArray): Boolean {
        val myId = keystoreManager.getUserId() ?: return false
        if (!cryptoManager.isMessagingReady) return false
        return try {
            // That device's ratchet and that device's key: the seal names the device it is for
            // (`SealedInner.recipient_device`), and a copy sealed to one never opens on another.
            val device = sessionManager.ensureSessionForDevice(peerAccountId, deviceId)
            val actions = orchestrator.handleEvent(CfeIncomingEvent.OutgoingCallSignal(device.deviceId, messageId, frame))
            persistSessionActions(actions)
            actions.filterIsInstance<CfeAction.NotifyError>().forEach { Log.w(TAG, "call signal: core [${it.code}] ${it.message}") }
            val payload = actions.filterIsInstance<CfeAction.SendEncryptedMessage>().firstOrNull { it.to == device.deviceId }?.payload
                ?: return false
            val result = sendOneCopy(
                myId = myId,
                accountId = peerAccountId,
                wireMessageId = messageId,
                timestampMs = System.currentTimeMillis(),
                encrypted = payload,
                identityPublic = device.identityPublic,
            )
            result?.success == true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "call signal ${messageId.take(8)}… to ${peerAccountId.take(8)}… failed", e)
            false
        }
    }

    /**
     * The devices of [peerAccountId] a call offer goes to, as the core plans them: the recipient
     * set of an ordinary send with no own-device copies — our siblings do not ring on a call we
     * make (vault `decisions/a-call-rings-every-device.md`).
     */
    suspend fun callRecipientDevices(peerAccountId: String): List<String> {
        val pinned = sessionManager.ensureSession(peerAccountId)
        return cryptoManager.planSend(
            recipientDeviceIds = recipientDeviceSet(peerAccountId, pinned).map { it.deviceId },
            ownDeviceIds = emptyList(),
            ourDeviceId = "",
            recipientIsSelf = false,
        ).filter { it.audience == DeliveryAudience.RECIPIENT }.map { it.deviceId }
    }

    /**
     * A sticker: `MessageContent.sticker`, a reference of about 40 bytes inside the ciphertext —
     * no upload, the ordinary text path (iOS `ChatSendCoordinator.sendSticker`). No quote travels
     * with it: `StickerRef` has no field for one, on iOS either.
     */
    suspend fun sendSticker(contactId: String, ref: com.construct.messenger.stickers.StickerReference, turn: SendTurn = SendTurn.NOW): SendOutcome {
        val myId = keystoreManager.getUserId() ?: return SendOutcome.Failed("", "not authenticated")
        if (isOurs(contactId, myId)) return SendOutcome.Failed("", OWN_ACCOUNT)
        if (!cryptoManager.isMessagingReady) return SendOutcome.Failed("", "orchestrator not ready")
        val messageId = UUID.randomUUID().toString().lowercase()
        val timestampMs = System.currentTimeMillis()
        persistOutgoing(myId, contactId, messageId, "", timestampMs, DeliveryStatus.SENDING, null, MediaWire.sticker(ref))
        val content = shared.proto.messaging.v1.Content.MessageContent.newBuilder().setSticker(ref.toWire()).build().toByteArray()
        return turn.go { deliver(myId, contactId, messageId, timestampMs, content) }
    }

    /**
     * An outgoing message with media, shown before it is sent: the row the bubble reads, in
     * SENDING, while its media uploads (`SendMediaUseCase`). [media] names the staged copies.
     */
    suspend fun persistMedia(contactId: String, messageId: String, timestampMs: Long, media: MediaWire.Stored, reply: ReplyRef?) {
        val myId = keystoreManager.getUserId() ?: error("not authenticated")
        check(!isOurs(contactId, myId)) { OWN_ACCOUNT }
        persistOutgoing(myId, contactId, messageId, media.caption, timestampMs, DeliveryStatus.SENDING, reply, media)
    }

    /** The uploaded media, by the ids the store gave it, in place of the staged ones. */
    suspend fun replaceMedia(messageId: String, media: MediaWire.Stored) {
        messages.setMedia(messageId, media.kind, media.bytes)
    }

    suspend fun markFailed(messageId: String) {
        messages.setDeliveryStatus(messageId, DeliveryStatus.FAILED)
    }

    suspend fun markSending(messageId: String) {
        messages.setDeliveryStatus(messageId, DeliveryStatus.SENDING)
    }

    /** One of our messages in the chat with [contactId] that no device took — what Retry may send. */
    suspend fun failedRow(contactId: String, messageId: String): MessageRecord? {
        if (keystoreManager.getUserId() == null) return null
        val chatId = chats.forPeer(contactId)?.id ?: return null
        val row = messages.get(messageId) ?: return null
        return row.takeIf {
            it.isSentByMe && it.contentType == 0 && it.chatId == chatId && !it.isClosed &&
                it.deliveryStatus == DeliveryStatus.FAILED
        }
    }

    /**
     * Retry ([failedRow]): the same message, under the same id, sent again — iOS
     * `MessageRetryManager`. Its text with its quote, or its media once uploaded.
     */
    suspend fun retry(contactId: String, row: MessageRecord, turn: SendTurn = SendTurn.NOW): SendOutcome {
        val content = resendableContent(row) ?: return SendOutcome.Failed(row.id, "nothing to send")
        messages.setDeliveryStatus(row.id, DeliveryStatus.SENDING)
        return deliverPrepared(contactId, row.id, row.timestampMs, content, turn)
    }

    /**
     * Send [content] as the row [messageId] already written, on its [turn]; its status follows the
     * answer. Whether the core is up is asked when the turn comes, not before the wait.
     */
    suspend fun deliverPrepared(
        contactId: String,
        messageId: String,
        timestampMs: Long,
        content: ByteArray,
        turn: SendTurn = SendTurn.NOW,
    ): SendOutcome = turn.go {
        val myId = keystoreManager.getUserId() ?: return@go SendOutcome.Failed(messageId, "not authenticated")
        if (!cryptoManager.isMessagingReady) return@go SendOutcome.Failed(messageId, "orchestrator not ready")
        deliver(myId, contactId, messageId, timestampMs, content)
    }

    private suspend fun deliver(
        myId: String,
        contactId: String,
        messageId: String,
        timestampMs: Long,
        content: ByteArray,
    ): SendOutcome {
        return try {
            if (isOurs(contactId, myId)) {
                messages.setDeliveryStatus(messageId, DeliveryStatus.FAILED)
                return SendOutcome.Failed(messageId, OWN_ACCOUNT)
            }
            // Nothing is opened here: each copy asks for its own device's session below, through
            // the core's machine. Two sends at once to a device with none used to open it twice
            // here, account-wide, before either knew the other (todo 305). The pinned device is
            // only the offline answer for the set when the key server cannot be reached.
            val pinned = sessionManager.resolveTarget(contactId)
            val tally = deliverCopies(OutgoingKind.WORDS, myId, contactId, messageId, timestampMs, content, pinned, hasRow = true)
            if (tally.recipientAccepted > 0) {
                // `sent` has always meant "in the person's mailbox", and one accepted copy puts
                // it there. Devices that refused are named in the log, not in the row — a per
                // device status needs a per device carrier, which the store does not have yet.
                messages.setDeliveryStatus(messageId, DeliveryStatus.SENT)
                // Out of the pending place at the bottom, into the server's order — which may put
                // a message that arrived meanwhile after it, so the list follows.
                tally.orderKey?.let {
                    messages.setOrderKey(messageId, it)
                    messages.get(messageId)?.let { row -> messages.refreshChatPreview(chats, row.chatId, mediaPreview::of) }
                }
                // The devices that refused are the retry's (TODO 155) — only them: another copy to
                // one that took it would show the message twice.
                if (tally.owed.isEmpty()) {
                    owedCopies.settled(messageId, contactId)
                } else {
                    owedCopies.owed(messageId, contactId, myId, tally.owed, late = tally.waiting + tally.unanswered)
                }
                SendOutcome.Sent(messageId)
            } else if (tally.waiting.isNotEmpty() || tally.unanswered.isNotEmpty()) {
                // Waiting is not failing: the open another send was granted answers these copies,
                // and the retry sends them over it ([FanoutRetries.openAnswered]). Nor is a copy the
                // path cut off (todo 321, the core's `after_send_failure`): the retry sends it again.
                messages.setDeliveryStatus(messageId, DeliveryStatus.QUEUED)
                owedCopies.owed(messageId, contactId, myId, tally.owed, late = tally.waiting + tally.unanswered)
                SendOutcome.Queued(messageId)
            } else {
                messages.setDeliveryStatus(messageId, DeliveryStatus.FAILED)
                SendOutcome.Failed(messageId, tally.lastError)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "send failed ${messageId.take(8)}…", e)
            messages.setDeliveryStatus(messageId, DeliveryStatus.FAILED)
            SendOutcome.Failed(messageId, e.message ?: "send failed")
        }
    }

    /**
     * Our own account is not a peer: no session with ourselves, no chat, nothing sent (iOS
     * `OutboundSessionService`, `validation(.selfSend)`; `decisions/notes-stay-on-the-device.md`).
     * A send to it came back to this device as a message from ourselves, so each showed twice.
     */
    private fun isOurs(contactId: String, myId: String): Boolean = contactId.equals(myId, ignoreCase = true)

    /** Signed in and the core up: a send can go now. */
    fun isReady(): Boolean = keystoreManager.getUserId() != null && cryptoManager.isMessagingReady

    /**
     * Send one of our own messages again, to one device of [contactId] — the answer to the core's
     * `ResendMessage`: that device could not read [messageId] (a DECRYPTION_ERROR named it). If
     * the core retired our state with the device, the copy opens a new one on the way. Always
     * encrypted again: the bytes that device has are the ones it could not read.
     *
     * The same per-device path as a send, and only to [deviceId]: the account's other devices
     * read their copies. Text, and media from the wire message its row keeps — iOS resends text
     * only, keeping no plaintext of media. Until
     * 2026-09-27 nothing on Android resent anything; a message lost to a broken session stayed
     * lost (`decisions/sessions-renew-by-sending.md`). Canon: iOS
     * `SessionCoordinator.resendAfterDecryptionError`.
     */
    suspend fun resend(contactId: String, deviceId: String, messageId: String): ResendOutcome =
        sendRow(OutgoingKind.UPKEEP, contactId, deviceId, messageId, encryptAgain = true)

    /**
     * Send the copy of [messageId] one device of [contactId] is still owed
     * ([com.construct.messenger.service.FanoutRetries], TODO 155): what is held of it, as it was
     * encrypted — the server may have taken it and only the answer was lost. Encrypted here when
     * nothing is held: the copy waited for a session and was never written.
     */
    suspend fun sendOwed(contactId: String, deviceId: String, messageId: String): ResendOutcome =
        sendRow(OutgoingKind.WORDS, contactId, deviceId, messageId, encryptAgain = false)

    private suspend fun sendRow(purpose: OutgoingKind, contactId: String, deviceId: String, messageId: String, encryptAgain: Boolean): ResendOutcome {
        if (!suspended.allows(purpose)) return ResendOutcome.FAILED
        val myId = keystoreManager.getUserId() ?: return ResendOutcome.FAILED
        // The peer names the id it received, which for a sealed copy is the server's.
        val localId = serverMessageIds.localId(messageId)
        if (isOurs(contactId, myId)) return ResendOutcome.NOT_OURS
        val row = messages.get(localId)
        val content = row?.let(::resendableContent)
        // What a past account of this chat was sent is not the peer's to ask for, nor is a copy.
        if (row == null || !row.isSentByMe || row.contentType != 0 || content == null || row.isClosed ||
            row.chatId != chats.forPeer(contactId)?.id
        ) {
            Log.i(TAG, "resend ${messageId.take(8)}… for ${deviceId.take(8)}… — no message of ours to resend here")
            return ResendOutcome.NOT_OURS
        }
        return try {
            val peer = sessionManager.ensureSessionForDevice(contactId, deviceId)
            val tag = cryptoManager.deviceCopyTag(row.id, deviceId, peer.identityPublic)
            val result = sendFrames(
                frames = framesOf(content, row.id, isOwnReplica = false, partner = contactId),
                wireIdBase = "${row.id}-fd-$tag",
                deviceId = deviceId,
                myId = myId,
                accountId = contactId,
                localId = row.id,
                hasRow = true,
                encryptAgain = encryptAgain,
                timestampMs = row.timestampMs,
                identityPublic = peer.identityPublic,
            )
            val sent = result?.success == true
            Log.i(TAG, "resend ${messageId.take(8)}… to ${deviceId.take(8)}… — ${if (sent) "sent" else "failed"}")
            if (sent && row.deliveryStatus == DeliveryStatus.QUEUED) {
                // The first copy of a message that waited for its session: now in the mailbox.
                messages.setDeliveryStatus(row.id, DeliveryStatus.SENT)
                result?.orderKey?.let {
                    messages.setOrderKey(row.id, it)
                    messages.refreshChatPreview(chats, row.chatId, mediaPreview::of)
                }
            }
            if (sent) ResendOutcome.SENT else ResendOutcome.FAILED
        } catch (e: CancellationException) {
            throw e
        } catch (e: SessionManager.OpenInFlight) {
            Log.i(TAG, "resend ${messageId.take(8)}… to ${deviceId.take(8)}… waits for the open")
            ResendOutcome.FAILED
        } catch (e: Exception) {
            Log.w(TAG, "resend ${messageId.take(8)}… to ${deviceId.take(8)}… threw", e)
            ResendOutcome.FAILED
        }
    }

    /**
     * The retry gave up on [messageId]'s copies. A message no device took, waiting for a session
     * that never opened, is not sent: it says so, and the person can retry it.
     */
    suspend fun givenUp(messageId: String) {
        val row = messages.get(messageId) ?: return
        if (row.deliveryStatus == DeliveryStatus.QUEUED) messages.setDeliveryStatus(row.id, DeliveryStatus.FAILED)
    }

    /**
     * What [row] was sent as, again: its text with its quote, or its media — which iOS cannot
     * resend, keeping no plaintext of it; the row here holds the wire message. Null when there is
     * nothing to send, or the media never finished uploading.
     */
    private fun resendableContent(row: MessageRecord): ByteArray? {
        val reply = row.replyToId?.let { ReplyRef(it, row.replyPreview.orEmpty(), row.replyMediaType) }
        val payload = row.mediaPayload
        if (row.mediaType != null && payload != null) {
            val media = MediaWire.decode(row.mediaType, payload) ?: return null
            if (MediaWire.isStaged(media)) return null
            return MediaWire.content(row.mediaType, payload)
        }
        return row.text.takeIf { it.isNotEmpty() }?.let { TextWire.encode(it, reply) }
    }

    /**
     * Our profile to every device of [contactId] (iOS `ProfileShareViewModel.deliver`): [payload],
     * a `ProfileShare`, as a content-type-29 KNST frame under a fresh id, per device, as a message
     * is — the type lives inside the ciphertext; the envelope stays generic. Not to our own devices,
     * as on iOS: it is about us, they already know. No row is written. True when a device of theirs
     * took it.
     */
    suspend fun shareProfile(contactId: String, payload: ByteArray): Boolean {
        val myId = keystoreManager.getUserId() ?: return false
        if (!cryptoManager.isMessagingReady || isOurs(contactId, myId)) return false
        val id = UUID.randomUUID()
        return try {
            val pinned = sessionManager.ensureSession(contactId)
            val tally = deliverCopies(
                OutgoingKind.WORDS, myId, contactId, id.toString(), System.currentTimeMillis(), payload, pinned,
                recipientsOnly = true, contentType = ContentType.CONTENT_TYPE_PROFILE_VALUE,
            )
            Log.i(TAG, "profile to ${contactId.take(8)}… — ${tally.recipientAccepted} device(s) took it")
            tally.recipientAccepted > 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "profile to ${contactId.take(8)}… failed", e)
            false
        }
    }

    /**
     * How far this account has read its chats ([payload], `ReadMarkers`), to its own other devices
     * only (TODO 153): a content-type-30 frame inside, SENDER_SYNC outside, like any own copy. The
     * addressee is this account and nothing else, so no path here reaches a contact; the core's
     * plan is empty when this is the only device. True when a device of ours took it or there is
     * none to tell; false when it should be tried again ([com.construct.messenger.readsync.ReadSyncOutbox]).
     */
    suspend fun sendReadMarkers(payload: ByteArray): Boolean {
        val myId = keystoreManager.getUserId() ?: return false
        if (!cryptoManager.isMessagingReady) return false
        val tally = deliverCopies(
            OutgoingKind.OWN_DEVICES, myId, myId, UUID.randomUUID().toString(), System.currentTimeMillis(), payload, pinned = null,
            replicaContentType = KnstFrame.TYPE_READ_SYNC,
        )
        Log.i(TAG, "read markers — ${tally.replicaAccepted} own device(s) took them")
        return tally.replicaAccepted > 0 || tally.lastError == NO_DEVICE
    }

    /**
     * The account's intake key, as a contact card (27), to our own other devices not in
     * [skipping] — a device linked since, or every one of them after the key changed. Framed as
     * read markers are: a type-27 frame inside, SENDER_SYNC outside, so the receiver takes it as
     * our own key only off a session with one of our devices. Returns the devices that took it.
     * **Canon:** iOS `MultiDeviceSendCoordinator.sendOwnContactCard`.
     */
    suspend fun sendOwnContactCard(card: ByteArray, skipping: Set<String>): List<String> {
        val myId = keystoreManager.getUserId() ?: return emptyList()
        if (!cryptoManager.isMessagingReady) return emptyList()
        val tally = deliverCopies(
            OutgoingKind.OWN_DEVICES, myId, myId, UUID.randomUUID().toString(), System.currentTimeMillis(), card, pinned = null,
            replicaContentType = ContentType.CONTENT_TYPE_CONTACT_CARD_VALUE,
            toOwn = { it !in skipping },
        )
        return tally.reachedOwn
    }

    /**
     * A letter about the account's key to [devices], our own and no others: framed as read markers
     * are. True when every one of them took it. **Canon:** iOS
     * `MultiDeviceSendCoordinator.sendAccountKeyFrame`.
     */
    suspend fun sendAccountKeyLetter(letter: AccountKeyService.Letter, body: ByteArray, devices: Set<String>): Boolean {
        val myId = keystoreManager.getUserId() ?: return false
        if (!cryptoManager.isMessagingReady || devices.isEmpty()) return false
        val named = devices.mapTo(HashSet()) { it.lowercase() }
        val tally = deliverCopies(
            OutgoingKind.OWN_DEVICES, myId, myId, UUID.randomUUID().toString(), System.currentTimeMillis(), body, pinned = null,
            replicaContentType = when (letter) {
                AccountKeyService.Letter.KEY -> KnstFrame.TYPE_ACCOUNT_KEY
                AccountKeyService.Letter.REQUEST -> KnstFrame.TYPE_ACCOUNT_KEY_REQUEST
            },
            toOwn = { it in named },
        )
        return tally.reachedOwn.mapTo(HashSet()) { it.lowercase() } == named
    }

    /**
     * Edit one of our own text messages, or a photo's caption. Same fan-out as a send, different payload:
     * `MessageContent.edit` names the row, and no new row is written. The local
     * text changes only after a recipient copy is accepted — a failure leaves the
     * original in place, as on iOS.
     */
    suspend fun edit(contactId: String, targetMessageId: String, newText: String): SendOutcome {
        val body = newText.trim()
        if (body.isEmpty()) return SendOutcome.Failed(targetMessageId, "empty message")
        val myId = keystoreManager.getUserId()
            ?: return SendOutcome.Failed(targetMessageId, "not authenticated")
        if (!cryptoManager.isMessagingReady) {
            return SendOutcome.Failed(targetMessageId, "orchestrator not ready")
        }
        val row = messages.get(targetMessageId)
            ?: return SendOutcome.Failed(targetMessageId, "missing")
        if (!row.isSentByMe) return SendOutcome.Failed(targetMessageId, "not author")
        if (row.isClosed) return SendOutcome.Failed(targetMessageId, "of a past account, or a copy")

        return when (val outcome = sendAction(myId, contactId, EditWire.encode(row.id, body), "edit")) {
            is SendOutcome.Sent -> {
                messages.applyEdit(row, body)
                messages.refreshChatPreview(chats, row.chatId, mediaPreview::of)
                outcome
            }
            is SendOutcome.Failed -> SendOutcome.Failed(targetMessageId, outcome.reason)
            // An action is not kept in the outbox: one no device took is not sent.
            is SendOutcome.Queued -> SendOutcome.Failed(targetMessageId, "not sent")
        }
    }

    /**
     * A reaction: `MessageContent.reaction` ([ReactionWire]) through the same fan-out as an edit,
     * our own devices included. No row is written here — the caller has already applied it to the
     * reaction store and puts the old one back on a failure.
     */
    suspend fun react(contactId: String, content: ByteArray): SendOutcome {
        val myId = keystoreManager.getUserId() ?: return SendOutcome.Failed("", "not authenticated")
        if (!cryptoManager.isMessagingReady) return SendOutcome.Failed("", "orchestrator not ready")
        return sendAction(myId, contactId, content, "reaction")
    }

    /**
     * Something said about a message already sent (an edit, a reaction), under a fresh action id.
     * Sent when a recipient device took it.
     */
    private suspend fun sendAction(myId: String, contactId: String, content: ByteArray, label: String): SendOutcome {
        val actionId = UUID.randomUUID().toString().lowercase()
        val timestampMs = System.currentTimeMillis()
        return try {
            if (isOurs(contactId, myId)) return SendOutcome.Failed(actionId, OWN_ACCOUNT)
            val pinned = sessionManager.ensureSession(contactId)
            val tally = deliverCopies(OutgoingKind.WORDS, myId, contactId, actionId, timestampMs, content, pinned)
            if (tally.recipientAccepted == 0) return SendOutcome.Failed(actionId, tally.lastError)
            SendOutcome.Sent(actionId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "$label failed ${actionId.take(8)}…", e)
            SendOutcome.Failed(actionId, e.message ?: "$label failed")
        }
    }

    private data class DeliveryTally(
        val recipientAccepted: Int,
        val replicaAccepted: Int,
        val lastError: String,
        /** The server's order of the first recipient copy it took — where the message now sits. */
        val orderKey: String? = null,
        /** Recipient devices the plan named that did not take their copy. */
        val owed: List<String> = emptyList(),
        /** Our own devices that took their copy. */
        val reachedOwn: List<String> = emptyList(),
        /** Recipient devices whose session another send is opening: their copies wait for it (in [owed] too). */
        val waiting: List<String> = emptyList(),
        /** Recipient devices whose copy got no answer: the path failed, not the message (in [owed] too). */
        val unanswered: List<String> = emptyList(),
    )

    /**
     * One copy per device, through one sender.
     *
     * §B item 1 of `decisions/a-peer-is-a-set-of-devices`, the Android twin of the iOS change
     * `construct-messenger@4a74c013`. Until now a message reached one of the recipient's devices
     * by an ordinary send — addressed to the account, sealed to the pinned key, retried, its
     * answer the row's status — and every other device by a fan-out with no retry, no status and
     * a different naming. The second device of anyone was a second-class recipient.
     *
     * Every recipient copy now looks the same: named `<base>-fd-<tag>`, sealed to *that* device's
     * identity key, retried the same way. Nothing is privileged, so nothing can be already
     * covered — `plan_send` lost the parameter that used to say so, once this was the last caller
     * relying on it.
     *
     * [purpose] has no default: every send says what it is for, because a suspended account may
     * make some of them and the server cannot refuse the rest ([SuspendedAccount]).
     */
    private suspend fun deliverCopies(
        purpose: OutgoingKind,
        myId: String,
        contactId: String,
        baseMessageId: String,
        timestampMs: Long,
        content: ByteArray,
        /** The contact's pinned device, the offline answer for its set; null when none is known, or [contactId] is this account. */
        pinned: SessionManager.SessionPeer?,
        recipientsOnly: Boolean = false,
        /** What a recipient's frames say they carry; an ordinary message is type 1. */
        contentType: Int = KnstFrame.TYPE_E2EE_SIGNAL,
        /**
         * What our own devices' frames carry: a copy of the message (23, `SSR1 ‖ content`), or a
         * type of their own — read markers (30) — framed as they are.
         */
        replicaContentType: Int = KnstFrame.TYPE_SENDER_SYNC,
        /** Which of our own devices this is for, by lowercase id. */
        toOwn: (String) -> Boolean = { true },
        /** [baseMessageId] is a stored message: the recipients' copies are held until taken. */
        hasRow: Boolean = false,
    ): DeliveryTally {
        if (!suspended.allows(purpose)) {
            Log.i(TAG, "${baseMessageId.take(8)}… not sent — the account is suspended")
            return DeliveryTally(0, 0, SUSPENDED)
        }
        val ourDeviceId = cryptoManager.currentDeviceId()
            ?: return DeliveryTally(0, 0, "no device id")
        val recipientIsSelf = contactId == myId
        // `own_devices_only` (knst_content_types.json): never to a contact, by construction.
        check(!KnstFrame.isOwnDevicesOnly(contentType)) { "type $contentType is for own devices only" }
        if (replicaContentType != KnstFrame.TYPE_SENDER_SYNC) check(recipientIsSelf) { "type $replicaContentType addressed to a contact" }
        val recipientDevices =
            if (recipientIsSelf) emptyList() else recipientDeviceSet(contactId, pinned)
        val ownBundles = if (recipientsOnly) {
            emptyList()
        } else {
            ownDeviceSet(myId).filter { toOwn(it.deviceId.lowercase()) }
        }

        val targets = cryptoManager.planSend(
            recipientDeviceIds = recipientDevices.map { it.deviceId },
            ownDeviceIds = ownBundles.map { it.deviceId },
            ourDeviceId = ourDeviceId,
            recipientIsSelf = recipientIsSelf,
        )
        if (targets.isEmpty()) return DeliveryTally(0, 0, NO_DEVICE)

        val identityByDevice = HashMap<String, ByteArray>()
        recipientDevices.forEach { identityByDevice[it.deviceId] = it.identityPublic }
        ownBundles.forEach { identityByDevice[it.deviceId] = it.identityPublic }

        var recipientAccepted = 0
        var replicaAccepted = 0
        var lastError = "send failed"
        var orderKey: String? = null
        val owed = mutableListOf<String>()
        val reachedOwn = mutableListOf<String>()
        val waiting = mutableListOf<String>()
        val unanswered = mutableListOf<String>()
        // The answer each sealed recipient copy carries about the recipient's devices (empty
        // from an identified send, an older server, another server).
        val answers = mutableListOf<List<String>>()

        suspend fun deliver(target: DeliveryTarget) {
            val isOwnReplica = target.audience == DeliveryAudience.OWN_REPLICA
            // The certificate names the device that wrote a copy, and every copy carries it: nothing
            // else says which session it is read on, and whether the sibling still holds this
            // session is its knowledge, not ours. Without one no copy is written, before a session
            // is opened or the ratchet moves.
            val ownCopyCertificate = if (isOwnReplica) {
                runCatching { OwnDeviceCopy.certificateFrom(stealthSender.getSenderCertificate()) }
                    .getOrElse {
                        Log.w(TAG, "no sender certificate — no copy for ${target.deviceId.take(8)}…", it)
                        lastError = "no sender certificate"
                        return
                    }
            } else {
                null
            }
            val accountId = if (isOwnReplica) myId else contactId
            val peer = runCatching {
                sessionManager.ensureSessionForDevice(accountId, target.deviceId)
            }.getOrElse {
                if (it is CancellationException) throw it
                if (it is SessionManager.OpenInFlight) {
                    // Counted by scripts/verify.sh --device.
                    Log.i(TAG, "copy for ${target.deviceId.take(8)}… waits for the open")
                    if (!isOwnReplica) {
                        waiting += target.deviceId
                        owed += target.deviceId
                    }
                    return
                }
                Log.w(TAG, "session init failed ${target.deviceId.take(8)}…", it)
                lastError = "session init failed"
                if (!isOwnReplica) owed += target.deviceId
                return
            }
            val identity = identityByDevice[target.deviceId] ?: peer.identityPublic
            if (identity.isEmpty()) {
                // Fail closed rather than seal to nothing: with stealth on an empty key is an
                // identified downgrade wearing a seal's name, and with stealth off it is a copy
                // the named device could never verify.
                Log.w(TAG, "identity missing ${target.deviceId.take(8)}… — copy skipped")
                lastError = "no identity key"
                if (!isOwnReplica) owed += target.deviceId
                return
            }
            val tag = runCatching {
                cryptoManager.deviceCopyTag(baseMessageId, target.deviceId, identity)
            }.getOrElse {
                Log.w(TAG, "copy tag failed ${target.deviceId.take(8)}…", it)
                lastError = "tag failed"
                if (!isOwnReplica) owed += target.deviceId
                return
            }
            val result = sendFrames(
                frames = framesOf(content, baseMessageId, isOwnReplica, partner = contactId, contentType, replicaContentType),
                wireIdBase = baseMessageId + if (isOwnReplica) "-ss-$tag" else "-fd-$tag",
                deviceId = target.deviceId,
                myId = myId,
                accountId = accountId,
                localId = if (isOwnReplica) null else baseMessageId,
                hasRow = hasRow,
                timestampMs = timestampMs,
                identityPublic = identity,
                ownCopyCertificate = ownCopyCertificate,
            )
            if (!isOwnReplica && result != null) answers += result.recipientActiveDevices
            if (result?.success == true) {
                if (isOwnReplica) {
                    replicaAccepted++
                    reachedOwn += target.deviceId
                } else {
                    recipientAccepted++
                }
                if (!isOwnReplica && orderKey == null) orderKey = result.orderKey
            } else {
                lastError = result?.errorCode?.ifEmpty { "send failed" } ?: "send failed"
                if (result?.unanswered == true) {
                    // Counted by scripts/verify.sh --device.
                    Log.w(TAG, "copy unanswered ${target.deviceId.take(8)}… $lastError — waits for a path")
                    if (!isOwnReplica) unanswered += target.deviceId
                } else {
                    Log.w(TAG, "copy rejected ${target.deviceId.take(8)}… $lastError")
                }
                if (!isOwnReplica) owed += target.deviceId
            }
        }

        for (target in targets) deliver(target)

        // The answers name the devices the server holds. One the plan did not have gets its copy
        // of this message now, while the plan is in hand; the retry queue cannot rebuild media.
        // Only a message asks: a receipt or a control answers someone, and receiving fetches
        // nothing. A device the key server does not hand over stays owed.
        if (!recipientIsSelf && contentType == KnstFrame.TYPE_E2EE_SIGNAL) {
            val planned = recipientDevices.map { it.deviceId }
            deviceSets.toAsk(contactId, answers, planned)?.let { named ->
                val found = runCatching { sessionManager.discoverPeerBundles(contactId) }
                    .getOrElse {
                        if (it is CancellationException) throw it
                        Log.w(TAG, "the device set the answer named for ${contactId.take(8)}… was not asked about", it)
                        owed += named.filter { device -> device !in planned }
                        null
                    }
                    ?.also { deviceSets.asked(contactId, named) }
                    ?.filter { it.deviceId !in planned }
                    .orEmpty()
                // Counted by scripts/verify.sh --device.
                Log.i(TAG, "server names ${named.size} device(s) of ${contactId.take(8)}…, planned ${planned.size}; ${found.size} new with keys")
                found.forEach { identityByDevice[it.deviceId] = it.identityPublic }
                found.forEach { deliver(DeliveryTarget(it.deviceId, DeliveryAudience.RECIPIENT)) }
            }
        }
        return DeliveryTally(recipientAccepted, replicaAccepted, lastError, orderKey, owed, reachedOwn, waiting, unanswered)
    }

    /**
     * The devices of [contactId] this send must reach: the ones this device knows.
     *
     * The key server is asked only when it knows none — a first message to someone. Until todo
     * 321 every send asked it first, and on a bad path that request held the message for up to
     * 30 s. A device added since, or one removed, shows in the answer to the send
     * ([DeviceSetAnswers]), and that answer is what asks. The pinned device is the *offline*
     * answer and only that: adding it unconditionally would resurrect a device the directory
     * deliberately dropped.
     */
    private suspend fun recipientDeviceSet(
        contactId: String,
        pinned: SessionManager.SessionPeer?,
    ): List<SessionManager.SessionPeer> {
        val known = sessionManager.knownPeerDevices(contactId)
        if (known.isNotEmpty()) return known
        val discovered = runCatching { sessionManager.discoverPeerBundles(contactId) }
            .getOrElse {
                if (it is CancellationException) throw it
                Log.w(TAG, "recipient device discovery failed ${contactId.take(8)}…", it)
                emptyList()
            }
            .map { SessionManager.SessionPeer(accountId = it.accountId, deviceId = it.deviceId, identityPublic = it.identityPublic) }
        if (discovered.isEmpty() && pinned != null) return listOf(pinned)
        return discovered
    }

    /**
     * Our own devices a copy goes to: the ones this device knows, the key server asked only when
     * it knows none. A sibling's copy goes by `SendMessage`, whose answer names no devices
     * (decision point 6), so there is no answer to correct it. A device linked since is known
     * once it writes to us (`SessionManager.recordOpenedDevice`) or once this device links one
     * (`DeviceCertificateIssuer`) — the same reach as iOS's own-device list between refreshes.
     */
    private suspend fun ownDeviceSet(myId: String): List<SessionManager.SessionPeer> {
        val known = sessionManager.knownPeerDevices(myId)
        if (known.isNotEmpty()) return known
        return runCatching { sessionManager.discoverOwnDeviceBundles(myId) }
            .getOrElse {
                if (it is CancellationException) throw it
                Log.w(TAG, "own device discovery failed", it)
                emptyList()
            }
            .map { SessionManager.SessionPeer(accountId = it.accountId, deviceId = it.deviceId, identityPublic = it.identityPublic) }
    }

    /**
     * Encrypt one copy for one device. The session blob is persisted **before** the caller is
     * allowed to send it — see `decisions/sender-state-durability-before-send`: a ciphertext
     * released over an advance a crash can roll back reuses a message number, and healing
     * (msgNum==0 only) does not cover a mid-session desync.
     */
    private suspend fun encryptFor(
        deviceId: String,
        wireMessageId: String,
        plaintext: ByteArray,
    ): ByteArray? {
        val actions = orchestrator.handleEvent(
            CfeIncomingEvent.OutgoingMessage(
                contactId = deviceId,
                messageId = wireMessageId,
                plaintext = plaintext,
                contentType = 0u,
            ),
        )
        persistSessionActions(actions)
        val payload = actions.filterIsInstance<CfeAction.SendEncryptedMessage>()
            .firstOrNull { it.to == deviceId }
            ?.payload
        if (payload == null) Log.w(TAG, "core returned no ciphertext ${deviceId.take(8)}…")
        return payload
    }

    /**
     * Send one copy, with the retry budget every copy now gets. `null` means the transport threw
     * on the last attempt; a returned result may still carry `success = false`.
     */
    private suspend fun sendOneCopy(
        myId: String,
        accountId: String,
        wireMessageId: String,
        timestampMs: Long,
        encrypted: ByteArray,
        identityPublic: ByteArray,
        ownCopyCertificate: EnvelopeOuterClass.SenderCertificate? = null,
        /** The logical message the copy is a frame of: its frames to the account pay once. */
        spendUnit: String? = null,
    ): MessagingService.SendResult? {
        // A copy to a sibling carries our certificate beside the wire payload: it goes unsealed,
        // and a sibling's first copy opens its session from nothing else.
        val ownCopy = ownCopyCertificate?.let { OwnDeviceCopy.wrap(it, encrypted) }
        var last: MessagingService.SendResult? = null
        repeat(MAX_ATTEMPTS) { attempt ->
            val result = try {
                if (ownCopy != null) {
                    messagingService.sendMessage(
                        messageId = wireMessageId,
                        senderId = myId,
                        recipientId = myId,
                        conversationId = "",
                        encryptedPayload = ownCopy,
                        timestampMs = timestampMs,
                        contentType = ContentType.CONTENT_TYPE_SENDER_SYNC,
                    )
                } else {
                    sendRecipientCopy(
                        messageId = wireMessageId,
                        senderId = myId,
                        recipientId = accountId,
                        timestampMs = timestampMs,
                        encryptedPayload = encrypted,
                        identityPublic = identityPublic,
                        spendUnit = spendUnit,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: FirstFlightNotSealed) {
                // The same bytes cannot do better on the next attempt.
                throw e
            } catch (e: Exception) {
                if (attempt == MAX_ATTEMPTS - 1) {
                    Log.w(TAG, "copy send threw ${wireMessageId.takeLast(16)}", e)
                    // What the throw says about the message is the core's rule; the queue resends
                    // an unanswered copy, a refused one is the person's to see.
                    return MessagingService.SendResult(
                        messageId = wireMessageId,
                        success = false,
                        errorCode = io.grpc.Status.fromThrowable(e).code.name,
                        retryable = false,
                        retryAfterMs = 0,
                        attemptId = "",
                        unanswered = SendFailureReading.waitsForAPath(e),
                    )
                }
                delay(BACKOFF_MS * (attempt + 1))
                return@repeat
            }
            last = result
            if (result.success) return result
            // A time named by the server is not waited out here: a limit names the end of its window,
            // up to an hour on, and the row, the next device and the caller would all wait with it.
            if (!result.retryable || result.retryAfterMs > 0 || attempt == MAX_ATTEMPTS - 1) return result
            delay(BACKOFF_MS * (attempt + 1))
        }
        return last
    }

    private suspend fun persistSessionActions(actions: List<CfeAction>) {
        if (!sessionStateStore.saveCfeActions(actions)) {
            error("session-state persist missing after encrypt — refusing to release ciphertext")
        }
    }

    private suspend fun persistOutgoing(
        ownId: String,
        contactId: String,
        messageId: String,
        text: String,
        timestampMs: Long,
        status: DeliveryStatus,
        reply: ReplyRef?,
        media: MediaWire.Stored? = null,
    ) {
        // The core holds a message to its chat and the chat to its contact: both first.
        contacts.ensure(contactId)
        val chatId = chats.ensureForPeer(ownId, contactId)
        messages.insert(
            MessageRecord(
                id = messageId,
                chatId = chatId,
                text = text,
                isSentByMe = true,
                timestampMs = timestampMs,
                deliveryStatus = status,
                // At the bottom until the server answers with its place (`setOrderKey`).
                orderKey = ServerMessageOrder.pending(messageId, timestampMs),
                replyToId = reply?.messageId,
                replyPreview = reply?.preview?.ifEmpty { null },
                replyMediaType = reply?.mediaType,
                mediaType = media?.kind,
                mediaPayload = media?.bytes,
            ),
        )
        messages.refreshChatPreview(chats, chatId, mediaPreview::of)
    }

    private suspend fun sendRecipientCopy(
        messageId: String,
        senderId: String,
        recipientId: String,
        timestampMs: Long,
        encryptedPayload: ByteArray,
        identityPublic: ByteArray,
        spendUnit: String?,
    ): MessagingService.SendResult {
        return if (stealthPolicy.shouldUseSealedSender()) {
            sealedSend.send(
                recipientUserId = recipientId,
                recipientIdentityKey = identityPublic,
                encryptedPayload = encryptedPayload,
                contentType = SealedEnvelopeType.GENERIC,
                spendUnit = spendUnit,
            )
        } else {
            messagingService.sendMessage(
                messageId = messageId,
                senderId = senderId,
                recipientId = recipientId,
                conversationId = "",
                encryptedPayload = encryptedPayload,
                timestampMs = timestampMs,
                contentType = ContentType.CONTENT_TYPE_E2EE_SIGNAL,
            )
        }
    }

    /**
     * [content] as the frames one device receives. A recipient gets type-1 frames of the content;
     * our own device gets type-23 frames of `SSR1 ‖ content` — iOS `MultiDeviceSendCoordinator`:
     * the partner goes on before chunking, so a long copy carries it once. Until 2026-09-30
     * Android put `SSR1` outside the frame, and iOS siblings could not read those copies.
     */
    private fun framesOf(
        content: ByteArray,
        messageId: String,
        isOwnReplica: Boolean,
        partner: String,
        contentType: Int = KnstFrame.TYPE_E2EE_SIGNAL,
        replicaContentType: Int = KnstFrame.TYPE_SENDER_SYNC,
    ): List<ByteArray> {
        val uuid = runCatching { UUID.fromString(messageId) }.getOrElse { UUID.randomUUID() }
        return if (isOwnReplica && replicaContentType != KnstFrame.TYPE_SENDER_SYNC) {
            // A type of its own (read markers): the frame names it; no partner header.
            KnstFrame.chunks(content, replicaContentType, uuid)
        } else if (isOwnReplica) {
            KnstFrame.chunks(SenderSyncRouting.encode(partner, content), KnstFrame.TYPE_SENDER_SYNC, uuid)
        } else {
            KnstFrame.chunks(content, contentType, uuid)
        }
    }

    /**
     * One copy to one device, every frame of it ([transmit]).
     *
     * The copy of a stored message ([hasRow]) is held before it is sent and sent again as the same
     * bytes: an attempt whose answer was lost may have arrived, and encrypted again it would be a
     * second message there. It is encrypted anew when the device could not read the bytes it got
     * ([encryptAgain]), and when they can no longer go ([FirstFlightNotSealed]).
     */
    private suspend fun sendFrames(
        frames: List<ByteArray>,
        wireIdBase: String,
        deviceId: String,
        myId: String,
        accountId: String,
        localId: String?,
        timestampMs: Long,
        identityPublic: ByteArray,
        ownCopyCertificate: EnvelopeOuterClass.SenderCertificate? = null,
        hasRow: Boolean = false,
        encryptAgain: Boolean = false,
    ): MessagingService.SendResult? {
        val heldAs = localId?.takeIf { hasRow }
        suspend fun send(copy: List<LocalHeldFrame>) =
            transmit(copy, wireIdBase, deviceId, myId, accountId, localId, heldAs, timestampMs, identityPublic, ownCopyCertificate)

        val held = if (heldAs == null || encryptAgain) emptyList() else heldCopies.held(heldAs, deviceId, System.currentTimeMillis())
        if (held.isNotEmpty()) {
            Log.i(TAG, "${wireIdBase.take(8)}… to ${deviceId.take(8)}… — ${held.size} held frame(s) sent again")
            try {
                return send(held)
            } catch (e: FirstFlightNotSealed) {
                Log.w(TAG, "${wireIdBase.take(8)}… to ${deviceId.take(8)}… — held on a session since replaced, encrypted again", e)
            }
        }
        val copy = frames.mapIndexed { index, frame ->
            val payload = encryptFor(deviceId, wireId(wireIdBase, index, frames.size), frame) ?: return null
            LocalHeldFrame(index.toUInt(), payload)
        }
        if (heldAs != null) heldCopies.hold(heldAs, deviceId, copy.map { it.payload }, System.currentTimeMillis())
        return try {
            send(copy)
        } catch (e: FirstFlightNotSealed) {
            Log.w(TAG, "${wireIdBase.take(8)}… to ${deviceId.take(8)}… — not sealed", e)
            MessagingService.SendResult(wireIdBase, success = false, errorCode = "NOT_SEALED", retryable = false, retryAfterMs = 0, attemptId = "")
        }
    }

    /** `<base>` for a copy of one frame, else `<base>-c<n>` (iOS `DeviceDeliveryPlan.wireId`). */
    private fun wireId(base: String, index: Int, of: Int): String = if (of <= 1) base else "$base-c$index"

    /**
     * [copy], in order. Stops at the first frame not taken — a partial set never reassembles — and
     * returns that answer; otherwise the last one. A frame of a held copy ([heldAs]) is crossed off
     * once taken. The frames of [localId] to the account are one spend unit, paid by one token.
     */
    private suspend fun transmit(
        copy: List<LocalHeldFrame>,
        wireIdBase: String,
        deviceId: String,
        myId: String,
        accountId: String,
        localId: String?,
        heldAs: String?,
        timestampMs: Long,
        identityPublic: ByteArray,
        ownCopyCertificate: EnvelopeOuterClass.SenderCertificate?,
    ): MessagingService.SendResult? {
        // What is left of a held copy ends with its last frame, so this is how many it had.
        val frames = copy.last().index.toInt() + 1
        var last: MessagingService.SendResult? = null
        copy.forEachIndexed { position, frame ->
            if (position > 0) delay(Random.nextLong(CHUNK_JITTER_MIN_MS, CHUNK_JITTER_MAX_MS + 1))
            val result = sendOneCopy(
                myId = myId,
                accountId = accountId,
                wireMessageId = wireId(wireIdBase, frame.index.toInt(), frames),
                timestampMs = timestampMs,
                encrypted = frame.payload,
                identityPublic = identityPublic,
                ownCopyCertificate = ownCopyCertificate,
                spendUnit = localId,
            )
            if (result?.success != true) return result
            if (heldAs != null) heldCopies.taken(heldAs, deviceId, frame.index)
            if (localId != null) serverMessageIds.record(result.messageId, localId)
            last = result
        }
        return last
    }

    companion object {
        /** Why nothing was sent: the operator suspended this account ([SuspendedAccount]). */
        const val SUSPENDED = "account suspended"

        /** The plan had nobody to send to: for read markers, this is the only device. */
        private const val NO_DEVICE = "no device to send to"
        private const val OWN_ACCOUNT = "our own account"
        private const val TAG = "SendMessageUseCase"
        private const val MAX_ATTEMPTS = 3
        private const val BACKOFF_MS = 400L

        /** iOS `ChunkedDeliveryConfig.chunkSendJitter*`: frames of one message are not a burst. */
        const val CHUNK_JITTER_MIN_MS = 50L
        const val CHUNK_JITTER_MAX_MS = 200L
    }
}

package com.construct.messenger.domain.usecase

import com.construct.messenger.diagnostics.Log
import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.api.MessagingService
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.SessionStateStore
import com.construct.messenger.service.OrchestratorGateway
import com.construct.messenger.service.SessionManager
import com.construct.messenger.stealth.StealthPolicy
import com.construct.messenger.stealth.SealedEnvelopeType
import com.construct.messenger.stealth.SealedSend
import com.construct.messenger.util.KnstFrame
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import shared.proto.core.v1.EnvelopeOuterClass.ContentType
import shared.proto.signaling.v1.Presence.DeliveryReceipt
import shared.proto.signaling.v1.Presence.DirectReceipt
import shared.proto.signaling.v1.Presence.ReceiptStatus
import uniffi.construct_core.CfeAction
import uniffi.construct_core.CfeIncomingEvent

/**
 * E2E delivery receipt (KNST type 14). Not a chat bubble.
 *
 * **Canon:** iOS `OutboundSessionService.sendEncryptedDeliveryReceipt`.
 * Type rides in KNST byte 5. Outer envelope / SealedInner stay unspecified.
 * To every device of the account with a session: which of them wrote the message is not ours to
 * guess, and each shows it (vault `a-receipt-reaches-every-device-and-waits.md`).
 * Fail-closed under stealth. Skip if there is no session. When a receipt leaves, and whether it
 * may, is [com.construct.messenger.service.DeliveryReceipts].
 */
@Singleton
class SendReceiptUseCase @Inject constructor(
    private val keystoreManager: KeystoreManager,
    private val sessionManager: SessionManager,
    private val orchestrator: OrchestratorGateway,
    private val cryptoManager: CryptoManager,
    private val messagingService: MessagingService,
    private val stealthPolicy: StealthPolicy,
    private val sealedSend: SealedSend,
    private val sessionStateStore: SessionStateStore,
) {
    /**
     * [messageIds] of [contactId] are here. To every device of theirs, or to [onlyDevices] when an
     * earlier attempt reached the others. The devices that did not take it: they are owed it still.
     */
    suspend fun delivered(contactId: String, messageIds: List<String>, onlyDevices: List<String> = emptyList()): List<String> {
        if (messageIds.isEmpty()) return emptyList()
        val myId = keystoreManager.getUserId() ?: return emptyList()
        if (!cryptoManager.isMessagingReady) return emptyList()
        val targets = sessionManager.controlTargets(contactId).filter { onlyDevices.isEmpty() || it.deviceId in onlyDevices }
        if (targets.isEmpty()) {
            Log.d(TAG, "receipt skip — no session with ${contactId.take(8)}…")
            return emptyList()
        }

        val receiptId = UUID.randomUUID()
        val payload = DeliveryReceipt.newBuilder()
            .setDirect(
                DirectReceipt.newBuilder()
                    .addAllMessageIds(messageIds)
                    .setStatus(ReceiptStatus.RECEIPT_STATUS_DELIVERED)
                    .setTimestamp(System.currentTimeMillis())
                    .setRecipientUserId(targets.first().accountId),
            )
            .build()
            .toByteArray()
        val plaintext = KnstFrame.pack(payload, ContentType.CONTENT_TYPE_DELIVERY_RECEIPT_VALUE, receiptId)
        // Several envelopes of one receipt pay once, as a message's copies do.
        val spendUnit = receiptId.toString().takeIf { targets.size > 1 }
        return targets.filterNot { target ->
            try {
                sendTo(target, receiptId.toString(), plaintext, myId, spendUnit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "receipt send failed ${target.deviceId.take(8)}…", e)
                false
            }
        }.map { it.deviceId }
    }

    /** False: the device is owed it still. One it can never be sealed to is not. */
    private suspend fun sendTo(
        target: SessionManager.SessionPeer,
        receiptId: String,
        plaintext: ByteArray,
        myId: String,
        spendUnit: String?,
    ): Boolean {
        val deviceId = target.deviceId
        val stealthOn = stealthPolicy.shouldUseSealedSender()
        if (stealthOn && target.identityPublic.isEmpty()) {
            Log.w(TAG, "receipt stealth-on, no IK — dropped")
            return true
        }
        val actions = orchestrator.handleEvent(
            CfeIncomingEvent.OutgoingMessage(
                contactId = deviceId,
                messageId = receiptId,
                plaintext = plaintext,
                contentType = 0u,
            ),
        )
        if (!sessionStateStore.saveCfeActions(actions)) {
            Log.w(TAG, "receipt encrypt without session persist — not sent")
            return false
        }
        val wire = actions.filterIsInstance<CfeAction.SendEncryptedMessage>()
            .firstOrNull { it.to == deviceId }
            ?.payload
            ?: run {
                Log.w(TAG, "receipt: no SendEncryptedMessage")
                return false
            }
        val result = if (stealthOn) {
            sealedSend.send(
                recipientUserId = target.accountId,
                recipientIdentityKey = target.identityPublic,
                encryptedPayload = wire,
                contentType = SealedEnvelopeType.GENERIC,
                spendUnit = spendUnit,
            )
        } else {
            messagingService.sendMessage(
                messageId = receiptId,
                senderId = myId,
                recipientId = target.accountId,
                conversationId = "",
                encryptedPayload = wire,
                timestampMs = System.currentTimeMillis(),
                contentType = ContentType.CONTENT_TYPE_E2EE_SIGNAL,
            )
        }
        if (!result.success) Log.w(TAG, "receipt to ${deviceId.take(8)}… refused (${result.errorCode})")
        return result.success
    }

    private companion object {
        const val TAG = "SendReceipt"
    }
}

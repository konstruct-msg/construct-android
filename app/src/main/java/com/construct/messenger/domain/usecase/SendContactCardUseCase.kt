package com.construct.messenger.domain.usecase

import com.construct.messenger.diagnostics.Log
import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.api.MessagingService
import com.construct.messenger.data.local.ContactStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.SessionStateStore
import com.construct.messenger.invite.OwnAccountAddress
import com.construct.messenger.service.OrchestratorGateway
import com.construct.messenger.service.SessionManager
import com.construct.messenger.stealth.StealthPolicy
import com.construct.messenger.stealth.SealedEnvelopeType
import com.construct.messenger.stealth.IntakeCredentials
import com.construct.messenger.stealth.SealedSend
import com.construct.messenger.util.KnstFrame
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import shared.proto.core.v1.EnvelopeOuterClass.ContentType
import uniffi.construct_core.CfeAction
import uniffi.construct_core.CfeIncomingEvent
import uniffi.construct_core.ContactCard
import uniffi.construct_core.contactCardEncode

/**
 * Our contact card (KNST type 27) to every device of a contact that does not have it yet: this account's
 * address, so they name us by key rather than by server id — and only an address the server
 * confirms is this account's ([OwnAccountAddress]).
 *
 * Sent once per device — when we first hear from it and when we first write to it, whichever
 * comes first. **Canon:** iOS `OutboundSessionService.sendContactCard`; decision
 * `contact-card-carries-the-address-back.md`.
 *
 * Sealed or not sent, like every other control here: fail-closed under stealth.
 */
@Singleton
class SendContactCardUseCase @Inject constructor(
    private val keystoreManager: KeystoreManager,
    private val sessionManager: SessionManager,
    private val orchestrator: OrchestratorGateway,
    private val cryptoManager: CryptoManager,
    private val messagingService: MessagingService,
    private val stealthPolicy: StealthPolicy,
    private val sealedSend: SealedSend,
    private val intake: IntakeCredentials,
    private val sessionStateStore: SessionStateStore,
    private val ownAddress: OwnAccountAddress,
    private val contacts: ContactStore,
) {
    suspend fun sendIfOwed(contactId: String) {
        if (!cryptoManager.isMessagingReady || !stealthPolicy.shouldUseSealedSender()) return
        val reached = keystoreManager.contactCardSentTo()
        val owed = sessionManager.controlTargets(contactId)
            .filter { it.deviceId.lowercase() !in reached && it.identityPublic.isNotEmpty() }
        if (owed.isEmpty()) return
        // A blocked contact is the one a rotation took our key from (IntakeRotationUseCase).
        if (contacts.get(owed.first().accountId)?.isBlocked == true) return

        // No key of a generation the server holds yet (unreadable, due from our own devices, or
        // its publish not landed): no card now, the devices stay owed and the next exchange retries.
        val ownKey = intake.publishedOwnKey() ?: return
        // The key always, the address only when the server confirms it is this account's: a
        // contact pins the first one it gets (TODO 109).
        val address = ownAddress.forCard()
        val cardId = UUID.randomUUID()
        val plaintext = KnstFrame.pack(
            contactCardEncode(ContactCard(intakeKey = ownKey.key, accountAddress = address, intakeGeneration = ownKey.generation)),
            ContentType.CONTENT_TYPE_CONTACT_CARD_VALUE,
            cardId,
        )
        // Several envelopes of one card pay once, as a message's copies do.
        val spendUnit = cardId.toString().takeIf { owed.size > 1 }
        for (target in owed) {
            try {
                handTo(target, cardId.toString(), plaintext, spendUnit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "contact card to ${target.deviceId.take(8)}… not sent — next exchange retries", e)
            }
        }
    }

    private suspend fun handTo(target: SessionManager.SessionPeer, cardId: String, plaintext: ByteArray, spendUnit: String?) {
        val deviceId = target.deviceId
        val actions = orchestrator.handleEvent(
            CfeIncomingEvent.OutgoingMessage(
                contactId = deviceId,
                messageId = cardId,
                plaintext = plaintext,
                contentType = 0u,
            ),
        )
        if (!sessionStateStore.saveCfeActions(actions)) {
            Log.w(TAG, "card encrypt without session persist — dropping")
            return
        }
        val wire = actions.filterIsInstance<CfeAction.SendEncryptedMessage>()
            .firstOrNull { it.to == deviceId }
            ?.payload
            ?: return
        val result = sealedSend.send(
            recipientUserId = target.accountId,
            recipientIdentityKey = target.identityPublic,
            encryptedPayload = wire,
            contentType = SealedEnvelopeType.GENERIC,
            spendUnit = spendUnit,
        )
        // Only after the server took it: marking first would cost the device our address on
        // one failed RPC. A refusal returns rather than throws.
        if (!result.success) {
            Log.w(TAG, "contact card to ${deviceId.take(8)}… refused (${result.errorCode}) — next exchange retries")
            return
        }
        keystoreManager.markContactCardSent(deviceId)
        Log.i(TAG, "contact card handed to ${deviceId.take(8)}…")
    }

    private companion object {
        const val TAG = "SendContactCard"
    }
}

package com.construct.messenger.service

import com.construct.messenger.diagnostics.Log
import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.stealth.ServerKeysProvider
import javax.inject.Inject
import javax.inject.Singleton
import shared.proto.core.v1.EnvelopeOuterClass.ContentType
import uniffi.construct_core.CfeAction
import uniffi.construct_core.CfeIncomingEvent
import uniffi.construct_core.ControlType
import uniffi.construct_core.CryptoException
import uniffi.construct_core.EnvelopeFacts
import uniffi.construct_core.MessagePart

/**
 * Hands a routed incoming message to the core (`OrchestratorCore.handleEvent`), has the answer
 * carried out ([CfeTimerBridge.execute], the one executor), and says what became of the message for
 * the cursor. It decides nothing about sessions, healing or duplicates: the core does
 * (`decisions/android-receive-path-cfe-not-component.md`). **Canon:** iOS
 * `MessageRouter.processWithRustOrchestrator`.
 *
 * The core keeps every message it opens in the store before this app sees it, until
 * [ProcessorEffects.handled] (todo 428). So once the core has answered, the cursor may pass the
 * message, whatever happens to its row: an unhandled one comes again on the next launch.
 */
@Singleton
class MessageProcessor @Inject constructor(
    private val orchestrator: OrchestratorGateway,
    private val effects: ProcessorEffects,
    private val sessionManager: SessionManager,
    private val bridge: CfeTimerBridge,
    private val cryptoManager: CryptoManager,
    private val serverKeys: ServerKeysProvider,
) {
    suspend fun process(incoming: MessageRouter.IncomingMessage): ProcessingOutcome {
        val copyRoute = resolveCopyRoute(incoming)
        if (copyRoute is CopyRouteResolution.Foreign) {
            effects.markProcessed(incoming.messageId, incoming.senderId)
            return ProcessingOutcome.Acked
        }
        if (incoming.contentType == ContentType.CONTENT_TYPE_SENDER_SYNC) {
            val origin = SenderSyncOrigin.of(
                certifiedAccount = incoming.senderCertificate?.userId,
                device = incoming.senderCertificate?.deviceId,
                myUserId = effects.ownAccountId(),
                myDeviceId = cryptoManager.currentDeviceId(),
                accountOfDevice = { sessionManager.accountIdForDevice(it) },
            )
            if (origin !is SenderSyncOrigin.Device) {
                Log.w(TAG, "sender-sync ${incoming.messageId.take(8)}… $origin — dropped")
                effects.markProcessed(incoming.messageId, incoming.senderId)
                return ProcessingOutcome.Acked
            }
        }
        // The device comes from the message: its certificate names it. The pinned device of the
        // account is the answer only for an unsealed message on a session we already hold. There
        // is no third answer — until 2026-09-27 this asked the directory and took its *first*
        // device, a guess that filed a stranger's first message under whichever device answered.
        val contactId = incoming.senderDeviceId.ifEmpty { null }
            ?: sessionManager.resolveDeviceId(incoming.senderId)
            ?: run {
                Log.w(TAG, "cannot name incoming peer device ${incoming.senderId.take(8)}… — refused")
                effects.markProcessed(incoming.messageId, incoming.senderId)
                return ProcessingOutcome.Acked
            }
        val event = CfeIncomingEvent.MessageReceived(
            messageId = incoming.messageId,
            from = contactId,
            // Everything the core routes on is read from `data`; a payload that does not parse
            // comes back as MALFORMED_WIRE_PAYLOAD → ACKed below.
            data = incoming.encryptedPayload,
            // What a first message opens its session from; the core checks it when it does.
            senderCertificate = incoming.senderCertificate,
            // The session whose envelope it came in: an unreadable one is answered along that pair.
            envelopeSession = incoming.envelopeSession,
            envelope = incoming.facts,
        )

        // The core answers a message nothing reads with a decryption error only when it can check
        // the writer's certificate, against these keys. They used to arrive with the first
        // receiving open, so after a restart a message on a forgotten state (a deleted chat or
        // contact) was dropped with no answer, and its writer never resent it. iOS hands them
        // over at the same point, before an open, and has the same gap.
        cryptoManager.setServerTrust(serverKeys.trust())
        val actions = try {
            orchestrator.handleEvent(event)
        } catch (e: CryptoException.StoreUnavailable) {
            // Nothing was given out and nothing is lost: the server sends it again.
            Log.e(TAG, "the store took nothing for ${incoming.messageId.take(8)}… — left to its redelivery", e)
            return ProcessingOutcome.Deferred
        } catch (e: Exception) {
            // A throw is the core refusing the event, not a session failing to read the message,
            // so there is no state to name in a decryption error. Recorded, so background fetch
            // does not re-process it forever. It used to send END_SESSION to the *account*.
            Log.e(TAG, "handleEvent threw for ${incoming.messageId.take(8)}… — dropped", e)
            effects.markProcessed(incoming.messageId, incoming.senderId)
            return ProcessingOutcome.Acked
        }
        return route(actions, incoming, contactId)
    }

    /**
     * Whether this is a per-device copy for another device. Decided from the certificate's key
     * alone: the tag is a MAC under the secret we share with the device that wrote it, and the
     * certificate names that device's key.
     *
     * Without a certificate nothing here can decide, and the copy is treated as ours — a wrong
     * attempt costs a failed decrypt, a wrong discard loses a message. Until 2026-09-27 this
     * fetched the sender account's bundles for every copy, which told the server whom each sealed
     * message was from.
     */
    private fun resolveCopyRoute(incoming: MessageRouter.IncomingMessage): CopyRouteResolution {
        val route = DeviceCopyRoute.parse(incoming.messageId) ?: return CopyRouteResolution.NotADeviceCopy
        val certificate = incoming.senderCertificate ?: return CopyRouteResolution.NotADeviceCopy
        val ours = runCatching {
            cryptoManager.deviceCopyTagMatches(
                tag = route.tag,
                baseMessageId = route.baseMessageId,
                peerIdentityPublic = certificate.identityKey,
            )
        }.getOrDefault(true)
        // A validly shaped copy for another device is not a decrypt failure. ACK it without
        // burning a pre-key on a ciphertext we cannot open.
        return if (ours) CopyRouteResolution.Ours else CopyRouteResolution.Foreign
    }

    /**
     * Carry out [actions], the core's answer to [incoming] from [device], and read in it what
     * became of that message. The answer may carry earlier messages too (one whose write had to
     * wait), so it is read by id.
     */
    internal suspend fun route(
        actions: List<CfeAction>,
        incoming: MessageRouter.IncomingMessage,
        device: String,
    ): ProcessingOutcome {
        bridge.execute(actions)
        val id = incoming.messageId
        return when (val verdict = verdictOn(id, device, actions)) {
            Verdict.OPENED -> ProcessingOutcome.Processed
            Verdict.DROPPED -> ProcessingOutcome.Acked
            // It carries a handshake header the held session (if any) cannot read: the core queued
            // it and asks for an open. Nothing is fetched — the queued messages open with the keys
            // their certificates name, and a session held meanwhile is kept as a previous state
            // (`decisions/sessions-renew-by-sending.md`).
            Verdict.TO_OPEN -> effects.openReceiving(device, incoming)
            // Queued behind an open already under way, whose drain reads it, or refused by a full
            // queue: either way the server still has it.
            Verdict.WAITING -> {
                Log.i(TAG, "${id.take(8)}… waits for a session with ${device.take(8)}… — holding cursor")
                ProcessingOutcome.Deferred
            }
            Verdict.NONE -> {
                Log.w(TAG, "no decision on ${id.take(8)}… actions=[${actions.joinToString(",") { it::class.simpleName ?: "?" }}] — passed")
                ProcessingOutcome.Acked
            }
        }
    }

    private companion object {
        const val TAG = "MessageProcessor"
    }

    private sealed interface CopyRouteResolution {
        data object NotADeviceCopy : CopyRouteResolution
        data object Ours : CopyRouteResolution
        data object Foreign : CopyRouteResolution
    }
}

/** What the core said of one message. */
internal enum class Verdict { OPENED, DROPPED, TO_OPEN, WAITING, NONE }

/**
 * What [actions] say of the message [id] from [device]. A queue names the device, not the message;
 * `decrypt_failed` names neither, and comes with no other action when the message is unsealed and
 * names no writer to answer.
 */
internal fun verdictOn(id: String, device: String, actions: List<CfeAction>): Verdict {
    val named = actions.firstNotNullOfOrNull { action ->
        when (action) {
            is CfeAction.MessageDecrypted -> Verdict.OPENED.takeIf { action.messageId == id }
            is CfeAction.CallSignalDecrypted -> Verdict.OPENED.takeIf { action.messageId == id }
            is CfeAction.ControlFrameDecrypted -> Verdict.OPENED.takeIf { action.messageId == id }
            is CfeAction.UnsupportedMessage -> Verdict.OPENED.takeIf { action.messageId == id }
            // Nothing held reads it and it carries no handshake. The core told its writer, who
            // resends it on the state it opens next (`decisions/sessions-renew-by-sending.md`).
            is CfeAction.SendDecryptionError -> Verdict.DROPPED.takeIf { action.messageId == id }
            is CfeAction.DuplicateDropped -> Verdict.DROPPED.takeIf { action.messageId == id }
            is CfeAction.MalformedDropped -> Verdict.DROPPED.takeIf { action.messageId == id }
            else -> null
        }
    }
    return named ?: actions.firstNotNullOfOrNull { action ->
        when (action) {
            is CfeAction.OpenReceiving -> Verdict.TO_OPEN.takeIf { action.contactId == device }
            is CfeAction.MessageQueuedPendingInit -> Verdict.WAITING.takeIf { action.contactId == device }
            is CfeAction.NotifyError -> when (action.code) {
                "decrypt_failed" -> Verdict.DROPPED
                "QUEUE_FULL" -> Verdict.WAITING
                else -> null
            }
            else -> null
        }
    } ?: Verdict.NONE
}

/** Cursor-control result — mirrors iOS `streamOutcome`. */
enum class ProcessingOutcome {
    /** Decrypted & routed — advance the stream cursor. */
    Processed,

    /** Acked as delivered without a user-visible message — advance cursor. */
    Acked,

    /** Queued for a session to open — hold the cursor until it drains. */
    Deferred,
}

/** Single-threaded access to `OrchestratorCore.handleEvent`. Implemented by
 * `CryptoManager` (owns the core lock). Kept as an interface so [MessageProcessor]
 * is testable without the native core. */
interface OrchestratorGateway {
    fun handleEvent(event: CfeIncomingEvent): List<CfeAction>
}

/** Outward side effects the processor delegates to the repository/session layer.
 * Semantics ported from iOS `SessionActionExecutor` + `MessageRouter` delegate. */
interface ProcessorEffects {
    /** The account signed in on this device; null before there is one. */
    fun ownAccountId(): String?

    // What an opened message asks for. Each must do the same done twice: the core hands a message
    // out again until [handled], and a throw is how one says it is not.

    suspend fun onDecrypted(contactId: String, messageId: String, part: MessagePart, envelope: EnvelopeFacts)
    suspend fun onSenderSync(contactId: String, messageId: String, part: MessagePart, envelope: EnvelopeFacts) = Unit
    suspend fun onCallSignal(contactId: String, messageId: String, protoBytes: ByteArray, envelope: EnvelopeFacts)
    suspend fun onControlFrame(contactId: String, messageId: String, control: ControlType, body: ByteArray, envelope: EnvelopeFacts)

    /**
     * A message [contactId] wrote in a type this version does not know ([contentType], for the log):
     * a placeholder row under [e2eMessageId], the message's own id, which every part repeats. A copy
     * from another device of ours names no chat to stand in.
     */
    suspend fun onUnsupported(
        contactId: String,
        messageId: String,
        e2eMessageId: String,
        contentType: Int,
        envelope: EnvelopeFacts,
    ) = Unit

    /** What [messageId] asked for is written: the core lets it go. */
    suspend fun handled(messageId: String)
    suspend fun notifyNewMessage(chatId: String, preview: String)
    suspend fun markDelivered(messageId: String)

    /** Records a message that never reached the core; what did, the core records. */
    suspend fun markProcessed(messageId: String, senderId: String)
    suspend fun saveSecureStore(slot: uniffi.construct_core.CfeSecureStoreSlot, data: ByteArray)

    /** We could not read [messageId] from [contactId]: send the core's sealed [payload] to that
     * device as a DECRYPTION_ERROR — a session envelope back along the pair when [enveloped]. */
    suspend fun sendDecryptionError(contactId: String, messageId: String, payload: ByteArray, enveloped: Boolean)

    /** The peer could not read our current state with [contactId] and the core retired it; the
     * next send opens a new one. [withoutOneTimePrekey] is for the log: the core keeps it and
     * applies it at that open itself (0.64). */
    suspend fun sessionRetired(contactId: String, withoutOneTimePrekey: Boolean)

    /** The core decrypted a message from [deviceId]: [SessionManager.heardFrom]. */
    suspend fun heardFrom(deviceId: String)

    /** The peer could not read [messageId]: send it again to [contactId]. */
    suspend fun resendMessage(contactId: String, messageId: String)

    /** Open a receiving session with [device] from what the core holds for it, execute what the
     * open produced, and say what became of [trigger]. Nothing is announced: the peer learns the
     * session opened from our next message, as it does on iOS since 2026-09-27. */
    suspend fun openReceiving(
        device: String,
        trigger: MessageRouter.IncomingMessage?,
    ): ProcessingOutcome
}

package com.construct.messenger.domain.usecase

import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.api.MessagingService
import com.construct.messenger.data.local.ContactRecord
import com.construct.messenger.data.local.FakeContactStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.SessionStateStore
import com.construct.messenger.service.OrchestratorGateway
import com.construct.messenger.service.SessionManager
import com.construct.messenger.stealth.IntakeCredentials
import com.construct.messenger.stealth.SealedSend
import com.construct.messenger.stealth.StealthPolicy
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import uniffi.construct_core.CfeAction
import uniffi.construct_core.CfeIncomingEvent
import uniffi.construct_core.IntakeKeyState

class SendContactCardUseCaseTest {
    private val peer = "00000000-0000-0000-0000-000000000002"
    private val device = "a".repeat(32)
    private val keystore = mock<KeystoreManager> { on { contactCardSentTo() } doReturn emptySet() }
    private val sessions = mock<SessionManager>()
    private val orchestrator = mock<OrchestratorGateway>()
    private val crypto = mock<CryptoManager> { on { isMessagingReady } doReturn true }
    private val policy = mock<StealthPolicy> { on { shouldUseSealedSender() } doReturn true }
    private val intake = mock<IntakeCredentials> { on { publishedOwnKey() } doReturn IntakeKeyState(2u, ByteArray(32)) }
    private val contacts = FakeContactStore()
    private val sealedSend = mock<SealedSend>()
    private val sessionState = mock<SessionStateStore>()

    private val useCase = SendContactCardUseCase(
        keystore, sessions, orchestrator, crypto, mock(), policy, sealedSend, intake, sessionState, mock(), contacts,
    )

    private fun answered(success: Boolean) =
        MessagingService.SendResult("s", success, if (success) "" else "refused", retryable = false, retryAfterMs = 0, attemptId = "")

    /**
     * Our intake key went to one device of two, and the other paid a token for every envelope to
     * us (todo 422). Each device that lacks the card gets it, one that has it does not, and only
     * the ones the server took are marked. Mutations: first target only; drop the sent filter;
     * mark whatever the answer; stop at the first failure.
     */
    @Test
    fun `the card goes to every device that lacks it`() = runTest {
        val refused = SessionManager.SessionPeer(peer, "b".repeat(32), ByteArray(32) { 2 })
        val second = SessionManager.SessionPeer(peer, "c".repeat(32), ByteArray(32) { 3 })
        val unreachable = SessionManager.SessionPeer(peer, "e".repeat(32), ByteArray(32) { 5 })
        val has = SessionManager.SessionPeer(peer, "d".repeat(32), ByteArray(32) { 4 })
        contacts.rows[peer] = ContactRecord(id = peer, isContact = true)
        whenever(keystore.contactCardSentTo()).thenReturn(setOf(has.deviceId))
        whenever(sessions.controlTargets(peer)).thenReturn(listOf(has, unreachable, refused, second))
        whenever(sessionState.saveCfeActions(any())).thenReturn(true)
        whenever(orchestrator.handleEvent(any())).thenAnswer {
            val event = it.getArgument<CfeIncomingEvent>(0) as CfeIncomingEvent.OutgoingMessage
            listOf(CfeAction.SendEncryptedMessage(to = event.contactId, payload = byteArrayOf(1), messageId = event.messageId, contentType = 0u))
        }
        whenever(sealedSend.send(eq(peer), any(), any(), any(), anyOrNull(), anyOrNull())).thenAnswer {
            val key = it.getArgument<ByteArray>(1)
            check(!key.contentEquals(unreachable.identityPublic)) { "no route" }
            answered(success = !key.contentEquals(refused.identityPublic))
        }

        useCase.sendIfOwed(peer)

        verify(sealedSend, never()).send(any(), eq(has.identityPublic), any(), any(), anyOrNull(), anyOrNull())
        verify(sealedSend).send(any(), eq(second.identityPublic), any(), any(), anyOrNull(), anyOrNull())
        verify(keystore).markContactCardSent(second.deviceId)
        verify(keystore, never()).markContactCardSent(refused.deviceId)
        verify(keystore, never()).markContactCardSent(unreachable.deviceId)
    }

    /**
     * A rotation took our key from a blocked contact; nothing hands it back — not the hour's
     * sweep, not their next message. Mutation: drop the blocked check — this reddens.
     */
    @Test
    fun `a blocked contact is never handed the key`() = runTest {
        whenever(sessions.controlTargets(peer)).thenReturn(listOf(SessionManager.SessionPeer(peer, device, ByteArray(32) { 1 })))
        contacts.rows[peer] = ContactRecord(id = peer, isContact = true, isBlocked = true)

        useCase.sendIfOwed(peer)

        verify(orchestrator, never()).handleEvent(any())
    }

    /**
     * A key the server does not hold yet — a rotation whose publish failed — is not named in a
     * card: the contact would have it refused. Mutation: read `currentOwnKey` — this reddens.
     */
    @Test
    fun `no card names a key whose publish has not landed`() = runTest {
        whenever(sessions.controlTargets(peer)).thenReturn(listOf(SessionManager.SessionPeer(peer, device, ByteArray(32) { 1 })))
        contacts.rows[peer] = ContactRecord(id = peer, isContact = true)
        whenever(intake.currentOwnKey()).thenReturn(IntakeKeyState(3u, ByteArray(32)))
        whenever(intake.publishedOwnKey()).thenReturn(null)

        useCase.sendIfOwed(peer)

        verify(orchestrator, never()).handleEvent(any())
    }
}

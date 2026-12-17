package com.construct.messenger.domain.usecase

import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.api.MessagingService
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.SessionStateStore
import com.construct.messenger.data.repository.SecuritySettingsRepository
import com.construct.messenger.service.OrchestratorGateway
import com.construct.messenger.service.SessionManager
import com.construct.messenger.stealth.SealedEnvelopeType
import com.construct.messenger.stealth.SealedSend
import com.construct.messenger.stealth.StealthPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import uniffi.construct_core.CfeAction
import uniffi.construct_core.CfeIncomingEvent

/**
 * The delivery receipt: the switch (iOS `DeliveryReceiptPreferenceTests`), and that it goes to
 * every device of the person who wrote (todo 422) — one device got it, and it was not the one
 * that had written.
 */
class SendReceiptUseCaseTest {
    private val account = "00000000-0000-0000-0000-000000000002"
    private val phone = SessionManager.SessionPeer(account, "a".repeat(32), ByteArray(32) { 1 })
    private val tablet = SessionManager.SessionPeer(account, "b".repeat(32), ByteArray(32) { 2 })

    private val keystore = mock<KeystoreManager> { on { getUserId() } doReturn "me" }
    private val sessionManager: SessionManager = mock()
    private val orchestrator: OrchestratorGateway = mock()
    private val crypto = mock<CryptoManager> { on { isMessagingReady } doReturn true }
    private val messaging: MessagingService = mock()
    private val policy = mock<StealthPolicy> { on { shouldUseSealedSender() } doReturn true }
    private val sealedSend: SealedSend = mock()
    private val sessionState: SessionStateStore = mock()
    private val settings: SecuritySettingsRepository = mock()
    private val useCase = SendReceiptUseCase(
        keystore, sessionManager, orchestrator, crypto, messaging, policy, sealedSend, sessionState, settings,
    )

    /** What the core seals for a device is told apart by the first byte: the device's letter. */
    private fun wireFor(deviceId: String) = byteArrayOf(deviceId.first().code.toByte())

    @Before
    fun setUp() = runTest {
        whenever(settings.sendsDeliveryReceipts).thenReturn(MutableStateFlow(true))
        whenever(sessionState.saveCfeActions(any())).thenReturn(true)
        whenever(orchestrator.handleEvent(any())).thenAnswer {
            val event = it.getArgument<CfeIncomingEvent>(0) as CfeIncomingEvent.OutgoingMessage
            listOf(CfeAction.SendEncryptedMessage(to = event.contactId, payload = wireFor(event.contactId), messageId = event.messageId, contentType = 0u))
        }
    }

    /** Mutation: drop the check — reddens. */
    @Test
    fun `off, no receipt is prepared`() = runTest {
        whenever(settings.sendsDeliveryReceipts).thenReturn(MutableStateFlow(false))
        useCase.delivered(account, listOf("m1"))
        verify(sessionManager, never()).controlTargets(any())
    }

    /**
     * Each device gets its own envelope, sealed to its own key, and the two pay once. Mutations:
     * send to the first target only; seal every envelope to the first device's key; no spend unit.
     */
    @Test
    fun `the receipt goes to every device, each under its own key`() = runTest {
        whenever(sessionManager.controlTargets(account)).thenReturn(listOf(phone, tablet))

        useCase.delivered(account, listOf("m1"))

        val keys = argumentCaptor<ByteArray>()
        val wires = argumentCaptor<ByteArray>()
        val units = argumentCaptor<String>()
        verify(sealedSend, times(2)).send(
            eq(account), keys.capture(), wires.capture(), eq(SealedEnvelopeType.GENERIC), anyOrNull(), units.capture(),
        )
        assertEquals(listOf(1, 2), keys.allValues.map { it.first().toInt() })
        assertEquals(listOf('a', 'b'), wires.allValues.map { it.first().toInt().toChar() })
        assertNotNull(units.firstValue)
        assertEquals(1, units.allValues.toSet().size)
    }

    /** Mutation: catch around the whole loop — the second device gets nothing. */
    @Test
    fun `one device failing does not cost the other its receipt`() = runTest {
        whenever(sessionManager.controlTargets(account)).thenReturn(listOf(phone, tablet))
        whenever(sealedSend.send(any(), eq(phone.identityPublic), any(), any(), anyOrNull(), anyOrNull()))
            .thenThrow(IllegalStateException("no route"))

        useCase.delivered(account, listOf("m1"))

        verify(sealedSend).send(eq(account), eq(tablet.identityPublic), any(), any(), anyOrNull(), anyOrNull())
    }
}

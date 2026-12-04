package com.construct.messenger.stealth

import com.construct.messenger.data.api.MessagingService
import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import shared.proto.services.v1.MessagingServiceOuterClass.IntakeVerdict

class SealedSendTest {

    @Test
    fun `only the server's privacy pass refusal is recognised`() {
        assertEquals("missing_token", SealedSend.rejectionLabel(refusal("privacy_pass:missing_token")))
        assertNull(SealedSend.rejectionLabel(StatusException(Status.FAILED_PRECONDITION.withDescription("other"))))
        assertNull(SealedSend.rejectionLabel(StatusException(Status.UNAVAILABLE.withDescription("privacy_pass:x"))))
    }

    private val stealth = mock<StealthSenderService>()
    private val messaging = mock<MessagingService>()
    private val tokens = mock<BlindTokenService>()
    private val intake = mock<IntakeCredentials>()
    private val send = SealedSend(stealth, messaging, tokens, intake)
    private val ok = MessagingService.SendResult("id", true, "", false, 0, "a")

    /** Mutation: retry without afterPaymentRefusal — the same credential is refused again. */
    @Test
    fun `a refusal tops up, rebuilds paying, and sends once more — sealed`() = runTest {
        whenever(stealth.buildSealedInner(any(), any(), any(), any(), eq(false), anyOrNull(), anyOrNull(), anyOrNull())).thenReturn(byteArrayOf(1))
        whenever(stealth.buildSealedInner(any(), any(), any(), any(), eq(true), anyOrNull(), anyOrNull(), anyOrNull())).thenReturn(byteArrayOf(2))
        whenever(messaging.sendSealedMessage(any())).thenAnswer {
            if ((it.arguments[0] as ByteArray)[0] == 1.toByte()) throw refusal("privacy_pass:missing_token") else ok
        }

        val result = send.send("peer", ByteArray(32), byteArrayOf(9), SealedEnvelopeType.GENERIC)

        assertTrue(result.success)
        inOrder(tokens, stealth) {
            verify(tokens).forceReplenish()
            verify(stealth).buildSealedInner(any(), any(), any(), any(), eq(true), anyOrNull(), anyOrNull(), anyOrNull())
        }
        verify(messaging, never()).sendMessage(any(), any(), any(), any(), any(), any(), anyOrNull())
    }

    /** Both builds name the message's spend unit. Mutation that reddens it: drop it from `build`. */
    @Test
    fun `the spend unit goes with the first build and the paid one`() = runTest {
        whenever(stealth.buildSealedInner(any(), any(), any(), any(), eq(false), anyOrNull(), anyOrNull(), anyOrNull())).thenReturn(byteArrayOf(1))
        whenever(stealth.buildSealedInner(any(), any(), any(), any(), eq(true), anyOrNull(), anyOrNull(), anyOrNull())).thenReturn(byteArrayOf(2))
        whenever(messaging.sendSealedMessage(any())).thenAnswer {
            if ((it.arguments[0] as ByteArray)[0] == 1.toByte()) throw refusal("privacy_pass:double_spent") else ok
        }

        send.send("peer", ByteArray(32), byteArrayOf(9), SealedEnvelopeType.GENERIC, spendUnit = "m1")

        verify(stealth).buildSealedInner(any(), any(), any(), any(), eq(false), anyOrNull(), anyOrNull(), eq("m1"))
        verify(stealth).buildSealedInner(any(), any(), any(), any(), eq(true), anyOrNull(), anyOrNull(), eq("m1"))
    }

    @Test
    fun `any other error is the caller's`() = runTest {
        whenever(stealth.buildSealedInner(any(), any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull())).thenReturn(byteArrayOf(1))
        whenever(messaging.sendSealedMessage(any())).thenAnswer { throw StatusException(Status.UNAVAILABLE) }

        val thrown = runCatching { send.send("peer", ByteArray(32), byteArrayOf(9), SealedEnvelopeType.GENERIC) }.exceptionOrNull()

        assertTrue(thrown is StatusException)
        verify(tokens, never()).forceReplenish()
    }

    /** On an established session the core's envelope goes, sealed once: the rebuild after a refusal
     * changes the payment, not the message. Mutation that reddens it: seal inside `build`. */
    @Test
    fun `a ratchet message goes as the core's envelope, sealed once`() = runTest {
        val envelope = byteArrayOf(0x45)
        whenever(stealth.sessionEnvelope(any(), any())).thenReturn(envelope)
        whenever(stealth.buildSealedInner(any(), any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull())).thenReturn(byteArrayOf(1))
        whenever(messaging.sendSealedMessage(any())).thenAnswer { throw refusal("privacy_pass:missing_token") }.thenReturn(ok)

        send.send("peer", ByteArray(32), byteArrayOf(9), SealedEnvelopeType.GENERIC)

        verify(stealth, times(1)).sessionEnvelope(any(), any())
        verify(stealth).buildSealedInner(any(), any(), any(), any(), eq(false), eq(envelope), anyOrNull(), anyOrNull())
        verify(stealth).buildSealedInner(any(), any(), any(), any(), eq(true), eq(envelope), anyOrNull(), anyOrNull())
    }

    /** A DECRYPTION_ERROR the core boxed to the identity key is not a ratchet message: it is never
     * offered for sealing, and one it already enveloped is sent as it is. */
    @Test
    fun `only a ratchet message is offered to the core for sealing`() = runTest {
        whenever(stealth.buildSealedInner(any(), any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull())).thenReturn(byteArrayOf(1))
        whenever(messaging.sendSealedMessage(any())).thenReturn(ok)

        send.send("peer", ByteArray(32), byteArrayOf(9), SealedEnvelopeType.DECRYPTION_ERROR)
        send.send("peer", ByteArray(32), ByteArray(0), SealedEnvelopeType.GENERIC, envelope = byteArrayOf(0x28))

        verify(stealth, never()).sessionEnvelope(any(), any())
        verify(stealth).buildSealedInner(any(), any(), any(), eq(SealedEnvelopeType.DECRYPTION_ERROR), any(), eq(null), anyOrNull(), anyOrNull())
        verify(stealth).buildSealedInner(any(), any(), any(), eq(SealedEnvelopeType.GENERIC), any(), eq(byteArrayOf(0x28)), anyOrNull(), anyOrNull())
    }

    /** Before the peer answers, a first flight goes sealed whole, sealed once for a rebuild too.
     * Mutation that reddens it: drop `firstFlight` from `build`. */
    @Test
    fun `a first flight goes sealed whole, sealed once`() = runTest {
        val sealed = byteArrayOf(0x22)
        whenever(stealth.firstFlight(any(), any())).thenReturn(sealed)
        whenever(stealth.buildSealedInner(any(), any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull())).thenReturn(byteArrayOf(1))
        whenever(messaging.sendSealedMessage(any())).thenAnswer { throw refusal("privacy_pass:missing_token") }.thenReturn(ok)

        send.send("peer", ByteArray(32), byteArrayOf(9), SealedEnvelopeType.GENERIC)

        verify(stealth, times(1)).firstFlight(any(), any())
        verify(stealth).buildSealedInner(any(), any(), any(), any(), eq(false), eq(null), eq(sealed), anyOrNull())
        verify(stealth).buildSealedInner(any(), any(), any(), any(), eq(true), eq(null), eq(sealed), anyOrNull())
    }

    /** A first flight the core cannot seal is not sent at all: its header names the sender.
     * Mutation that reddens it: catch the throw and fall back to the certificate path. */
    @Test
    fun `a first flight that cannot be sealed is not sent`() = runTest {
        whenever(stealth.firstFlight(any(), any())).thenAnswer { throw IllegalStateException("cannot seal") }

        val thrown = runCatching { send.send("peer", ByteArray(32), byteArrayOf(9), SealedEnvelopeType.GENERIC) }.exceptionOrNull()

        assertTrue(thrown is IllegalStateException)
        verify(messaging, never()).sendSealedMessage(any())
    }

    /** An established session's envelope is never also offered as a first flight. */
    @Test
    fun `an envelope is not offered as a first flight`() = runTest {
        whenever(stealth.sessionEnvelope(any(), any())).thenReturn(byteArrayOf(0x45))
        whenever(stealth.buildSealedInner(any(), any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull())).thenReturn(byteArrayOf(1))
        whenever(messaging.sendSealedMessage(any())).thenReturn(ok)

        send.send("peer", ByteArray(32), byteArrayOf(9), SealedEnvelopeType.GENERIC)

        verify(stealth, never()).firstFlight(any(), any())
    }

    private fun refusal(description: String) = StatusException(Status.FAILED_PRECONDITION.withDescription(description))

    /** Mutation: suspend on anything but NOT_ACCEPTED — a server outage or rotation costs a working key a day. */
    @Test
    fun `only a tag the recipient does not accept suspends the key`() {
        IntakeVerdict.values().filter { it != IntakeVerdict.UNRECOGNIZED }.forEach { verdict ->
            assertEquals(
                verdict.name,
                verdict == IntakeVerdict.INTAKE_VERDICT_NOT_ACCEPTED,
                IntakeCredentials.Verdict.suspendsKey(verdict),
            )
        }
    }

    /** Mutation: ignore the verdict — under warn a stale key is presented forever, the defect. */
    @Test
    fun `the server's verdict reaches the key of the recipient it was for`() = runTest {
        whenever(stealth.buildSealedInner(any(), any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull())).thenReturn(byteArrayOf(1))
        whenever(messaging.sendSealedMessage(any())).thenReturn(ok.copy(intakeVerdict = IntakeVerdict.INTAKE_VERDICT_NOT_ACCEPTED))

        send.send("peer", ByteArray(32), byteArrayOf(9), SealedEnvelopeType.GENERIC)

        verify(intake).onVerdict("peer", IntakeVerdict.INTAKE_VERDICT_NOT_ACCEPTED)
    }
}

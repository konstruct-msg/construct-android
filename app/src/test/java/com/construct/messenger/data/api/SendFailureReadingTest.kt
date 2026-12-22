package com.construct.messenger.data.api

import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.construct_core.SendFailureKind

/**
 * The platform → `SendFailureKind` adapter, and what the core's `after_send_failure` then decides
 * for it (todo 294). The decision itself is construct-rules `send_failure`, tested in the core;
 * this pins the mapping Android feeds it — the boundary that used to mark every failure failed.
 *
 * Mutations: `kindOf` collapsing every error to one kind, or `waitsForAPath` answering a constant,
 * redden the cases below.
 */
class SendFailureReadingTest {

    @Test
    fun `a gRPC status maps to that status`() {
        assertEquals(SendFailureKind.Status(1u), SendFailureReading.kindOf(StatusException(Status.CANCELLED)))
        assertEquals(SendFailureKind.Status(4u), SendFailureReading.kindOf(StatusException(Status.DEADLINE_EXCEEDED)))
        assertEquals(SendFailureKind.Status(14u), SendFailureReading.kindOf(StatusRuntimeException(Status.UNAVAILABLE)))
    }

    @Test
    fun `a socket failure is no answer, not a status`() {
        assertEquals(SendFailureKind.NoAnswer, SendFailureReading.kindOf(IOException("connection reset")))
    }

    @Test
    fun `a wrapped cause is read through the chain`() {
        assertEquals(SendFailureKind.NoAnswer, SendFailureReading.kindOf(RuntimeException(IOException("reset"))))
        assertEquals(
            SendFailureKind.Status(1u),
            SendFailureReading.kindOf(RuntimeException(StatusException(Status.CANCELLED))),
        )
    }

    @Test
    fun `an error that is neither status nor path is unknown`() {
        assertEquals(SendFailureKind.Status(2u), SendFailureReading.kindOf(IllegalStateException("boom")))
    }

    @Test
    fun `no answer and the cut-path statuses queue`() {
        assertTrue(SendFailureReading.waitsForAPath(IOException("reset")))
        assertTrue(SendFailureReading.waitsForAPath(StatusException(Status.CANCELLED)))
        assertTrue(SendFailureReading.waitsForAPath(StatusException(Status.DEADLINE_EXCEEDED)))
        assertTrue(SendFailureReading.waitsForAPath(StatusException(Status.UNAVAILABLE)))
    }

    /** The address sent too much; the message is as good as before (vault todo 446). */
    @Test
    fun `a refusal by the rate limit queues`() {
        assertTrue(SendFailureReading.waitsForAPath(StatusException(Status.RESOURCE_EXHAUSTED)))
    }

    @Test
    fun `an answer about the message fails it`() {
        for (code in listOf(Status.UNKNOWN, Status.INVALID_ARGUMENT, Status.NOT_FOUND, Status.PERMISSION_DENIED, Status.INTERNAL, Status.UNAUTHENTICATED)) {
            assertFalse("code ${code.code}", SendFailureReading.waitsForAPath(StatusException(code)))
        }
    }
}

package com.construct.messenger.history

import io.grpc.Status
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import uniffi.construct_core.HistoryException
import uniffi.construct_core.HistoryExportException
import uniffi.construct_core.HistoryImport
import uniffi.construct_core.HistoryImportException

/** The loop around the core's import, and the names of what stops one. Each test names its mutation. */
class HistoryStreamsTest {
    /**
     * Cancelled while it waits for bytes: the core hears the input is over and drops the half of a
     * file it was writing. Mutation: let the cancellation pass without `endOfInput`.
     */
    @Test
    fun aCancelledImportIsClosed() = runTest {
        val import: HistoryImport = mock { on { need() } doReturn 10u }
        val waiting = CompletableDeferred<Unit>()
        val job = launch {
            import.run(input = { waiting.complete(Unit); awaitCancellation() }, account = { emptyList() })
        }
        waiting.await()
        job.cancelAndJoin()
        verify(import).endOfInput()
        verify(import, never()).feed(any())
    }

    /** The same broken signature is the file's when we read it, the directory's when we write to a device. */
    @Test
    fun aBadSignatureIsNamedByTheDirection() {
        val signature = HistoryException.SignatureInvalid("signature_invalid")
        assertEquals(HistoryTransferFailure.DAMAGED, historyFailureOf(HistoryImportException.Protocol(signature), sending = false))
        assertEquals(HistoryTransferFailure.NOT_VERIFIED, historyFailureOf(HistoryExportException.Protocol(signature), sending = true))
    }

    /** Each has its own thing to do about it. Mutation: any two of these under one name. */
    @Test
    fun whatStoppedItIsNamed() {
        fun named(e: Throwable) = historyFailureOf(e, sending = false)
        assertEquals(HistoryTransferFailure.STALE, named(HistoryImportException.Protocol(HistoryException.KemKeyIdMismatch(""))))
        assertEquals(HistoryTransferFailure.OTHER_ACCOUNT, named(HistoryImportException.Protocol(HistoryException.UserMismatch(""))))
        assertEquals(HistoryTransferFailure.DAMAGED, named(HistoryImportException.Protocol(HistoryException.Malformed(""))))
        assertEquals(HistoryTransferFailure.DEVICE_GONE, named(HistoryImportException.UnknownSender()))
        assertEquals(HistoryTransferFailure.STORAGE, named(HistoryImportException.Storage()))
        assertEquals(HistoryTransferFailure.PLACE, named(IOException("gone")))
        assertEquals(HistoryTransferFailure.NETWORK, named(Status.UNAVAILABLE.asRuntimeException()))
        assertEquals(HistoryTransferFailure.NETWORK, named(Status.UNAVAILABLE.asException()))
    }

    /** Over the network an early end is the connection's, and there is no file. Mutation: the file's names here too. */
    @Test
    fun whatStoppedANearbyTransferIsNamed() {
        fun named(e: Throwable) = historyFailureOf(e, sending = false, nearby = true)
        assertEquals(HistoryTransferFailure.CONNECTION_LOST, named(IOException("reset")))
        assertEquals(HistoryTransferFailure.CONNECTION_LOST, named(HistoryImportException.Protocol(HistoryException.Truncated(""))))
        assertEquals(HistoryTransferFailure.NO_LOCAL_NETWORK, named(NearbyUnavailableException("refused")))
        assertEquals(HistoryTransferFailure.DAMAGED, historyFailureOf(HistoryImportException.Protocol(HistoryException.Truncated("")), sending = false))
    }

    /** The UUID's bytes in order. Mutation: swap the halves. */
    @Test
    fun theAccountIsItsSixteenBytes() {
        val bytes = historyAccountBytes("00010203-0405-0607-0809-0a0b0c0d0e0f")
        assertArrayEquals(ByteArray(16) { it.toByte() }, bytes)
    }
}

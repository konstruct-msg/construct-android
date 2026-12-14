package com.construct.messenger.media

import java.io.ByteArrayInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How a shared file is read into memory. The exact-size read saves one copy of a large file — and
 * the first version of it refused a provider that under-reported its size, which this pins down
 * (2026-12-11). Each test names the mutation that reddens it.
 */
class InMemoryReadTest {
    private fun bytes(size: Int) = ByteArray(size) { (it % 251).toByte() }
    private fun read(size: Int, declared: Long, remaining: Long = 10_000) =
        readWithinLimit(ByteArrayInputStream(bytes(size)), declared, remaining)

    @Test
    fun anExactSizeIsReadOnce() {
        val got = read(size = 4096, declared = 4096)
        assertEquals(4096, got.size)
        assertArrayEquals(bytes(4096), got)
    }

    /** A provider that named more than it has: the array is trimmed, the file is accepted. */
    @Test
    fun anOverReportedSizeIsTrimmed() {
        val got = read(size = 1000, declared = 4096)
        assertEquals(1000, got.size)
        assertArrayEquals(bytes(1000), got)
    }

    /**
     * A provider that named less than it has: the rest is read within the same limit. Mutation:
     * refuse the byte past the declared size — this reddens.
     */
    @Test
    fun anUnderReportedSizeIsReadOn() {
        val got = read(size = 4096, declared = 1000)
        assertEquals(4096, got.size)
        assertArrayEquals(bytes(4096), got)
    }

    /** No size at all: a growing stream, still bounded. */
    @Test
    fun anUnknownSizeIsReadWithinTheLimit() {
        val got = read(size = 500, declared = -1)
        assertEquals(500, got.size)
    }

    /** More than the caller allows is refused, whether it was declared or discovered. */
    @Test
    fun moreThanTheLimitIsRefused() {
        assertTrue(
            runCatching { read(size = 500, declared = 400, remaining = 400) }.exceptionOrNull() is PickedFiles.TooLarge,
        )
        assertTrue(
            runCatching { read(size = 500, declared = -1, remaining = 400) }.exceptionOrNull() is PickedFiles.TooLarge,
        )
        assertTrue(
            runCatching { read(size = 500, declared = 900, remaining = 400) }.exceptionOrNull() is PickedFiles.TooLarge,
        )
    }

    /** A cancelled import stops reading and yields to the caller's cancellation. */
    @Test
    fun aCancelledReadStops() {
        var calls = 0
        val failure = runCatching {
            readWithinLimit(ByteArrayInputStream(bytes(10_000)), declaredSize = -1, remaining = 10_000) { calls++ < 2 }
        }.exceptionOrNull()
        assertTrue("$failure", failure is kotlinx.coroutines.CancellationException)
        assertTrue(calls >= 2)
    }

    /**
     * The picker's own read: a file over the limit is refused before a byte is read, and a phone
     * without the room refuses too, instead of dying at the send button. Mutation: drop the
     * `refusingOutOfMemory` wrapper — the last case reddens.
     */
    @Test
    fun aPickedFileIsSizedOnceAndRefusedWithoutRoom() {
        val files = PickedFiles(android.app.Application())
        val exact = files.readPicked("v.mp4", "video/mp4", 4096) { ByteArrayInputStream(bytes(4096)) }
        assertEquals(4096, exact.bytes.size)

        val over = runCatching {
            files.readPicked("v.mp4", "video/mp4", PickedFiles.MAX_BYTES + 1) { ByteArrayInputStream(bytes(10)) }
        }.exceptionOrNull()
        assertTrue("$over", over is PickedFiles.TooLarge)

        val noRoom = runCatching {
            files.readPicked("v.mp4", "video/mp4", 4096) { throw OutOfMemoryError("heap") }
        }.exceptionOrNull()
        assertTrue("$noRoom", noRoom is PickedFiles.TooLarge)
    }
}

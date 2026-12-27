package com.construct.messenger.data.local

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What this device holds about the account's others. Each test names its mutation. */
class HistoryPinStoreTest {
    private val pins = HistoryPinStore(FakeSessionBlobStore())
    private val scanned = ByteArray(32) { 1 }

    /** An old QR names nobody, and what an earlier link named goes. Mutation: keep the old pin. */
    @Test
    fun aQrWithoutAFingerprintPinsNothing() = runTest {
        assertNull(pins.current())
        pins.holdScanned(scanned)
        assertArrayEquals(scanned, pins.current())
        pins.holdScanned(null)
        assertNull(pins.current())
    }

    /** No pin yet is not the same as nobody known. Mutation: hold nothing when the QR was ours. */
    @Test
    fun theDirectorysWordIsHeldAsAnEmptyList() = runTest {
        pins.holdDirectoryOnly()
        assertArrayEquals(ByteArray(0), pins.current())
        pins.keep(scanned + scanned)
        assertArrayEquals(scanned + scanned, pins.current())
    }
}

package com.construct.messenger.data.local

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.construct_core.HistoryPin

/** What this device holds about the other one. Each test names its mutation. */
class HistoryPinStoreTest {
    private val pins = HistoryPinStore(FakeSessionBlobStore())
    private val scanned = ByteArray(32) { 1 }
    private val other = ByteArray(32) { 2 }

    private suspend fun held() = (pins.current() as HistoryPin.Fingerprint).fingerprint

    /** An old QR names nobody, and what an earlier link named goes. Mutation: keep the old pin. */
    @Test
    fun aQrWithoutAFingerprintPinsNothing() = runTest {
        assertEquals(HistoryPin.Absent, pins.current())
        pins.holdScanned(scanned)
        assertArrayEquals(scanned, held())
        pins.holdScanned(null)
        assertEquals(HistoryPin.Absent, pins.current())
    }

    /** Mutation: settle over any pin: the certificates of the account start from the scanned device. */
    @Test
    fun onlyTheDirectorysWordIsReplacedByTheFirstSender() = runTest {
        pins.settle(other)
        assertEquals(HistoryPin.Absent, pins.current())
        pins.holdDirectoryOnly()
        assertEquals(HistoryPin.BundleOnly, pins.current())
        pins.settle(scanned)
        assertArrayEquals(scanned, held())
        pins.settle(other)
        assertArrayEquals(scanned, held())
    }
}

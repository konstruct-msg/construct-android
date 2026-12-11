package com.construct.messenger.data.repository

import com.construct.messenger.data.api.MediaService
import io.grpc.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * A download's failure line has to say what the tester log of 2026-12-10 could not: whether a byte
 * arrived, how long to the first one, and what the connection and network were. Each test names
 * the mutation that reddens it.
 */
class TransferFailureLineTest {
    private fun line(bytes: Int, firstByte: Long?, wire: Long = 0) = transferFailure(
        Status.Code.UNAVAILABLE,
        ms = 34_521,
        attempt = 2,
        stats = MediaService.TransferStats().apply {
            this.bytes = bytes
            this.firstByteMs = firstByte
            this.wire = wire
        },
        link = "IDLE",
        network = "cellular+vpn",
    )

    /** A connection that never came up, or a server that never answered. Mutation: drop the zero case. */
    @Test
    fun nothingArrivedSaysSo() {
        assertEquals(
            "failed (UNAVAILABLE) after 34521 ms, try 2 — wire 0 KB, 0 B delivered, no message; link IDLE; network cellular+vpn",
            line(0, null),
        )
    }

    /**
     * Bytes that stopped mid-way say where they stopped. Mutation: print only the byte count, or
     * only the first byte — this reddens.
     */
    @Test
    fun whatArrivedSaysHowFarAndHowFast() {
        assertEquals(
            "failed (UNAVAILABLE) after 34521 ms, try 2 — wire 256 KB, 262144 B delivered, first message 41 ms; link IDLE; network cellular+vpn",
            line(262_144, 41, wire = 262_149),
        )
    }

    /**
     * A message here is 256 KiB. A path that stalls after 16–20 KB of one must read as 18 KB on the
     * wire and nothing delivered — not as "nothing arrived". Mutation: report `bytes` instead of
     * `wire` — this reddens (2026-12-11).
     */
    @Test
    fun bytesThatNeverMadeAMessageStillCount() {
        assertEquals(
            "failed (UNAVAILABLE) after 34521 ms, try 2 — wire 18 KB, 0 B delivered, no message; link READY, up 12 s, call 1; network cellular+vpn",
            transferFailure(
                Status.Code.UNAVAILABLE, ms = 34_521, attempt = 2,
                stats = MediaService.TransferStats().apply { wire = 18_432 },
                link = "READY, up 12 s, call 1", network = "cellular+vpn",
            ),
        )
    }

    /** A log line is a file a tester sends: no address, no id, no port in it. */
    @Test
    fun theLineCarriesNoAddress() {
        val text = line(262_144, 41)
        assertFalse(text, text.contains("@") || text.contains("://") || text.contains("443"))
    }
}

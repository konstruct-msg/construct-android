package com.construct.messenger.data.api

/**
 * The last time a byte moved on the wire, either way. A transfer ends when this goes quiet, not
 * when a clock runs out: a 70 MB video at 3 Mbit/s needs minutes by design, and the whole-call
 * deadlines this replaces (180 s down, 300 s up) cut it mid-transfer on an OnePlus on 2026-12-11
 * (`DEADLINE_EXCEEDED after 300010 ms`, then the retry started from zero).
 */
/**
 * Monotonic milliseconds. `SystemClock` reads 0 in the JVM unit tests (`returnDefaultValues`), and a
 * watchdog that cannot see time cannot be tested.
 */
internal fun monotonicMs(): Long = System.nanoTime() / 1_000_000

class WireWatch(private val quietMs: Long, private val now: () -> Long = ::monotonicMs) {
    @Volatile private var last = now()

    /** A byte reached or left the socket. */
    fun sawBytes() {
        last = now()
    }

    /** How long the wire has said nothing. */
    fun quietFor(): Long = now() - last

    /** Nothing for [quietMs]: the transfer is over, whatever the clock says. */
    fun stalled(): Boolean = quietFor() >= quietMs
}

package com.construct.messenger.veil

import java.io.Closeable
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import uniffi.construct_core.FrontDial
import uniffi.construct_core.FrontDialEnd
import uniffi.construct_core.FrontDialWay
import uniffi.construct_core.FrontResult
import uniffi.construct_core.FrontStanding
import uniffi.construct_core.NextFrontDial
import uniffi.construct_core.frontDialResults
import uniffi.construct_core.nextFrontDial

/**
 * Dials fronts until one comes up. Which is dialled, when, and for how long is the core's rule
 * ([nextFrontDial]): the next front starts beside the last after a second of silence, and the
 * first handshake wins. This runs the dials, each on a thread of its own, and closes the losers.
 * One front alone is a race too: a second connection beside a silent first. **Canon:** iOS
 * `FrontRace`.
 *
 * Until 2026-12-20 fronts were dialled one after another, and with the first one down every start
 * took 13 s more (vault `decisions/the-next-front-does-not-wait-for-the-last.md`).
 */
internal class FrontRace<T : Any>(
    /**
     * A native handshake. It hands the socket it opens to `opened` before it blocks on it, so the
     * race can close it — the only thing that wakes a blocked handshake.
     */
    private val native: (address: String, opened: (Closeable) -> Unit) -> T,
    /** rustls to this front; it bounds itself and blocks. Throws when it did not come up. */
    private val fallback: (address: String) -> T = { throw SocketTimeoutException("no handshake") },
    /** A handshake that came up after the race was over. */
    private val discard: (T) -> Unit,
    /** Tests run the core's seconds faster. */
    private val speed: Int = 1,
) {
    /** [won]: the front that came up, with [value]. Else [error] is why the last one tried did not. */
    class Outcome<T>(val won: String?, val value: T?, val results: List<FrontResult>, val error: Throwable?)

    private class Answer<T>(val dial: Int, val result: Result<T>)

    private val startedNs = System.nanoTime()
    private fun nowMs() = (System.nanoTime() - startedNs) * speed / 1_000_000

    private val answers = LinkedBlockingQueue<Answer<T>>()
    private val dials = mutableListOf<FrontDial>()
    private val giveUpAtMs = mutableMapOf<Int, Long>()
    private var lastError: Throwable? = null

    /** Guards itself and [over]: the sockets opened, by dial. */
    private val opened = mutableListOf<Pair<Int, Closeable>>()
    private var over = false

    /** Blocks until a front came up or all failed. An interrupt ends it: every socket is closed. Once per instance. */
    fun run(order: List<String>): Outcome<T> {
        try {
            while (true) {
                if (Thread.interrupted()) throw InterruptedException()
                when (val next = nextFrontDial(order, dials, nowMs())) {
                    is NextFrontDial.Native -> dialNatively(next.address, next.timeoutMs.toLong())
                    is NextFrontDial.Fallback -> {
                        val dial = begin(next.address, FrontDialWay.FALLBACK)
                        val result = runCatching { fallback(next.address) }
                        result.onSuccess { return won(dial, it) }
                        failed(dial, result.exceptionOrNull()!!)
                    }
                    is NextFrontDial.Wait -> {
                        val answer = await(next.untilMs) ?: continue
                        // Given up already, and its socket closed.
                        if (dials[answer.dial].ended != null) {
                            answer.result.onSuccess(discard)
                            continue
                        }
                        answer.result.onSuccess { return won(answer.dial, it) }
                        failed(answer.dial, answer.result.exceptionOrNull()!!)
                    }
                    NextFrontDial.AllFailed -> return Outcome(null, null, frontDialResults(dials, null, nowMs()), lastError)
                }
            }
        } finally {
            settle(winner = null)
        }
    }

    private fun begin(address: String, way: FrontDialWay): Int {
        dials += FrontDial(address, way, nowMs(), ended = null)
        return dials.lastIndex
    }

    private fun dialNatively(address: String, timeoutMs: Long) {
        val dial = begin(address, FrontDialWay.NATIVE)
        giveUpAtMs[dial] = nowMs() + timeoutMs
        thread(name = "veil-front-dial", isDaemon = true) {
            val result = runCatching {
                native(address) { socket ->
                    val late = synchronized(opened) {
                        if (!over) opened += dial to socket
                        over
                    }
                    // Opened after the race was over: not to be dialled at all.
                    if (late) socket.close()
                }
            }
            val late = synchronized(opened) {
                if (!over) answers.put(Answer(dial, result))
                over
            }
            if (late) result.onSuccess(discard)
        }
    }

    /** The next answer; null when the time to ask again came first, or a dial ran out of its own. */
    private fun await(untilMs: Long?): Answer<T>? {
        val (expiring, expiresMs) = giveUpAtMs.filterKeys { dials[it].ended == null }.minBy { it.value }
        val wakeMs = minOf(untilMs ?: expiresMs, expiresMs)
        // Rounded up: woken a moment early, the rule would only say to wait again.
        val waitMs = ((wakeMs - nowMs()).coerceAtLeast(0) + speed - 1) / speed
        answers.poll(waitMs, TimeUnit.MILLISECONDS)?.let { return it }
        if (nowMs() >= expiresMs) {
            synchronized(opened) { opened.filter { it.first == expiring } }.forEach { runCatching { it.second.close() } }
            failed(expiring, SocketTimeoutException("no handshake in time"))
        }
        return null
    }

    private fun failed(dial: Int, error: Throwable) {
        val end = if (AnotherKeyException.behind(error) != null) FrontDialEnd.ANOTHER_KEY else FrontDialEnd.FAILED
        dials[dial] = dials[dial].copy(ended = end)
        lastError = error
    }

    private fun won(dial: Int, value: T): Outcome<T> {
        val address = dials[dial].address
        val results = frontDialResults(dials, address, nowMs())
        settle(winner = dial)
        return Outcome(address, value, results, null)
    }

    /** Ends the race: closes every socket but the winner's, and discards a handshake already queued. */
    private fun settle(winner: Int?) {
        val losers = synchronized(opened) {
            over = true
            opened.filter { it.first != winner }.also { opened.clear() }
        }
        generateSequence { answers.poll() }.forEach { it.result.onSuccess(discard) }
        losers.forEach { runCatching { it.second.close() } }
    }
}

/**
 * What the dials of this process showed of each front, for the order of the next start
 * (`frontDialOrder`). In memory only and cleared on a network path change: nothing about which
 * front died on which network is persisted (`decisions/no-client-side-network-learning.md`). A
 * front is only put behind the others, never dropped; its pin stays in [VeilFrontStore], so
 * eviction is never censor-triggerable.
 */
internal class FrontStandings {
    private val failures = ConcurrentHashMap<String, Int>()
    private val silent: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun failures(address: String): Int = failures[address] ?: 0
    fun isSilent(address: String): Boolean = address in silent

    /** Fronts whose last dial failed: they are no spares now. */
    fun failing(): Set<String> = failures.keys.toSet()

    fun note(results: List<FrontResult>) = results.forEach {
        when (it.standing) {
            FrontStanding.CAME_UP -> {
                failures -= it.address
                silent -= it.address
            }
            FrontStanding.FAILED -> failed(it.address)
            FrontStanding.SILENT -> silent += it.address
        }
    }

    fun failed(address: String) {
        failures.merge(address, 1, Int::plus)
    }

    fun clear() {
        failures.clear()
        silent.clear()
    }
}

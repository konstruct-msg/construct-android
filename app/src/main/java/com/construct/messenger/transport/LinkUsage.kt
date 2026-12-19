package com.construct.messenger.transport

import android.os.SystemClock

/**
 * How long the connection under a channel has been carrying, and how many calls it has carried
 * since: a failure line has to say whether a dead download sat on a socket opened long ago or on a
 * fresh one. The tester log of 2026-12-10 could not say, and that is the one fact that separates
 * "our client reused a dead connection" from "the network carried nothing on any connection".
 */
class LinkUsage(private val now: () -> Long = SystemClock::elapsedRealtime) {
    /** One connection, for the calls that started on it: they still hold it when it is replaced. */
    class Link(private val now: () -> Long) {
        @Volatile private var lastAnswerAt: Long? = null

        /** Headers, a message or a refusal came. */
        fun answered() {
            lastAnswerAt = now()
        }

        /** How long nothing has come on it; null when nothing ever did. */
        fun quietMs(): Long? = lastAnswerAt?.let { now() - it }
    }

    /** The connection the next call goes on. */
    @Volatile var link = Link(now)
        private set

    @Volatile private var readyAt: Long? = null
    @Volatile private var calls = 0

    /**
     * The channel became `READY`. The age is stamped here; the call that caused the dial has
     * already been counted and stays counted, so a fresh connection says "up 0 s, call 1".
     */
    fun ready() {
        if (readyAt == null) readyAt = now()
    }

    /**
     * The connection is gone (idle, failed, shut down): the next call dials, and the count starts
     * over. `CONNECTING` is not this: a dial is already under way and its call is counted.
     */
    fun idle() {
        readyAt = null
        calls = 0
        link = Link(now)
    }

    /** A call started on the current connection; returns its place in the count. */
    fun callStarted(): Int {
        calls++
        return calls
    }

    /** `READY, up 42 s, call 3`; `IDLE, no connection up`. */
    fun describe(state: String): String {
        val at = readyAt ?: return "$state, no connection up"
        return "$state, up ${(now() - at) / 1000} s, call $calls"
    }
}

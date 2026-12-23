package com.construct.messenger.diagnostics

import android.content.Context
import androidx.core.content.edit

/**
 * Whether a tester build keeps its log on disk (vault TODO 455). Off until the person turns it on:
 * testers are people we do not know, and a log shows which devices they wrote to and when. While
 * it is off the latest lines live in memory only, and turning it on puts them at the top of the file.
 *
 * iOS has the same choice (`LogRecording.swift`). It is this device's own setting, never compared
 * with another device's, and the core writes lines into this log, so it is not asked of the core.
 */
sealed interface LogRecording {
    data object Off : LogRecording

    /** Ends by itself at [endMs], and the log is deleted then. */
    data class Until(val endMs: Long) : LogRecording

    /** For those who report to us all the time. The log still goes back [DAYS] at most. */
    data object UntilTurnedOff : LogRecording

    fun isOn(nowMs: Long): Boolean = when (this) {
        Off -> false
        // An end further away than a term can be means the clock was moved back: over, not extended.
        is Until -> endMs > nowMs && endMs <= nowMs + LIMIT_MS
        UntilTurnedOff -> true
    }

    /** As kept in the preferences: when recording ends, in Unix ms. */
    val stored: Long
        get() = when (this) {
            Off -> 0
            is Until -> endMs
            UntilTurnedOff -> Long.MAX_VALUE
        }

    companion object {
        const val DAYS = 3
        const val DAY_MS = 86_400_000L
        const val LIMIT_MS = DAYS * DAY_MS

        fun threeDays(nowMs: Long): LogRecording = Until(nowMs + LIMIT_MS)

        /** [stored] is null before the person has chosen: then [unset]. */
        fun read(stored: Long?, nowMs: Long, unset: LogRecording): LogRecording = when (stored) {
            null -> unset
            Long.MAX_VALUE -> UntilTurnedOff
            else -> Until(stored).takeIf { it.isOn(nowMs) } ?: Off
        }
    }
}

/** Where the person's choice is kept. */
interface LogChoice {
    fun load(): Long?
    fun save(stored: Long)
}

/** Signing out clears it with everything else (`LocalDataWipe`). */
class LogChoicePreferences(context: Context) : LogChoice {
    private val prefs = context.getSharedPreferences("diagnostics", Context.MODE_PRIVATE)

    override fun load(): Long? = if (prefs.contains(KEY)) prefs.getLong(KEY, 0) else null
    override fun save(stored: Long) = prefs.edit { putLong(KEY, stored) }

    private companion object {
        const val KEY = "log_recording_until"
    }
}

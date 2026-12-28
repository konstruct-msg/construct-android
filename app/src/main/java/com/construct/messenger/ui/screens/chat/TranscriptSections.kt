package com.construct.messenger.ui.screens.chat

import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.construct.messenger.R
import com.construct.messenger.data.model.Message
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import uniffi.construct_core.TranscriptDayLabel
import uniffi.construct_core.transcriptDayHeaders

/** The reader's calendar day and the time zone it is counted in. */
internal data class Today(val date: LocalDate, val zone: ZoneId) {
    companion object {
        fun now(): Today = ZoneId.systemDefault().let { Today(LocalDate.now(it), it) }
    }
}

/** [Today], for a chat left open past midnight or brought back in another time zone. */
@Composable
internal fun rememberToday(): Today {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val today by produceState(remember { Today.now() }, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = Today.now()
                val midnight = value.date.plusDays(1).atStartOfDay(value.zone)
                delay(Duration.between(ZonedDateTime.now(value.zone), midnight).toMillis().coerceAtLeast(1))
            }
        }
    }
    return today
}

/**
 * What stands between the messages of a transcript: the day they were sent, the "new messages"
 * line, the one where the chat went on with another account ([Message.startsNextAccount]), and
 * the edges of a copy a contact handed over ([Message.copiedFrom]).
 * Where a day begins and what it is called is the core's (`transcript_day_headers`), so
 * every client draws the same; the words of a date are the platform's ([dayText]).
 */
internal class TranscriptSections(private val messages: List<Message>, unreadLine: String?, private val today: Today) {
    data class Day(val label: TranscriptDayLabel, val date: LocalDate)

    private val days: Map<Int, Day>
    private val starts: List<Int>
    private val lineIndex = if (unreadLine == null) -1 else messages.indexOfFirst { it.id == unreadLine }

    init {
        val dates = messages.map { Instant.ofEpochMilli(it.timestamp).atZone(today.zone).toLocalDate() }
        val headers = transcriptDayHeaders(dates.map { it.toEpochDay().toInt() }, today.date.toEpochDay().toInt())
        days = headers.associate { it.beforeRow.toInt().let { row -> row to Day(it.label, dates[row]) } }
        starts = days.keys.sorted()
    }

    /** The day to write above the row, when it is the first of one. */
    fun dayAbove(index: Int): Day? = days[index]

    /** The day the row belongs to. */
    fun dayOf(index: Int): Day? = days[starts.lastOrNull { it <= index }]

    fun isUnreadLine(index: Int): Boolean = index == lineIndex && index >= 0

    fun isAccountLine(index: Int): Boolean = messages.getOrNull(index)?.startsNextAccount == true

    /** The line above the row where a copy begins, or where it is over; null inside one and outside. */
    fun copyLine(index: Int): CopyLine? {
        val copy = (messages.getOrNull(index) ?: return null).copiedFrom
        if (copy == messages.getOrNull(index - 1)?.copiedFrom) return null
        return if (copy != null) CopyLine.BEGINS else CopyLine.ENDS
    }

    /** How many marks stand above the row: its day, a line, all or none. */
    fun marksAbove(index: Int): Int =
        listOf(index in days, isUnreadLine(index), isAccountLine(index), copyLine(index) != null).count { it }

    /**
     * The message after this one in its group. A date or the line between two messages ends the
     * group: the time under the first would otherwise be left out, with nothing beneath to say it.
     */
    fun nextInGroup(index: Int): Message? = if (marksAbove(index + 1) > 0) null else nextInGroup(index, messages)
}

/** The edges of what a contact handed over (todo 466). */
internal enum class CopyLine { BEGINS, ENDS }

/** The day in words: "Today", "Yesterday", "12 December", "12 December 2025". */
@Composable
internal fun dayText(day: TranscriptSections.Day): String {
    val locale = LocalConfiguration.current.locales[0]
    return when (day.label) {
        TranscriptDayLabel.TODAY -> stringResource(R.string.calls_section_today)
        TranscriptDayLabel.YESTERDAY -> stringResource(R.string.calls_section_yesterday)
        TranscriptDayLabel.THIS_YEAR -> remember(day, locale) { dateText(day.date, "dMMMM", locale) }
        TranscriptDayLabel.OTHER_YEAR -> remember(day, locale) { dateText(day.date, "dMMMMy", locale) }
    }
}

/** [date] with the fields of [skeleton], in the order and the forms of [locale]. */
internal fun dateText(date: LocalDate, skeleton: String, locale: Locale): String =
    date.format(DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, skeleton), locale))

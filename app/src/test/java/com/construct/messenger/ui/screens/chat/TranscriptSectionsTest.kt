package com.construct.messenger.ui.screens.chat

import android.app.Application
import com.construct.messenger.data.model.Message
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.construct_core.TranscriptDayLabel

/** The dates and the "new messages" line between messages, and the date over a scrolling chat (454). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TranscriptSectionsTest {
    private val zone = ZoneId.of("Asia/Yerevan")
    private val today = Today(LocalDate.of(2026, 12, 23), zone)

    private fun at(id: String, time: String, mine: Boolean = false) = Message(
        id = id, chatId = "c", body = id, isOutgoing = mine,
        timestamp = LocalDateTime.parse(time).atZone(zone).toInstant().toEpochMilli(),
    )

    private val messages = listOf(
        at("a", "2025-12-31T23:59"),
        at("b", "2026-12-12T10:00"),
        at("c", "2026-12-12T10:01"),
        // Past midnight here, still the 21st in UTC.
        at("d", "2026-12-22T00:01"),
        at("e", "2026-12-23T09:00"),
        at("f", "2026-12-23T09:01"),
    )

    @Test
    fun aDayIsTheReadersOwn() {
        val sections = TranscriptSections(messages, null, today)
        assertEquals(
            listOf(
                TranscriptDayLabel.OTHER_YEAR to LocalDate.of(2025, 12, 31),
                TranscriptDayLabel.THIS_YEAR to LocalDate.of(2026, 12, 12),
                null,
                TranscriptDayLabel.YESTERDAY to LocalDate.of(2026, 12, 22),
                TranscriptDayLabel.TODAY to LocalDate.of(2026, 12, 23),
                null,
            ),
            messages.indices.map { i -> sections.dayAbove(i)?.let { it.label to it.date } },
        )
        assertEquals(LocalDate.of(2026, 12, 12), sections.dayOf(2)!!.date)
        assertEquals(LocalDate.of(2026, 12, 23), sections.dayOf(5)!!.date)
    }

    /** Without it the time under the first of the two is left out, and nothing beneath says it. */
    @Test
    fun aDateOrTheLineEndsAGroup() {
        val night = listOf(at("a", "2026-12-22T23:59"), at("b", "2026-12-23T00:00"), at("c", "2026-12-23T00:01"), at("d", "2026-12-23T00:02"))
        val sections = TranscriptSections(night, unreadLine = "d", today)
        assertNull("a new day", sections.nextInGroup(0))
        assertEquals("c", sections.nextInGroup(1)?.id)
        assertNull("the line", sections.nextInGroup(2))
        assertEquals("d", TranscriptSections(night, null, today).nextInGroup(2)?.id)
    }

    /** Mutations: `marksAbove` does not count the line, or it stands above every row. */
    @Test
    fun theNewAccountsLineIsAMarkOfItsOwn() {
        val rows = messages.map { it.copy(startsNextAccount = it.id == "c") }
        val sections = TranscriptSections(rows, "c", today)
        assertEquals(listOf(2), rows.indices.filter(sections::isAccountLine))
        assertEquals("no new day there: two lines", 2, sections.marksAbove(2))
        assertFalse((-1..rows.size).any(TranscriptSections(messages, null, today)::isAccountLine))
        assertNull("it ends the group", TranscriptSections(rows, null, today).nextInGroup(1))
    }

    /** Mutations: a line above every message of the copy; no line where it is over; two copies read as one; `marksAbove` does not count it. */
    @Test
    fun aCopyHasItsEdges() {
        val givers = mapOf("b" to "anna", "c" to "anna", "d" to "kim")
        val sections = TranscriptSections(messages.map { it.copy(copiedFrom = givers[it.id]) }, null, today)
        val lines = messages.indices.associate { messages[it].id to sections.copyLine(it) }.filterValues { it != null }
        assertEquals(mapOf("b" to CopyLine.BEGINS, "d" to CopyLine.BEGINS, "e" to CopyLine.ENDS), lines)
        assertNull(sections.copyLine(messages.size))
        val sameDay = TranscriptSections(messages.map { it.copy(copiedFrom = if (it.id == "c") "anna" else null) }, null, today)
        assertEquals("no new day there: the line alone", 1, sameDay.marksAbove(2))
        assertNull("it ends the group", sameDay.nextInGroup(1))
        assertFalse(messages.indices.any { TranscriptSections(messages, null, today).copyLine(it) != null })
    }

    @Test
    fun theLineStandsAboveItsMessageAndNowhereWithoutOne() {
        val sections = TranscriptSections(messages, "e", today)
        assertEquals(listOf(4), messages.indices.filter(sections::isUnreadLine))
        assertEquals(2, sections.marksAbove(4))
        val gone = TranscriptSections(messages, "deleted", today)
        assertFalse((-1..messages.size).any(gone::isUnreadLine))
        assertTrue(TranscriptSections(emptyList(), "e", today).dayOf(0) == null)
    }

    @Test
    fun theFloatingDateIsTheFirstRowsUnlessAMarkStandsThere() {
        val sections = TranscriptSections(messages, "f", today)
        fun day(vararg rows: Pair<Int, Int>) = floatingDay(rows.map { RowPlace(it.first, it.second) }, sections, markHeight = 30)?.date?.dayOfMonth
        assertEquals(12, day(2 to -10, 3 to 100))
        assertNull("the next day's header is under it", day(2 to -80, 3 to 20))
        assertEquals("its own header has gone up", 12, day(1 to -30, 2 to 40))
        assertNull("its own header is still there", day(1 to -29, 2 to 40))
        assertNull("the line", day(5 to 0))
        assertNull(day())
    }

    @Test
    fun aDateIsWrittenInTheFormsOfTheLanguage() {
        val date = LocalDate.of(2025, 12, 31)
        assertEquals("31 декабря", dateText(date, "dMMMM", Locale.forLanguageTag("ru")))
        assertEquals("December 31", dateText(date, "dMMMM", Locale.US))
        assertEquals("December 31, 2025", dateText(date, "dMMMMy", Locale.US))
    }
}

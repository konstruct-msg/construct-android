package com.construct.messenger.diagnostics

import java.io.File
import java.util.Date
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A tester build keeps its log on disk only when the person asked for it, and not for long (vault TODO 455). */
class LogRecordingTest {

    @get:Rule val tmp = TemporaryFolder()

    private var nowMs = System.currentTimeMillis()
    private val choice = KeptChoice()
    private val logs get() = File(tmp.root, "logs")
    private val exports get() = File(tmp.root, "out")
    private val onDisk get() = logs.list().orEmpty().sorted()

    /** The collector of a tester build: off until chosen. A second one is a relaunch. */
    private fun launch(unset: LogRecording = LogRecording.Off) =
        LogCollector(logs, exports, available = true, unset = unset, choice = choice, now = { Date(nowMs) })

    private fun pass(days: Double) { nowMs += (days * LogRecording.DAY_MS).toLong() }
    private fun age(name: String, days: Double) =
        assertTrue(File(logs, name).setLastModified(nowMs - (days * LogRecording.DAY_MS).toLong()))

    private fun LogCollector.line(text: String) = append("INFO", "Test", text)

    /** What the person would send. */
    private fun LogCollector.sent() = createArchive("Device: test\n").readText()

    @Test
    fun `nothing is written until the person turns it on`() {
        val log = launch()
        log.line("before")
        log.recordCrash("main", RuntimeException("x"))
        assertTrue("sharing works from memory", log.sent().contains("before"))
        assertFalse(logs.exists())
        assertEquals(LogRecording.Off, log.recording)
        assertFalse("memory goes with the process", launch().sent().contains("before"))
    }

    /** The directory may be there: a crash between the end of a term and the deletion leaves it. */
    @Test
    fun `a line logged while off is not written even where a directory stands`() {
        val log = launch()
        logs.mkdirs()
        log.line("before")
        log.flush()
        assertEquals(emptyList<String>(), onDisk)
    }

    @Test
    fun `a debug build records from the start`() {
        val log = launch(unset = LogRecording.UntilTurnedOff)
        log.line("on disk")
        log.flush()
        assertTrue(File(logs, "current.log").readText().contains("on disk"))
    }

    @Test
    fun `memory is bounded`() {
        val log = launch()
        repeat(LogCollector.RECENT_CAPACITY + 10) { log.line("line $it") }
        val held = log.recentLines(Int.MAX_VALUE)
        assertEquals(LogCollector.RECENT_CAPACITY, held.size)
        assertTrue(held.last().endsWith("line ${LogCollector.RECENT_CAPACITY + 9}"))
    }

    @Test
    fun `the file begins with what was in memory and survives a relaunch`() {
        val log = launch()
        log.line("the failure")
        log.setRecording(LogRecording.threeDays(nowMs))
        log.line("after it")

        val text = log.sent()
        assertTrue(text.indexOf("the failure") in 0 until text.indexOf("after it"))
        assertEquals("one line, once", 2, text.split("after it").size)

        val next = launch()
        assertTrue(next.recording is LogRecording.Until)
        assertTrue(next.sent().contains("the failure"))
    }

    @Test
    fun `turning it off deletes the log, the copy made for sharing and the lines in memory`() {
        val log = launch()
        log.setRecording(LogRecording.UntilTurnedOff)
        log.line("secret")
        assertTrue(log.sent().contains("secret"))
        log.setRecording(LogRecording.Off)
        assertFalse(logs.exists())
        assertEquals(0, exports.list()!!.size)
        assertFalse(log.sent().contains("secret"))
        assertEquals(LogRecording.Off, launch().recording)
    }

    @Test
    fun `clearing while off leaves no file`() {
        val log = launch()
        log.line("secret")
        log.clear()
        assertFalse(logs.exists())
        assertFalse(log.sent().contains("secret"))
    }

    @Test
    fun `the term ends while the app runs`() {
        val log = launch()
        log.setRecording(LogRecording.threeDays(nowMs))
        pass(days = 2.9)
        assertTrue(log.recording is LogRecording.Until)
        pass(days = 0.2)
        assertEquals(LogRecording.Off, log.recording)
        log.line("one line later")
        log.flush()
        assertFalse(logs.exists())

        pass(days = -1.0)
        assertEquals("a clock moved back does not bring it back", LogRecording.Off, launch().recording)
    }

    @Test
    fun `the term ends while the app is closed`() {
        launch().setRecording(LogRecording.threeDays(nowMs))
        assertEquals(listOf("current.log"), onDisk)
        pass(days = 3.1)
        assertEquals(LogRecording.Off, launch().recording)
        assertFalse(logs.exists())
    }

    @Test
    fun `an end further than a term is not a term`() {
        val open = LogRecording.UntilTurnedOff
        assertEquals(LogRecording.Off, LogRecording.read(nowMs + 10 * LogRecording.DAY_MS, nowMs, unset = open))
        assertEquals(LogRecording.Off, LogRecording.read(null, nowMs, unset = LogRecording.Off))
        assertEquals(open, LogRecording.read(open.stored, nowMs, unset = LogRecording.Off))
        assertEquals("chosen off is not unset", LogRecording.Off, LogRecording.read(0, nowMs, unset = open))
    }

    @Test
    fun `a log without a term goes back three days`() {
        val log = launch()
        log.setRecording(LogRecording.UntilTurnedOff)
        for (name in listOf("1.log", "2.log", "crashes.log")) File(logs, name).writeText(name)
        age("1.log", 1.5)
        age("2.log", 2.1)
        age("crashes.log", 2.9)
        log.removeOld()
        assertEquals(listOf("1.log", "crashes.log", "current.log"), onDisk)
        age("crashes.log", 3.1)
        log.removeOld()
        assertEquals(listOf("1.log", "current.log"), onDisk)
    }

    /** An app left running would write one file for weeks, and its age is that of its last line. */
    @Test
    fun `a session's file is closed after a day`() {
        val log = launch()
        log.setRecording(LogRecording.UntilTurnedOff)
        log.line("first day")
        pass(days = 1.1)
        log.line("second day")
        log.flush()
        assertEquals(listOf("1.log", "current.log"), onDisk)
        assertFalse(File(logs, "current.log").readText().contains("first day"))
    }

    /** A mail app may read the copy after our process died; being started to serve it must not delete it. */
    @Test
    fun `a copy made for sharing outlives a restart by an hour`() {
        val log = launch()
        log.line("x")
        val copy = log.createArchive("")
        launch()
        assertTrue(copy.exists())
        nowMs += LogCollector.EXPORT_KEPT_MS + 60_000
        launch()
        assertFalse(copy.exists())
    }
}

package com.construct.messenger.diagnostics

import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The app's log, written to files so a session can be read after the fact and sent with a report.
 * **Canon:** iOS `LogCollector` — `current.log` plus three rotated files of 5 MB, the previous
 * session set aside at launch, the last lines held in memory, one archive to share.
 *
 * A public build has no log ([available]): nothing on disk, no lines in memory. A tester build has
 * one the person turns on ([LogRecording]); until then the last lines are in memory only.
 *
 * Plain `java.io`, no Android types: the rules are tested on the JVM against a temporary directory.
 */
class LogCollector(
    private val directory: File,
    /** Copies made for sharing; only this class writes and empties it. */
    private val exports: File,
    val available: Boolean,
    /** Before the person has chosen. */
    unset: LogRecording,
    private val choice: LogChoice,
    private val header: () -> String = { "" },
    private val maxFileBytes: Long = MAX_FILE_BYTES,
    private val now: () -> Date = { Date() },
) {
    private val current = File(directory, "current.log")
    private val crashes = File(directory, "crashes.log")

    /** Writes in order, off the caller's thread. */
    private val writer: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "log-collector").apply { isDaemon = true }
    }

    /**
     * The last lines. Its lock also guards [chosen]: a line is either among those handed to a new
     * file or written to it after them.
     */
    private val recent = ArrayDeque<String>()

    /** What the person chose; read it through [recording], which knows that a term ends. */
    private var chosen: LogRecording

    /** When the current file was begun. Only [writer] touches it after construction. */
    private var sessionStartedMs = now().time

    init {
        val at = now().time
        chosen = if (available) LogRecording.read(choice.load(), at, unset) else LogRecording.Off
        // A mail app may read an archive after this process has died: starting it again to serve
        // the file must not delete it.
        exports.listFiles()?.filter { at - it.lastModified() > EXPORT_KEPT_MS }?.forEach { it.delete() }
        if (!chosen.isOn(at)) {
            // A term that ended while the app was closed, and a tester who moved to a public build.
            directory.deleteRecursively()
        } else {
            directory.mkdirs()
            removeOld()
            // The session before this one is the interesting one after a crash or a force-quit;
            // writing the new header over it lost it on iOS until 2026-08-18.
            if (shouldPreserveSession(current.takeIf { it.exists() }?.length())) rotate()
            writeHeader()
        }
    }

    /** The choice as it stands now: [LogRecording.Off] once a term is over. */
    val recording: LogRecording
        get() = synchronized(recent) { if (chosen.isOn(now().time)) chosen else LogRecording.Off }

    private val isRecording: Boolean get() = recording != LogRecording.Off

    /**
     * Turning recording on begins the file with the lines memory holds; turning it off deletes
     * what is on disk and in memory. Returns once that is done: call it off the main thread.
     */
    fun setRecording(new: LogRecording) {
        if (!available) return
        choice.save(new.stored)
        synchronized(recent) {
            val at = now().time
            val wasOn = chosen.isOn(at)
            chosen = new
            if (!new.isOn(at)) {
                recent.clear()
                writer.execute(::removeFiles)
            } else if (!wasOn) {
                val held = recent.toList()
                writer.execute { beginFile(held) }
            }
        }
        flush()
    }

    private fun beginFile(held: List<String>) {
        directory.mkdirs()
        writeHeader()
        current.appendText(
            "=== ${held.size} lines from before recording was turned on ===\n" +
                held.joinToString("") { it + "\n" } + "=== Recording ===\n",
        )
    }

    private fun removeFiles() {
        directory.deleteRecursively()
        exports.listFiles()?.forEach { it.delete() }
    }

    /** Keep a line in memory, and on disk while recording. */
    fun append(level: String, tag: String, message: String) {
        if (!available) return
        val at = now()
        val line = "[${timestamp(at)}] [$level] [$tag] $message"
        synchronized(recent) {
            // Before the hop, so the line exists in memory even if the process does not survive to
            // write it — the crash handler reads this.
            recent.addLast(line)
            while (recent.size > RECENT_CAPACITY) recent.removeFirst()

            if (chosen.isOn(at.time)) {
                writer.execute { record(line, at.time) }
            } else if (chosen != LogRecording.Off) {
                // The term is over. Stored as off, so a clock moved back does not bring it back.
                chosen = LogRecording.Off
                writer.execute {
                    choice.save(LogRecording.Off.stored)
                    removeFiles()
                }
            }
        }
    }

    private fun record(line: String, atMs: Long) {
        if (current.length() > maxFileBytes) {
            rotate()
        } else if (atMs - sessionStartedMs > LogRecording.DAY_MS) {
            rotate()
            removeOld()
            writeHeader()
        }
        current.appendText(line + "\n")
    }

    /**
     * Files whose newest line is too old to keep. A session's file is closed after a day, so one
     * last written two days ago holds nothing younger than that and nothing older than three.
     */
    internal fun removeOld() {
        val at = now().time
        directory.listFiles()?.forEach { file ->
            val keep = LogRecording.LIMIT_MS - if (file.name == crashes.name) 0 else LogRecording.DAY_MS
            if (at - file.lastModified() > keep) file.delete()
        }
    }

    /** The last [count] lines, newest last. Safe from any thread, including a dying one. */
    fun recentLines(count: Int): List<String> = synchronized(recent) { recent.toList().takeLast(count) }

    /**
     * An uncaught exception, written synchronously: the process is about to die and the writer
     * queue with it. The recent lines go with it because the queue may still hold them.
     */
    fun recordCrash(thread: String, error: Throwable) {
        if (!isRecording) return
        val trace = StringWriter().also { LogRedaction.redact(error).printStackTrace(PrintWriter(it)) }
        val report = buildString {
            append("── crash ${timestamp()} on thread $thread\n")
            append(trace)
            append("── last lines before it\n")
            recentLines(CRASH_CONTEXT_LINES).forEach { append("  ").append(it).append('\n') }
            append('\n')
        }
        runCatching {
            directory.mkdirs()
            // The newest reports matter; a crash loop must not grow this without bound.
            val kept = crashes.takeIf { it.exists() }?.readText()?.takeLast(MAX_CRASH_BYTES - report.length).orEmpty()
            crashes.writeText(kept + report)
        }
    }

    /** Every log file, newest first. */
    fun files(): List<File> =
        (listOf(current) + (1..ROTATED_FILES).map { File(directory, "$it.log") }).filter { it.exists() }

    fun totalBytes(): Long = files().sumOf { it.length() } + (crashes.takeIf { it.exists() }?.length() ?: 0)

    /**
     * One text file with everything: crash reports first — they are why an archive is sent after
     * an incident — then the sessions, oldest to newest. While recording is off it is what memory
     * holds: sharing is the person's own act, and a failed sign-in is shared before Settings.
     */
    fun createArchive(deviceInfo: String): File {
        val held = if (isRecording) null else recentLines(RECENT_CAPACITY)
        flush()
        exports.mkdirs()
        exports.listFiles()?.forEach { it.delete() }
        val archive = File(exports, "construct-logs-${now().time / 1000}.txt")
        archive.bufferedWriter().use { out ->
            out.write("========================================\n")
            out.write("Konstruct Debug Logs\n")
            out.write("========================================\n")
            out.write("Exported: ${timestamp()}\n")
            out.write(deviceInfo)
            out.write("\n========================================\n\n")
            if (crashes.exists() && crashes.length() > 0) {
                out.write("=== CRASH REPORTS ===\n")
                out.write(crashes.readText())
                out.write("\n")
            }
            if (held != null) {
                out.write("=== Recording is off: the last ${held.size} lines, from memory ===\n")
                held.forEach { out.write(it + "\n") }
            }
            val sessions = files().reversed()
            sessions.forEachIndexed { i, file ->
                out.write("=== Log File ${i + 1}/${sessions.size}: ${file.name} ===\n")
                out.write(file.readText())
                out.write("\n\n")
            }
        }
        return archive
    }

    /** Remove every log and crash report; while recording a fresh header follows, a few hundred bytes. */
    fun clear() {
        if (!available) return
        synchronized(recent) { recent.clear() }
        writer.submit {
            removeFiles()
            if (isRecording) {
                directory.mkdirs()
                writeHeader()
            }
        }.get(FLUSH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    /** Wait for every queued line to reach the file. */
    fun flush() {
        if (!available) return
        runCatching { writer.submit {}.get(FLUSH_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
    }

    private fun rotate() {
        // current → 1 → 2 → 3, and the oldest falls off.
        File(directory, "$ROTATED_FILES.log").delete()
        for (i in ROTATED_FILES - 1 downTo 1) File(directory, "$i.log").renameTo(File(directory, "${i + 1}.log"))
        current.renameTo(File(directory, "1.log"))
    }

    private fun writeHeader() {
        sessionStartedMs = now().time
        current.writeText(
            "========================================\n" +
                "Konstruct - Log Session\n" +
                "========================================\n" +
                header() +
                "Started: ${timestamp()}\n" +
                "========================================\n\n",
        )
    }

    private fun timestamp(at: Date = now()): String = ISO.get()!!.format(at)

    companion object {
        const val MAX_FILE_BYTES = 5L * 1024 * 1024
        const val ROTATED_FILES = 3

        /** While recording is off this is the whole log: what led up to a failure just seen, some 300 KB. */
        const val RECENT_CAPACITY = 2000

        /** Long enough for whatever received a shared archive to read it. */
        const val EXPORT_KEPT_MS = 60 * 60 * 1000L
        const val CRASH_CONTEXT_LINES = 40
        const val MAX_CRASH_BYTES = 256 * 1024
        private const val FLUSH_TIMEOUT_SECONDS = 5L

        /** Empty or absent recorded nothing; rotating it would push a real session out of the window. */
        fun shouldPreserveSession(existingBytes: Long?): Boolean = (existingBytes ?: 0) > 0

        private val ISO = ThreadLocal.withInitial {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        }
    }
}

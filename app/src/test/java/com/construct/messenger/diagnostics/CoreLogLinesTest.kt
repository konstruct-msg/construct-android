package com.construct.messenger.diagnostics

import android.app.Application
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.construct_core.CoreLogLevel
import uniffi.construct_core.MailboxGapState

/** The core's warnings reach the log a tester sends (vault TODO 418). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CoreLogLinesTest {

    @get:Rule
    val dir = TemporaryFolder()

    private val lines get() = Diagnostics.collector!!.recentLines(50)

    @After
    fun tearDown() {
        Diagnostics.collector = null
    }

    /** The core as it is, not a stand-in: bytes that are not a notice make it warn and start empty. */
    @Test
    fun `a warning of the core reaches the app's log`() {
        Diagnostics.collector = testCollector(dir.root)
        CoreLogLines.install()
        MailboxGapState.fromBytes(byteArrayOf(1, 2, 3)).close()
        assertTrue(
            lines.joinToString("\n"),
            lines.any { "[WARN] [core.rules] kept mailbox-gap notice does not read" in it },
        )
    }

    @Test
    fun `an error of the core is an error in the log`() {
        Diagnostics.collector = testCollector(dir.root)
        CoreLogLines.write(CoreLogLevel.ERROR, "crypto::keys", "not opened")
        assertEquals("[ERROR] [core.crypto::keys] not opened", lines.single().substringAfter("] "))
    }
}

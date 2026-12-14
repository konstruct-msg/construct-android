package com.construct.messenger.media

import android.Manifest
import android.content.res.Configuration
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.construct.messenger.R
import com.construct.messenger.ui.screens.chat.VideoNoteRecordingOverlay
import com.construct.messenger.ui.theme.KonstructMessengerTheme
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real CameraX and a real display rotation, without sending a message or opening an account. */
@RunWith(AndroidJUnit4::class)
class VideoNoteRotationInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val target = instrumentation.targetContext

    @Test
    fun rotatingDuringCaptureKeepsTheTakeAndReleasesOrientationAfterSend() {
        assumeTrue("emulator-only rotation stand", Build.HARDWARE in setOf("ranchu", "goldfish"))
        for (permission in listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)) {
            instrumentation.uiAutomation.grantRuntimePermission(target.packageName, permission)
        }
        val previousRotation = shell("cmd window user-rotation").trim()
        check(previousRotation == "free" || previousRotation.matches(Regex("lock [0-3]")))
        val takes = LinkedBlockingQueue<VideoNoteTake>()
        try {
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                val (turn, orientationAfterTurn) = if (orientationOf(scenario) == Configuration.ORIENTATION_LANDSCAPE) {
                    0 to Configuration.ORIENTATION_PORTRAIT
                } else {
                    1 to Configuration.ORIENTATION_LANDSCAPE
                }
                scenario.onActivity { activity ->
                    activity.setContent {
                        var recording by remember { mutableStateOf(true) }
                        KonstructMessengerTheme {
                            if (recording) VideoNoteRecordingOverlay({ takes.add(it) }, { recording = false })
                        }
                    }
                }
                await("the camera started recording") { control(R.string.video_note_pause) != null }
                SystemClock.sleep(1_200)
                val request = "lock $turn"
                shell("cmd window user-rotation $request")
                await("the rotation request") { shell("cmd window user-rotation").trim() == request }
                // Give WindowManager time to apply the turn and CameraX time to capture after it.
                SystemClock.sleep(1_200)
                val send = checkNotNull(control(R.string.video_note_send)) { "the recording overlay disappeared on rotation" }
                val button = generateSequence(send) { it.parent }.first { it.isClickable }
                val bounds = Rect().also(button::getBoundsInScreen)
                assertTrue("Send has no touch target after rotation", !bounds.isEmpty)
                shell("input tap ${bounds.centerX()} ${bounds.centerY()}")
                val take = checkNotNull(takes.poll(10, TimeUnit.SECONDS)) { "no take after rotation" }
                try {
                    assertTrue("recorded time was lost: ${take.durationMs}", take.durationMs >= 1_500)
                    MediaMetadataRetriever().use { retriever ->
                        retriever.setDataSource(take.segments.single().file.path)
                        assertEquals("yes", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO))
                        assertEquals("yes", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))
                    }
                } finally {
                    take.delete()
                }
                await("orientation restored after send") { orientationOf(scenario) == orientationAfterTurn }
            }
        } finally {
            shell("cmd window user-rotation $previousRotation")
            takes.forEach(VideoNoteTake::delete)
        }
    }

    private fun control(label: Int) = instrumentation.uiAutomation.rootInActiveWindow?.find(target.getString(label))

    private fun AccessibilityNodeInfo.find(label: String): AccessibilityNodeInfo? {
        if (contentDescription?.toString() == label) return this
        for (i in 0 until childCount) getChild(i)?.find(label)?.let { return it }
        return null
    }

    private fun orientationOf(scenario: ActivityScenario<ComponentActivity>): Int {
        var current = Configuration.ORIENTATION_UNDEFINED
        scenario.onActivity { current = it.resources.configuration.orientation }
        return current
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        do {
            if (condition()) return
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("Timed out waiting for $what")
    }

    private fun shell(command: String): String =
        AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }
}

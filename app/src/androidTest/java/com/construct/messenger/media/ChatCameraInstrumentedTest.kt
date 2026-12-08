package com.construct.messenger.media

import android.Manifest
import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Real CameraX output on the device, independent of chat accounts and the network. */
@RunWith(AndroidJUnit4::class)
class ChatCameraInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private val captureRoot get() = File(context.cacheDir, "chat-capture")

    @Before
    fun allowCameraAndMic() {
        for (permission in listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, permission)
        }
    }

    @Test
    fun photoIsReadableByTheNormalAttachmentPipeline() = withCamera { camera, results ->
        instrumentation.runOnMainSync { camera.takePhoto() }
        val capture = results.awaitCapture()
        try {
            assertEquals("image/jpeg", context.contentResolver.getType(capture.uri))
            val image = context.contentResolver.openInputStream(capture.uri)!!.use { BitmapFactory.decodeStream(it) }
            assertNotNull(image)
            assertTrue(image.width > 0 && image.height > 0)
            image.recycle()
        } finally {
            capture.discard()
        }
    }

    @Test
    fun videoIsASeekableMp4WithAudio() = withCamera { camera, results ->
        instrumentation.runOnMainSync { camera.select(ChatCamera.Mode.VIDEO) }
        assertEquals(ChatCamera.Mode.VIDEO, camera.mode.value)
        instrumentation.runOnMainSync { camera.startVideo() }
        await("recorded video frames") { camera.elapsedSeconds.value >= 2L }
        instrumentation.runOnMainSync { camera.stopVideo() }
        val capture = results.awaitCapture()
        try {
            assertEquals("video/mp4", context.contentResolver.getType(capture.uri))
            MediaMetadataRetriever().use { retriever ->
                retriever.setDataSource(context, capture.uri)
                assertEquals("yes", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO))
                assertEquals("yes", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))
                assertTrue(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong() >= 1_000L)
            }
        } finally {
            capture.discard()
        }
    }

    @Test
    fun closingBeforeVideoFinishesDoesNotPublishOrKeepTheTake() = withCamera { camera, results ->
        val before = captureRoot.listFiles().orEmpty().toSet()
        instrumentation.runOnMainSync {
            camera.select(ChatCamera.Mode.VIDEO)
            camera.startVideo()
        }
        await("recorded video frames") { camera.elapsedSeconds.value >= 1L }
        instrumentation.runOnMainSync { camera.close() }
        assertEquals(null, results.poll(3, TimeUnit.SECONDS))
        assertEquals(before, captureRoot.listFiles().orEmpty().toSet())
    }

    private fun withCamera(test: (ChatCamera, LinkedBlockingQueue<CapturedChatMedia>) -> Unit) {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            val results = LinkedBlockingQueue<CapturedChatMedia>()
            lateinit var camera: ChatCamera
            lateinit var preview: PreviewView
            scenario.onActivity { activity ->
                camera = ChatCamera(activity) { results.add(it) }
                preview = PreviewView(activity).apply {
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                    controller = camera.controller
                }
                activity.setContentView(preview)
                camera.open(activity)
            }
            try {
                await("camera preview") {
                    camera.phase.value == ChatCamera.Phase.READY &&
                        preview.previewStreamState.value == PreviewView.StreamState.STREAMING
                }
                test(camera, results)
            } finally {
                scenario.onActivity { camera.close() }
                results.forEach(CapturedChatMedia::discard)
            }
        }
    }

    private fun LinkedBlockingQueue<CapturedChatMedia>.awaitCapture(): CapturedChatMedia =
        poll(10, TimeUnit.SECONDS) ?: error("No completed capture")

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (!condition() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50)
        assertTrue("Timed out waiting for $what", condition())
    }
}

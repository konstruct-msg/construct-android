package com.construct.messenger.ui.components

import android.app.Application
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.construct.messenger.media.VoiceRecorder
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class KeepScreenOnWhileCapturingTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun onlyAnActiveRecordingKeepsTheChatScreenOn() {
        val state = mutableStateOf<VoiceRecorder.State>(VoiceRecorder.State.Idle)
        val camera = mutableStateOf(false)
        val chatVisible = mutableStateOf(true)
        lateinit var hostView: View
        compose.setContent {
            val view = LocalView.current
            SideEffect { hostView = view }
            if (chatVisible.value) Box(Modifier.keepScreenOnWhileCapturing(state, camera.value))
        }

        compose.runOnIdle {
            assertFalse("Idle chat respects the system timeout", hostView.keepScreenOn)
            state.value = VoiceRecorder.State.Recording(0, emptyList())
        }
        compose.runOnIdle {
            assertTrue("A chat recording keeps the screen on", hostView.keepScreenOn)
            state.value = VoiceRecorder.State.Recorded(File("unused.m4a"), 1_000, emptyList())
        }
        compose.runOnIdle {
            assertFalse("Reviewing a finished note respects the timeout", hostView.keepScreenOn)
            state.value = VoiceRecorder.State.Recording(0, emptyList())
        }
        compose.runOnIdle {
            assertTrue("A new recording keeps the screen on again", hostView.keepScreenOn)
            state.value = VoiceRecorder.State.Idle
        }
        compose.runOnIdle {
            assertFalse("Canceling the note releases the screen", hostView.keepScreenOn)
            state.value = VoiceRecorder.State.Recording(0, emptyList())
        }
        compose.runOnIdle {
            assertTrue("The screen is held before navigation", hostView.keepScreenOn)
            chatVisible.value = false
        }
        compose.runOnIdle {
            assertFalse("Leaving the chat releases the screen", hostView.keepScreenOn)
            state.value = VoiceRecorder.State.Idle
            chatVisible.value = true
            camera.value = true
        }
        compose.runOnIdle {
            assertTrue("A video note or the camera keeps the screen on", hostView.keepScreenOn)
            camera.value = false
        }
        compose.runOnIdle {
            assertFalse("Closing the camera releases the screen", hostView.keepScreenOn)
        }
    }
}

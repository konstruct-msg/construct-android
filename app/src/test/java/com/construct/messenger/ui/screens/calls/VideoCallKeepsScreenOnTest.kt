package com.construct.messenger.ui.screens.calls

import android.app.Application
import android.opengl.EGLContext
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.construct.messenger.data.model.CallUi
import com.construct.messenger.data.model.CallVideoFrames
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import org.webrtc.EglBase14

/**
 * The call screen itself, not the modifier: a video call holds the screen, an audio call does not.
 * Mutations: drop `keepScreenOn()` from `VideoCallScreen`; put it on the audio screen too.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class VideoCallKeepsScreenOnTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    /** No GL here: the panes are laid out and never drawn to. */
    private val noGl = object : EglBase14.Context {
        override fun getRawContext(): EGLContext = ReflectionHelpers.callConstructor(EGLContext::class.java, ClassParameter.from(Long::class.javaPrimitiveType, 0L))
        override fun getNativeEglContext() = 0L
    }
    private val frames = CallVideoFrames(noGl, { _, _ -> }, { _, _ -> })
    private val audio = CallUi("call", "peer", "Peer", incoming = true, phase = CallUi.Phase.ACTIVE)
    private val peerOnly = CallUi.Video(canSend = true, peerCameraOn = true)
    private val ours = CallUi.Video(canSend = true, cameraOn = true, sending = true)

    @Test
    fun `the screen is held exactly while the call shows video`() {
        val call = mutableStateOf(audio)
        lateinit var host: View
        compose.setContent {
            val view = LocalView.current
            SideEffect { host = view }
            CallScreen(call.value, {}, {}, {}, {}, {}, {}, frames = frames)
        }
        fun expect(held: Boolean, why: String, next: CallUi) {
            compose.runOnIdle { call.value = next }
            compose.runOnIdle { assertEquals(why, held, host.keepScreenOn) }
        }
        expect(false, "an audio call times out", audio)
        expect(true, "both cameras", audio.copy(video = ours.copy(peerCameraOn = true)))
        expect(true, "only the peer's camera — still watching", audio.copy(video = peerOnly))
        expect(true, "only our camera — a timeout would stop it", audio.copy(video = ours))
        expect(false, "both cameras off is an audio call again", audio)
        expect(true, "our camera while it rings", audio.copy(phase = CallUi.Phase.RINGING, video = ours))
        expect(false, "an ended call lets go", audio.copy(phase = CallUi.Phase.ENDED, ended = CallUi.EndedAs.ENDED, video = ours))
    }
}

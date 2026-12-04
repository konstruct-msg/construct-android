package com.construct.messenger.calls

import android.app.Application
import android.media.AudioManager
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The phone's audio mode after a call. Robolectric's audio manager keeps one mode, not one per
 * process, so this pins this app's half: what it sets when the call goes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CallAudioTest {
    private val context = RuntimeEnvironment.getApplication()
    private val manager = context.getSystemService(AudioManager::class.java)

    /**
     * Telecom had put a self-managed call into `MODE_IN_COMMUNICATION` before the media existed.
     * After the call this app must leave `MODE_NORMAL`, not the mode it found: set by this process,
     * that mode outlived Telecom's reset and left the phone without sound (Huawei, 2026-12-04).
     * Mutation: restore the mode found at `acquire` — this reddens.
     */
    @Test
    fun `after a call the mode is normal even when Telecom had set call mode first`() {
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        val audio = CallAudio(context)
        audio.acquire()
        audio.release()
        assertEquals(AudioManager.MODE_NORMAL, manager.mode)
    }

    @Test
    fun `a call from a quiet phone leaves it quiet`() {
        manager.mode = AudioManager.MODE_NORMAL
        val audio = CallAudio(context)
        audio.acquire()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, manager.mode)
        audio.release()
        assertEquals(AudioManager.MODE_NORMAL, manager.mode)
    }
}

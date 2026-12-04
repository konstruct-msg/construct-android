package com.construct.messenger.calls

import android.app.Application
import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Who sets the phone's audio mode during a call: Telecom when it holds the call, this app only when
 * it does not (construct-docs todo 379). Robolectric's audio manager keeps one mode, not one per
 * process, so these pin what this app sets and when.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CallAudioTest {
    private val context = RuntimeEnvironment.getApplication()
    private val manager = context.getSystemService(AudioManager::class.java)
    private val focusRequests get() = shadowOf(manager).lastAudioFocusRequest

    @Test
    fun `the app holds the audio only while media runs and Telecom does not hold the call`() {
        assertTrue(CallAudio.ownsAudio(mediaUp = true, telecomOwns = false))
        assertFalse(CallAudio.ownsAudio(mediaUp = true, telecomOwns = true))
        assertFalse(CallAudio.ownsAudio(mediaUp = false, telecomOwns = false))
        assertFalse(CallAudio.ownsAudio(mediaUp = false, telecomOwns = true))
    }

    /**
     * Telecom holds the call: it set the mode (here the ringtone mode of the Huawei log) and the app
     * leaves it alone, during and after the call. Mutation: ignore `telecomOwns` — the app sets call
     * mode and this reddens.
     */
    @Test
    fun `with Telecom holding the call the app touches neither mode nor focus`() {
        manager.mode = AudioManager.MODE_RINGTONE
        val audio = CallAudio(context)
        audio.telecomOwnsCall(true)
        audio.acquire()
        assertEquals(AudioManager.MODE_RINGTONE, manager.mode)
        assertEquals(null, focusRequests)
        audio.release()
        assertEquals(AudioManager.MODE_RINGTONE, manager.mode)
    }

    /** No connection (Telecom refused the call): the app takes call mode and gives back normal. */
    @Test
    fun `without Telecom the app takes call mode and gives back normal`() {
        manager.mode = AudioManager.MODE_NORMAL
        val audio = CallAudio(context)
        audio.acquire()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, manager.mode)
        audio.release()
        assertEquals(AudioManager.MODE_NORMAL, manager.mode)
    }

    /**
     * Back is `MODE_NORMAL`, never a mode found (Huawei, 2026-12-04: the ringtone mode put back after a
     * call silenced the phone until a reboot). Mutation: restore the mode found — reddens.
     */
    @Test
    fun `after a call the mode is normal even when it was not normal before`() {
        manager.mode = AudioManager.MODE_RINGTONE
        val audio = CallAudio(context)
        audio.acquire()
        audio.release()
        assertEquals(AudioManager.MODE_NORMAL, manager.mode)
    }

    /**
     * Telecom's connection arrives after the media started: the app lets go of what it set, so its
     * request does not outlive the call. Mutation: no handover in `telecomOwnsCall` — reddens.
     */
    @Test
    fun `a connection arriving mid-call takes the audio over`() {
        manager.mode = AudioManager.MODE_NORMAL
        val audio = CallAudio(context)
        audio.acquire()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, manager.mode)
        audio.telecomOwnsCall(true)
        assertEquals(AudioManager.MODE_NORMAL, manager.mode)
    }

    /** Telecom drops the connection while media runs: the app takes the audio, so the call keeps its voice path. */
    @Test
    fun `a connection lost mid-call hands the audio to the app`() {
        manager.mode = AudioManager.MODE_NORMAL
        val audio = CallAudio(context)
        audio.telecomOwnsCall(true)
        audio.acquire()
        audio.telecomOwnsCall(false)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, manager.mode)
        audio.release()
        assertEquals(AudioManager.MODE_NORMAL, manager.mode)
    }

    /**
     * A loudspeaker the app turned on (no Telecom) goes off with the call: before Android 12 it is a
     * global switch, and every later call would start on the speaker. Mutation: drop `dropSpeaker`.
     */
    @Test
    @Config(sdk = [29])
    fun `a loudspeaker the app turned on goes off with the call`() {
        val audio = CallAudio(context)
        audio.acquire()
        audio.setSpeaker(true)
        @Suppress("DEPRECATION")
        assertTrue(manager.isSpeakerphoneOn)
        audio.release()
        @Suppress("DEPRECATION")
        assertFalse(manager.isSpeakerphoneOn)
    }
}

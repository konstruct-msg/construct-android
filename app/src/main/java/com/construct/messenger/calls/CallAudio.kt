package com.construct.messenger.calls

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import com.construct.messenger.diagnostics.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The phone's audio for the length of a call, when nobody else holds it. **Canon:** iOS
 * `CallAudioController` — one owner, the system choosing the route.
 *
 * **One owner.** A call Telecom holds (a self-managed connection, [CallTelecom]) has its audio
 * mode and focus set by Telecom: AOSP `CallAudioModeStateMachine` puts it in `MODE_RINGTONE` while it
 * rings, `MODE_IN_COMMUNICATION` with call focus while it is dialing or active, and back to
 * `MODE_NORMAL` when the last call goes. This class then touches neither. It takes them — the voice
 * path (echo cancelling, the earpiece by default) and focus so music pauses — only while call media
 * runs and Telecom holds no connection for it: Telecom refused the call, the account is not
 * registered, or the connection is not there yet. When a connection appears mid-call it hands over.
 *
 * Two owners is what silenced Huawei phones after calls (2026-12-04, construct-docs todo 379): this
 * class set the mode Telecom had set, its request outlived Telecom's reset (the audio service keeps
 * one per process), and the phone stayed in ringtone mode until a reboot. Its focus request was
 * refused on every call there anyway: Telecom held call focus.
 *
 * Whatever this class set goes back when it lets go: `MODE_NORMAL` (never a mode it found), focus,
 * and a loudspeaker it chose.
 */
@Singleton
class CallAudio @Inject constructor(@ApplicationContext context: Context) {
    private val manager = context.getSystemService(AudioManager::class.java)

    /** Call media is running ([acquire] … [release]). */
    private var mediaUp = false
    /** Telecom holds a connection for the call ([telecomOwnsCall]). */
    private var telecomOwns = false
    /** Set while this class holds the mode and focus. */
    private var focus: AudioFocusRequest? = null
    /** A loudspeaker this class turned on, to turn off when it lets go. */
    private var speakerSet = false

    /** Call media starts: the call needs its audio. */
    @Synchronized
    fun acquire() {
        mediaUp = true
        reconcile("media up")
    }

    /** Call media stopped. */
    @Synchronized
    fun release() {
        mediaUp = false
        reconcile("media down")
    }

    /** Telecom holds a connection for the call ([CallTelecom]), or no longer does. */
    @Synchronized
    fun telecomOwnsCall(owns: Boolean) {
        if (telecomOwns == owns) return
        telecomOwns = owns
        reconcile(if (owns) "Telecom took the call" else "Telecom let go of the call")
    }

    private fun reconcile(why: String) {
        val ours = ownsAudio(mediaUp, telecomOwns)
        when {
            ours && focus == null -> take(why)
            !ours && focus != null -> giveBack(why)
            mediaUp && telecomOwns -> Log.i(TAG, "$why — Telecom holds the call audio: mode=${manager.mode}")
        }
    }

    private fun take(why: String) {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .build()
        val granted = manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        focus = request
        val found = manager.mode
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        Log.i(TAG, "$why — call audio on: focus=${if (granted) "granted" else "refused"} mode $found → ${manager.mode}")
    }

    private fun giveBack(why: String) {
        val request = focus ?: return
        focus = null
        dropSpeaker()
        manager.mode = AudioManager.MODE_NORMAL
        manager.abandonAudioFocusRequest(request)
        Log.i(TAG, "$why — call audio off: mode=${manager.mode}")
    }

    /**
     * Loudspeaker, when Telecom has no connection for this call to route through. With a
     * connection, [CallTelecom] asks Telecom, which owns the route of a self-managed call — and
     * `setCommunicationDevice` must not be used beside it (Android Core-Telecom guide).
     */
    @Synchronized
    fun setSpeaker(on: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (on) {
                manager.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let(manager::setCommunicationDevice)
            } else {
                manager.clearCommunicationDevice()
            }
        } else {
            @Suppress("DEPRECATION")
            manager.isSpeakerphoneOn = on
        }
        speakerSet = on
    }

    /** Before Android 12 the loudspeaker is a global switch: left on, every later call uses it. */
    private fun dropSpeaker() {
        if (!speakerSet) return
        speakerSet = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            manager.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            manager.isSpeakerphoneOn = false
        }
    }

    /** The sound goes to the earpiece — when Telecom has no connection to say where it goes. */
    @Synchronized
    fun outputIsEarpiece(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            manager.communicationDevice?.type.let { it == null || it == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
        } else {
            @Suppress("DEPRECATION")
            !manager.isSpeakerphoneOn && !manager.isWiredHeadsetOn && !manager.isBluetoothScoOn
        }

    private var ringback: ToneGenerator? = null

    /**
     * The caller hears the far end ringing — the country's ringback cadence on the voice stream,
     * until the call is answered or ends. iOS `DialTonePlayer`; and iOS's lesson: it stops the
     * moment the call is answered, or it holds the audio path the call needs.
     */
    @Synchronized
    fun startRingback() {
        if (ringback != null) return
        ringback = runCatching { ToneGenerator(AudioManager.STREAM_VOICE_CALL, RINGBACK_VOLUME) }
            .onFailure { Log.w(TAG, "no ringback: ${it.message}") }
            .getOrNull()
            ?.also { it.startTone(ToneGenerator.TONE_SUP_RINGTONE) }
    }

    @Synchronized
    fun stopRingback() {
        ringback?.run {
            stopTone()
            release()
        }
        ringback = null
    }

    internal companion object {
        private const val TAG = "CallAudio"
        private const val RINGBACK_VOLUME = 60

        /** This class holds the call's audio mode and focus only while media runs and Telecom does not hold the call. */
        fun ownsAudio(mediaUp: Boolean, telecomOwns: Boolean): Boolean = mediaUp && !telecomOwns
    }
}

package com.construct.messenger.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.keepScreenOn
import com.construct.messenger.media.VoiceRecorder

/**
 * The screen does not time out while a person is recording: a voice note, or [camera] — a video
 * note, a photo or a video. The one rule for all of them, on the chat's own window. Until
 * 2026-12-10 each had its own: the voice note here, the two camera screens inside their dialogs'
 * windows, and testers' phones went on locking themselves during a video note.
 */
@Composable
internal fun Modifier.keepScreenOnWhileCapturing(voice: State<VoiceRecorder.State>, camera: Boolean): Modifier {
    // Derived: the meter's updates do not recompose the chat.
    val speaking by remember(voice) { derivedStateOf { voice.value is VoiceRecorder.State.Recording } }
    return if (speaking || camera) keepScreenOn() else this
}

package com.construct.messenger.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.construct.messenger.data.model.MediaItem
import com.construct.messenger.data.model.Message
import com.construct.messenger.data.model.MessageMedia

/**
 * Which message's media is open full screen in a chat. The screen's, not the bubble's: until
 * 2026-12-10 the bubble held it, and turning the phone closed the picture — the activity is made
 * anew, and in landscape the bubble may not be on screen at all.
 */
@Stable
class MediaViewing(messageId: String? = null, index: Int = 0) {
    var messageId by mutableStateOf(messageId)
        private set
    var index by mutableIntStateOf(index)
        private set

    fun open(messageId: String, index: Int) {
        this.messageId = messageId
        this.index = index
    }

    fun close() {
        messageId = null
    }

    companion object {
        val Saver = listSaver<MediaViewing, Any?>(
            save = { listOf(it.messageId, it.index) },
            restore = { MediaViewing(it[0] as String?, it[1] as Int) },
        )
    }
}

@Composable
fun rememberMediaViewing(): MediaViewing = rememberSaveable(saver = MediaViewing.Saver) { MediaViewing() }

/** The viewer over the chat, when [viewing] names a message in it that has an album. */
@Composable
fun MediaViewingHost(
    viewing: MediaViewing,
    messages: List<Message>,
    loadVideo: suspend (MediaItem) -> ByteArray,
    onSave: (MediaItem) -> Unit,
    onShare: (MediaItem) -> Unit,
) {
    val id = viewing.messageId ?: return
    val album = messages.firstOrNull { it.id == id }?.media as? MessageMedia.Album ?: return
    MediaViewer(
        album,
        viewing.index,
        onDismiss = viewing::close,
        loadVideo = loadVideo,
        onSave = onSave,
        onShare = onShare,
        // Full screen opens playing, with sound (iOS: the expanded note's button).
        autoPlay = album.videoNote != null,
    )
}

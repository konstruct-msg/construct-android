package com.construct.messenger.media

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.construct.messenger.diagnostics.Log
import java.io.File

/**
 * A temporary CameraX output, never a gallery item or a persisted draft. The camera writes a
 * JPEG/MP4 in private cache; the composer owns it after capture, and the normal media sender
 * prepares and seals it. No URI grants are issued for this path.
 */
class CapturedChatMedia internal constructor(val uri: Uri, internal val file: File) {
    fun discard() {
        if (!file.delete() && file.exists()) Log.w(TAG, "could not discard a capture")
    }

    companion object {
        private const val TAG = "ChatCapture"
        private const val DIRECTORY = "chat-capture"

        fun create(context: Context, video: Boolean): CapturedChatMedia {
            val directory = File(context.cacheDir, DIRECTORY)
            check(directory.isDirectory || directory.mkdirs())
            val file = File.createTempFile("capture_", if (video) ".mp4" else ".jpg", directory)
            return try {
                CapturedChatMedia(FileProvider.getUriForFile(context, "${context.packageName}.media", file), file)
            } catch (e: Exception) {
                file.delete()
                throw e
            }
        }

        /** Before any camera owns files in this process, discard leftovers of a killed process. */
        fun pruneAbandoned(cacheDir: File) {
            val directory = File(cacheDir, DIRECTORY)
            if (directory.exists() && !directory.deleteRecursively()) Log.w(TAG, "could not clear abandoned captures")
        }
    }
}

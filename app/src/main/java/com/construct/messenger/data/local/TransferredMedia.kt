package com.construct.messenger.data.local

import com.construct.messenger.diagnostics.Log
import java.io.ByteArrayOutputStream
import java.io.File
import uniffi.construct_core.localMediaPath
import uniffi.construct_core.openLocalMedia

/**
 * The files a history transfer brought: sealed by the core under the store's own key, beside the
 * store (`noBackupFilesDir/media/<id>`). Not the cache of downloads in `filesDir/media`, whose files
 * are the server's blobs: these are mostly the only copy, the server having dropped the blob long ago.
 */
class TransferredMedia(
    private val database: File,
    private val key: LocalStoreKey,
    /** The cache of downloads; the core refuses to read a transferred file from there. */
    private val downloads: File,
) {
    private val databaseDir: String get() = requireNotNull(database.parent) { "the store has no directory" }

    /** The file of [mediaId], or null when no transfer brought it. */
    fun file(mediaId: String): File? = sequenceOf(mediaId, mediaId.lowercase()).distinct()
        .mapNotNull { id -> runCatching { File(localMediaPath(databaseDir, id)) }.getOrNull() }
        .firstOrNull(File::isFile)

    /** The file in the clear; null when there is none, or when it does not open. */
    fun read(mediaId: String): ByteArray? {
        val file = file(mediaId) ?: return null
        val key = key.current() ?: return null
        return try {
            openLocalMedia(databaseDir, file.name, key, downloads.path)?.use { reader ->
                val clear = ByteArrayOutputStream(file.length().toInt())
                while (true) clear.write(reader.nextChunk() ?: break)
                clear.toByteArray()
            }
        } catch (e: Exception) {
            Log.e(TAG, "transferred media ${mediaId.take(8)}… does not open", e)
            null
        } finally {
            key.fill(0)
        }
    }

    /** The finished files; one still being written is hidden by its name. */
    fun files(): List<File> = directory()?.listFiles()?.filter { it.isFile && !it.isHidden }.orEmpty()

    private fun directory(): File? = File(localMediaPath(databaseDir, ANY_ID)).parentFile

    private companion object {
        const val TAG = "TransferredMedia"

        /** The core names the directory only through a file in it. */
        const val ANY_ID = "00000000-0000-0000-0000-000000000000"
    }
}

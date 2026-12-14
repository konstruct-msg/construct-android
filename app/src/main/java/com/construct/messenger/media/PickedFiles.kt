package com.construct.messenger.media

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** A file the user picked, read whole: what it is called, what it is, and its bytes. */
@Singleton
class PickedFiles @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    class Picked(val name: String, val mime: String, val bytes: ByteArray)

    class TooLarge(val bytes: Long) : Exception("file of $bytes bytes is over the store's limit")

    /** Name and size, without reading it. */
    fun describe(uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment ?: "file"
        var size = -1L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getString(0)?.let { name = it }
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        return FileContent.safeName(name) to size
    }

    fun read(uri: Uri): Picked {
        val (name, size) = describe(uri)
        val mime = context.contentResolver.getType(uri)
            ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        return readPicked(name, mime, size) { context.contentResolver.openInputStream(uri)!! }
    }

    /**
     * A file the person picked, read whole. Sized once when the provider says so — one array
     * instead of a growing stream and its copy — and a phone without the room refuses it the way
     * it refuses a file over the limit (2026-12-11).
     */
    internal fun readPicked(name: String, mime: String, size: Long, open: () -> java.io.InputStream): Picked {
        if (size > MAX_BYTES) throw TooLarge(size)
        val bytes = refusingOutOfMemory(size.takeIf { it > 0 } ?: MAX_BYTES) {
            open().use { readWithinLimit(it, size, MAX_BYTES) }
        }
        return Picked(name, mime, bytes)
    }

    companion object {
        /** What the core seals: the store takes a 100 000 000-byte blob (the well-known says so),
         * less the seal's own bytes. Not 100 MiB — that was 4 857 600 bytes over. */
        val MAX_BYTES: Long get() = MediaCrypto.maxPlaintextBytes
    }
}

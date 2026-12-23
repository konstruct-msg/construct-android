package com.construct.messenger.domain.usecase

import android.net.Uri
import com.construct.messenger.data.model.ReplyRef
import com.construct.messenger.data.repository.MediaRepository
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.media.ImagePreparer
import com.construct.messenger.media.MediaCrypto
import com.construct.messenger.media.PickedFiles
import com.construct.messenger.media.VideoPreparer
import com.construct.messenger.util.MediaWire
import com.construct.messenger.util.TextWire
import com.google.protobuf.ByteString
import java.io.File
import java.util.UUID
import kotlin.math.roundToInt
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import shared.proto.messaging.v1.Content.MediaAlbumMessage
import com.construct.messenger.data.model.MediaItem
import shared.proto.messaging.v1.Content.MediaDimensions
import shared.proto.messaging.v1.Content.MediaMessage
import shared.proto.messaging.v1.Content.MediaType
import shared.proto.messaging.v1.Content.MessageContent
import shared.proto.messaging.v1.Content.VoiceMessage

/**
 * Photos sent as one album. **Canon:** iOS `ChatSendCoordinator` + `MediaUploadManager` +
 * `MediaWireCodec.albumContent`: every photo is its own upload, at most 4 at a time, in order;
 * the message is `MessageContent.media_album` — always an album, one photo or many — with the
 * caption on the album and the quote there too.
 *
 * The row appears first, with each photo sealed and kept under a local id, so the bubble shows
 * the photos while they upload; after the uploads it is rewritten with the store's ids and sent.
 * A failed upload fails the message: nothing is sent that the recipient could not open.
 */
class SendMediaUseCase @Inject constructor(
    private val images: ImagePreparer,
    private val files: PickedFiles,
    private val videos: VideoPreparer,
    private val media: MediaRepository,
    private val sendMessage: SendMessageUseCase,
    private val originals: com.construct.messenger.media.OwnOriginals,
) {
    /**
     * A recorded video note: the video path with the mark (`MediaMessage.presentation`), the centre
     * 3:4 at 720×960. The placeholder carries the mark too, so the uploading row is already the
     * note. **Canon:** iOS `MediaAttachment(presentation: .videoNote)`. The segments are deleted.
     */
    suspend fun videoNote(
        contactId: String,
        take: com.construct.messenger.media.VideoNoteTake,
        reply: ReplyRef?,
        turn: SendTurn = SendTurn.NOW,
    ): SendOutcome =
        try {
            photos(contactId, emptyList(), "", reply, note = take, turn = turn)
        } finally {
            take.delete()
        }

    /** [quality] applies to every video among [uris] (iOS sets it for all selected at once). */
    suspend fun photos(
        contactId: String,
        uris: List<Uri>,
        caption: String,
        reply: ReplyRef?,
        quality: com.construct.messenger.media.VideoQuality = com.construct.messenger.media.VideoQuality.DEFAULT,
        turn: SendTurn = SendTurn.NOW,
    ): SendOutcome = photos(contactId, uris, caption, reply, note = null, quality = quality, turn = turn)

    private suspend fun photos(
        contactId: String,
        uris: List<Uri>,
        caption: String,
        reply: ReplyRef?,
        note: com.construct.messenger.media.VideoNoteTake?,
        quality: com.construct.messenger.media.VideoQuality = com.construct.messenger.media.VideoQuality.DEFAULT,
        turn: SendTurn,
    ): SendOutcome {
        require(uris.isNotEmpty() || note != null)
        val messageId = UUID.randomUUID().toString().lowercase()
        val timestampMs = System.currentTimeMillis()

        val staged = try {
            withContext(Dispatchers.Default) {
                if (note != null) {
                    val localId = MediaWire.LOCAL_PREFIX + UUID.randomUUID()
                    val video = videos.prepareNote(note)
                    val sealed = MediaCrypto.seal(video.mp4)
                    media.stage(localId, sealed.blob)
                    return@withContext listOf(
                        Staged(
                            localId, sealed.key, sealed.sha256, sealed.blob.size.toLong(),
                            video.width, video.height, video.durationMs, video.thumbnail, video.blurhash,
                            video = true, note = true,
                        ),
                    )
                }
                uris.map { uri ->
                    val localId = MediaWire.LOCAL_PREFIX + UUID.randomUUID()
                    if (videos.isVideo(uri)) {
                        val video = videos.prepare(uri, quality)
                        val sealed = MediaCrypto.seal(video.mp4)
                        media.stage(localId, sealed.blob)
                        Staged(
                            localId, sealed.key, sealed.sha256, sealed.blob.size.toLong(),
                            video.width, video.height, video.durationMs, video.thumbnail, video.blurhash,
                            video = true,
                        )
                    } else {
                        val photo = images.prepare(uri)
                        val sealed = MediaCrypto.seal(photo.bytes)
                        media.stage(localId, sealed.blob)
                        Staged(
                            localId, sealed.key, sealed.sha256, sealed.blob.size.toLong(),
                            photo.width, photo.height, blurhash = photo.blurhash, mime = photo.mime,
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            // Before a row exists, so this is the same refusal a video over the limit gets.
            Log.w(TAG, "photos could not be prepared: out of memory")
            return SendOutcome.Failed(messageId, "photo too large")
        } catch (e: Exception) {
            Log.w(TAG, "photos could not be prepared", e)
            val why = when (e) {
                is VideoPreparer.TooLarge -> "video too large"
                is PickedFiles.TooLarge -> "photo too large"
                else -> "photo unreadable"
            }
            return SendOutcome.Failed(messageId, why)
        }

        val caption = caption.trim()
        sendMessage.persistMedia(contactId, messageId, timestampMs, stored(staged.map { it.item(it.localId, "") }, caption, reply), reply)

        val uploaded = try {
            coroutineScope {
                val gate = Semaphore(PARALLEL_UPLOADS)
                staged.map { s ->
                    async { gate.withPermit { s.item(media.upload(s.localId, s.sha256)) } }
                }.awaitAll()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            // The row and the sealed blob exist: this is the send that failed, not a file that can
            // never be sent — what else is open on the phone may be gone after a restart.
            Log.w(TAG, "upload for ${messageId.take(8)}… ran out of memory")
            sendMessage.markFailed(messageId)
            return SendOutcome.Failed(messageId, "upload failed")
        } catch (e: Exception) {
            Log.w(TAG, "upload for ${messageId.take(8)}… failed", e)
            sendMessage.markFailed(messageId)
            return SendOutcome.Failed(messageId, "upload failed")
        }

        val album = stored(uploaded, caption, reply)
        sendMessage.replaceMedia(messageId, album)
        val content = MessageContent.newBuilder().setMediaAlbum(MediaAlbumMessage.parseFrom(album.bytes)).build()
        return sendMessage.deliverPrepared(contactId, messageId, timestampMs, content.toByteArray(), turn)
    }

    /**
     * Retry a message no device took. Photos and files whose upload failed are still sealed under
     * their local ids: those are uploaded now, as on the first try, and the row is rewritten with
     * the store's ids before it is sent. A voice note whose upload failed cannot be — its id
     * lives in `codec`, and is recorded again instead.
     */
    suspend fun retry(contactId: String, messageId: String, turn: SendTurn = SendTurn.NOW): SendOutcome {
        val row = sendMessage.failedRow(contactId, messageId) ?: return SendOutcome.Failed(messageId, "not retryable")
        val payload = row.mediaPayload
        if (row.mediaType == MediaWire.KIND_ALBUM && payload != null) {
            val album = MediaAlbumMessage.parseFrom(payload)
            if (album.itemsList.any { it.mediaId.startsWith(MediaWire.LOCAL_PREFIX) }) {
                sendMessage.markSending(messageId)
                val uploaded = try {
                    coroutineScope {
                        val gate = Semaphore(PARALLEL_UPLOADS)
                        album.itemsList.map { item ->
                            async {
                                if (!item.mediaId.startsWith(MediaWire.LOCAL_PREFIX)) return@async item
                                gate.withPermit {
                                    val done = media.upload(item.mediaId, item.fileHash.toByteArray())
                                    item.toBuilder().setMediaId(done.mediaId).setFileUrl(done.downloadUrl).build()
                                }
                            }
                        }.awaitAll()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: OutOfMemoryError) {
                    // The case this guard exists for: the first send ran out of room, the row says
                    // "failed", and the person presses Retry. It fails again, not the app.
                    Log.w(TAG, "retry upload for ${messageId.take(8)}… ran out of memory")
                    sendMessage.markFailed(messageId)
                    return SendOutcome.Failed(messageId, "upload failed")
                } catch (e: Exception) {
                    Log.w(TAG, "retry upload for ${messageId.take(8)}… failed", e)
                    sendMessage.markFailed(messageId)
                    return SendOutcome.Failed(messageId, "upload failed")
                }
                val bytes = album.toBuilder().clearItems().addAllItems(uploaded).build().toByteArray()
                sendMessage.replaceMedia(messageId, MediaWire.Stored(MediaWire.KIND_ALBUM, bytes, row.text))
                return sendMessage.retry(contactId, row.copy(mediaPayload = bytes), turn)
            }
        }
        return sendMessage.retry(contactId, row, turn)
    }

    /**
     * Documents, as one album of files. **Canon:** iOS `MediaManager.uploadFile` +
     * `MediaWireCodec.fileAlbumContent` — each file whole, its type as the system names it (the
     * album's items say what kind it is, `MediaType` from the type as iOS maps it), its name, and
     * its own size. Never compressed: iOS's receiver cannot tell a compressed file (the flag is
     * not on the wire), so Android does not make any.
     */
    suspend fun files(contactId: String, uris: List<Uri>, caption: String, reply: ReplyRef?, turn: SendTurn = SendTurn.NOW): SendOutcome {
        require(uris.isNotEmpty())
        val messageId = UUID.randomUUID().toString().lowercase()
        val timestampMs = System.currentTimeMillis()
        val staged = try {
            withContext(Dispatchers.IO) {
                uris.map { uri ->
                    val picked = files.read(uri)
                    val sealed = com.construct.messenger.media.refusingOutOfMemory(picked.bytes.size.toLong()) {
                        MediaCrypto.seal(picked.bytes)
                    }
                    val localId = MediaWire.LOCAL_PREFIX + UUID.randomUUID()
                    media.stage(localId, sealed.blob)
                    StagedFile(
                        localId, sealed.key, sealed.sha256, picked.name, picked.mime,
                        picked.bytes.size.toLong(), uri,
                        com.construct.messenger.media.OwnOriginals.sha256(picked.bytes),
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "files could not be read: out of memory")
            return SendOutcome.Failed(messageId, "file too large")
        } catch (e: Exception) {
            Log.w(TAG, "files could not be read", e)
            return SendOutcome.Failed(messageId, if (e is PickedFiles.TooLarge) "file too large" else "file unreadable")
        }
        val caption = caption.trim()
        sendMessage.persistMedia(contactId, messageId, timestampMs, stored(staged.map { it.item(it.localId, "") }, caption, reply), reply)
        val uploaded = try {
            coroutineScope {
                val gate = Semaphore(PARALLEL_UPLOADS)
                staged.map { f ->
                    async {
                        gate.withPermit {
                            val done = media.upload(f.localId, f.sha256)
                            // The file is on this device already: link to it, keep no second copy (TODO 154).
                            if (originals.remember(done.mediaId, f.source, f.size, f.plainSha256)) media.dropCopy(done.mediaId)
                            f.item(done.mediaId, done.downloadUrl)
                        }
                    }
                }.awaitAll()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "file upload for ${messageId.take(8)}… ran out of memory")
            sendMessage.markFailed(messageId)
            return SendOutcome.Failed(messageId, "upload failed")
        } catch (e: Exception) {
            Log.w(TAG, "file upload for ${messageId.take(8)}… failed", e)
            sendMessage.markFailed(messageId)
            return SendOutcome.Failed(messageId, "upload failed")
        }
        val album = stored(uploaded, caption, reply)
        sendMessage.replaceMedia(messageId, album)
        return sendMessage.deliverPrepared(contactId, messageId, timestampMs, MediaWire.content(album.kind, album.bytes)!!, turn)
    }

    /**
     * A forwarded album (TODO 143, `decisions/forward-carries-no-author.md`): each item's [plain]
     * bytes sealed again under a new key, staged and uploaded as a new object, and described as the
     * original was — kind, size, dimensions, length, BlurHash, poster, name, the video-note mark.
     * Nothing of the original's object goes: not its id, key, digest or address. No quote. Sent as
     * the bytes it arrived as — compressing again would only lose more of it. **Canon:** iOS
     * `ChatSendCoordinator+Forward`.
     */
    suspend fun forward(contactId: String, items: List<MediaItem>, plain: List<ByteArray>, caption: String, turn: SendTurn = SendTurn.NOW): SendOutcome {
        require(items.isNotEmpty() && items.size == plain.size)
        val messageId = UUID.randomUUID().toString().lowercase()
        val timestampMs = System.currentTimeMillis()
        val staged = try {
            withContext(Dispatchers.Default) {
                items.zip(plain).map { (item, bytes) ->
                    val localId = MediaWire.LOCAL_PREFIX + UUID.randomUUID()
                    val sealed = MediaCrypto.seal(bytes)
                    media.stage(localId, sealed.blob)
                    Forwarded(localId, sealed.key, sealed.sha256, sealed.blob.size.toLong(), item, bytes.size.toLong())
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "forward could not be prepared: out of memory")
            return SendOutcome.Failed(messageId, "too large")
        }
        val caption = caption.trim()
        sendMessage.persistMedia(contactId, messageId, timestampMs, stored(staged.map { it.wire(it.localId, "") }, caption, null), null)
        val uploaded = try {
            coroutineScope {
                val gate = Semaphore(PARALLEL_UPLOADS)
                staged.map { f -> async { gate.withPermit { media.upload(f.localId, f.sha256).let { f.wire(it.mediaId, it.downloadUrl) } } } }.awaitAll()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "forward upload for ${messageId.take(8)}… ran out of memory")
            sendMessage.markFailed(messageId)
            return SendOutcome.Failed(messageId, "upload failed")
        } catch (e: Exception) {
            Log.w(TAG, "forward upload for ${messageId.take(8)}… failed", e)
            sendMessage.markFailed(messageId)
            return SendOutcome.Failed(messageId, "upload failed")
        }
        val album = stored(uploaded, caption, null)
        sendMessage.replaceMedia(messageId, album)
        return sendMessage.deliverPrepared(contactId, messageId, timestampMs, MediaWire.content(album.kind, album.bytes)!!, turn)
    }

    /** A forwarded item: the original's description, this upload's object. */
    private class Forwarded(
        val localId: String,
        val key: ByteArray,
        val sha256: ByteArray,
        val blobSize: Long,
        val original: MediaItem,
        val plainSize: Long,
    ) {
        fun wire(mediaId: String, url: String): MediaMessage {
            val o = original
            val m = MediaMessage.newBuilder()
                .setMediaType(MediaWire.mediaTypeOf(o.mimeType))
                .setMimeType(o.mimeType)
                .setFileUrl(url)
                .setEncryptionKey(ByteString.copyFrom(key))
                .setFileHash(ByteString.copyFrom(sha256))
                .setMediaId(mediaId)
                // As the first send counted it: the blob for pictures and video, the file itself for files.
                .setFileSize(if (o.isImage || o.isVideo) blobSize else plainSize)
            if (o.width != null && o.height != null) m.setDimensions(MediaDimensions.newBuilder().setWidth(o.width).setHeight(o.height))
            o.durationMs?.let { m.setDurationMs(it.toInt()) }
            o.blurhash?.let { m.setBlurhash(it) }
            o.thumbnail?.let { m.setThumbnail(ByteString.copyFrom(it)) }
            o.filename?.let { m.setFilename(it) }
            if (o.isVideoNote) m.setPresentation(shared.proto.messaging.v1.Content.MediaPresentation.MEDIA_PRESENTATION_VIDEO_NOTE)
            return m.build()
        }
    }

    private class StagedFile(
        val localId: String,
        val key: ByteArray,
        val sha256: ByteArray,
        val name: String,
        val mime: String,
        val size: Long,
        /** Where the user picked it; its plaintext hash says later whether it is still that file. */
        val source: Uri,
        val plainSha256: ByteArray,
    ) {
        fun item(mediaId: String, url: String): MediaMessage = MediaMessage.newBuilder()
            .setMediaType(MediaWire.mediaTypeOf(mime))
            .setFileUrl(url)
            .setEncryptionKey(ByteString.copyFrom(key))
            .setFileHash(ByteString.copyFrom(sha256))
            .setFileSize(size)
            .setMimeType(mime)
            .setFilename(name)
            .setMediaId(mediaId)
            .build()
    }

    /**
     * A voice note. **Canon:** iOS `MediaWireCodec.voiceMessageContent` — `MessageContent.voice`
     * with the key and the blob's digest, the length, the waveform as 0–255, and — there being
     * no field for it — the media id in `codec` as `audio/m4a|<id>|<size of the recording>`.
     * The recording is sealed, kept under a local id for the bubble, and deleted from the cache.
     */
    suspend fun voice(
        contactId: String,
        recording: File,
        durationMs: Long,
        waveform: List<Float>,
        reply: ReplyRef? = null,
        turn: SendTurn = SendTurn.NOW,
    ): SendOutcome {
        val audio = withContext(Dispatchers.IO) { recording.readBytes().also { recording.delete() } }
        return voice(contactId, audio, durationMs, waveform, reply, turn)
    }

    /** A voice note from its bytes — a recording, or one being forwarded; [reply] it answers. */
    suspend fun voice(
        contactId: String,
        audio: ByteArray,
        durationMs: Long,
        waveform: List<Float>,
        reply: ReplyRef? = null,
        turn: SendTurn = SendTurn.NOW,
    ): SendOutcome {
        val messageId = UUID.randomUUID().toString().lowercase()
        val timestampMs = System.currentTimeMillis()
        val localId = MediaWire.LOCAL_PREFIX + UUID.randomUUID()
        val sealed = try {
            MediaCrypto.seal(audio)
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "voice could not be sealed: out of memory")
            return SendOutcome.Failed(messageId, "voice too large")
        }
        media.stage(localId, sealed.blob)
        fun wire(mediaId: String, url: String) = MediaWire.stored(
            MessageContent.newBuilder().setVoice(
                VoiceMessage.newBuilder()
                    .setFileUrl(url)
                    .setEncryptionKey(ByteString.copyFrom(sealed.key))
                    .setFileHash(ByteString.copyFrom(sealed.sha256))
                    .setDurationMs(durationMs.toInt())
                    .addAllWaveform(waveform.map { (it * 255).roundToInt().coerceIn(0, 255) })
                    .setCodec("$VOICE_MIME|$mediaId|${audio.size}")
                    .apply { TextWire.quoted(reply)?.let { setQuoted(it) } },
            ).build(),
        )!!
        sendMessage.persistMedia(contactId, messageId, timestampMs, wire(localId, ""), reply)
        val uploaded = try {
            media.upload(localId, sealed.sha256)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "voice upload for ${messageId.take(8)}… ran out of memory")
            sendMessage.markFailed(messageId)
            return SendOutcome.Failed(messageId, "upload failed")
        } catch (e: Exception) {
            Log.w(TAG, "voice upload for ${messageId.take(8)}… failed", e)
            sendMessage.markFailed(messageId)
            return SendOutcome.Failed(messageId, "upload failed")
        }
        val stored = wire(uploaded.mediaId, uploaded.downloadUrl)
        sendMessage.replaceMedia(messageId, stored)
        return sendMessage.deliverPrepared(contactId, messageId, timestampMs, MediaWire.content(stored.kind, stored.bytes)!!, turn)
    }

    /**
     * An item waiting to be uploaded. The blob is on disk after `stage`, so neither the sealed blob
     * nor the prepared MP4 or picture is held here: for a 70 MB video that was three copies alive at
     * once while the upload read a fourth from disk (2026-12-11).
     */
    private class Staged(
        val localId: String,
        val key: ByteArray,
        val sha256: ByteArray,
        val blobSize: Long,
        val width: Int = 0,
        val height: Int = 0,
        val durationMs: Long = 0,
        val thumbnail: ByteArray? = null,
        val blurhash: String? = null,
        val video: Boolean = false,
        val note: Boolean = false,
        val mime: String = "image/jpeg",
    ) {
        fun item(uploaded: com.construct.messenger.data.api.MediaService.Uploaded) = item(uploaded.mediaId, uploaded.downloadUrl)

        /**
         * iOS `MediaWireCodec.albumContent`: the blob's size and digest, pixel dimensions, a
         * BlurHash. A photo has no thumbnail when it has a BlurHash; a video always has its
         * poster, and its length (`InlinePreviewPolicy`).
         */
        fun item(mediaId: String, url: String): MediaMessage {
            val m = MediaMessage.newBuilder()
                .setFileUrl(url)
                .setEncryptionKey(ByteString.copyFrom(key))
                .setFileHash(ByteString.copyFrom(sha256))
                .setFileSize(blobSize)
                .setMediaId(mediaId)
            if (video) {
                m.setMediaType(MediaType.MEDIA_TYPE_VIDEO).setMimeType("video/mp4")
                if (width > 0 && height > 0) m.setDimensions(MediaDimensions.newBuilder().setWidth(width).setHeight(height))
                m.setDurationMs(durationMs.toInt())
                thumbnail?.let { m.setThumbnail(ByteString.copyFrom(it)) }
                blurhash?.let { m.setBlurhash(it) }
                if (note) m.setPresentation(shared.proto.messaging.v1.Content.MediaPresentation.MEDIA_PRESENTATION_VIDEO_NOTE)
            } else {
                m.setMediaType(MediaWire.mediaTypeOf(mime)).setMimeType(mime)
                m.setDimensions(MediaDimensions.newBuilder().setWidth(width).setHeight(height))
                blurhash?.let { m.setBlurhash(it) }
            }
            return m.build()
        }
    }

    private fun stored(items: List<MediaMessage>, caption: String, reply: ReplyRef?): MediaWire.Stored {
        val album = MediaAlbumMessage.newBuilder().addAllItems(items)
        if (caption.isNotEmpty()) album.caption = caption
        TextWire.quoted(reply)?.let { album.quoted = it }
        return MediaWire.stored(MessageContent.newBuilder().setMediaAlbum(album).build())!!
    }

    private companion object {
        const val TAG = "SendMediaUseCase"

        /** iOS `MediaUploadManager`: four at a time. */
        const val PARALLEL_UPLOADS = 4

        /** What iOS names a voice note's type — not a registered one, but the one it reads. */
        const val VOICE_MIME = "audio/m4a"
    }
}

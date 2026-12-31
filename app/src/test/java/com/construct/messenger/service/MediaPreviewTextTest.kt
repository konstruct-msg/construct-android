package com.construct.messenger.service

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.construct.messenger.util.MediaWire
import com.google.protobuf.ByteString
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import shared.proto.messaging.v1.Content.MediaAlbumMessage
import shared.proto.messaging.v1.Content.MediaMessage
import shared.proto.messaging.v1.Content.MessageContent

/** The chat list's line for an album with no caption — iOS `LocalMessagePayload.previewHint`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MediaPreviewTextTest {
    private val contacts = com.construct.messenger.data.local.FakeContactStore()
    private val preview = AndroidMediaPreviewText(ApplicationProvider.getApplicationContext(), contacts)

    private fun of(vararg items: Pair<String, String>): String {
        val album = MediaAlbumMessage.newBuilder()
        items.forEachIndexed { n, (mime, name) ->
            album.addItems(
                MediaMessage.newBuilder().setMediaId("m$n").setMimeType(mime).setFilename(name)
                    .setEncryptionKey(ByteString.copyFrom(ByteArray(32) { 1 })),
            )
        }
        return preview.of(MediaWire.stored(MessageContent.newBuilder().setMediaAlbum(album).build())!!)
    }

    /** A message this version cannot show reads as its placeholder, whatever its row holds (todo 427). */
    @Test
    fun aMessageThisVersionCannotShowReadsAsItsPlaceholder() = runTest {
        val row = com.construct.messenger.data.local.MessageRecord(
            id = "u1", chatId = "c", text = "", isSentByMe = false, timestampMs = 1,
            deliveryStatus = com.construct.messenger.data.model.DeliveryStatus.DELIVERED,
            contentType = com.construct.messenger.data.local.CONTENT_TYPE_UNSUPPORTED,
        )
        assertEquals("A message from a newer version of Konstruct. Update the app to see it.", preview.of(row))
        assertEquals("hi", preview.of(row.copy(text = "hi", contentType = 0)))
    }

    /** The name is the contact's now, not the one they had then. Mutations: no words; the account of the row is not read. */
    @Test
    fun aRestoredAccountIsSaidWithTheContactsName() = runTest {
        val account = "14f28d31-0000-4000-8000-00000000000b"
        val row = com.construct.messenger.data.local.MessageRecord(
            id = com.construct.messenger.security.AccountRestoredRow.messageId(account, byteArrayOf(1)),
            chatId = "c", text = "", isSentByMe = false, timestampMs = 1,
            deliveryStatus = com.construct.messenger.data.model.DeliveryStatus.DELIVERED,
            contentType = com.construct.messenger.data.local.CONTENT_TYPE_ACCOUNT_RESTORED,
        )
        contacts.ensure(account)
        contacts.setAlias(account, "Bob")
        assertEquals("Bob restored their account", preview.of(row))
        contacts.setAlias(account, "Robert")
        assertEquals("Robert restored their account", preview.of(row))
    }

    /** Until 2026-10-13 a sent mp3 read "Photo" here. */
    @Test
    fun aTrackIsAudio() = assertEquals("Audio", of("audio/mpeg" to "song.mp3"))

    @Test
    fun tracksAreAudio() = assertEquals("Audio", of("audio/mpeg" to "a.mp3", "audio/flac" to "b.flac"))

    @Test
    fun aTrackBesideADocumentIsFiles() = assertEquals("2 files", of("audio/mpeg" to "a.mp3", "application/pdf" to "b.pdf"))

    @Test
    fun aDocumentIsNamed() = assertEquals("b.pdf", of("application/pdf" to "b.pdf"))
}

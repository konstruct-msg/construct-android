package com.construct.messenger.media

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import coil.ImageLoader
import coil.decode.DataSource
import coil.decode.Decoder
import coil.decode.GifDecoder
import coil.decode.ImageDecoderDecoder
import coil.decode.ImageSource
import coil.fetch.SourceResult
import coil.request.ImageRequest
import coil.request.Options
import com.construct.messenger.data.model.MediaItem
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.construct_core.pictureFile
import java.io.File

/**
 * A GIF or animated WebP was sent as a JPEG of its first frame, and one that arrived stood still
 * (construct-docs todo 453). How a file is taken apart is the core's and tested there; what needs
 * the platform's decoder is in `AnimatedPicturesInstrumentedTest`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class AnimatedPicturesTest {
    private val context get() = RuntimeEnvironment.getApplication()

    // ── Sending ─────────────────────────────────────────────────────────────────────────────

    private fun prepared(bytes: ByteArray): ImagePreparer.Prepared {
        val file = File.createTempFile("picked", ".bin", context.cacheDir).apply { writeBytes(bytes) }
        return ImagePreparer(context).prepare(Uri.fromFile(file))
    }

    /** Mutation: skip `animated`, or send the bytes as they were picked — reddens. */
    @Test
    fun `an animated picture is sent with its frames and without its metadata`() {
        for ((mime, bytes) in listOf("image/gif" to GIF, "image/webp" to WEBP)) {
            assertTrue(mime, SECRET in String(bytes, Charsets.ISO_8859_1))
            val sent = prepared(bytes)
            assertEquals(mime, sent.mime)
            assertEquals(mime, listOf(30u, 30u, 30u), pictureFile(sent.bytes)!!.delaysMs)
            assertFalse(mime, SECRET in String(sent.bytes, Charsets.ISO_8859_1))
            assertEquals(8 to 4, sent.width to sent.height)
        }
    }

    @Test
    fun `only the two signatures are read whole`() {
        assertTrue(ImagePreparer.mayHaveFrames(GIF.copyOf(12)))
        assertTrue(ImagePreparer.mayHaveFrames(WEBP.copyOf(12)))
        assertFalse(ImagePreparer.mayHaveFrames("RIFF1234WAVE".toByteArray()))
        assertFalse(ImagePreparer.mayHaveFrames(ByteArray(12)))
        assertFalse(ImagePreparer.mayHaveFrames("GIF".toByteArray()))
    }

    // ── Playing ─────────────────────────────────────────────────────────────────────────────

    private fun decoder(bytes: ByteArray, motion: AnimatedPictures.Motion? = null): Decoder? {
        val request = motion?.let { AnimatedPictures.model(context, item("image/gif"), it) as ImageRequest }
        val options = request?.let { Options(context, parameters = it.parameters) } ?: Options(context)
        val source = Buffer().write(bytes)
        val result = SourceResult(ImageSource(source, context), null, DataSource.MEMORY)
        val made = AnimatedPictures.DecoderFactory().create(result, options, ImageLoader(context))
        assertEquals("the next decoder reads from the start", bytes.size.toLong(), source.size)
        return made
    }

    private fun item(mime: String) = MediaItem("id", ByteArray(32), ByteArray(32), 1, mime)

    @Test
    fun `what has frames gets the decoder that plays them`() {
        assertTrue(decoder(GIF) is ImageDecoderDecoder)
        assertTrue(decoder(WEBP) is ImageDecoderDecoder)
        assertNull(decoder(GIF_HEADER + gifFrame(0, 8)))
        assertNull(decoder(STILL_WEBP))
        assertNull(decoder(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())))
    }

    /** A canvas the core refuses is not decoded. Mutation: ask for frames, not `plays` — reddens. */
    @Test
    fun `a canvas too large to decode stays still`() {
        val huge = GIF.copyOf().also { for (at in 6..9) it[at] = 0x7F }
        assertEquals(3, pictureFile(huge)!!.delaysMs.size)
        assertNull(decoder(huge))
    }

    /**
     * Before Android 11 `ImageDecoderDecoder` writes the decrypted picture to a file. Mutation:
     * let it have them there — reddens.
     */
    @Test
    @Config(sdk = [29])
    fun `before Android 11 nothing is written to a file to play it`() {
        assertTrue(decoder(GIF) is GifDecoder)
        assertNull(decoder(WEBP))
    }

    @Test
    fun `a grid stays still and an opened picture plays whatever the system says`() {
        assertNull(decoder(GIF, AnimatedPictures.Motion.NEVER))
        assertNotNull(decoder(GIF, AnimatedPictures.Motion.ALWAYS))
        val moves = AnimatedPictures.Motion.entries.associateWith { motion ->
            listOf(true, false).map { AnimatedPictures.moves(motion, animationsAreOn = it) }
        }
        assertEquals(
            mapOf(
                AnimatedPictures.Motion.WHEN_ALLOWED to listOf(true, false),
                AnimatedPictures.Motion.ALWAYS to listOf(true, true),
                AnimatedPictures.Motion.NEVER to listOf(false, false),
            ),
            moves,
        )
    }

    /** A photo keeps its own model, so its cached copy is shared as before. */
    @Test
    fun `only a type that can have frames is asked about motion`() {
        val photo = item("image/jpeg")
        assertSame(photo, AnimatedPictures.model(context, photo, AnimatedPictures.Motion.ALWAYS))
        for (mime in listOf("image/gif", "image/webp", "IMAGE/GIF")) {
            assertTrue(AnimatedPictures.model(context, item(mime), AnimatedPictures.Motion.ALWAYS) is ImageRequest)
        }
    }

    private companion object {
        const val SECRET = "taken at 40.1792 44.4991"

        fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

        /** 8×4, a table of red, green, blue and black. */
        val GIF_HEADER = "GIF89a".toByteArray() + bytes(8, 0, 4, 0, 0x91, 0, 0, 255, 0, 0, 0, 255, 0, 0, 0, 255, 0, 0, 0)

        fun gifFrame(color: Int, width: Int): ByteArray {
            val codes = bytes(128) + ByteArray(width * 4) { color.toByte() } + bytes(129)
            return bytes(0x21, 0xF9, 4, 4, 3, 0, 0, 0, 0x2C, 0, 0, 0, 0, width, 0, 4, 0, 0, 7, codes.size) + codes + bytes(0)
        }

        val GIF = GIF_HEADER + bytes(0x21, 0xFE, SECRET.length) + SECRET.toByteArray() + bytes(0) +
            gifFrame(0, 8) + gifFrame(1, 4) + gifFrame(2, 8) + bytes(0x3B)

        fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

        /** webpmux: the same three frames, the secret as XMP. */
        val WEBP = hex(
            "52494646d400000057454250565038580a00000006000000070000030000414e494d06000000000000000000414e4d46" +
            "280000000000000000000700000300001e0000005650384c0f0000002f07c000000710fd8ffe0722a2ff0100414e4d46" +
            "280000000000000000000300000300001e0000005650384c0f0000002f03c0000007d0ff88fe0722a2ff0100414e4d46" +
            "280000000000000000000700000300001e0000005650384c0f0000002f07c000000710d1fffe0722a2ff0100584d5020" +
            "1800000074616b656e2061742034302e313739322034342e34393931",
        )

        /** 60×30, one frame, with EXIF. */
        val STILL_WEBP = hex(
            "524946469200000057454250565038580a000000080000003b00001d0000565038203e0000005003009d012a3c001e00" +
            "3e6d369748a4232221240800800d896700760000469428996000fef0e8f7ffeb6bdb786507fffdc1c7fd838ffb071faf" +
            "00000000455849462e0000004d4d002a000000080002010f000200000007000000260112000300000001000600000000" +
            "000043414d4552410000",
        )
    }
}

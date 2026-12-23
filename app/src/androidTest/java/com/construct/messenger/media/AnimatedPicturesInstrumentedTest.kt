package com.construct.messenger.media

import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil.Coil
import coil.request.ImageRequest
import com.construct.messenger.data.api.MediaService
import com.construct.messenger.data.model.MediaItem
import com.construct.messenger.data.model.MessageMedia
import com.construct.messenger.data.repository.MediaRepository
import com.construct.messenger.media.AnimatedPictures.motion
import com.construct.messenger.ui.components.MediaAlbumView
import com.construct.messenger.ui.components.MediaGridTile
import com.construct.messenger.ui.components.MediaViewer
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What only the platform's decoder can show: the frames change on screen, and a picture is read
 * for its preview (construct-docs todo 453). Emulator only: run it with
 * `adb -s emulator-5554 shell am instrument`, never `connectedAndroidTest` with a phone attached.
 */
@RunWith(AndroidJUnit4::class)
class AnimatedPicturesInstrumentedTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private object Store : MediaRepository {
        override suspend fun bytes(item: MediaItem) = if (item.mimeType == "image/gif") GIF else WEBP
        override suspend fun openable(item: MediaItem, name: String): Uri = error("not here")
        override suspend fun saveToGallery(item: MediaItem) = error("not here")
        override suspend fun stage(localId: String, blob: ByteArray) = error("not here")
        override suspend fun dropCopy(mediaId: String) = error("not here")
        override suspend fun upload(localId: String, sha256: ByteArray): MediaService.Uploaded = error("not here")
    }

    @Before
    fun loadFromTheTest() = Coil.setImageLoader(MediaImages.loader(context, Store))

    private fun item(mime: String) = MediaItem("animated-${mime.takeLast(4)}", ByteArray(32), ByteArray(32), 1, mime, width = 8, height = 4)
    private val album = MessageMedia.Album(listOf(item("image/gif"), item("image/webp")))

    /** The colours seen at [x] of the width, half way down, in a few seconds of looking. */
    private fun colors(at: List<Float>, enough: Int, node: () -> SemanticsNodeInteraction): List<Set<String>> {
        val seen = at.map { mutableSetOf<String>() }
        val end = System.nanoTime() + 4_000_000_000
        while (System.nanoTime() < end && seen.any { it.size < enough }) {
            val pixels = node().captureToImage().toPixelMap()
            at.forEachIndexed { i, x -> name(pixels[(pixels.width * x).toInt(), pixels.height / 2])?.let { seen[i] += it } }
        }
        return seen
    }

    private fun name(c: Color): String? = when {
        c.red > 0.9f && c.green < 0.1f && c.blue < 0.1f -> "red"
        c.green > 0.9f && c.red < 0.1f && c.blue < 0.1f -> "green"
        c.blue > 0.9f && c.red < 0.1f && c.green < 0.1f -> "blue"
        else -> null
    }

    private val all = setOf("red", "green", "blue")

    @Test
    fun a_gif_and_a_webp_play_in_the_album() {
        compose.setContent { Box(Modifier.testTag("shown")) { MediaAlbumView(album, onOpen = {}, onLongPress = {}) } }
        assertEquals(listOf(all, all), colors(listOf(0.1f, 0.6f), 3) { compose.onNodeWithTag("shown") })
    }

    @Test
    fun an_opened_picture_plays() {
        for (index in 0..1) assertTrue(album.items[index].isImage)
        compose.setContent { MediaViewer(album, startIndex = 1, onDismiss = {}, loadVideo = { error("no video") }) }
        assertEquals(listOf(all), colors(listOf(0.2f), 3) { compose.onNode(isDialog()) })
    }

    @Test
    fun the_grid_stays_on_the_first_frame() {
        compose.setContent { Box(Modifier.testTag("shown")) { MediaGridTile(item("image/webp"), 100.dp, onTap = {}) } }
        assertEquals(listOf(setOf("red")), colors(listOf(0.3f), 2) { compose.onNodeWithTag("shown") })
    }

    /** A picked avatar is cropped from a bitmap: an animated one must still come as one. */
    @Test
    fun a_picture_asked_to_be_still_comes_as_a_bitmap() = runBlocking {
        suspend fun load(motion: AnimatedPictures.Motion) = Coil.imageLoader(context).execute(
            ImageRequest.Builder(context).data(picked(GIF)).motion(motion).allowHardware(false).build(),
        ).drawable
        assertTrue(load(AnimatedPictures.Motion.NEVER) is BitmapDrawable)
        assertTrue(load(AnimatedPictures.Motion.ALWAYS) is Animatable)
    }

    @Test
    fun an_animated_picture_goes_with_a_blurhash_and_a_still_one_as_a_jpeg() {
        for (bytes in listOf(GIF, WEBP)) {
            val sent = ImagePreparer(context).prepare(picked(bytes))
            assertNotNull(sent.blurhash)
            assertTrue(sent.mime != "image/jpeg")
        }
        for (bytes in listOf(GIF_HEADER + gifFrame(0, 8), STILL_WEBP)) {
            val sent = ImagePreparer(context).prepare(picked(bytes))
            assertEquals("image/jpeg", sent.mime)
            assertEquals(listOf(0xFF.toByte(), 0xD8.toByte()), sent.bytes.take(2))
        }
    }

    private fun picked(bytes: ByteArray): Uri =
        Uri.fromFile(File.createTempFile("picked", ".bin", context.cacheDir).apply { writeBytes(bytes); deleteOnExit() })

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

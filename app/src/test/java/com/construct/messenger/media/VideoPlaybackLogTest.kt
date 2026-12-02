package com.construct.messenger.media

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import com.construct.messenger.media.VideoPlaybackLog.Offered
import com.construct.messenger.media.VideoPlaybackLog.Verdict
import org.junit.Assert.assertEquals
import org.junit.Test

/** The black picture with the time running is a video track no decoder here takes. */
class VideoPlaybackLogTest {
    private val hevc = Format.Builder()
        .setSampleMimeType(MimeTypes.VIDEO_H265)
        .setCodecs("hvc1.1.6.L120.90")
        .setWidth(1280)
        .setHeight(720)
        .build()
    private val avc = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).setWidth(640).setHeight(360).build()

    @Test
    fun `a video track nothing here decodes is said to be one`() {
        assertEquals(Verdict.UNSUPPORTED, VideoPlaybackLog.verdict(listOf(Offered(hevc, supported = false))))
    }

    @Test
    fun `one decodable track is enough`() {
        assertEquals(
            Verdict.PLAYABLE,
            VideoPlaybackLog.verdict(listOf(Offered(hevc, supported = false), Offered(avc, supported = true))),
        )
    }

    @Test
    fun `no video track is its own case`() {
        assertEquals(Verdict.NO_VIDEO, VideoPlaybackLog.verdict(emptyList()))
    }

    @Test
    fun `a format reads as type, codec and size`() {
        assertEquals("video/hevc hvc1.1.6.L120.90 1280x720", VideoPlaybackLog.describe(hevc))
    }
}

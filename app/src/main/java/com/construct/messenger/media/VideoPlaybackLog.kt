package com.construct.messenger.media

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import com.construct.messenger.diagnostics.Log

/**
 * What a video player found in a file, in the log: the video track, whether this phone can decode
 * it, the decoder, the first frame, and any error.
 *
 * Until 2026-12-01 no player here wrote a line. A tester's OnePlus showed a video from a Huawei
 * black, with the time running — ExoPlayer leaves out a video track the device cannot decode and
 * plays the sound — and the log said nothing at all, so nothing told a codec from a surface.
 * Nothing of the content: the media id's first eight characters, the format, the decoder's name.
 */
object VideoPlaybackLog {
    private const val TAG = "VideoPlayback"

    enum class Verdict { NO_VIDEO, UNSUPPORTED, PLAYABLE }

    /** One video track as the player offers it: its format and whether this phone can decode it. */
    data class Offered(val format: Format, val supported: Boolean)

    /**
     * What the tracks say, apart from any player. [Verdict.UNSUPPORTED] is the black picture with
     * the time running: a video track is there and none of them can be decoded here.
     */
    fun verdict(video: List<Offered>): Verdict = when {
        video.isEmpty() -> Verdict.NO_VIDEO
        video.none { it.supported } -> Verdict.UNSUPPORTED
        else -> Verdict.PLAYABLE
    }

    fun describe(format: Format): String = buildString {
        append(format.sampleMimeType ?: "?")
        format.codecs?.let { append(" ").append(it) }
        if (format.width > 0 && format.height > 0) append(" ").append(format.width).append('x').append(format.height)
        if (format.frameRate > 0) append(" @").append(format.frameRate.toInt())
        format.colorInfo?.let { append(" color=").append(it.toLogString()) }
    }

    /** Attaches the listeners to [player]; [where] names the screen, [id] the media. */
    @OptIn(UnstableApi::class)
    fun attach(player: ExoPlayer, where: String, id: String) {
        val tag = "$where ${id.take(8)}"
        player.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                val video = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }.flatMap { group ->
                    (0 until group.length).map { Offered(group.getTrackFormat(it), group.isTrackSupported(it)) }
                }
                if (video.isEmpty() && tracks.groups.isEmpty()) return // not prepared yet
                val formats = video.joinToString { describe(it.format) + if (it.supported) "" else " (unsupported)" }
                when (verdict(video)) {
                    Verdict.NO_VIDEO -> Log.w(TAG, "$tag: no video track")
                    Verdict.UNSUPPORTED -> Log.w(TAG, "$tag: this device cannot decode the video: $formats")
                    Verdict.PLAYABLE -> Log.i(TAG, "$tag: video $formats")
                }
            }

            override fun onRenderedFirstFrame() {
                Log.i(TAG, "$tag: first frame")
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "$tag: ${error.errorCodeName}", error)
            }
        })
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                Log.i(TAG, "$tag: decoder $decoderName")
            }

            override fun onVideoCodecError(eventTime: AnalyticsListener.EventTime, videoCodecError: Exception) {
                Log.w(TAG, "$tag: video codec error", videoCodecError)
            }

            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                Log.d(TAG, "$tag: dropped $droppedFrames frames in ${elapsedMs}ms")
            }
        })
    }
}

package com.construct.messenger.media

import android.animation.ValueAnimator
import android.content.Context
import android.os.Build
import coil.ImageLoader
import coil.decode.DecodeUtils
import coil.decode.Decoder
import coil.decode.GifDecoder
import coil.decode.ImageDecoderDecoder
import coil.decode.isGif
import coil.decode.isWebP
import coil.fetch.SourceResult
import coil.request.ImageRequest
import coil.request.Options
import com.construct.messenger.data.model.MediaItem
import uniffi.construct_core.pictureFile

/**
 * GIFs and WebPs with their frames. Which file plays is the core's to say (`pictureFile`), as on
 * iOS: more than one frame, on a canvas that can be decoded. Every other picture, and the first
 * frame of one that does not play here, is drawn by Coil's own decoder.
 */
object AnimatedPictures {

    /** Whether an animated picture moves where it is shown. */
    enum class Motion {
        /** In the chat: not when the system's animations are off. */
        WHEN_ALLOWED,

        /** Opened by the person, so it plays whatever the system says. */
        ALWAYS,

        /** In a grid of many. */
        NEVER,
    }

    private const val MOTION = "motion"
    private val MIMES = setOf("image/gif", "image/webp")

    /** The model an `AsyncImage` takes for [item]. */
    fun model(context: Context, item: MediaItem, motion: Motion): Any =
        if (item.mimeType.lowercase() !in MIMES) item
        else ImageRequest.Builder(context).data(item).motion(motion).build()

    fun ImageRequest.Builder.motion(motion: Motion) = setParameter(MOTION, motion)

    internal fun moves(motion: Motion, animationsAreOn: Boolean): Boolean = when (motion) {
        Motion.WHEN_ALLOWED -> animationsAreOn
        Motion.ALWAYS -> true
        Motion.NEVER -> false
    }

    class DecoderFactory : Decoder.Factory {
        override fun create(result: SourceResult, options: Options, imageLoader: ImageLoader): Decoder? {
            val source = result.source.source()
            val isGif = DecodeUtils.isGif(source)
            if (!isGif && !DecodeUtils.isWebP(source)) return null
            val motion = options.parameters.value<Motion>(MOTION) ?: Motion.WHEN_ALLOWED
            if (!moves(motion, ValueAnimator.areAnimatorsEnabled())) return null
            if (pictureFile(source.peek().readByteArray())?.plays != true) return null
            return when {
                // Before Android 11 this decoder reads a file, and would write the decrypted
                // picture to one. There a GIF plays from memory and a WebP stays still.
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> ImageDecoderDecoder(result.source, options)
                isGif -> GifDecoder(result.source, options)
                else -> null
            }
        }
    }
}

package com.construct.messenger.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import com.construct.messenger.util.BlurHash
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.roundToInt
import uniffi.construct_core.pictureFile

/**
 * A picked photo made ready to send. **Canon:** iOS `MediaOptimizer.optimizeImage` (compressed
 * path): the original resolution when the long side is at most 1920, otherwise 1920, then 1440,
 * 1080, 1024 until it fits; at each size the highest JPEG quality between 0.35 and 0.88 that is
 * within 4 MiB. A 4×3 BlurHash of the picture at 32 px goes with it.
 *
 * The picture is decoded and drawn again, so nothing of the file's metadata — EXIF, GPS — is
 * carried; the orientation it recorded is applied first. A GIF or WebP with frames would keep one
 * of them that way: it goes as the file it is, and the core takes the metadata out.
 */
@Singleton
class ImagePreparer @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    class Prepared(
        val bytes: ByteArray,
        val width: Int,
        val height: Int,
        val blurhash: String?,
        val mime: String = "image/jpeg",
    )

    fun prepare(uri: Uri): Prepared {
        animated(uri)?.let { return it }
        val source = decode(uri, MAX_SIDES.first())
        val opaque = if (source.hasAlpha()) flatten(source) else source
        for (side in MAX_SIDES) {
            val bitmap = scaledTo(opaque, side)
            val jpeg = bestJpeg(bitmap)
            if (jpeg != null) return Prepared(jpeg, bitmap.width, bitmap.height, blurhash(bitmap))
        }
        error("photo does not fit ${MAX_BYTES} bytes at any size")
    }

    /** [uri] as it is sent when it has frames; null for a still picture. */
    private fun animated(uri: Uri): Prepared? {
        // A photo is not read whole just to learn that it is not one of these.
        val head = ByteArray(12)
        context.contentResolver.openInputStream(uri)!!.use { java.io.DataInputStream(it).runCatching { readFully(head) } }
        if (!mayHaveFrames(head)) return null
        val file = pictureFile(PickedFiles(context).read(uri).bytes)?.takeIf { it.delaysMs.size > 1 } ?: return null
        val firstFrame = runCatching { decode(uri, BLUR_SIDE) }.getOrNull()
        return Prepared(file.bytes, file.width.toInt(), file.height.toInt(), firstFrame?.let(::blurhash), file.mimeType)
    }

    /** Decoded upright, its long side no longer than [maxSide]. */
    private fun decode(uri: Uri, maxSide: Int): Bitmap {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // ImageDecoder applies the EXIF orientation itself.
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val long = max(info.size.width, info.size.height)
                if (long > maxSide) {
                    val f = maxSide.toFloat() / long
                    decoder.setTargetSize((info.size.width * f).roundToInt(), (info.size.height * f).roundToInt())
                }
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val bitmap = context.contentResolver.openInputStream(uri)!!.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: error("not an image")
        val degrees = context.contentResolver.openInputStream(uri)?.use {
            when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } ?: 0f
        return if (degrees == 0f) bitmap else Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(degrees) }, true)
    }

    /** JPEG has no transparency; iOS sends such a picture as PNG, here it goes onto white. */
    private fun flatten(src: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        Canvas(out).apply { drawColor(Color.WHITE); drawBitmap(src, 0f, 0f, null) }
        return out
    }

    private fun scaledTo(src: Bitmap, side: Int): Bitmap {
        val long = max(src.width, src.height)
        if (long <= side) return src
        val f = side.toFloat() / long
        return Bitmap.createScaledBitmap(src, (src.width * f).roundToInt(), (src.height * f).roundToInt(), true)
    }

    /** The highest quality in [Q_MIN]..[Q_MAX] (in whole percent) within [MAX_BYTES], or null. */
    private fun bestJpeg(bitmap: Bitmap): ByteArray? {
        fun at(q: Int) = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, q, it) }.toByteArray()
        at(Q_MAX).let { if (it.size <= MAX_BYTES) return it }
        var best = at(Q_MIN).takeIf { it.size <= MAX_BYTES } ?: return null
        var lo = Q_MIN + 1
        var hi = Q_MAX - 1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            val bytes = at(mid)
            if (bytes.size <= MAX_BYTES) { best = bytes; lo = mid + 1 } else hi = mid - 1
        }
        return best
    }

    /**
     * A poster small enough to ride in the message itself. **Canon:** iOS `ThumbnailBudget` —
     * 320, 240, 180, 128 px on the long side, the best JPEG quality from 0.35 to 0.88 within
     * 3258 bytes (one KNST chunk less room for the item around it).
     */
    fun thumbnail(bitmap: Bitmap): ByteArray? {
        for (side in THUMB_SIDES) {
            val small = scaledTo(bitmap, side)
            fun at(q: Int) = ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, q, it) }.toByteArray()
            at(Q_MAX).let { if (it.size <= THUMB_BYTES) return it }
            var best = at(Q_MIN).takeIf { it.size <= THUMB_BYTES } ?: continue
            var lo = Q_MIN + 1
            var hi = Q_MAX - 1
            while (lo <= hi) {
                val mid = (lo + hi) / 2
                val bytes = at(mid)
                if (bytes.size <= THUMB_BYTES) { best = bytes; lo = mid + 1 } else hi = mid - 1
            }
            return best
        }
        return null
    }

    fun blurhash(bitmap: Bitmap): String? = runCatching {
        val f = BLUR_SIDE.toFloat() / max(bitmap.width, bitmap.height)
        val w = max(1, (bitmap.width * f).roundToInt())
        val h = max(1, (bitmap.height * f).roundToInt())
        val small = Bitmap.createScaledBitmap(bitmap, w, h, true)
        val px = IntArray(w * h).also { small.getPixels(it, 0, w, 0, 0, w, h) }
        BlurHash.encode(px, w, h)
    }.getOrNull()

    companion object {
        /** The first twelve bytes are a GIF's or a WebP's; whether it has frames is the core's to say. */
        internal fun mayHaveFrames(head: ByteArray): Boolean {
            fun at(offset: Int, text: String) = text.indices.all { head.getOrNull(offset + it) == text[it].code.toByte() }
            return at(0, "GIF8") || (at(0, "RIFF") && at(8, "WEBP"))
        }

        val MAX_SIDES = listOf(1920, 1440, 1080, 1024)
        const val MAX_BYTES = 4 * 1024 * 1024
        const val Q_MIN = 35
        const val Q_MAX = 88
        private const val BLUR_SIDE = 32
        private val THUMB_SIDES = listOf(320, 240, 180, 128)
        const val THUMB_BYTES = 3770 - 512
    }
}

package com.construct.messenger.invite

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.NotFoundException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ResultMetadataType
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.qrcode.QRCodeMultiReader

/**
 * QR codes read out of a picture: a photo, a screenshot, the PNG `provision-link.sh` writes for a
 * VEIL front (vault todo 376). What it returns goes to the scanner's own `recognise` exactly as a
 * camera frame does, so a code from a file is never parsed a second way.
 *
 * A picture the person chose is an explicit act, as pointing the camera is. The device-link
 * scanners take no pictures until todo 248 decides linking from a file.
 *
 * **Canon:** iOS `QRImageDecoder`. Pure: the screen turns the picked image into pixels.
 */
object QrImage {

    /**
     * The longest side a picture is decoded at. A 48 MP photo decoded whole is ~190 MB of pixels;
     * at 2048 a code that fills a tenth of the frame still has ~5 px per module at version 10.
     */
    const val MAX_SIDE = 2048

    /** A decoded code: the text (read as ISO-8859-1) and any raw byte segments, as from the camera. */
    data class Code(val text: String, val byteSegments: List<ByteArray>?)

    /** Every QR code in [pixels] (ARGB, row by row, [width] × [height]); empty for none. */
    fun codes(pixels: IntArray, width: Int, height: Int): List<Code> {
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(width, height, pixels)))
        return try {
            QRCodeMultiReader().decodeMultiple(bitmap, HINTS).map { result ->
                @Suppress("UNCHECKED_CAST")
                Code(result.text, result.resultMetadata?.get(ResultMetadataType.BYTE_SEGMENTS) as List<ByteArray>?)
            }.filter { it.text.isNotEmpty() }
        } catch (_: NotFoundException) {
            emptyList()
        }
    }

    /**
     * Of the codes in one picture, the one to act on: the first [recognises] takes, else the
     * first at all — so a picture whose only code is foreign says "not a Konstruct code", and
     * only a picture with no code says there is none. Null for no code.
     */
    fun pick(codes: List<Code>, recognises: (Code) -> Boolean): Code? =
        codes.firstOrNull(recognises) ?: codes.firstOrNull()

    // ISO-8859-1 as the camera reads, so a byte-mode CIv1 code decodes byte-for-byte. No
    // TRY_HARDER: it changed nothing down to a 90 px code in a 2000 px picture (measured
    // 2026-12-02); add it with a picture it reads that this does not.
    private val HINTS = mapOf(DecodeHintType.CHARACTER_SET to "ISO-8859-1")
}

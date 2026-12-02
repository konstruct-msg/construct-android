package com.construct.messenger.invite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** A QR read out of a picture (vault todo 376) is what the same code from the camera is. */
class QrImageTest {

    private val veilLink = "konstruct://veil-config?d=eyJjYXBhYmlsaXR5IjoiYWJj"
    private val black = 0xFF000000.toInt()
    private val white = 0xFFFFFFFF.toInt()

    /** The app's own QR drawn at [size] px, placed at ([x], [y]) on a [width] × [height] grey picture. */
    private fun picture(payload: String?, width: Int, height: Int, size: Int = 0, x: Int = 0, y: Int = 0): IntArray {
        val pixels = IntArray(width * height) { 0xFFC0C0C0.toInt() }
        if (payload != null) {
            val matrix = InviteQr.matrix(payload, size)
            for (row in 0 until size) for (col in 0 until size) {
                pixels[(y + row) * width + (x + col)] = if (matrix[col, row]) black else white
            }
        }
        return pixels
    }

    @Test
    fun theAppsOwnQrIsReadBack() {
        val codes = QrImage.codes(picture(veilLink, 600, 600, size = 600), 600, 600)
        assertEquals(listOf(veilLink), codes.map { it.text })
    }

    @Test
    fun aSmallCodeInALargePictureIsFound() {
        // A sixth of the width, off centre — how a code sits in a photo of a screen.
        val codes = QrImage.codes(picture(veilLink, 2000, 1500, size = 330, x = 1200, y = 300), 2000, 1500)
        assertEquals(listOf(veilLink), codes.map { it.text })
    }

    @Test
    fun aPictureWithoutACodeHasNone() {
        assertTrue(QrImage.codes(picture(null, 400, 400), 400, 400).isEmpty())
    }

    @Test
    fun ofSeveralCodesTheRecognisedOneIsTaken() {
        val codes = listOf(QrImage.Code("https://example.com/menu", null), QrImage.Code(veilLink, null))
        assertEquals(veilLink, QrImage.pick(codes) { it.text.startsWith("konstruct://") }?.text)
    }

    @Test
    fun aForeignCodeIsStillPickedSoItIsReportedAsForeign() {
        // Not null: null means "no code in the picture", a different message.
        val codes = listOf(QrImage.Code("https://example.com/menu", null))
        assertEquals("https://example.com/menu", QrImage.pick(codes) { false }?.text)
    }

    @Test
    fun noCodesPickNothing() {
        assertNull(QrImage.pick(emptyList()) { true })
    }

    /**
     * Linking from a picture waits on vault todo 248: a link QR passed off as something else is how
     * accounts were taken over. The device-link scanners are camera-only.
     */
    @Test
    fun theDeviceLinkScannersTakeNoPictures() {
        val ui = "src/main/java/com/construct/messenger/ui/screens"
        for (path in listOf("$ui/settings/DeviceLinkScreen.kt", "$ui/onboarding/JoinAccountScreen.kt")) {
            val source = File(path).readText()
            // A whole word: `InviteQrImage` draws a code, it reads none.
            assertFalse("$path opens pictures", source.contains("PickVisualMedia") || Regex("\\bQrImage\\b").containsMatchIn(source))
        }
    }
}

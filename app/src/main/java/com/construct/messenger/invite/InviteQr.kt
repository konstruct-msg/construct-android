package com.construct.messenger.invite

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import uniffi.construct_core.Invite
import uniffi.construct_core.inviteDecode
import uniffi.construct_core.inviteParse
import uniffi.construct_core.inviteText

/**
 * What goes into an invite QR and how a scan is read back.
 *
 * **Canon:** iOS `ContactQRCodeView` / `QRCodeGenerator` / `QRScannerView.handleScannedCode`.
 * The code carries base64url(CIv1) as text — not the `konstruct://` link, and not raw bytes:
 * scanners surface text reliably, while byte-mode CIv1 often comes back without a string.
 * Byte-mode codes printed by older builds are still read, from the raw byte segment.
 */
object InviteQr {

    /** Module matrix for [payload]: level H (iOS), one-module quiet zone. Pure — rendering to
     * pixels is the UI's job. */
    fun matrix(payload: String, sizePx: Int): BitMatrix = QRCodeWriter().encode(
        payload,
        BarcodeFormat.QR_CODE,
        sizePx,
        sizePx,
        mapOf(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.H,
            EncodeHintType.MARGIN to 1,
            EncodeHintType.CHARACTER_SET to "UTF-8",
        ),
    )

    /**
     * Turns one decoded QR into the `konstruct://add?invite=…` link the deep-link path redeems,
     * or `null` if it is not an invite. Only the format is checked here (the core's
     * `inviteDecode`/`inviteParse`); signature, expiry and reuse are the verifier's.
     *
     * @param text the decoded string (read as ISO-8859-1, so byte-mode data survives it).
     * @param byteSegments raw byte-mode segments, when the decoder kept them.
     */
    fun linkFromScan(text: String?, byteSegments: List<ByteArray>? = null): String? {
        byteSegments
            ?.fold(ByteArray(0)) { acc, seg -> acc + seg }
            ?.let(::decoded)
            ?.let { return linkFor(it) }

        var value = text?.trim().orEmpty()
        if (value.isEmpty()) return null
        value = value
            .replaceFirst("https://https://", "https://")
            .replaceFirst("http://https://", "https://")

        // Byte-mode CIv1 whose bytes reached us as an ISO-8859-1 string.
        decoded(value.toByteArray(Charsets.ISO_8859_1))?.let { return linkFor(it) }

        // A link or the code alone, read by the core (`inviteParse`).
        val invite = runCatching { inviteParse(value) }.getOrNull() ?: return null
        return linkFor(invite)
    }

    private fun decoded(bytes: ByteArray): Invite? = runCatching { inviteDecode(bytes) }.getOrNull()

    private fun linkFor(invite: Invite) = "${InviteConfig.DEEP_LINK_SCHEME}?invite=${inviteText(invite)}"
}

package com.construct.messenger.invite

import java.util.Base64

// Text-boundary helpers. The invite format itself (CIv1, its checks, its signature) is the core's
// since 0.88 (`inviteDecode`, `inviteParse`, `inviteText`…).

internal fun hexEncode(bytes: ByteArray): String =
    bytes.joinToString("") { "%02x".format(it) }

internal fun hexDecode(hex: String): ByteArray {
    require(hex.length % 2 == 0)
    return ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}

internal fun b64encode(bytes: ByteArray): String =
    Base64.getEncoder().encodeToString(bytes)

internal fun b64decode(s: String): ByteArray =
    Base64.getDecoder().decode(s)

internal fun base64UrlEncode(bytes: ByteArray): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

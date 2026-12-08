package com.construct.messenger.invite

import uniffi.construct_core.inviteLinkTtlSeconds
import uniffi.construct_core.inviteQrTtlSeconds

/**
 * Invite settings this app owns. The protocol — version, clock skew, ttl floor, id formats, the
 * clamp — is the core's since 0.88 (`invite_*`).
 *
 * **Canon:** iOS `InviteConfig` in `Constants.swift` + `INVITE_LIST_REVOKE_SERVER_SPEC`.
 * v5 is the only version minted and accepted, by both clients and the server, since 2026-09-28
 * (`decisions/invite-carries-the-account-address.md`).
 */
object InviteConfig {
    /** A link's life, and the most any invite is worth (the server's maximum): the core's. */
    val TTL_SECONDS: Long get() = inviteLinkTtlSeconds().toLong()
    /** A QR's life: the core's. */
    val QR_TTL_SECONDS: Int get() = inviteQrTtlSeconds().toInt()
    const val DEFAULT_SERVER = "konstruct.cc"
    const val DEEP_LINK_SCHEME = "konstruct://add"

    /** Hosts whose `/add` is ours (iOS `applinks:` entitlement, Android App Links). */
    val LINK_HOSTS = setOf("konstruct.cc", "web.konstruct.cc")

    /**
     * The link a person copies or shares. **Canon:** iOS `ContactQRCodeView.copyLink` →
     * `generateDeepLink(useHTTPS: true)`: `https://<host>/add?invite=…`, which opens the app where
     * it is installed (Universal Links / App Links) and otherwise lands on the page at that address,
     * which hands over to `konstruct://add`. A bare `konstruct://` link is not a link in most
     * messengers — it is not tappable, and the person it is sent to cannot open it at all without
     * the app. The QR keeps carrying the payload alone.
     */
    fun shareLink(payload: String, server: String = DEFAULT_SERVER): String =
        "https://${normalizeServer(server)}/add?invite=$payload"

    /** A `konstruct://add` link, or an `https` one to `/add` on one of [LINK_HOSTS]. */
    fun isInviteLink(raw: String): Boolean {
        val value = raw.trim()
        if (value.startsWith(DEEP_LINK_SCHEME)) return true
        val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            uri.host?.lowercase() in LINK_HOSTS &&
            (uri.path == "/add" || uri.path.startsWith("/add/"))
    }

    fun normalizeServer(server: String): String {
        var value = server.trim()
        value = value.removePrefix("https://").removePrefix("http://")
        return value.trimEnd('/')
    }
}

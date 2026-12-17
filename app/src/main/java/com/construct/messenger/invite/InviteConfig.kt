package com.construct.messenger.invite

import uniffi.construct_core.inviteLinkTtlSeconds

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
    const val DEFAULT_SERVER = "konstruct.cc"
    const val DEEP_LINK_SCHEME = "konstruct://add"

    /** Hosts whose `/add` is ours (iOS `applinks:` entitlement, Android App Links). */
    val LINK_HOSTS = setOf("konstruct.cc", "web.konstruct.cc")

    /** A `konstruct://add` link, or an `https` one to `/add` on one of [LINK_HOSTS]. */
    fun isInviteLink(raw: String): Boolean {
        val value = raw.trim()
        if (value.startsWith(DEEP_LINK_SCHEME)) return true
        val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            uri.host?.lowercase() in LINK_HOSTS &&
            (uri.path == "/add" || uri.path.startsWith("/add/"))
    }
}

package com.construct.messenger.invite

import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.local.KeystoreManager
import uniffi.construct_core.Invite
import uniffi.construct_core.InviteUse
import uniffi.construct_core.inviteLink
import uniffi.construct_core.inviteText
import javax.inject.Inject
import javax.inject.Singleton

data class MintedInvite(
    val jti: String,
    val issuedAtEpochSec: Long,
    val ttlSeconds: Int,
    val payload: String,
    val deepLink: String,
)

/**
 * Asks the core for an invite (`mint_invite`, 0.101): it drafts, signs and checks it in one call,
 * and decides how long it lives and whether it names us — an HTTPS link never does, because the
 * messengers it travels through keep it in their logs (construct-docs TODO 95, 98).
 */
@Singleton
class InviteGenerator @Inject constructor(
    private val cryptoManager: CryptoManager,
    private val keystoreManager: KeystoreManager,
) {
    /** An invite for the `https://…/add` link a person shares. */
    fun mintLink(userId: String, server: String = InviteConfig.DEFAULT_SERVER): MintedInvite {
        val invite = mint(userId, server, InviteUse.Link)
        // `inviteLink` names the invite's own (normalised) server: https://<server>/add?invite=…
        return minted(invite, fromCore { inviteLink(invite) })
    }

    /**
     * An invite for a QR on screen: it carries [username], so the person who scans it sees who they
     * added (iOS does the same since `0522e471`). Its [MintedInvite.deepLink] is the `konstruct://`
     * form, which may carry it too.
     */
    fun mintQr(userId: String, username: String?, server: String = InviteConfig.DEFAULT_SERVER): MintedInvite {
        val invite = mint(userId, server, InviteUse.Qr(username))
        return minted(invite, "${InviteConfig.DEEP_LINK_SCHEME}?invite=${fromCore { inviteText(invite) }}")
    }

    /**
     * Refuses without this account's address ([InviteException.NoAccountAddress]): an invite
     * naming none would leave the redeemer writing to the server-assigned id. The UI gates on the
     * recovery phrase before it gets here.
     */
    private fun mint(userId: String, server: String, use: InviteUse): Invite {
        val address = keystoreManager.getOwnAccountAddress() ?: throw InviteException.NoAccountAddress
        return fromCore { cryptoManager.mintInvite(userId, server, address, use, System.currentTimeMillis() / 1000) }
    }

    private fun minted(invite: Invite, deepLink: String) =
        MintedInvite(invite.jti, invite.ts, invite.ttl.toInt(), fromCore { inviteText(invite) }, deepLink)
}

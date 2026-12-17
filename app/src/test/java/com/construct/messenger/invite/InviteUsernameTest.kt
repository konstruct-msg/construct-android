package com.construct.messenger.invite

import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.local.KeystoreManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import uniffi.construct_core.inviteLinkTtlSeconds
import uniffi.construct_core.inviteParse
import uniffi.construct_core.inviteQrTtlSeconds

/**
 * Which invites carry our username (construct-docs TODO 95, 98): the QR and a `konstruct://` link
 * do, so the person adding us sees who they added; an HTTPS link never does — it passes through
 * other messengers, whose previews and scanners keep it in their logs. Same rule and test as iOS
 * `InviteUsernameTests`.
 */
class InviteUsernameTest {
    private val user = "11111111-1111-4111-8111-111111111111"
    private val crypto = CryptoManager().apply { loadOrCreate(); setLocalUserId(user) }
    private val keystore = mock<KeystoreManager>().also {
        whenever(it.getOwnAccountAddress()).thenReturn(ByteArray(AccountAddress.LENGTH) { 3 })
    }
    private val generator = InviteGenerator(crypto, keystore)

    /** Mutation: mint the link with `InviteUse.Qr` — it lives five minutes, and this reddens. */
    @Test
    fun `the shared link is https, names no one and lives as long as a link`() {
        val minted = generator.mintLink(user)
        assertEquals(true, minted.deepLink.startsWith("https://konstruct.cc/add?invite="))
        assertNull(inviteParse(minted.deepLink).un)
        assertEquals(inviteLinkTtlSeconds().toInt(), minted.ttlSeconds)
    }

    @Test
    fun `the QR carries it, and so does its konstruct link`() {
        val minted = generator.mintQr(user, username = "alice")
        assertEquals("alice", inviteParse(minted.payload).un)
        assertEquals(true, minted.deepLink.startsWith(InviteConfig.DEEP_LINK_SCHEME))
        assertEquals("alice", inviteParse(minted.deepLink).un)
        assertEquals(inviteQrTtlSeconds().toInt(), minted.ttlSeconds)
    }
}

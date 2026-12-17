package com.construct.messenger.invite

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Both forms of an invite link are ours: the shared `https` one and `konstruct://`. */
class InviteLinkTest {

    @Test fun `both link forms are recognised, nothing else is`() {
        assertTrue(InviteConfig.isInviteLink("konstruct://add?invite=Q0l2"))
        assertTrue(InviteConfig.isInviteLink("https://konstruct.cc/add?invite=Q0l2"))
        assertTrue(InviteConfig.isInviteLink("https://web.konstruct.cc/add/Q0l2"))
        assertFalse(InviteConfig.isInviteLink("https://evil.example/add?invite=Q0l2"))
        assertFalse(InviteConfig.isInviteLink("http://konstruct.cc/add?invite=Q0l2"))
        assertFalse(InviteConfig.isInviteLink("https://konstruct.cc/faq"))
    }

}

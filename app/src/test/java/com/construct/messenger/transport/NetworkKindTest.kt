package com.construct.messenger.transport

import org.junit.Assert.assertEquals
import org.junit.Test

/** What a failure line says the phone was on. Mutation: drop `+vpn` or `unvalidated` — each reddens. */
class NetworkKindTest {
    @Test
    fun eachTransportHasItsOwnWord() {
        assertEquals("wifi", NetworkKind.of(wifi = true, cellular = false, ethernet = false, vpn = false, validated = true))
        assertEquals("cellular", NetworkKind.of(wifi = false, cellular = true, ethernet = false, vpn = false, validated = true))
        assertEquals("ethernet", NetworkKind.of(wifi = false, cellular = false, ethernet = true, vpn = false, validated = true))
        assertEquals("unknown", NetworkKind.of(wifi = false, cellular = false, ethernet = false, vpn = false, validated = true))
    }

    /** A VPN on top of Wi-Fi is both: the tunnel is what its bytes cross. */
    @Test
    fun aTunnelIsNamedOnTopOfTheTransport() {
        assertEquals("wifi+vpn", NetworkKind.of(wifi = true, cellular = false, ethernet = false, vpn = true, validated = true))
        assertEquals("vpn", NetworkKind.of(wifi = false, cellular = false, ethernet = false, vpn = true, validated = true))
    }

    /** A captive portal or a dead mobile link: reachable to Android, carrying nothing. */
    @Test
    fun aPathThatIsNotValidatedSaysSo() {
        assertEquals("wifi, unvalidated", NetworkKind.of(wifi = true, cellular = false, ethernet = false, vpn = false, validated = false))
        assertEquals("cellular+vpn, unvalidated", NetworkKind.of(wifi = false, cellular = true, ethernet = false, vpn = true, validated = false))
    }
}

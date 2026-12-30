package com.construct.messenger.stealth

import com.google.protobuf.ByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import shared.proto.core.v1.EnvelopeOuterClass

/**
 * What Android owes the core for TODO 108: every delegation the server serves, and a certificate
 * with its hybrid fields. The verdict itself is the core's (`certificate_verdict`); a field
 * dropped here would leave the hybrid signature unchecked forever, and nothing would say so.
 */
class ServerTrustWireTest {

    @Test
    fun `held delegations are read back, and an entry that does not decode is skipped`() {
        val kept = ServerDelegations.encode(listOf(byteArrayOf(1, 2, 3), byteArrayOf(4, 5)))
        kept.put("").put("!!")
        val decoded = ServerDelegations.decode(kept)
        assertEquals(2, decoded.size)
        assertArrayEquals(byteArrayOf(1, 2, 3), decoded[0])
        assertArrayEquals(byteArrayOf(4, 5), decoded[1])
    }

    /** Mutation: drop `serverKid` or `serverSignatureHybrid` in `toCore` — this reddens. */
    @Test
    fun `the certificate reaches the core with its hybrid signature`() {
        val proto = EnvelopeOuterClass.SenderCertificate.newBuilder()
            .setSenderUserId("u")
            .setSenderDeviceId("d")
            .setServerSignature(ByteString.copyFrom(byteArrayOf(9)))
            .setServerKid(ByteString.copyFrom(byteArrayOf(1, 2)))
            .setServerSignatureHybrid(ByteString.copyFrom(byteArrayOf(3, 4, 5)))
            .build()
        val core = proto.toCore()
        assertArrayEquals(byteArrayOf(1, 2), core.serverKid)
        assertArrayEquals(byteArrayOf(3, 4, 5), core.serverSignatureHybrid)
        assertArrayEquals(byteArrayOf(9), core.signature)
    }
}

package com.construct.messenger.util

import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.construct_core.transcriptServerKey

class ServerMessageOrderTest {
    @Test
    fun protobufSequenceKeepsItsUnsignedBitsAcrossFfi() {
        assertEquals(
            transcriptServerKey(9, ULong.MAX_VALUE, null),
            ServerMessageOrder.key(9, -1),
        )
    }
}

package com.construct.messenger.util

import org.junit.Assert.assertEquals
import org.junit.Test
import shared.proto.signaling.v1.Presence.DeliveryReceipt
import shared.proto.signaling.v1.Presence.DirectReceipt
import shared.proto.signaling.v1.Presence.ReceiptStatus

class IncomingReceiptTest {

    @Test
    fun protoBody() {
        val inner = DeliveryReceipt.newBuilder()
            .setDirect(
                DirectReceipt.newBuilder()
                    .addMessageIds("aaaa")
                    .addMessageIds("bbbb")
                    .setStatus(ReceiptStatus.RECEIPT_STATUS_DELIVERED),
            )
            .build()
            .toByteArray()
        assertEquals(listOf("aaaa", "bbbb"), IncomingReceipt.messageIds(inner))
    }

    @Test
    fun legacyJson() {
        val json = """{"type":"delivery_receipt","message_ids":["x"]}""".toByteArray()
        assertEquals(listOf("x"), IncomingReceipt.messageIds(json))
    }
}

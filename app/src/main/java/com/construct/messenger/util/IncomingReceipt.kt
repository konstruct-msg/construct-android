package com.construct.messenger.util

import org.json.JSONObject
import shared.proto.signaling.v1.Presence.DeliveryReceipt

/**
 * E2E delivery receipt payload (KNST type 14). Consumer-first: proto, then legacy JSON.
 *
 * **Canon:** `decisions/delivery-receipt-binary-payload.md`.
 */
object IncomingReceipt {
    /** The messages a receipt names; [body] comes from the core without its frame. */
    fun messageIds(body: ByteArray): List<String> {
        if (body.isEmpty()) return emptyList()
        if (body[0] == '{'.code.toByte()) return parseJson(body)
        return runCatching {
            val receipt = DeliveryReceipt.parseFrom(body)
            if (receipt.hasDirect()) receipt.direct.messageIdsList else emptyList()
        }.getOrDefault(emptyList())
    }

    private fun parseJson(payload: ByteArray): List<String> = runCatching {
        val obj = JSONObject(String(payload, Charsets.UTF_8))
        val ids = obj.optJSONArray("message_ids") ?: return emptyList()
        buildList {
            for (i in 0 until ids.length()) add(ids.getString(i))
        }
    }.getOrDefault(emptyList())
}

package me.rerere.rikkahub.web.routes

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.orbis.sentinel.SentinelIngressReceipt
import org.junit.Assert.*
import org.junit.Test

class OrbisTouchReceiptDtoTest {
    @Test fun wireReceiptExposesOnlyEventMetadataAndFirstAttemptReason() {
        val receipt = SentinelIngressReceipt("touch", "event", "private-payload-hash", 1000, 2000,
            status = "no_rules", reason = "event_before_rule_activation")
        val encoded = Json.encodeToString(receipt.touchDto(true))
        val value = Json.parseToJsonElement(encoded).jsonObject
        assertEquals(setOf("event_id", "state", "delivered", "duplicate", "occurred_at", "received_at", "reason"), value.keys)
        assertEquals("1000", value["occurred_at"]!!.jsonPrimitive.content)
        assertEquals("2000", value["received_at"]!!.jsonPrimitive.content)
        assertEquals("event_before_rule_activation", value["reason"]!!.jsonPrimitive.content)
        assertFalse(encoded.contains("private-payload-hash"))
        assertFalse(encoded.contains("conversation"))
    }

    @Test fun legacyReceiptKeepsOldStateWithoutInventingReason() {
        val dto = SentinelIngressReceipt("touch", "old", "hash", 1000, 2000, status = "no_rules").touchDto(false)
        assertEquals("no_rules", dto.state)
        assertNull(dto.reason)
        assertFalse(dto.duplicate)
    }
}

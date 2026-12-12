package me.rerere.rikkahub.ui.components.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class McpElicitationDialogStateTest {
    @Test
    fun sameRequestRestoresOnlyItsSavedValues() {
        val saved = """{"promptId":"request-a","values":{"approved":true,"text":"draft","choice":"x"}}"""
        assertEquals(
            Json.parseToJsonElement("""{"approved":true,"text":"draft","choice":"x"}""").jsonObject,
            decodeMcpElicitationInputs("request-a", saved),
        )
    }

    @Test
    fun newRequestNeverInheritsPreviousApprovalOrUnboundDraft() {
        val oldDraft = """{"promptId":"request-a","values":{"approved":true,"text":"old"}}"""
        assertNull(decodeMcpElicitationInputs("request-b", oldDraft))
        assertNull(decodeMcpElicitationInputs("request-b", """{"approved":true}"""))
        assertNull(decodeMcpElicitationInputs("request-b", "invalid saved state"))
        assertNull(decodeMcpElicitationInputs("request-b", """{"promptId":"request-b","values":null}"""))
    }
}

package me.rerere.rikkahub.data.orbis.external

import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ExternalAssistantIdentityTest {
    private fun request(text: String) = ExternalAssistantAppendRequest(
        callerIdentity = "synthetic-authenticated-caller", conversationId = Uuid.random(),
        source = "synthetic-vps", requestId = "stable-request", text = text)

    @Test fun retryFingerprintPreservesWhitespaceNewlinesAndUnicodeInsteadOfNormalizingText() {
        val original = request("  已生成\r\ncafé  ")
        assertEquals("  已生成\r\ncafé  ", original.text)
        assertEquals(original.textSha256, original.copy().textSha256)
        listOf("已生成\r\ncafé", "  已生成\ncafé  ", "  已生成\r\ncafe\u0301  ").forEach { changed ->
            assertNotEquals(original.textSha256, original.copy(text = changed).textSha256)
        }
    }

    @Test fun blankInputsFailBeforeARequestIdentityCanBeCommitted() {
        val valid = request("literal text")
        val cases = listOf<Pair<String, () -> Unit>>(
            "external_assistant_text_required" to { request(" \r\n\t") },
            "external_assistant_identity_required" to { valid.copy(source = " ") },
            "external_assistant_identity_required" to { valid.copy(requestId = " ") },
            "external_assistant_identity_required" to { valid.copy(callerIdentity = " ") },
        )
        cases.forEach { (code, create) ->
            val failure = runCatching(create).exceptionOrNull()
            assertTrue(failure is ExternalAssistantAppendException)
            assertEquals(code, (failure as ExternalAssistantAppendException).code)
        }
    }
}

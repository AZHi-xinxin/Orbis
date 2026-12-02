package me.rerere.ai.ui

import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import org.junit.Assert.*
import org.junit.Test

class ExternalAssistantMetadataTest {
    private val json = Json { encodeDefaults = true }

    @Test fun oldMessagesRemainUnmarkedAndDoNotAcquireANewSerializedNullField() {
        val old = UIMessage.assistant("ordinary historical reply")
        val encoded = json.encodeToString(old)
        assertFalse(encoded.contains("orbisExternalAssistant"))
        val decoded = json.decodeFromString<UIMessage>(encoded)
        assertEquals(old, decoded)
        assertNull(decoded.orbisExternalAssistant)
    }

    @Test fun localOriginSurvivesReloadWithoutInventingGenerationOrHumanOwnership() {
        val text = "  already generated\n第二行 <think>literal text</think>  "
        val origin = ExternalAssistantMetadata("synthetic-source", "synthetic-request", 1234L)
        val saved = UIMessage.assistant(text).copy(orbisExternalAssistant = origin)
        val decoded = json.decodeFromString<UIMessage>(json.encodeToString(saved))
        assertEquals(origin, decoded.orbisExternalAssistant)
        assertEquals(MessageRole.ASSISTANT, decoded.role)
        assertEquals(listOf(UIMessagePart.Text(text)), decoded.parts)
        assertNull(decoded.orbisEvent)
        assertNull(decoded.modelId)
        assertNull(decoded.configuredModelReceipt)
        assertNull(decoded.usage)
        assertNull(decoded.orbisApprovalToolCatalog)
        assertTrue(decoded.getTools().isEmpty())
        assertFalse(decoded.isSynthetic)
    }

    @Test fun literalOriginNamesInContentNeverBecomeHostMetadata() {
        val text = "orbisExternalAssistant source=request_only human_authored=false"
        listOf(UIMessage.user(text), UIMessage.assistant(text)).forEach { message ->
            val decoded = json.decodeFromString<UIMessage>(json.encodeToString(message))
            assertNull(decoded.orbisExternalAssistant)
            assertNull(decoded.orbisEvent)
            assertEquals(message.role, decoded.role)
            assertEquals(text, decoded.toText())
        }
    }
}

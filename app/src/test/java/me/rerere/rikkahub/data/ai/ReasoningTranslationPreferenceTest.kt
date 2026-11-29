package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.DisplaySetting
import org.junit.Assert.*
import org.junit.Test

class ReasoningTranslationPreferenceTest {
    @Test fun `older preferences preserve automatic translation without a new toggle field`() {
        val restored = Json.decodeFromString<DisplaySetting>(
            """{"autoTranslateReasoning":true,"reasoningTranslationLanguage":"ja"}""")
        assertTrue(restored.reasoningTranslationEnabled)
        assertTrue(restored.autoTranslateReasoning)
        assertEquals("ja", restored.reasoningTranslationLanguage)
    }

    @Test fun `disabled preference survives persistence without deleting language or auto choice`() {
        val settings = DisplaySetting(reasoningTranslationEnabled = false,
            autoTranslateReasoning = true, reasoningTranslationLanguage = "en")
        val restored = Json.decodeFromString<DisplaySetting>(Json.encodeToString(settings))
        assertEquals(settings, restored)
        assertFalse(restored.reasoningTranslationEnabled)
    }
}

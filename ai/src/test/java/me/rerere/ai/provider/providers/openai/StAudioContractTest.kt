package me.rerere.ai.provider.providers.openai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StAudioContractTest {

    @Test
    fun `parses tri-state st_audio enabled flags strictly while ignoring missing or non-boolean entries`() {
        val body = """
            {
              "object": "list",
              "data": [
                {
                  "id": "gemini-3.8-flash",
                  "st_audio": { "enabled": true }
                },
                {
                  "id": "relay-gemini-3.8-flash",
                  "st_audio": { "enabled": false }
                },
                {
                  "id": "legacy-model-no-field"
                },
                {
                  "id": "malformed-string-enabled",
                  "st_audio": { "enabled": "false" }
                },
                {
                  "id": "malformed-number-enabled",
                  "st_audio": { "enabled": 0 }
                },
                {
                  "id": "malformed-non-object",
                  "st_audio": true
                }
              ]
            }
        """.trimIndent()

        val parsed = parseStAudioEnabledFromModelsJson(body)

        assertEquals(2, parsed.size)
        assertTrue(parsed["gemini-3.8-flash"] == true)
        assertFalse(parsed["relay-gemini-3.8-flash"] == true)
        assertEquals(false, parsed["relay-gemini-3.8-flash"])
        assertNull(parsed["legacy-model-no-field"])
        assertNull(parsed["malformed-string-enabled"])
        assertNull(parsed["malformed-number-enabled"])
        assertNull(parsed["malformed-non-object"])
    }

    @Test
    fun `returns empty map on invalid json or missing data array`() {
        assertTrue(parseStAudioEnabledFromModelsJson("not-json").isEmpty())
        assertTrue(parseStAudioEnabledFromModelsJson("""{"object":"list"}""").isEmpty())
        assertTrue(parseStAudioEnabledFromModelsJson("").isEmpty())
    }
}

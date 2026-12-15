package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

private val stAudioDirectoryJson = Json { ignoreUnknownKeys = true }

/**
 * Parses authenticated `GET /v1/models` JSON and extracts exact model ID -> `st_audio.enabled`
 * tri-state declarations:
 * - `true`: ST explicitly permits forwarding `input_audio` on this route.
 * - `false`: ST explicitly disables `input_audio` on this route (client should fall back to
 *   existing audio analysis or transcript settings instead of sending raw `input_audio`).
 * - absent (`null` when looked up): field missing, malformed, non-boolean, or non-ST/legacy
 *   server; callers preserve legacy behavior without guessing.
 */
fun parseStAudioEnabledFromModelsJson(body: String): Map<String, Boolean> {
    val root = runCatching { stAudioDirectoryJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        ?: return emptyMap()
    val data = root["data"] as? JsonArray ?: return emptyMap()
    val result = linkedMapOf<String, Boolean>()
    for (element in data) {
        val entry = element as? JsonObject ?: continue
        val id = (entry["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            ?.takeIf { it.isNotEmpty() } ?: continue
        val rawAudio = entry["st_audio"] as? JsonObject ?: continue
        val enabled = (rawAudio["enabled"] as? JsonPrimitive)
            ?.takeUnless { it.isString }
            ?.booleanOrNull
            ?: continue
        result[id] = enabled
    }
    return result
}

package me.rerere.ai.util

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Recursively sorts JSON object keys in tool schemas so MCP reconnects or map iteration order
 * never permute the wire `tools` prefix and bust cross-turn prompt caches.
 */
internal fun stableSchemaObjects(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.toSortedMap().mapValues { stableSchemaObjects(it.value) })
    is JsonArray -> JsonArray(value.map(::stableSchemaObjects))
    else -> value
}

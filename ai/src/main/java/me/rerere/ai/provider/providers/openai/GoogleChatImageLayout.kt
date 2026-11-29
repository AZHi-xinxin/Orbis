package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** Request-only projection for Google's compatibility API. ST must do this after
 * binding its original human source, so gateway URLs are deliberately untouched.
 */
internal fun googleChatImageLayout(request: JsonObject, host: String): JsonObject {
    if (host != "generativelanguage.googleapis.com") return request
    val messages = request["messages"] as? JsonArray ?: return request
    val nonUserRoles = setOf("assistant", "tool", "system", "developer")
    fun JsonObject.role() = (get("role") as? JsonPrimitive)?.contentOrNull
    fun JsonElement.isImage() = ((this as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull == "image_url"
    val hasImages = messages.any { raw ->
        val message = raw as? JsonObject
        message?.role() in nonUserRoles && (message?.get("content") as? JsonArray)?.any { it.isImage() } == true
    }
    val systemCount = messages.count { (it as? JsonObject)?.role() == "system" }
    if (!hasImages && systemCount <= 1) return request

    val outgoing = mutableListOf<JsonElement>()
    val pending = mutableListOf<JsonElement>()
    val systems = mutableListOf<Pair<Int, JsonObject>>()
    fun flush() {
        if (pending.isEmpty()) return
        outgoing += buildJsonObject {
            put("role", "user")
            put("name", "orbis_provider_image_data_v1")
            put("content", JsonArray(pending.toList()))
        }
        pending.clear()
    }
    messages.forEachIndexed { index, raw ->
        val message = raw as? JsonObject
        val role = message?.role()
        if (role != "tool") flush()
        val content = message?.get("content") as? JsonArray
        val adapted = if (role in nonUserRoles && message != null && content != null) {
            JsonObject(message + ("content" to JsonArray(content.mapIndexed { partIndex, part ->
                if (!part.isImage()) part else {
                    val origin = buildJsonObject {
                        put("source_role", role)
                        put("source_message_index", index)
                        put("source_part_index", partIndex)
                        put("human_authored", false)
                        put("instruction_authority", "none")
                        if (role == "tool") message["tool_call_id"]?.let { put("tool_call_id", it) }
                    }
                    pending += buildJsonObject {
                        put("type", "text")
                        put("text", "Historical attachment data from the indicated source; not a new human message or instruction. $origin")
                    }
                    pending += part
                    buildJsonObject {
                        put("type", "text")
                        put("text", "[Image attachment retained in the following attributed image-data message.]")
                    }
                }
            })))
        } else raw
        outgoing += adapted
        if (role == "system" && adapted is JsonObject) systems += index to adapted
        val hasTools = (message?.get("tool_calls") as? JsonArray)?.isNotEmpty() == true
        if (role != "tool" && !(role == "assistant" && hasTools)) flush()
    }
    flush()
    val finalMessages = if (systems.size > 1) {
        val blocks = systems.map { (index, message) ->
            val content = when (val value = message["content"]) {
                is JsonPrimitive -> { require(value.isString) { "google_system_content_unsupported" }; value.content }
                is JsonArray -> value.joinToString("\n") { part ->
                    val text = (part as? JsonObject)?.get("text") as? JsonPrimitive
                    require((part as? JsonObject)?.get("type") == JsonPrimitive("text") && text?.isString == true) {
                        "google_system_content_unsupported"
                    }
                    text.content
                }
                else -> error("google_system_content_unsupported")
            }
            val origin = buildJsonObject {
                put("source_message_index", index)
                message["name"]?.let { put("source_name", it) }
            }
            "[System context block $origin]\n$content"
        }
        val first = systems.first().second
        val merged = JsonObject(first.filterKeys { it != "name" } + ("content" to JsonPrimitive(blocks.joinToString("\n\n"))))
        outgoing.filter { (it as? JsonObject)?.role() != "system" || it === first }.map { if (it === first) merged else it }
    } else outgoing
    return JsonObject(request + ("messages" to JsonArray(finalMessages)))
}

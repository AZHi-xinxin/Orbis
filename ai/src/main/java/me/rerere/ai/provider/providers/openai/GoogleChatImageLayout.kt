package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Request-only projection for OpenAI Chat Completions tool image results.
 * Non-ST gateways/relays (including OpenAI-compatible Claude relays) often drop or ignore
 * `image_url` parts inside `role="tool"`, while preserving `image_url` on `role="user"`.
 * Move tool `image_url` parts into a trailing attributed `role="user"` carrier right after
 * any contiguous tool batch. ST gateways MUST stay untouched so ST can bind human source and
 * validate tool continuations before upstream translation.
 */
internal fun chatCompletionsToolImageLayout(request: JsonObject, isStGateway: Boolean): JsonObject {
    if (isStGateway) return request
    val messages = request["messages"] as? JsonArray ?: return request
    fun JsonObject.role() = (get("role") as? JsonPrimitive)?.contentOrNull
    fun JsonElement.isImage() = ((this as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull == "image_url"
    val hasToolImages = messages.any { raw ->
        val message = raw as? JsonObject
        message?.role() == "tool" && (message["content"] as? JsonArray)?.any { it.isImage() } == true
    }
    if (!hasToolImages) return request

    val outgoing = mutableListOf<JsonElement>()
    val pending = mutableListOf<JsonElement>()
    fun flush() {
        if (pending.isEmpty()) return
        outgoing += buildJsonObject {
            put("role", "user")
            put("name", "orbis_provider_image_data_v1")
            put("content", JsonArray(pending.toList()))
        }
        pending.clear()
    }
    fun collapseToolContentIfPlainText(parts: List<JsonElement>): JsonElement {
        val texts = parts.map { part ->
            val obj = part as? JsonObject ?: return JsonArray(parts)
            if (obj.keys != setOf("type", "text")) return JsonArray(parts)
            if ((obj["type"] as? JsonPrimitive)?.contentOrNull != "text") return JsonArray(parts)
            val text = obj["text"] as? JsonPrimitive ?: return JsonArray(parts)
            if (!text.isString) return JsonArray(parts)
            text.content
        }
        return JsonPrimitive(texts.joinToString("\n"))
    }

    messages.forEachIndexed { index, raw ->
        val message = raw as? JsonObject
        val role = message?.role()
        if (role != "tool") flush()
        val content = message?.get("content") as? JsonArray
        val adapted = if (role == "tool" && content != null && content.any { it.isImage() }) {
            val rewrittenParts = content.mapIndexed { partIndex, part ->
                if (!part.isImage()) part else {
                    val origin = buildJsonObject {
                        put("source_role", "tool")
                        put("source_message_index", index)
                        put("source_part_index", partIndex)
                        put("human_authored", false)
                        message["tool_call_id"]?.let { put("tool_call_id", it) }
                        message["name"]?.let { put("tool_name", it) }
                    }
                    pending += buildJsonObject {
                        put("type", "text")
                        put("text", "工具图片，来源：$origin")
                    }
                    pending += part
                    buildJsonObject {
                        put("type", "text")
                        put("text", "[图片保留在后续带来源的图片消息中。]")
                    }
                }
            }
            JsonObject(message + ("content" to collapseToolContentIfPlainText(rewrittenParts)))
        } else raw
        outgoing += adapted
    }
    flush()
    return JsonObject(request + ("messages" to JsonArray(outgoing)))
}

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
                        put("text", "历史附件，来源：$origin")
                    }
                    pending += part
                    buildJsonObject {
                        put("type", "text")
                        put("text", "[图片保留在后续带来源的图片消息中。]")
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
            "[系统上下文 $origin]\n$content"
        }
        val first = systems.first().second
        val merged = JsonObject(first.filterKeys { it != "name" } + ("content" to JsonPrimitive(blocks.joinToString("\n\n"))))
        outgoing.filter { (it as? JsonObject)?.role() != "system" || it === first }.map { if (it === first) merged else it }
    } else outgoing
    return JsonObject(request + ("messages" to JsonArray(finalMessages)))
}

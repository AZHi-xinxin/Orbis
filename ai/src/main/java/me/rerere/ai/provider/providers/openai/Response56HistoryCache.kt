package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.OpenAiPromptCacheTtl
import okhttp3.HttpUrl

/**
 * Opt-in, stateless GPT-5.6 prompt-cache projection for official OpenAI API-key routes:
 * 1. [project]: places up to 3 explicit `prompt_cache_breakpoint` markers on completed historical
 *    human plain-text `input` items for `/v1/responses` (never mutates instructions, current turn,
 *    synthetic worldbooks, assistant/tool/reasoning items, or caller-supplied cache policies).
 * 2. [applyCacheTtlOption]: attaches request-level `prompt_cache_options: {"ttl": "12h"}` ONLY
 *    when explicitly selected on official `api.openai.com` GPT-5.6 streaming routes without
 *    overriding caller-supplied cache options. Default `30m` leaves the request untouched.
 */
internal object Response56HistoryCache {
    private const val marker = "prompt_cache_breakpoint"
    private val optOut = setOf(
        "prompt_cache_options", "prompt_cache_retention", "prompt_cache_key",
        marker, "conversation", "previous_response_id", "prompt", "truncation",
    )
    private val ttlOptOut = setOf("prompt_cache_options", "prompt_cache_retention")
    private val owned = setOf("input", "instructions", "model", "store", "stream")
    private val role = JsonPrimitive("user")
    private val textType = JsonPrimitive("input_text")
    private val messageKeys = setOf("role", "content")
    private val textKeys = setOf("type", "text")
    private val point = buildJsonObject { put("mode", "explicit") }

    // Do not include the request body in generated toString()/diagnostics.
    class Projection(val body: JsonObject, val indices: List<Int>)

    fun isOfficialOpenAiResponsesEndpoint(endpoint: HttpUrl): Boolean =
        endpoint.scheme.equals("https", ignoreCase = true) &&
            endpoint.host.equals("api.openai.com", ignoreCase = true) &&
            endpoint.port == 443 &&
            endpoint.encodedPath == "/v1/responses" &&
            endpoint.username.isEmpty() &&
            endpoint.password.isEmpty() &&
            endpoint.query == null &&
            endpoint.fragment == null

    fun isOfficialOpenAiChatCompletionsEndpointStrict(endpoint: HttpUrl): Boolean =
        endpoint.scheme.equals("https", ignoreCase = true) &&
            endpoint.host.equals("api.openai.com", ignoreCase = true) &&
            endpoint.port == 443 &&
            endpoint.encodedPath == "/v1/chat/completions" &&
            endpoint.username.isEmpty() &&
            endpoint.password.isEmpty() &&
            endpoint.query == null &&
            endpoint.fragment == null

    fun applyCacheTtlOption(
        body: JsonObject,
        endpoint: HttpUrl,
        ttl: OpenAiPromptCacheTtl,
        isPlan: Boolean,
        customKeys: Collection<String>,
    ): JsonObject {
        val apiTtl = ttl.apiValue ?: return body
        if (isPlan) return body
        if (!isOfficialOpenAiResponsesEndpoint(endpoint) &&
            !isOfficialOpenAiChatCompletionsEndpointStrict(endpoint)
        ) return body
        val model = (body["model"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (!OpenAiExplicitPrefixCache.isSupportedExplicitBreakpointModel(model)) return body
        if (body["stream"] != JsonPrimitive(true) || body["store"] == JsonPrimitive(true)) return body
        if (body.keys.any { it in ttlOptOut } || customKeys.any { it in ttlOptOut }) return body
        return JsonObject(
            body + ("prompt_cache_options" to buildJsonObject { put("ttl", apiTtl) })
        )
    }

    fun project(
        body: JsonObject,
        endpoint: HttpUrl,
        enabled: Boolean,
        isPlan: Boolean,
        conversationId: String?,
        customKeys: Collection<String>,
        historyFlags: List<Boolean>,
    ): Projection? {
        if (!enabled || isPlan || conversationId.isNullOrBlank()) return null
        if (!isOfficialOpenAiResponsesEndpoint(endpoint)) return null
        val model = (body["model"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (!OpenAiExplicitPrefixCache.isSupportedExplicitBreakpointModel(model)) return null
        if (body["stream"] != JsonPrimitive(true) || body["store"] != JsonPrimitive(false)) return null
        if (body.keys.any { it in optOut } || customKeys.any { it in owned || it in optOut }) return null

        val input = body["input"] as? JsonArray ?: return null
        // Reject foreign markers even in nested messages, without inspecting text.
        if (input.any { it !is JsonObject } || hasMarker(body)) return null
        // A synthetic user block can be a moving lorebook, even when followed by
        // a real user. Never infer authorship from role or matching text.
        val users = input.indices.filter { input[it].jsonObject["role"] == role }
        if (users.size != historyFlags.size || users.size < 2 || historyFlags.last()) return null
        val candidates = mutableListOf<Int>()
        val projected = input.toMutableList()
        for ((ordinal, i) in users.withIndex()) {
            if (!historyFlags[ordinal]) continue
            val item = input[i].jsonObject
            if (item.keys != messageKeys) continue
            val parts = plainTextParts(item["content"]) ?: continue
            // Keep all eligible historical messages in the same block form
            // when an old breakpoint slides off. Never split or trim text.
            projected[i] = JsonObject(item + ("content" to parts))
            candidates.add(i)
        }
        if (candidates.isEmpty()) return null
        // Three explicit writes plus the default implicit write. Preserve the
        // first stable user boundary and overlap the two most recent ones.
        val indices = (listOf(candidates.first()) + candidates.takeLast(2)).distinct()
        for (i in indices) {
            val item = projected[i].jsonObject
            val parts = item.getValue("content").jsonArray.toMutableList()
            parts[parts.lastIndex] = JsonObject(parts.last().jsonObject + (marker to point))
            projected[i] = JsonObject(item + ("content" to JsonArray(parts)))
        }
        return Projection(JsonObject(body + ("input" to JsonArray(projected))), indices)
    }

    private fun plainTextParts(content: JsonElement?): JsonArray? {
        if (content is JsonPrimitive && content.isString && content.content.isNotBlank()) {
            return buildJsonArray {
                add(buildJsonObject { put("type", textType); put("text", content) })
            }
        }
        val blocks = content as? JsonArray ?: return null
        if (blocks.isEmpty() || blocks.any {
                it !is JsonObject || it.keys != textKeys || it["type"] != textType ||
                    (it["text"] as? JsonPrimitive)?.let { s -> s.isString && s.content.isNotBlank() } != true
            }) return null
        return blocks
    }

    private fun hasMarker(root: JsonElement): Boolean {
        val stack = ArrayDeque<JsonElement>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            when (val node = stack.removeLast()) {
                is JsonObject -> {
                    if (marker in node) return true
                    node.values.forEach { if (it !is JsonPrimitive) stack.addLast(it) }
                }
                is JsonArray -> node.forEach { if (it !is JsonPrimitive) stack.addLast(it) }
                is JsonPrimitive -> Unit
            }
        }
        return false
    }
}

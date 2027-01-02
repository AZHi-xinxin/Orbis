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
 *    When [OpenAiPromptCacheTtl.HYBRID_12H_30M] is selected:
 *    - On historical turns, ONLY the first explicit breakpoint carries `"ttl": "12h"` while later
 *      explicit breakpoints and the implicit tail stay on default `30m` (no top-level
 *      `prompt_cache_options` is added).
 *    - On a cold-start first turn (`stepIndex == 0`, single non-synthetic plain-text user message),
 *      strictly validates the contiguous leading replayable prefix and places `"ttl": "12h"` on
 *      its final replayable text block so trailing transient recall/memory stays on default `30m`.
 *      Any ambiguous/leading-dynamic/non-text/tool-continuation input conservatively falls back to `30m`.
 * 2. [applyCacheTtlOption]: attaches request-level `prompt_cache_options: {"ttl": "12h"}` ONLY
 *    when [OpenAiPromptCacheTtl.TWELVE_HOURS] is selected on official `api.openai.com` GPT-5.6
 *    streaming routes without overriding caller-supplied cache options. Default `30m` and
 *    `HYBRID_12H_30M` leave request-level options untouched.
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
    private val point12h = buildJsonObject { put("mode", "explicit"); put("ttl", "12h") }

    // Do not include the request body in generated toString()/diagnostics.
    class Projection(val body: JsonObject, val indices: List<Int>)

    /**
     * Source-derived replayable prefix metadata for a cold-start first turn, captured BEFORE wire
     * conversion drops per-part metadata. Text is never included in [toString].
     */
    class ColdStartPrefixMeta(
        val blockTexts: List<String>,
        val splitBlockIndex: Int,
    ) {
        override fun toString(): String =
            "ColdStartPrefixMeta(blocks=${blockTexts.size}, split=$splitBlockIndex)"
    }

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
        ttl: OpenAiPromptCacheTtl = OpenAiPromptCacheTtl.DEFAULT_30M,
        stepIndex: Int? = null,
        coldStartPrefix: ColdStartPrefixMeta? = null,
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
        if (users.size != historyFlags.size) return null

        val isHybrid = ttl == OpenAiPromptCacheTtl.HYBRID_12H_30M
        if (users.size >= 2 && !historyFlags.last()) {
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
            if (candidates.isNotEmpty()) {
                // Three explicit writes plus the default implicit write. Preserve the
                // first stable user boundary and overlap the two most recent ones.
                val indices = (listOf(candidates.first()) + candidates.takeLast(2)).distinct()
                for ((pos, i) in indices.withIndex()) {
                    val item = projected[i].jsonObject
                    val parts = item.getValue("content").jsonArray.toMutableList()
                    val breakpoint = if (isHybrid && pos == 0) point12h else point
                    parts[parts.lastIndex] = JsonObject(parts.last().jsonObject + (marker to breakpoint))
                    projected[i] = JsonObject(item + ("content" to JsonArray(parts)))
                }
                return Projection(JsonObject(body + ("input" to JsonArray(projected))), indices)
            }
        }

        // Cold-start first-turn safe split (strictly opt-in under HYBRID_12H_30M):
        // Marks ONLY the last contiguous replayable plain-text block of a sole real user turn at
        // step 0 with 12h, leaving any trailing request-only recall/memory blocks on default 30m.
        if (isHybrid && (stepIndex ?: 0) == 0 && coldStartPrefix != null &&
            input.size == 1 && users == listOf(0) && historyFlags == listOf(false)
        ) {
            val item = input[0].jsonObject
            if (item.keys != messageKeys) return null
            val parts = plainTextParts(item["content"]) ?: return null
            if (parts.size != coldStartPrefix.blockTexts.size ||
                coldStartPrefix.splitBlockIndex !in parts.indices
            ) return null
            for (k in parts.indices) {
                val wireText = (parts[k].jsonObject["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (wireText != coldStartPrefix.blockTexts[k]) return null
            }
            val updatedParts = parts.toMutableList()
            val idx = coldStartPrefix.splitBlockIndex
            updatedParts[idx] = JsonObject(updatedParts[idx].jsonObject + (marker to point12h))
            val updatedItem = JsonObject(item + ("content" to JsonArray(updatedParts)))
            return Projection(JsonObject(body + ("input" to JsonArray(listOf(updatedItem)))), listOf(0))
        }

        return null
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

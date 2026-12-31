package me.rerere.ai.provider.providers.openai

import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isHostContextNotice

/** Opt-in plan transport projection only. No saved message is mutated. */
internal object Plan62 {
    // Keep Plan62 preference keys and the original per-window salt stable across upgrades.
    private val prefixModels = setOf("gpt-6.2-sol", "gpt-6.2-astra", "gpt-6.3-astra")
    private val models = prefixModels + setOf(
        "gpt-6-sol", "gpt-6-luna", "gpt-6-astra", "gpt-6.1-sol", "gpt-6.1-terra",
    )
    fun supportsPrefix(body: JsonObject) = (body["model"] as? JsonPrimitive)?.contentOrNull in prefixModels
    fun supported(body: JsonObject) = (body["model"] as? JsonPrimitive)?.contentOrNull in models

    // No chat text, credentials, display names, user-provided header values or per-call IDs.
    // The plan sender is bound to the official Responses endpoint. Other transports are unchanged.
    fun sessionId(body: JsonObject, provider: ProviderSetting.OpenAI, params: TextGenerationParams): String? {
        if (!provider.plan62Session || !supported(body) || params.orbisWakeSource != "human" ||
            body["model"] != JsonPrimitive(params.model.modelId) || body["store"] != JsonPrimitive(false) ||
            body["stream"] != JsonPrimitive(true)) return null
        val account = provider.chatGptAccountId?.takeIf { it.isNotBlank() } ?: return null
        val window = params.orbisConversationId?.takeIf { it.isNotBlank() } ?: return null
        val scope = listOf("orbis:siwc:62:v1", account, provider.id.toString(), window, params.model.modelId)
        val bytes = scope.joinToString("") { it.length.toString() + ":" + it }.toByteArray(Charsets.UTF_8)
        // Name-derived, application-specific UUIDv8 with the RFC 9562 variant.
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
        hash[6] = ((hash[6].toInt() and 15) or 128).toByte()
        hash[8] = ((hash[8].toInt() and 63) or 128).toByte()
        val id = java.nio.ByteBuffer.wrap(hash)
        return java.util.UUID(id.long, id.long).toString()
    }

    // Pinned notes are request-only historical data. Keep them with their original
    // instructions carrier. Never forward their text as part of the new developer item.
    private fun isPin(p: UIMessagePart): Boolean {
        if (p !is UIMessagePart.Text || p.text.isBlank()) return false
        val tag = p.metadata ?: return false
        return tag["source"] == JsonPrimitive("orbis_local_memory") &&
            tag["orbis_local_memory_projection"] == JsonPrimitive(true) &&
            tag["memory_layer"] == JsonPrimitive("pinned") &&
            tag["human_authored"] == JsonPrimitive(false) &&
            tag["instruction_authority"] == JsonPrimitive("none") &&
            tag["request_only"] == JsonPrimitive(true) && tag["orbis_compaction_reminder"] == null
    }

    fun project(body: JsonObject, provider: ProviderSetting.OpenAI, messages: List<UIMessage>,
                params: TextGenerationParams): JsonObject {
        if (!provider.plan62Prefix || provider.chatGptAccountId.isNullOrBlank() ||
            params.orbisWakeSource != "human" || params.orbisConversationId.isNullOrBlank() ||
            !supportsPrefix(body) || body["model"] != JsonPrimitive(params.model.modelId) ||
            body["store"] != JsonPrimitive(false) || body["stream"] != JsonPrimitive(true)) return body
        if (body.keys.any { it in setOf("previous_response_id","conversation","prompt","prompt_cache_options",
                "prompt_cache_retention","prompt_cache_breakpoint") }) return body
        val input = body["input"] as? JsonArray ?: return body
        if (input.isEmpty() || input.any { it !is JsonObject || it["role"] == JsonPrimitive("developer") ||
            it["role"] == JsonPrimitive("system") } || input.none { (it as? JsonObject)?.get("role") == JsonPrimitive("user") }) return body

        // Only split at boundaries of trusted, typed host notices. Never split user text by tags.
        val systems = messages.filter { it.role == MessageRole.SYSTEM }
        val main = systems.singleOrNull { !it.isHostContextNotice() } ?: return body
        val pin = main.parts.lastOrNull()?.takeIf { main.isSynthetic && isPin(it) } as? UIMessagePart.Text
        val stable = if (pin == null) main.parts else main.parts.dropLast(1)
        if (stable.isEmpty() || stable.any { p ->
                p !is UIMessagePart.Text || p.metadata?.get("human_authored") == JsonPrimitive(true) ||
                    p.metadata?.get("request_only") == JsonPrimitive(true) ||
                    p.metadata?.get("orbis_compaction_reminder") != null ||
                    (p.metadata?.get("source") != null &&
                        p.metadata?.get("source") != JsonPrimitive("orbis_prompt_injection"))
            }) return body
        val fixed = stable.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        if (fixed.isBlank()) return body
        val notices = listOfNotNull(pin?.text) + systems.filter { it.isHostContextNotice() }
            .flatMap { it.parts.filterIsInstance<UIMessagePart.Text>() }.map { it.text }
        if (notices.any { it.isBlank() }) return body
        val original = (listOf(fixed) + notices).joinToString("\n")
        if (body["instructions"] != JsonPrimitive(original)) return body
        val first = buildJsonObject {
            put("role","developer")
            putJsonArray("content") { add(buildJsonObject { put("type","input_text"); put("text",fixed) }) }
        }
        return buildJsonObject {
            body.forEach { (key, value) ->
                when (key) {
                    "instructions" -> if (notices.isNotEmpty()) put(key,notices.joinToString("\n"))
                    "input" -> put(key,JsonArray(listOf(first)+input))
                    else -> put(key,value)
                }
            }
        }
    }

    /** Reconstruct only local origin labels. Caller has verified that this is our own projection. */
    fun hints(messages: List<UIMessage>, input: JsonArray, hasNotice: Boolean): Map<Int,List<String>> {
        val main = messages.single { it.role == MessageRole.SYSTEM && !it.isHostContextNotice() }
        val pinned = main.parts.lastOrNull()?.let(::isPin) == true
        val core = if (pinned) main.copy(parts = main.parts.dropLast(1)) else main
        val text = core.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        val indexed = prefixResponsesSourceHints(messages.filterNot { it.isHostContextNotice() }.map { if (it === main) core else it },
            text, JsonArray(input.drop(1)))
        if (!hasNotice) return indexed
        val top = buildList {
            if (pinned) add("local_memory")
            if (messages.any { it.isHostContextNotice() } || !pinned) add("host_notice")
        }
        return indexed.mapKeys { it.key + 1 } + (0 to top)
    }
}

/** Optional local counts only. input is tracked independently of top-level instructions. */
@Serializable
data class Plan62WireCounts(
    val frontDeveloper: Boolean,
    val topTextBytes: Int,
    val topSame: Boolean?,
    val inputItems: Int,
    val commonInputItems: Int?,
    val commonInputBytes: Int?,
    val firstInputSame: Boolean?,
    val sessionHeader: Boolean = false,
    val prefixRequested: Boolean = false,
    val nonNoticeSystems: Int = 0,
    val lowEffort: Boolean? = null,
    val astraVersion: Int? = null,
    val returnedKeyPresent: Boolean? = null,
    val returnedKeyMatchesSession: Boolean? = null,
)

internal class Plan62WireProbe {
    private data class Item(val bytes: Int, val tag: List<Byte>)
    private data class Prev(val top: Item?, val items: List<Item>)
    private val slots = linkedMapOf<String, Prev>()

    @Synchronized fun observe(key: String, body: JsonObject, front: Boolean): Plan62WireCounts {
        val digest = MessageDigest.getInstance("SHA-256")
        fun stamp(text: String): Item {
            val bytes = text.toByteArray(Charsets.UTF_8)
            return Item(bytes.size, digest.digest(bytes).toList())
        }
        val top = (body["instructions"] as? JsonPrimitive)?.contentOrNull?.let { stamp(it) }
        val items = body.getValue("input").jsonArray.map { stamp(it.toString()) }
        val old = slots.remove(key)
        slots[key] = Prev(top, items)
        while (slots.size > 12) slots.remove(slots.keys.first())
        var n = 0
        var bytes = 0
        if (old != null) while (n < minOf(old.items.size, items.size) && old.items[n] == items[n]) {
            bytes += items[n].bytes
            n++
        }
        return Plan62WireCounts(front, top?.bytes ?: 0, old?.let { it.top == top }, items.size,
            old?.let { n }, old?.let { bytes }, old?.let { it.items.firstOrNull() == items.firstOrNull() })
    }
}

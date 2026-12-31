package me.rerere.ai.provider.providers.openai

import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl

/**
 * Production explicit prompt-cache breakpoint manager for official OpenAI GPT-5.6
 * Chat Completions (`https://api.openai.com/v1/chat/completions`, API-key route only).
 *
 * - Strictly scoped by `(providerId, conversationId, modelId, authDigest)` with bounded LRU eviction
 *   so windows, accounts, providers, and rotated API keys never cross-contaminate.
 * - Preserves OpenAI's default implicit caching and places up to 3 explicit breakpoints:
 *   index `0` (stable system prompt) + up to 2 eligible assistant history anchors (preferring the
 *   deepest unchanged prior anchor plus the latest eligible assistant message).
 * - Never mutates stored messages, tool calls/results, or caller-supplied custom cache policies.
 * - Commits updated snapshots only after a completed stream with a valid usage receipt via CAS.
 */
internal class OpenAiExplicitPrefixCache(
    private val maxSlots: Int = DEFAULT_MAX_SLOTS,
) {
    internal data class SlotKey(
        val providerId: String,
        val conversationId: String,
        val modelId: String,
        val authDigest: String,
    )

    internal data class Snapshot(
        val optionsDigest: List<Byte>,
        val toolsDigest: List<Byte>,
        val messageDigests: List<List<Byte>>,
        val wireDigests: List<List<Byte>>,
        val anchors: List<Int>,
    )

    internal class Receipt {
        @Volatile
        private var validUsage = false

        fun observe(usage: JsonElement?) {
            if (usage != null && usage !== JsonNull) {
                validUsage = isValidUsage(usage as? JsonObject)
            }
        }

        fun isValid(): Boolean = validUsage

        private fun isValidUsage(usage: JsonObject?): Boolean {
            fun JsonObject.nonNegLong(name: String): Long? =
                (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0L }

            val input = usage?.nonNegLong("prompt_tokens") ?: return false
            if (input <= 0L) return false
            usage.nonNegLong("completion_tokens") ?: return false
            val details = usage["prompt_tokens_details"] as? JsonObject ?: return false
            val cached = details.nonNegLong("cached_tokens") ?: return false
            if (cached > input) return false
            val rawWrite = details["cache_write_tokens"]
            if (rawWrite != null && rawWrite !== JsonNull) {
                val write = details.nonNegLong("cache_write_tokens") ?: return false
                if (write > input - cached) return false
            }
            return true
        }
    }

    internal inner class Attempt(
        val body: JsonObject,
        val anchors: List<Int>,
        private val slotRef: AtomicReference<Snapshot?>,
        private val previous: Snapshot?,
        private val candidate: Snapshot,
    ) {
        val receipt = Receipt()
        private val settled = AtomicBoolean(false)

        fun finish(streamSucceeded: Boolean) {
            if (!settled.compareAndSet(false, true)) return
            if (streamSucceeded && receipt.isValid()) {
                slotRef.compareAndSet(previous, candidate)
            }
        }
    }

    private val lock = Any()
    private val slots = object : LinkedHashMap<SlotKey, AtomicReference<Snapshot?>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SlotKey, AtomicReference<Snapshot?>>?): Boolean =
            size > maxSlots
    }

    private fun slotFor(key: SlotKey): AtomicReference<Snapshot?> = synchronized(lock) {
        slots.getOrPut(key) { AtomicReference(null) }
    }

    internal fun slotCountForTest(): Int = synchronized(lock) { slots.size }

    fun begin(
        endpoint: HttpUrl,
        authorization: String,
        providerId: String,
        conversationId: String?,
        isChatGptPlan: Boolean,
        callerOwnedMessages: Boolean,
        body: JsonObject,
    ): Attempt? {
        if (isChatGptPlan || callerOwnedMessages) return null
        if (!isOfficialOpenAiChatCompletionsEndpoint(endpoint)) return null
        val convId = conversationId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val modelId = body.stringValue("model")?.trim() ?: return null
        if (!isSupportedExplicitBreakpointModel(modelId)) return null
        if (body["stream"] != JsonPrimitive(true)) return null
        if (body["store"] == JsonPrimitive(true)) return null
        if (body.keys.any { it in OVERRIDE_KEYS }) return null

        val msgs = body["messages"] as? JsonArray ?: return null
        if (msgs.size < 2) return null
        if (msgs.any { m ->
                m !is JsonObject || MARKER_KEY in m ||
                    (m["content"] as? JsonArray)?.any { it !is JsonObject || MARKER_KEY in it } == true
            }
        ) return null

        val first = msgs.first().jsonObject
        if (first.keys != ROLE_CONTENT_KEYS || first.stringValue("role") != "system") return null

        // Preserve typed Orbis host advisory frame at tail if present; check the preceding turn message.
        val tail = msgs.last().jsonObject
        val hasHostTail = tail.isOrbisHostFrame() && tail.keys == ROLE_NAME_CONTENT_KEYS && textParts(tail) != null
        val checkIndex = msgs.lastIndex - if (hasHostTail) 1 else 0
        if (checkIndex <= 0) return null
        if (msgs[checkIndex].jsonObject.stringValue("role") !in setOf("user", "tool")) return null

        val items = msgs.toMutableList()
        val candidates = mutableListOf<Int>()
        for ((i, el) in msgs.withIndex()) {
            val m = el.jsonObject
            if (i != 0 && (m.stringValue("role") != "assistant" || m.keys != ROLE_CONTENT_KEYS)) continue
            val parts = textParts(m)
            if (parts == null) {
                if (i == 0) return null else continue
            }
            items[i] = JsonObject(m + ("content" to parts))
            if (i > 0) candidates.add(i)
        }

        val key = SlotKey(
            providerId = providerId,
            conversationId = convId,
            modelId = modelId.lowercase(),
            authDigest = sha256Hex(authorization),
        )
        val slotRef = slotFor(key)
        val previous = slotRef.get()

        val optionsDigest = digestElement(JsonObject(body.filterKeys { it !in DIGEST_EXCLUDED_OPTION_KEYS }))
        val toolsDigest = digestElement(body["tools"])
        val normalizedDigests = items.map(::digestElement)

        val comparable = previous != null &&
            previous.toolsDigest == toolsDigest &&
            previous.optionsDigest == optionsDigest
        val cut = commonPrefix(previous?.messageDigests, normalizedDigests)
        val reusable = if (comparable) {
            previous.anchors.filter { it > 0 && it < cut && it in candidates }
        } else {
            emptyList()
        }

        // Fixed system anchor (0) + up to 2 assistant history anchors (deepest reusable + latest).
        val recent = candidates.takeLast(2)
        val chosen = (listOfNotNull(candidates.lastOrNull(), reusable.maxOrNull()) + recent.asReversed())
            .distinct()
            .take(2)
            .sorted()
        val points = listOf(0) + chosen

        for (idx in points) {
            val m = items[idx].jsonObject
            val blocks = m.getValue("content").jsonArray.toMutableList()
            blocks[blocks.lastIndex] = JsonObject(blocks.last().jsonObject + (MARKER_KEY to MARKER_VALUE))
            items[idx] = JsonObject(m + ("content" to JsonArray(blocks)))
        }

        val wireDigests = normalizedDigests.toMutableList()
        points.forEach { wireDigests[it] = digestElement(items[it]) }

        val candidate = Snapshot(
            optionsDigest = optionsDigest,
            toolsDigest = toolsDigest,
            messageDigests = normalizedDigests,
            wireDigests = wireDigests,
            anchors = points,
        )
        val rewritten = JsonObject(body + ("messages" to JsonArray(items)))
        return Attempt(rewritten, points, slotRef, previous, candidate)
    }

    private fun JsonObject.stringValue(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.isOrbisHostFrame(): Boolean =
        stringValue("role") == "system" && stringValue("name") == "orbis_host_data_v1"

    private fun textParts(message: JsonObject): JsonArray? = when (val c = message["content"]) {
        is JsonPrimitive -> if (c.isString && c.content.isNotBlank()) {
            buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", c)
                })
            }
        } else null
        is JsonArray -> c.takeIf { arr ->
            arr.isNotEmpty() && arr.all {
                it is JsonObject && it.stringValue("type") == "text" && !it.stringValue("text").isNullOrBlank()
            }
        }
        else -> null
    }

    private fun commonPrefix(a: List<List<Byte>>?, b: List<List<Byte>>): Int {
        if (a == null) return -1
        val n = minOf(a.size, b.size)
        for (i in 0 until n) {
            if (a[i] != b[i]) return i
        }
        return n
    }

    private fun digestElement(element: JsonElement?): List<Byte> =
        MessageDigest.getInstance("SHA-256")
            .digest(element.toString().toByteArray(Charsets.UTF_8))
            .toList()

    private fun sha256Hex(raw: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    companion object {
        internal const val MARKER_KEY = "prompt_cache_breakpoint"
        internal val MARKER_VALUE: JsonObject = buildJsonObject { put("mode", "explicit") }
        private const val DEFAULT_MAX_SLOTS = 64
        private val ROLE_CONTENT_KEYS = setOf("role", "content")
        private val ROLE_NAME_CONTENT_KEYS = setOf("role", "name", "content")
        private val OVERRIDE_KEYS = setOf(
            "prompt_cache_options",
            "prompt_cache_retention",
            MARKER_KEY,
            "previous_response_id",
            "conversation",
        )
        private val DIGEST_EXCLUDED_OPTION_KEYS = setOf(
            "messages",
            "tools",
            "max_tokens",
            "max_completion_tokens",
        )
        private val GPT_56_MODEL_REGEX = Regex(
            "^gpt-5\\.6-(sol|terra|luna)(?:-\\d{4}-\\d{2}-\\d{2})?$",
            RegexOption.IGNORE_CASE,
        )

        val shared = OpenAiExplicitPrefixCache()

        internal fun isOfficialOpenAiChatCompletionsEndpoint(endpoint: HttpUrl): Boolean =
            endpoint.scheme.equals("https", ignoreCase = true) &&
                endpoint.host.equals("api.openai.com", ignoreCase = true) &&
                endpoint.encodedPath == "/v1/chat/completions"

        internal fun isSupportedExplicitBreakpointModel(modelId: String?): Boolean =
            !modelId.isNullOrBlank() && GPT_56_MODEL_REGEX.matches(modelId.trim())
    }
}

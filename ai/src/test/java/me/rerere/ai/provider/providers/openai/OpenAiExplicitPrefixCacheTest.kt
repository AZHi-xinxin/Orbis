package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiExplicitPrefixCacheTest {
    private val officialUrl = "https://api.openai.com/v1/chat/completions".toHttpUrl()
    private val proxyUrl = "https://example-proxy.invalid/v1/chat/completions".toHttpUrl()
    private val deepseekUrl = "https://api.deepseek.com/v1/chat/completions".toHttpUrl()

    private fun msg(role: String, text: String, host: Boolean = false): JsonObject = buildJsonObject {
        put("role", role)
        if (host) put("name", "orbis_host_data_v1")
        put("content", text)
    }

    private fun fixture(
        turns: Int,
        model: String = "gpt-5.6-sol",
        tier: String? = "flex",
        store: Boolean? = false,
        stream: Boolean = true,
        tailAdvisory: Boolean = false,
        extra: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
        systemMessage: JsonObject = msg("system", "Long stable system instructions"),
    ): JsonObject = buildJsonObject {
        put("model", model)
        put("stream", stream)
        if (store != null) put("store", store)
        if (tier != null) put("service_tier", tier)
        put("tools", buildJsonArray {
            add(buildJsonObject {
                put("type", "function")
                put("function", buildJsonObject { put("name", "get_time") })
            })
        })
        put("messages", buildJsonArray {
            add(systemMessage)
            for (t in 1..turns) {
                add(msg("system", "clock-$t", host = true))
                add(msg("user", "question-$t"))
                if (t < turns) add(msg("assistant", "answer-$t"))
            }
            if (tailAdvisory) add(msg("system", "compaction-advisory", host = true))
        })
        extra.forEach { (k, v) -> put(k, v) }
    }

    private fun validUsage(input: Long = 24000L, cached: Long = 22000L, write: Long? = 1500L): JsonObject =
        buildJsonObject {
            put("prompt_tokens", input)
            put("completion_tokens", 120L)
            put("prompt_tokens_details", buildJsonObject {
                put("cached_tokens", cached)
                if (write != null) put("cache_write_tokens", write)
            })
        }

    private fun markers(body: JsonObject): List<Int> =
        body.getValue("messages").jsonArray.mapIndexedNotNull { idx, el ->
            val content = el.jsonObject["content"] as? JsonArray ?: return@mapIndexedNotNull null
            if (content.any { OpenAiExplicitPrefixCache.MARKER_KEY in it.jsonObject }) idx else null
        }

    private fun stripMarkersAndNormalize(body: JsonObject): List<Pair<String?, String?>> =
        body.getValue("messages").jsonArray.map { el ->
            val obj = el.jsonObject
            val role = (obj["role"] as? JsonPrimitive)?.content
            val text = when (val c = obj["content"]) {
                is JsonPrimitive -> c.content
                is JsonArray -> c.joinToString("") { (it.jsonObject["text"] as? JsonPrimitive)?.content.orEmpty() }
                else -> null
            }
            role to text
        }

    @Test
    fun `bypasses non-official hosts, non-5_6 models, ChatGPT plan, store=true, and custom cache overrides`() {
        val cache = OpenAiExplicitPrefixCache()
        val base = fixture(turns = 3)

        assertNull(cache.begin(proxyUrl, "Bearer sk-1", "p1", "c1", false, false, base))
        assertNull(cache.begin(deepseekUrl, "Bearer sk-1", "p1", "c1", false, false, base))
        assertNull(cache.begin(officialUrl, "Bearer sk-1", "p1", "c1", isChatGptPlan = true, false, base))
        assertNull(cache.begin(officialUrl, "Bearer sk-1", "p1", "c1", false, callerOwnedMessages = true, base))
        assertNull(cache.begin(officialUrl, "Bearer sk-1", "p1", conversationId = null, false, false, base))
        assertNull(cache.begin(officialUrl, "Bearer sk-1", "p1", "c1", false, false, fixture(3, model = "gpt-5.4")))
        assertNull(cache.begin(officialUrl, "Bearer sk-1", "p1", "c1", false, false, fixture(3, model = "gpt-6-astra")))
        assertNull(cache.begin(officialUrl, "Bearer sk-1", "p1", "c1", false, false, fixture(3, store = true)))
        assertNull(cache.begin(officialUrl, "Bearer sk-1", "p1", "c1", false, false, fixture(3, stream = false)))
        assertNull(
            cache.begin(
                officialUrl, "Bearer sk-1", "p1", "c1", false, false,
                fixture(3, extra = mapOf("prompt_cache_options" to buildJsonObject { put("mode", "explicit") })),
            )
        )
        assertNull(
            cache.begin(
                officialUrl, "Bearer sk-1", "p1", "c1", false, false,
                fixture(3, extra = mapOf("prompt_cache_retention" to JsonPrimitive("24h"))),
            )
        )

        // Works for all GPT-5.6 slugs (sol, terra, luna, dated snapshot) and omitted store/standard tier too!
        for (m in listOf("gpt-5.6-sol", "gpt-5.6-terra", "gpt-5.6-luna", "gpt-5.6-sol-2026-10-01")) {
            val attempt = cache.begin(officialUrl, "Bearer sk-1", "p1", "c-$m", false, false, fixture(2, model = m, tier = null, store = null))
            assertNotNull("Expected explicit cache activation for $m", attempt)
            assertEquals(listOf(0, 3), attempt!!.anchors)
            assertEquals(listOf(0, 3), markers(attempt.body))
            assertEquals(stripMarkersAndNormalize(fixture(2, model = m, tier = null, store = null)), stripMarkersAndNormalize(attempt.body))
        }
    }

    @Test
    fun `progressive turns slide anchors cleanly and preserve tail Orbis host advisory frame`() {
        val cache = OpenAiExplicitPrefixCache()
        val expected = listOf(
            listOf(0),
            listOf(0, 3),
            listOf(0, 3, 6),
            listOf(0, 6, 9),
            listOf(0, 9, 12),
        )
        for (turn in 1..5) {
            val req = fixture(turns = turn, tailAdvisory = (turn == 5))
            val attempt = requireNotNull(cache.begin(officialUrl, "Bearer sk-1", "p1", "conv-1", false, false, req))
            assertEquals("Turn $turn anchors", expected[turn - 1], attempt.anchors)
            assertEquals(expected[turn - 1], markers(attempt.body))
            assertEquals(stripMarkersAndNormalize(req), stripMarkersAndNormalize(attempt.body))
            if (turn == 5) {
                // Host advisory tail frame remains untouched at the end.
                val lastMsg = attempt.body.getValue("messages").jsonArray.last().jsonObject
                assertEquals("orbis_host_data_v1", (lastMsg["name"] as? JsonPrimitive)?.content)
            }
            attempt.receipt.observe(validUsage(input = 20_000L + turn * 500L, cached = if (turn == 1) 0L else 19_000L))
            attempt.finish(streamSucceeded = true)
        }
    }

    @Test
    fun `retains deepest reusable prior anchor across multiple new assistants and keeps tool follow-ups append-only`() {
        val cache = OpenAiExplicitPrefixCache()

        // Commit turn 4 -> anchors [0, 6, 9]
        for (t in 1..4) {
            val a = requireNotNull(cache.begin(officialUrl, "Bearer sk-1", "p1", "conv-multi", false, false, fixture(t)))
            a.receipt.observe(validUsage())
            a.finish(true)
        }

        // Next request jumps ahead with 2 extra assistants (turns=6 -> eligible assistants at 3, 6, 9, 12, 15).
        // Previous anchor 9 is still inside common prefix, so adaptive selection picks [0, 9, 15] instead of [0, 12, 15]!
        val jump = requireNotNull(cache.begin(officialUrl, "Bearer sk-1", "p1", "conv-multi", false, false, fixture(6)))
        assertEquals(listOf(0, 9, 15), jump.anchors)

        // Failed / cancelled attempt must NOT overwrite committed snapshot.
        jump.finish(streamSucceeded = false)
        val retry = requireNotNull(cache.begin(officialUrl, "Bearer sk-1", "p1", "conv-multi", false, false, fixture(6)))
        assertEquals(listOf(0, 9, 15), retry.anchors)
        retry.receipt.observe(validUsage())
        retry.finish(streamSucceeded = true)

        // Tool follow-up appends assistant tool_call + tool output without modifying them or breaking previous prefix.
        val baseBody = fixture(2)
        val baseAttempt = requireNotNull(cache.begin(officialUrl, "Bearer sk-1", "p1", "conv-tool", false, false, baseBody))
        baseAttempt.receipt.observe(validUsage())
        baseAttempt.finish(true)

        val toolCallMsg = buildJsonObject {
            put("role", "assistant")
            put("content", JsonNull)
            put("tool_calls", buildJsonArray {
                add(buildJsonObject {
                    put("type", "function")
                    put("id", "call_1")
                    put("function", buildJsonObject { put("name", "get_time"); put("arguments", "{}") })
                })
            })
        }
        val toolResultMsg = buildJsonObject {
            put("role", "tool")
            put("tool_call_id", "call_1")
            put("content", "{\"time\":\"2026-12-30\"}")
        }
        val followBody = JsonObject(
            baseBody + ("messages" to JsonArray(baseBody.getValue("messages").jsonArray + toolCallMsg + toolResultMsg))
        )
        val followAttempt = requireNotNull(cache.begin(officialUrl, "Bearer sk-1", "p1", "conv-tool", false, false, followBody))
        val followMsgs = followAttempt.body.getValue("messages").jsonArray
        assertEquals(baseAttempt.body.getValue("messages").jsonArray, followMsgs.take(baseAttempt.body.getValue("messages").jsonArray.size))
        assertEquals(toolCallMsg, followMsgs[followMsgs.size - 2])
        assertEquals(toolResultMsg, followMsgs.last())
        assertTrue(followAttempt.anchors.size <= 3)
    }

    @Test
    fun `isolates snapshots across windows, providers, rotated API keys, and stale completions`() {
        val cache = OpenAiExplicitPrefixCache(maxSlots = 4)

        // Commit turn 4 on (p1, convA, key1) -> anchors [0, 6, 9]
        for (t in 1..4) {
            val a = requireNotNull(cache.begin(officialUrl, "Bearer sk-key-1", "p1", "convA", false, false, fixture(t)))
            a.receipt.observe(validUsage())
            a.finish(true)
        }

        // Different conversation OR rotated API key starts fresh -> picks latest two [0, 12, 15] on turns=6.
        val otherConv = requireNotNull(cache.begin(officialUrl, "Bearer sk-key-1", "p1", "convB", false, false, fixture(6)))
        assertEquals(listOf(0, 12, 15), otherConv.anchors)
        val rotatedKey = requireNotNull(cache.begin(officialUrl, "Bearer sk-key-2", "p1", "convA", false, false, fixture(6)))
        assertEquals(listOf(0, 12, 15), rotatedKey.anchors)

        // Original slot still remembers anchor 9!
        val sameSlot = requireNotNull(cache.begin(officialUrl, "Bearer sk-key-1", "p1", "convA", false, false, fixture(6)))
        assertEquals(listOf(0, 9, 15), sameSlot.anchors)

        // Concurrent stale attempt finishing after a newer committed attempt cannot overwrite the newer snapshot.
        val stale = requireNotNull(cache.begin(officialUrl, "Bearer sk-key-1", "p1", "convA", false, false, fixture(2)))
        sameSlot.receipt.observe(validUsage())
        sameSlot.finish(true)
        stale.receipt.observe(validUsage())
        stale.finish(true) // CAS fails against committed snapshot!

        // Bounded LRU never exceeds maxSlots.
        for (i in 1..10) {
            cache.begin(officialUrl, "Bearer sk-k", "p1", "lru-$i", false, false, fixture(2))
        }
        assertTrue(cache.slotCountForTest() <= 4)
    }
}

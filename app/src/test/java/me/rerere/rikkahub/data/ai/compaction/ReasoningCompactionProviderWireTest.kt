package me.rerere.rikkahub.data.ai.compaction

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.ui.CompactionPair
import me.rerere.ai.ui.compactionPairs
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import me.rerere.rikkahub.data.ai.GenerationContextSelection
import me.rerere.rikkahub.data.ai.GenerationInputSnapshot
import me.rerere.rikkahub.data.model.OrbisReasoningExperimentRequest
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

/** Real final provider serializer + real request snapshot. No network, device state or model. */
class ReasoningCompactionProviderWireTest {
    private val authored = "我想：\nSynthetic visible example.\n\n正文：\nComplete synthetic summary.\nSecond paragraph is retained."
    private val summaryText = "Complete synthetic summary.\nSecond paragraph is retained."
    private val request = OrbisReasoningExperimentRequest("synthetic-wire-request", 1, 1L, "wire-chat", "wire-assistant")
    private val system = UIMessage.system("Synthetic stable instructions.")
    private val source = listOf(UIMessage.user("Synthetic source before compaction."))
    private val call = UIMessagePart.Tool("wire-compact", "compact", "{}")
    private val response = UIMessage.assistant(authored).copy(parts = listOf(
        UIMessagePart.Reasoning("Native provider reasoning remains distinct."), UIMessagePart.Text(authored), call,
    ))

    private fun legacyCompact(pending: Boolean = true, text: String = authored): CompactionReplacement {
        val current = response.copy(parts = response.parts.map { if (it is UIMessagePart.Text) it.copy(text = text) else it })
        val ordinary = prepareCompaction(Json.parseToJsonElement("{\"keep_recent\":0}"), source, current)
        // Reconstruct an old persisted experiment; no production control can arm a new one.
        val prepared = if (pending) prepareReasoningCompaction(ordinary.summary, text, request).let {
            ordinary.copy(summary = it.summary, reasoningExperimentAudit = it.audit)
        } else ordinary
        val completed = current.copy(parts = current.parts.map {
            if (it is UIMessagePart.Tool) it.copy(output = listOf(UIMessagePart.Text("prepared"))) else it
        })
        return buildCompactionReplacement(prepared, source + completed, call.toolCallId)
    }

    private suspend fun currentContinuation(replacement: CompactionReplacement,
        currentResponse: UIMessage = response): List<UIMessage> {
        val snapshot = GenerationInputSnapshot()
        snapshot.initializeInput { listOf(system) + source }
        val tools = replacement.messages.last().getTools()
        val rebased = snapshot.prepareCompactionInput(replacement.messages, currentResponse, tools, currentResponse.id)
        snapshot.acceptCompactionInput(rebased, currentResponse, tools, currentResponse.id)
        return snapshot.input { error("The accepted compaction request must not rebuild its initial input.") }
    }

    private fun wire(messages: List<UIMessage>, host: String = "api.deepseek.com", stream: Boolean = false,
        history: Boolean = true): JsonObject {
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod("buildChatCompletionRequest",
            List::class.java, TextGenerationParams::class.java, ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val params = TextGenerationParams(
            Model(modelId = "deepseek-v4-pro", abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING)),
            tools = listOf(Tool("compact", "Synthetic compact declaration.", execute = { error("Never execute in wire test.") })),
            reasoningLevel = ReasoningLevel.AUTO,
        )
        return method.invoke(api, messages, params,
            ProviderSetting.OpenAI(baseUrl = "https://$host/v1", includeHistoryReasoning = history), stream) as JsonObject
    }

    private fun messages(body: JsonObject) = body.getValue("messages").jsonArray.map { it.jsonObject }
    private fun roles(messages: List<JsonObject>) = messages.map { it.getValue("role").jsonPrimitive.content }
    private fun assertTemplate(message: JsonObject) {
        assertEquals(JsonPrimitive("assistant"), message["role"])
        assertEquals(JsonPrimitive("Synthetic visible example."), message["reasoning_content"])
        assertEquals(JsonPrimitive(summaryText), message["content"])
    }

    @Test fun `actual compact continuation serializes example summary and complete call result`() = runBlocking {
        val replacement = legacyCompact()
        val before = Json.encodeToString(replacement.messages)
        val continuation = currentContinuation(replacement)
        for (host in listOf("api.deepseek.com", "synthetic-st.invalid")) for (stream in listOf(false, true)) {
            val sent = messages(wire(continuation, host, stream))
            assertEquals(listOf("system", "assistant", "assistant", "tool"), roles(sent))
            assertTemplate(sent[1])
            assertEquals(JsonPrimitive(authored), sent[2]["content"])
            assertEquals(JsonPrimitive("Native provider reasoning remains distinct."), sent[2]["reasoning_content"])
            assertEquals(JsonPrimitive(call.toolCallId), sent[2]["tool_calls"]!!.jsonArray.single().jsonObject["id"])
            assertEquals(JsonPrimitive(call.toolCallId), sent[3]["tool_call_id"])
            val receipt = Json.parseToJsonElement(sent[3].getValue("content").jsonPrimitive.content).jsonObject
            assertEquals(JsonPrimitive("compacted"), receipt["status"])
            assertEquals(JsonPrimitive(true), receipt["reasoning_experiment"]!!.jsonObject["has_template"])
        }
        assertEquals(before, Json.encodeToString(replacement.messages))
    }

    @Test fun `next real user goes through context selection before final provider serialization`() {
        val replacement = legacyCompact()
        val next = UIMessage.user("Synthetic next human turn.")
        val persisted = replacement.messages + next
        val before = Json.encodeToString(persisted)
        val selection = GenerationContextSelection(persisted, 0, reasoningExperimentProjection = true)
        assertFalse(selection.includesWholeBranch)
        val projected = listOf(system) + selection.requestMessages()
        for (host in listOf("api.deepseek.com", "synthetic-st.invalid")) for (stream in listOf(false, true)) {
            val sent = messages(wire(projected, host, stream))
            assertEquals(listOf("system", "assistant", "user"), roles(sent))
            assertTemplate(sent[1])
            assertEquals(JsonPrimitive(next.toText()), sent.last()["content"])
            assertFalse(sent.any { "tool_calls" in it || "tool_call_id" in it })
            assertFalse(sent.toString().contains("Native provider reasoning remains distinct."))
        }
        assertEquals(before, Json.encodeToString(persisted))
        assertTrue(persisted[1].getTools().single().isExecuted)
    }

    @Test fun `event user does not cause protocol tail to disappear from wire`() {
        val replacement = legacyCompact()
        val hostEvent = UIMessage.user("Synthetic external event.").copy(
            orbisEvent = OrbisEventMetadata("record", "device_event", "event", 1L))
        val selected = GenerationContextSelection(replacement.messages + hostEvent, 0,
            reasoningExperimentProjection = true).requestMessages()
        val sent = messages(wire(listOf(system) + selected))
        assertEquals(listOf("system", "assistant", "assistant", "tool", "user"), roles(sent))
        assertEquals(JsonPrimitive(call.toolCallId), sent[3]["tool_call_id"])
    }

    @Test fun `disabled experiment retains old text summary and historical tool wire`() {
        val replacement = legacyCompact(pending = false)
        assertNull(replacement.reasoningExperimentAudit)
        val later = replacement.messages + UIMessage.user("Synthetic next turn.")
        val withFeatureGate = GenerationContextSelection(later, 0, reasoningExperimentProjection = true).requestMessages()
        val ordinary = GenerationContextSelection(later, 0).requestMessages()
        for (stream in listOf(false, true)) {
            val current = wire(listOf(system) + withFeatureGate, stream = stream)
            assertEquals(wire(listOf(system) + ordinary, stream = stream), current)
            val sent = messages(current)
            assertEquals(listOf("system", "assistant", "assistant", "tool", "user"), roles(sent))
            assertEquals(JsonPrimitive(authored), sent[1]["content"])
            assertEquals(JsonPrimitive(""), sent[1]["reasoning_content"])
        }
    }

    @Test fun `fallback and history opt out do not fabricate provider reasoning`() {
        val next = UIMessage.user("Synthetic next turn.")
        val fallback = legacyCompact(text = "Complete ordinary summary without section markers.")
        val selected = GenerationContextSelection(fallback.messages + next, 0,
            reasoningExperimentProjection = true).requestMessages()
        val sentFallback = messages(wire(listOf(system) + selected))
        assertEquals(listOf("system", "assistant", "user"), roles(sentFallback))
        assertEquals(JsonPrimitive("Complete ordinary summary without section markers."), sentFallback[1]["content"])
        assertEquals(JsonPrimitive(""), sentFallback[1]["reasoning_content"])
        val applied = legacyCompact()
        val appliedMessages = GenerationContextSelection(applied.messages + next, 0,
            reasoningExperimentProjection = true).requestMessages()
        val optedOut = messages(wire(listOf(system) + appliedMessages, history = false))
        assertEquals(JsonPrimitive(summaryText), optedOut[1]["content"])
        assertFalse("reasoning_content" in optedOut[1])
        assertFalse("reasoning_details" in optedOut[1])
        assertEquals("Synthetic visible example.", applied.summary.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
    }

    @Test fun `permanent paired ordinary text reaches final wire and retains protocol history on next human`() = runBlocking {
        val pairs = listOf(CompactionPair("Synthetic first authored thought.", "假设正文输出内容占位-1"),
            CompactionPair("", "假设正文输出内容占位-2"))
        val text = pairs.joinToString("\n") { "我想：\n${it.thought}\n正文：\n${it.summary}" }
        val current = response.copy(parts = response.parts.map { if (it is UIMessagePart.Text) it.copy(text = text) else it })
        val prepared = prepareCompaction(Json.parseToJsonElement("{\"use_last_message\":true,\"keep_recent\":0}"),
            source, current, pairedSummaryEnabled = true)
        assertNull(prepared.reasoningExperimentAudit)
        assertEquals(pairs, prepared.summary.compactionPairs())
        val completed = current.copy(parts = current.parts.map {
            if (it is UIMessagePart.Tool) it.copy(output = listOf(UIMessagePart.Text("prepared"))) else it
        })
        val replacement = buildCompactionReplacement(prepared, source + completed, call.toolCallId)
        assertNull(replacement.reasoningExperimentAudit)
        val savedBefore = Json.encodeToString(replacement.messages)
        val continuation = currentContinuation(replacement, current)
        val next = UIMessage.user("Synthetic next human turn after permanent paired compaction.")
        val nextSelection = GenerationContextSelection(replacement.messages + next, 0,
            reasoningExperimentProjection = true)
        assertTrue(nextSelection.includesWholeBranch)
        for (host in listOf("api.deepseek.com", "synthetic-st.invalid")) for (stream in listOf(false, true)) {
            for (input in listOf(continuation, listOf(system) + nextSelection.requestMessages())) {
                val sent = messages(wire(input, host, stream))
                for (pair in pairs) {
                    val sample = sent.single { it["role"] == JsonPrimitive("assistant") && it["content"] == JsonPrimitive(pair.summary) }
                    assertEquals(JsonPrimitive(pair.thought), sample["reasoning_content"])
                }
                val toolCaller = sent.single { "tool_calls" in it }
                assertEquals(JsonPrimitive("Native provider reasoning remains distinct."), toolCaller["reasoning_content"])
                assertEquals(JsonPrimitive(text), toolCaller["content"])
                assertEquals(JsonPrimitive(call.toolCallId), toolCaller.getValue("tool_calls").jsonArray.single().jsonObject["id"])
                val result = sent.single { it["role"] == JsonPrimitive("tool") }
                assertEquals(JsonPrimitive(call.toolCallId), result["tool_call_id"])
                val receipt = Json.parseToJsonElement(result.getValue("content").jsonPrimitive.content).jsonObject
                assertEquals(JsonPrimitive("compacted"), receipt["status"])
                assertEquals(JsonPrimitive(2), receipt.getValue("paired_compaction").jsonObject["pair_count"])
                assertFalse("reasoning_experiment" in receipt)
            }
            val optedOut = messages(wire(continuation, host, stream, history = false))
            assertEquals(JsonPrimitive(pairs.joinToString("\n\n") { it.summary }), optedOut[1]["content"])
            assertFalse("reasoning_content" in optedOut[1])
        }
        assertEquals(savedBefore, Json.encodeToString(replacement.messages))
    }

}

package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

/** Uses the real request serializer; all material is synthetic and no network call is made. */
class GenerationSnapshotWireTest {
    private val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
    private val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
        "buildChatCompletionRequest", List::class.java, TextGenerationParams::class.java,
        ProviderSetting.OpenAI::class.java, Boolean::class.javaPrimitiveType,
    ).apply { isAccessible = true }

    private fun wire(messages: List<UIMessage>, reasoning: Boolean = true): JsonObject = method.invoke(
        api, messages,
        TextGenerationParams(
            model = Model(modelId = "deepseek-chat", abilities = listOf(ModelAbility.REASONING)),
            maxTokens = 4096, reasoningLevel = ReasoningLevel.HIGH,
        ),
        ProviderSetting.OpenAI(baseUrl = "http://127.0.0.1:1/v1", includeHistoryReasoning = reasoning),
        false,
    ) as JsonObject

    private fun call(id: String) = UIMessagePart.Tool(
        toolCallId = id, toolName = "synthetic_read", input = """{"query":"$id"}""",
    )

    private fun completed(call: UIMessagePart.Tool) = call.copy(
        output = listOf(UIMessagePart.Text("synthetic-result-${call.toolCallId}")),
    )

    private fun initial() = listOf(UIMessage.system("stable synthetic identity"), UIMessage.user("first question"))

    private fun assertPrefix(before: JsonObject, after: JsonObject) {
        val previous = before.getValue("messages").jsonArray
        val next = after.getValue("messages").jsonArray
        assertTrue(next.size > previous.size)
        // Compare serialized JSON, not just UIMessage identity or list length.
        assertEquals(previous.toString(), JsonArray(next.take(previous.size)).toString())
        assertEquals(before.filterKeys { it != "messages" }, after.filterKeys { it != "messages" })
    }

    @Test fun consecutiveToolOnlyResponsesKeepEveryPreviouslySerializedMessage() = runBlocking {
        val snapshot = GenerationInputSnapshot()
        var previous = wire(snapshot.input { initial() })
        repeat(4) { index ->
            val tool = call("call-$index")
            snapshot.appendCompletedResponse(
                UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool)), listOf(completed(tool)),
            )
            val current = wire(snapshot.input { error("initial transformation must run once") })
            assertPrefix(previous, current)
            val serialized = current.getValue("messages").jsonArray
            assertEquals(1, serialized[serialized.size - 2].jsonObject.getValue("tool_calls").jsonArray.size)
            assertEquals("call-$index", serialized.last().jsonObject["tool_call_id"]?.jsonPrimitive?.content)
            previous = current
        }
    }

    @Test fun legacyMergedToolOnlyBubbleReproducesTheChangedEarlierArray() {
        val first = completed(call("call-one"))
        val second = completed(call("call-two"))
        val earlier = wire(initial() + UIMessage(role = MessageRole.ASSISTANT, parts = listOf(first)))
            .getValue("messages").jsonArray
        val merged = wire(initial() + UIMessage(role = MessageRole.ASSISTANT, parts = listOf(first, second)))
            .getValue("messages").jsonArray
        assertNotEquals(earlier.toString(), JsonArray(merged.take(earlier.size)).toString())
        assertEquals(1, earlier[2].jsonObject.getValue("tool_calls").jsonArray.size)
        assertEquals(2, merged[2].jsonObject.getValue("tool_calls").jsonArray.size)
    }

    @Test fun reasoningAndParallelResultsKeepOrderAcrossAutomaticSteps() = runBlocking {
        for (includeReasoning in listOf(true, false)) {
            val snapshot = GenerationInputSnapshot()
            var previous = wire(snapshot.input { initial() }, includeReasoning)
            repeat(3) { index ->
                val a = call("a-$index")
                val b = call("b-$index")
                snapshot.appendCompletedResponse(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
                    UIMessagePart.Reasoning(reasoning = "synthetic reasoning $index"),
                    UIMessagePart.Text("synthetic step $index"), a, b,
                )), listOf(completed(b), completed(a)))
                val current = wire(snapshot.input { error("unexpected retransform") }, includeReasoning)
                assertPrefix(previous, current)
                val frames = current.getValue("messages").jsonArray
                assertEquals(listOf("a-$index", "b-$index"), frames.takeLast(2).map {
                    it.jsonObject.getValue("tool_call_id").jsonPrimitive.content
                })
                previous = current
            }
        }
    }

    @Test fun newHumanInvocationUsesFreshInputAndDoesNotCarryPreviousSnapshot() = runBlocking {
        val first = GenerationInputSnapshot()
        first.input { initial() }
        val tool = call("old-call")
        first.appendCompletedResponse(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool)), listOf(completed(tool)))
        val next = GenerationInputSnapshot()
        val newBody = wire(next.input {
            listOf(UIMessage.system("new synthetic device state"), UIMessage.user("new topic"))
        })
        assertEquals(2, newBody.getValue("messages").jsonArray.size)
        assertTrue(newBody.toString().contains("new synthetic device state"))
        assertFalse(newBody.toString().contains("old-call"))
    }

    @Test fun streamingToolFollowedByTextNormalizesToSingleAssistantThenToolContinuation() = runBlocking {
        val snapshot = GenerationInputSnapshot()
        val base = wire(snapshot.input { initial() })
        val pat = UIMessagePart.Tool(
            toolCallId = "call-pat-1",
            toolName = "orbis_pat",
            input = """{"action":"pat","target":"human"}""",
        )
        val response = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                pat,
                UIMessagePart.Text("synthetic trailing reply after tool call"),
            ),
        )
        snapshot.appendCompletedResponse(response, listOf(completed(pat)))
        val step1 = wire(snapshot.input { error("must use frozen input") })
        assertPrefix(base, step1)
        val frames = step1.getValue("messages").jsonArray
        // Must serialize as [system, user, assistant(content + tool_calls), tool], never A -> T -> A.
        assertEquals(4, frames.size)
        val assistantFrame = frames[2].jsonObject
        val toolFrame = frames[3].jsonObject
        assertEquals("assistant", assistantFrame.getValue("role").jsonPrimitive.content)
        assertEquals("synthetic trailing reply after tool call", assistantFrame.getValue("content").jsonPrimitive.content)
        assertEquals(1, assistantFrame.getValue("tool_calls").jsonArray.size)
        assertEquals("call-pat-1", assistantFrame.getValue("tool_calls").jsonArray[0].jsonObject.getValue("id").jsonPrimitive.content)
        assertEquals("tool", toolFrame.getValue("role").jsonPrimitive.content)
        assertEquals("call-pat-1", toolFrame.getValue("tool_call_id").jsonPrimitive.content)
    }

    @Test fun streamingInterleavedTextAndToolsMergesTrailingTextAndKeepsPrefixStable() = runBlocking {
        val snapshot = GenerationInputSnapshot()
        snapshot.input { initial() }
        val first = call("c1")
        val second = call("c2")
        val step0Response = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning(reasoning = "先处理再回复"),
                UIMessagePart.Text("前半句，"),
                first,
                UIMessagePart.Text("中间一句，"),
                second,
                UIMessagePart.Text("收尾。"),
            ),
        )
        snapshot.appendCompletedResponse(step0Response, listOf(completed(first), completed(second)))
        val step1 = wire(snapshot.input { error("must not retransform") }, reasoning = true)
        val frames1 = step1.getValue("messages").jsonArray
        // [system, user, A(reasoning + "前半句，", c1), T(c1), A("中间一句，收尾。", c2), T(c2)]
        assertEquals(6, frames1.size)
        assertEquals("assistant", frames1[2].jsonObject.getValue("role").jsonPrimitive.content)
        assertEquals("先处理再回复", frames1[2].jsonObject.getValue("reasoning_content").jsonPrimitive.content)
        assertEquals("前半句，", frames1[2].jsonObject.getValue("content").jsonPrimitive.content)
        assertEquals("tool", frames1[3].jsonObject.getValue("role").jsonPrimitive.content)
        assertEquals("c1", frames1[3].jsonObject.getValue("tool_call_id").jsonPrimitive.content)
        assertEquals("assistant", frames1[4].jsonObject.getValue("role").jsonPrimitive.content)
        assertEquals("中间一句，收尾。", frames1[4].jsonObject.getValue("content").jsonPrimitive.content)
        assertEquals("tool", frames1[5].jsonObject.getValue("role").jsonPrimitive.content)
        assertEquals("c2", frames1[5].jsonObject.getValue("tool_call_id").jsonPrimitive.content)

        // Follow-up step preserves the exact serialized prefix from step 1.
        val third = call("c3")
        snapshot.appendCompletedResponse(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(third)), listOf(completed(third)))
        val step2 = wire(snapshot.input { error("must not retransform") }, reasoning = true)
        assertPrefix(step1, step2)
        assertEquals("tool", step2.getValue("messages").jsonArray.last().jsonObject.getValue("role").jsonPrimitive.content)
    }

    @Test fun streamingParallelToolsFollowedByTextMovesTextBeforeWholeToolGroup() = runBlocking {
        val snapshot = GenerationInputSnapshot()
        snapshot.input { initial() }
        val first = call("p1")
        val second = call("p2")
        val step0 = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(first, second, UIMessagePart.Text("两个一起办好了")),
        )
        snapshot.appendCompletedResponse(step0, listOf(completed(first), completed(second)))
        val step1 = wire(snapshot.input { error("must not retransform") })
        val frames = step1.getValue("messages").jsonArray
        assertEquals(5, frames.size)
        assertEquals("assistant", frames[2].jsonObject.getValue("role").jsonPrimitive.content)
        assertEquals("两个一起办好了", frames[2].jsonObject.getValue("content").jsonPrimitive.content)
        assertEquals(listOf("p1", "p2"), frames[2].jsonObject.getValue("tool_calls").jsonArray.map {
            it.jsonObject.getValue("id").jsonPrimitive.content
        })
        assertEquals("tool", frames[3].jsonObject.getValue("role").jsonPrimitive.content)
        assertEquals("p1", frames[3].jsonObject.getValue("tool_call_id").jsonPrimitive.content)
        assertEquals("tool", frames[4].jsonObject.getValue("role").jsonPrimitive.content)
        assertEquals("p2", frames[4].jsonObject.getValue("tool_call_id").jsonPrimitive.content)
    }

    @Test fun approvalResumeNormalizationPreservesEarlierStepsAndEndsWithToolRole() {
        val earlier = completed(call("step0-call"))
        val resumed = completed(call("step1-approved"))
        val mergedBubble = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                earlier,
                UIMessagePart.Text("准备执行，"),
                resumed,
                UIMessagePart.Text("已经安排好啦。"),
            ),
        )
        val normalized = normalizeToolContinuationResponseEnvelope(mergedBubble, setOf("step1-approved"))
        val frames = wire(initial() + normalized).getValue("messages").jsonArray
        // [system, user, assistant(step0), tool(step0), assistant(content + step1), tool(step1)]
        assertEquals(6, frames.size)
        assertEquals("tool", frames[3].jsonObject.getValue("role").jsonPrimitive.content)
        assertEquals("step0-call", frames[3].jsonObject.getValue("tool_call_id").jsonPrimitive.content)
        assertEquals("assistant", frames[4].jsonObject.getValue("role").jsonPrimitive.content)
        assertEquals("准备执行，已经安排好啦。", frames[4].jsonObject.getValue("content").jsonPrimitive.content)
        assertEquals("tool", frames[5].jsonObject.getValue("role").jsonPrimitive.content)
        assertEquals("step1-approved", frames[5].jsonObject.getValue("tool_call_id").jsonPrimitive.content)
    }
}

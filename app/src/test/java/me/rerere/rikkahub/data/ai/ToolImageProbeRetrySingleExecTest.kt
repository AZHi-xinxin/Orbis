package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies GenerationInputSnapshot reuses one completed tool image receipt across continuation
 * rebuilds and preserves role=tool without re-executing the tool.
 */
class ToolImageProbeRetrySingleExecTest {
    @Test
    fun generationInputSnapshotReusesSingleToolExecutionAcrossContinuationRetries() = runBlocking {
        val execCount = AtomicInteger(0)
        val tool = Tool(
            name = "synthetic_snap",
            description = "synthetic shot",
            parameters = { InputSchema.Obj(JsonObject(emptyMap())) },
            execute = {
                val count = execCount.incrementAndGet()
                listOf(
                    UIMessagePart.Text("""{"call":$count}"""),
                    UIMessagePart.Image("data:image/jpeg;base64,/9j/SINGLE_EXEC_SHOT"),
                )
            },
        )
        val model = Model(
            modelId = "claude-opus-4-6-thinking",
            displayName = "claude-opus-4-6-thinking",
            type = ModelType.CHAT,
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
            abilities = listOf(ModelAbility.TOOL),
        )
        val setting = ProviderSetting.OpenAI(
            name = "st-single-exec",
            baseUrl = "https://st-single.invalid/v1",
            apiKey = "st-single-key",
        )
        val params = TextGenerationParams(
            model = model,
            tools = listOf(tool),
            orbisConversationId = "conv-single",
            customHeaders = listOf(CustomHeader("X-ST-Source-Kind", "human_message")),
            maxTokens = 256,
        )

        val snapshot = GenerationInputSnapshot()
        snapshot.input { listOf(UIMessage.user("capture once")) }
        val pendingCall = UIMessagePart.Tool(toolCallId = "call_once_1", toolName = "synthetic_snap", input = "{}")
        val assistantToolMsg = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(pendingCall))
        val receipt = pendingCall.copy(output = tool.execute(Json.parseToJsonElement(pendingCall.input)))
        snapshot.appendCompletedResponse(assistantToolMsg, listOf(receipt))
        assertEquals(1, execCount.get())

        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val buildMethod = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }

        // Continuation attempt 1 + retry attempt 2 both reuse snapshot without re-executing tool
        val retry1 = buildMethod.invoke(api, snapshot.input { error("cannot rerender") }, params, setting, false) as JsonObject
        val retry2 = buildMethod.invoke(api, snapshot.input { error("cannot rerender retry") }, params, setting, false) as JsonObject

        assertEquals(1, execCount.get())
        for (req in listOf(retry1, retry2)) {
            val msgs = req.getValue("messages").jsonArray.map { it.jsonObject }
            assertEquals(listOf("user", "assistant", "tool"), msgs.map { it.getValue("role").jsonPrimitive.content })
            assertEquals(JsonPrimitive("call_once_1"), msgs.last()["tool_call_id"])
            assertTrue(msgs.last().getValue("content").jsonArray.any { it.jsonObject["type"] == JsonPrimitive("image_url") })
        }
    }
}

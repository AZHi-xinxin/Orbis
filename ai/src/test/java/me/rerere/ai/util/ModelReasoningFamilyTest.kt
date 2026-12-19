package me.rerere.ai.util

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.ui.ClaudeReasoningMetadata
import me.rerere.ai.ui.ConfiguredModelReceipt
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ModelReasoningFamilyTest {
    private val client = OkHttpClient.Builder().addInterceptor {
        error("Network forbidden in unit tests")
    }.build()

    @Test
    fun classifiesCommonModelFamiliesWithRelayPrefixes() {
        assertEquals(ModelReasoningFamily.DEEPSEEK, classifyModelReasoningFamily("deepseek-reasoner"))
        assertEquals(ModelReasoningFamily.DEEPSEEK, classifyModelReasoningFamily("deepseek/deepseek-chat"))
        assertEquals(ModelReasoningFamily.GEMINI, classifyModelReasoningFamily("gemini-4-argon"))
        assertEquals(ModelReasoningFamily.GEMINI, classifyModelReasoningFamily("[ST]/google/gemini-3.5-pro"))
        assertEquals(ModelReasoningFamily.CLAUDE, classifyModelReasoningFamily("anthropic/claude-opus-4-6"))
        assertEquals(ModelReasoningFamily.OPENAI_GPT, classifyModelReasoningFamily("gpt-6.3a"))
        assertEquals(ModelReasoningFamily.OPENAI_GPT, classifyModelReasoningFamily("o3-mini"))
        assertEquals(ModelReasoningFamily.GROK, classifyModelReasoningFamily("x-ai/grok-4"))
        assertEquals(ModelReasoningFamily.UNKNOWN, classifyModelReasoningFamily("custom-local-model"))
    }

    @Test
    fun chatCompletionsIsolatesDeepSeekHistoricalReasoningFromGemini() {
        val dsModelUuid = Uuid.random()
        val geminiModelUuid = Uuid.random()
        val modelLookup = mapOf(
            dsModelUuid to "deepseek-reasoner",
            geminiModelUuid to "gemini-4-argon",
        )
        val dsHistory = UIMessage(
            role = MessageRole.ASSISTANT,
            modelId = dsModelUuid,
            configuredModelReceipt = ConfiguredModelReceipt("a", "c", "p", "deepseek-reasoner", "OpenAI compatible"),
            parts = listOf(
                UIMessagePart.Reasoning("DeepSeek long historical reasoning chain that costs tokens"),
                UIMessagePart.Text("DeepSeek historical reply"),
            ),
        )
        val geminiHistory = UIMessage(
            role = MessageRole.ASSISTANT,
            modelId = geminiModelUuid,
            configuredModelReceipt = ConfiguredModelReceipt("a", "c", "p", "gemini-4-argon", "OpenAI compatible"),
            parts = listOf(
                UIMessagePart.Reasoning("Gemini own historical thought"),
                UIMessagePart.Text("Gemini historical reply"),
            ),
        )
        val messages = listOf(
            UIMessage.user("Turn 1"),
            dsHistory,
            UIMessage.user("Turn 2"),
            geminiHistory,
            UIMessage.user("Turn 3"),
        )

        val api = ChatCompletionsAPI(client, KeyRoulette.default())
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }

        // 1. Target is Gemini (with includeHistoryReasoning=true): DS reasoning MUST be omitted, Gemini reasoning kept.
        val geminiParams = TextGenerationParams(
            model = Model(id = geminiModelUuid, modelId = "gemini-4-argon"),
            modelIdByUuid = modelLookup,
        )
        val geminiReq = method.invoke(
            api,
            messages,
            geminiParams,
            ProviderSetting.OpenAI(baseUrl = "https://example.invalid/v1", includeHistoryReasoning = true),
            true,
        ) as JsonObject
        val geminiMsgs = geminiReq["messages"]!!.jsonArray
        val dsMsgSeenByGemini = geminiMsgs[1].jsonObject
        val geminiMsgSeenByGemini = geminiMsgs[3].jsonObject
        assertNull("Gemini must NOT receive DeepSeek historical reasoning_content", dsMsgSeenByGemini["reasoning_content"])
        assertEquals("DeepSeek historical reply", dsMsgSeenByGemini["content"]!!.jsonPrimitive.content)
        assertEquals("Gemini own historical thought", geminiMsgSeenByGemini["reasoning_content"]!!.jsonPrimitive.content)

        // 2. Target is DeepSeek (with includeHistoryReasoning=true): DS reasoning MUST be kept, Gemini reasoning omitted.
        val dsParams = TextGenerationParams(
            model = Model(id = dsModelUuid, modelId = "deepseek-reasoner"),
            modelIdByUuid = modelLookup,
        )
        val dsReq = method.invoke(
            api,
            messages,
            dsParams,
            ProviderSetting.OpenAI(baseUrl = "https://example.invalid/v1", includeHistoryReasoning = true),
            true,
        ) as JsonObject
        val dsMsgs = dsReq["messages"]!!.jsonArray
        assertEquals(
            "DeepSeek long historical reasoning chain that costs tokens",
            dsMsgs[1].jsonObject["reasoning_content"]!!.jsonPrimitive.content,
        )
        assertNull("DeepSeek must NOT receive Gemini historical reasoning_content", dsMsgs[3].jsonObject["reasoning_content"])
    }

    @Test
    fun googleAndClaudeProvidersStripUnsignedCrossModelHistoricalReasoning() {
        val dsUuid = Uuid.random()
        val dsHistory = UIMessage(
            role = MessageRole.ASSISTANT,
            modelId = dsUuid,
            parts = listOf(
                UIMessagePart.Reasoning("Foreign unsigned DS thought"),
                UIMessagePart.Text("DS visible answer"),
            ),
        )
        val signedGeminiHistory = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning(
                    reasoning = "Signed Gemini thought",
                    metadata = GoogleThoughtMetadata(thoughtSignature = "sig_gem_1").toMetadata(),
                ),
                UIMessagePart.Text("Gemini visible answer"),
            ),
        )
        val signedClaudeHistory = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning(
                    reasoning = "Signed Claude thought",
                    metadata = ClaudeReasoningMetadata(signature = "sig_cla_1").toMetadata(),
                ),
                UIMessagePart.Text("Claude visible answer"),
            ),
        )

        // Google native provider
        val googleProvider = GoogleProvider(client)
        val googleMethod = GoogleProvider::class.java.getDeclaredMethod(
            "buildCompletionRequestBody",
            List::class.java,
            TextGenerationParams::class.java,
        ).apply { isAccessible = true }
        val googleBody = googleMethod.invoke(
            googleProvider,
            listOf(
                UIMessage.user("u1"),
                dsHistory,
                UIMessage.user("u2"),
                signedGeminiHistory,
                UIMessage.user("u3"),
            ),
            TextGenerationParams(
                model = Model(modelId = "gemini-4-argon"),
                modelIdByUuid = mapOf(dsUuid to "deepseek-reasoner"),
            ),
        ) as JsonObject
        val googleContents = googleBody["contents"]!!.jsonArray
        val googleDsParts = googleContents[1].jsonObject["parts"]!!.jsonArray
        assertFalse(googleDsParts.any { it.jsonObject["thought"]?.jsonPrimitive?.content == "true" })
        val googleGemParts = googleContents[3].jsonObject["parts"]!!.jsonArray
        assertTrue(googleGemParts.any { it.jsonObject["thought"]?.jsonPrimitive?.content == "true" })

        // Claude native provider
        val claudeProvider = ClaudeProvider(client)
        val claudeMethod = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessageRequest",
            ProviderSetting.Claude::class.java,
            List::class.java,
            TextGenerationParams::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val claudeBody = claudeMethod.invoke(
            claudeProvider,
            ProviderSetting.Claude(baseUrl = "https://example.invalid/v1", promptCaching = false),
            listOf(
                UIMessage.user("u1"),
                dsHistory,
                UIMessage.user("u2"),
                signedClaudeHistory,
                UIMessage.user("u3"),
            ),
            TextGenerationParams(
                model = Model(modelId = "claude-opus-4-6"),
                modelIdByUuid = mapOf(dsUuid to "deepseek-reasoner"),
            ),
            false,
        ) as JsonObject
        val claudeMsgs = claudeBody["messages"]!!.jsonArray
        val claudeDsContent = claudeMsgs[1].jsonObject["content"]!!.jsonArray
        assertFalse(claudeDsContent.any { it.jsonObject["type"]?.jsonPrimitive?.content == "thinking" })
        val claudeOwnContent = claudeMsgs[3].jsonObject["content"]!!.jsonArray
        assertTrue(claudeOwnContent.any { it.jsonObject["type"]?.jsonPrimitive?.content == "thinking" })
    }
}

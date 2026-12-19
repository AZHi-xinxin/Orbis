package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.providers.openai.REASONING_SCRUB_EXCLUDED_KEY
import me.rerere.ai.ui.ConfiguredModelReceipt
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ORBIS_HISTORICAL_REASONING_OPEN_TAG
import me.rerere.rikkahub.data.ai.projectHistoryReasoningIntoContext
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class OrbisHistoryReasoningToolTest {
    private val finishedTime = LocalDateTime(2026, 12, 16, 12, 0, 0)
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun contextProjectionIsolatesDifferentModelFamiliesWhileKeepingOwnFamily() {
        val dsUuid = Uuid.random()
        val gemUuid = Uuid.random()
        val lookup = mapOf(dsUuid to "deepseek-reasoner", gemUuid to "gemini-4-argon")

        val dsMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            modelId = dsUuid,
            finishedAt = finishedTime,
            parts = listOf(UIMessagePart.Reasoning("DS private drift thought"), UIMessagePart.Text("DS reply")),
        )
        val gemMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            modelId = gemUuid,
            finishedAt = finishedTime,
            parts = listOf(UIMessagePart.Reasoning("Gemini own thought"), UIMessagePart.Text("Gemini reply")),
        )
        val history = listOf(
            UIMessage.user("u1"),
            dsMsg,
            UIMessage.user("u2"),
            gemMsg,
            UIMessage.user("u3"),
        )

        val projectedForGemini = projectHistoryReasoningIntoContext(
            messages = history,
            enabled = true,
            targetModelId = "gemini-4-argon",
            targetModelUuid = gemUuid,
            modelIdLookup = lookup::get,
        )
        // DS turn must NOT be injected into text AND must have wire Reasoning stripped when targeting Gemini
        assertFalse(projectedForGemini[1].toText().contains(ORBIS_HISTORICAL_REASONING_OPEN_TAG))
        assertTrue(projectedForGemini[1].parts.none { it is UIMessagePart.Reasoning })
        assertEquals("DS reply", projectedForGemini[1].toText())
        // Gemini turn IS injected for Gemini
        assertTrue(projectedForGemini[3].toText().contains("Gemini own thought"))

        val projectedForDs = projectHistoryReasoningIntoContext(
            messages = history,
            enabled = true,
            targetModelId = "deepseek-reasoner",
            targetModelUuid = dsUuid,
            modelIdLookup = lookup::get,
        )
        // DS turn IS injected for DS, Gemini turn is NOT
        assertTrue(projectedForDs[1].toText().contains("DS private drift thought"))
        assertFalse(projectedForDs[3].toText().contains("Gemini own thought"))
        assertTrue(projectedForDs[3].parts.none { it is UIMessagePart.Reasoning })
    }

    @Test
    fun toolSupportsSingleMultiAllScopesAndReversibleReplaceRestore() = runBlocking {
        val assistantId = Uuid.random()
        val otherAssistantId = Uuid.random()
        val dsUuid = Uuid.random()
        val gemUuid = Uuid.random()
        val lookup = mapOf(dsUuid to "deepseek-reasoner", gemUuid to "gemini-4-argon")

        val dsMsg1 = UIMessage(
            role = MessageRole.ASSISTANT,
            modelId = dsUuid,
            finishedAt = finishedTime,
            configuredModelReceipt = ConfiguredModelReceipt(assistantId.toString(), "c1", "p", "deepseek-reasoner", "OpenAI compatible"),
            parts = listOf(
                UIMessagePart.Reasoning(
                    reasoning = "原始 DS 漂移思考链：我怀疑压缩太多了",
                    metadata = buildJsonObject { put(REASONING_SCRUB_EXCLUDED_KEY, true) },
                ),
                UIMessagePart.Text("第一段回复"),
            ),
        )
        val unfinishedMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            modelId = gemUuid,
            finishedAt = null,
            parts = listOf(UIMessagePart.Reasoning("正在流式生成中的思考"), UIMessagePart.Text("半截")),
        )
        val dsMsg2 = UIMessage(
            role = MessageRole.ASSISTANT,
            modelId = dsUuid,
            finishedAt = finishedTime,
            parts = listOf(UIMessagePart.Reasoning("窗口二的 DS 思考链内容"), UIMessagePart.Text("窗口二回复")),
        )
        val gemMsg2 = UIMessage(
            role = MessageRole.ASSISTANT,
            modelId = gemUuid,
            finishedAt = finishedTime,
            parts = listOf(UIMessagePart.Reasoning("窗口二的 Gemini 思考"), UIMessagePart.Text("窗口二 Gemini 回复")),
        )

        val conv1 = Conversation(
            id = Uuid.random(),
            assistantId = assistantId,
            title = "主窗口",
            messageNodes = listOf(
                MessageNode.of(UIMessage.user("早安")),
                MessageNode.of(dsMsg1),
                MessageNode.of(UIMessage.user("继续")),
                MessageNode.of(unfinishedMsg),
            ),
        )
        val conv2 = Conversation(
            id = Uuid.random(),
            assistantId = assistantId,
            title = "副窗口",
            messageNodes = listOf(
                MessageNode.of(UIMessage.user("聊聊昨天")),
                MessageNode.of(dsMsg2),
                MessageNode.of(UIMessage.user("换个模型")),
                MessageNode.of(gemMsg2),
            ),
        )
        val foreignConv = Conversation(
            id = Uuid.random(),
            assistantId = otherAssistantId,
            title = "别的助手窗口",
            messageNodes = listOf(MessageNode.of(dsMsg2)),
        )

        val store = linkedMapOf(conv1.id to conv1, conv2.id to conv2, foreignConv.id to foreignConv)
        val host = object : OrbisHistoryReasoningHost {
            override suspend fun listAssistantConversations(limit: Int): List<Conversation> =
                store.values.filter { it.assistantId == assistantId }.take(limit)

            override suspend fun readConversation(conversationId: Uuid): Conversation? = store[conversationId]

            override suspend fun applyMessageReasoningTransform(
                conversationId: Uuid,
                messageId: Uuid,
                transform: (UIMessage) -> UIMessage,
            ): UIMessage {
                val conv = store[conversationId] ?: error("missing")
                var updatedMsg: UIMessage? = null
                val nextNodes = conv.messageNodes.map { node ->
                    if (node.currentMessage.id != messageId) node
                    else {
                        val patched = transform(node.currentMessage)
                        updatedMsg = patched
                        node.copy(messages = node.messages.map { if (it.id == messageId) patched else it })
                    }
                }
                val result = requireNotNull(updatedMsg)
                store[conversationId] = conv.copy(messageNodes = nextNodes)
                return result
            }
        }

        val tool = createOrbisHistoryReasoningTool(
            assistantId = assistantId,
            currentConversationId = conv1.id,
            currentModelId = "gemini-4-argon",
            modelIdLookup = lookup::get,
            host = host,
        )

        suspend fun call(args: kotlinx.serialization.json.JsonObject) =
            json.parseToJsonElement((tool.execute(args).single() as UIMessagePart.Text).text).jsonObject

        // 1. list_conversations sees only own assistant windows & accurate counts (skips unfinished turn!)
        val listConvs = call(buildJsonObject { put("action", "list_conversations") })
        assertEquals("ok", listConvs["status"]!!.jsonPrimitive.content)
        assertEquals(2, listConvs["total_conversations"]!!.jsonPrimitive.int)
        val conv1Meta = listConvs["conversations"]!!.jsonArray.first { it.jsonObject["conversation_id"]!!.jsonPrimitive.content == conv1.id.toString() }.jsonObject
        assertEquals(1, conv1Meta["reasoning_message_count"]!!.jsonPrimitive.int)
        assertEquals(1, conv1Meta["model_families"]!!.jsonObject["deepseek"]!!.jsonPrimitive.int)

        // 2. list with scope=all + model_family=deepseek finds both DS messages across both windows, skips Gemini & unfinished
        val listAllDs = call(buildJsonObject {
            put("action", "list")
            put("scope", "all")
            put("model_family", "deepseek")
        })
        assertEquals(2, listAllDs["total_matches"]!!.jsonPrimitive.int)

        // 3. list with multi-select conversation_ids rejects foreign assistant window
        val rejectedForeign = call(buildJsonObject {
            put("action", "list")
            put("conversation_ids", buildJsonArray { add(JsonPrimitive(foreignConv.id.toString())) })
        })
        assertEquals("rejected", rejectedForeign["status"]!!.jsonPrimitive.content)
        assertEquals("conversation_access_denied", rejectedForeign["error"]!!.jsonPrimitive.content)

        // 4. batch read across both windows
        val batchRead = call(buildJsonObject {
            put("action", "read")
            put("targets", JsonArray(listOf(
                buildJsonObject { put("message_id", dsMsg1.id.toString()) },
                buildJsonObject {
                    put("conversation_id", conv2.id.toString())
                    put("message_id", dsMsg2.id.toString())
                },
            )))
        })
        assertEquals(2, batchRead["count"]!!.jsonPrimitive.int)
        assertTrue(batchRead["items"]!!.jsonArray[0].jsonObject["reasoning_parts"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("原始 DS 漂移思考链"))

        // 5. replace twice -> keeps TRUE original backup & clears manual scrub exclusion
        assertTrue(tool.needsApproval(buildJsonObject { put("action", "replace") }))
        val rep1 = call(buildJsonObject {
            put("action", "replace")
            put("message_id", dsMsg1.id.toString())
            put("new_reasoning", "温和且清醒的新思考链 v1")
            put("reason", "修正过度焦虑")
        })
        assertEquals("replaced", rep1["status"]!!.jsonPrimitive.content)
        assertTrue(rep1["backup_preserved"]!!.jsonPrimitive.boolean)

        val rep2 = call(buildJsonObject {
            put("action", "replace")
            put("message_id", dsMsg1.id.toString())
            put("new_reasoning", "温和且清醒的新思考链 v2")
        })
        assertEquals("replaced", rep2["status"]!!.jsonPrimitive.content)
        val afterEdit = store[conv1.id]!!.currentMessages.single { it.id == dsMsg1.id }
            .parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("温和且清醒的新思考链 v2", afterEdit.reasoning)
        assertFalse(afterEdit.metadata?.containsKey(REASONING_SCRUB_EXCLUDED_KEY) == true)

        // 6. restore recovers the TRUE original DS reasoning (not v1!)
        val restored = call(buildJsonObject {
            put("action", "restore")
            put("message_id", dsMsg1.id.toString())
        })
        assertEquals("restored", restored["status"]!!.jsonPrimitive.content)
        val afterRestore = store[conv1.id]!!.currentMessages.single { it.id == dsMsg1.id }
            .parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("原始 DS 漂移思考链：我怀疑压缩太多了", afterRestore.reasoning)
        assertFalse(afterRestore.metadata?.containsKey(ORBIS_ORIGINAL_REASONING_KEY) == true)

        // 7. replace refuses unfinished/active message
        val rejectUnfinished = call(buildJsonObject {
            put("action", "replace")
            put("message_id", unfinishedMsg.id.toString())
            put("new_reasoning", "不应允许")
        })
        assertEquals("rejected", rejectUnfinished["status"]!!.jsonPrimitive.content)
        assertEquals("active_or_unfinished_message", rejectUnfinished["error"]!!.jsonPrimitive.content)
    }
}

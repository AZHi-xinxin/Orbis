package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.orbis.agentwork.discoveryTool
import me.rerere.rikkahub.data.orbis.community.CommunityHintPreferences
import me.rerere.rikkahub.data.orbis.community.communityHintReport
import me.rerere.rikkahub.data.orbis.community.communityUuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class OrbisToolErgonomicsFixTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `community feed hint prompt clarifies post UUID instead of literal target=post and uuid error is actionable`() {
        val hints = buildJsonObject {
            put("group_mention_count", 0)
            put("feed_mention_count", 1)
            put("feed_items", buildJsonArray {
                add(buildJsonObject {
                    put("post", "11111111-2222-4333-8444-555555555555")
                    put("after_sequence", 42)
                })
            })
        }
        val prompt = communityHintReport(hints, CommunityHintPreferences(groups = true, feed = true))
        assertTrue(prompt.contains("target=条目中的post字段UUID"))
        assertFalse(prompt.contains("target=post,"))

        val err = runCatching { communityUuid("post") }.exceptionOrNull()
        assertTrue(err is IllegalArgumentException)
        assertTrue(err!!.message!!.contains("不要传字段名如 post/room/id"))
    }

    @Test
    fun `orbis_history_reasoning maps storage missing-message IllegalStateException to clean structured rejection`() = runBlocking {
        val assistantId = Uuid.random()
        val convId = Uuid.random()
        val host = object : OrbisHistoryReasoningHost {
            override suspend fun listAssistantConversations(limit: Int): List<Conversation> = emptyList()
            override suspend fun readConversation(conversationId: Uuid): Conversation? = null
            override suspend fun applyMessageReasoningTransform(
                conversationId: Uuid,
                messageId: Uuid,
                transform: (UIMessage) -> UIMessage,
            ): UIMessage = error("reasoning_edit_message_missing")
        }
        val tool = createOrbisHistoryReasoningTool(
            assistantId = assistantId,
            currentConversationId = convId,
            currentModelId = "gemini-4-carbon",
            modelIdLookup = { null },
            host = host,
        )
        val out = (tool.execute(buildJsonObject {
            put("action", "replace")
            put("message_id", Uuid.random().toString())
            put("new_reasoning", "测试自然思考")
        }).single() as UIMessagePart.Text).text
        val parsed = json.parseToJsonElement(out).jsonObject
        assertEquals("rejected", parsed["status"]!!.jsonPrimitive.content)
        assertEquals("message_not_found", parsed["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun `orbis_tool_discover tolerates explicit null on optional query and offset while rejecting unknown keys`() = runBlocking {
        val sample = Tool(name = "orbis_schedule_list", description = "查询课表", execute = { emptyList() })
        val discover = discoveryTool(catalog = { listOf(sample) })

        val okResp = json.parseToJsonElement(
            (discover.execute(buildJsonObject {
                put("query", "课表")
                put("name", JsonNull)
                put("offset", JsonNull)
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertTrue(okResp["ok"]!!.jsonPrimitive.boolean)
        assertEquals(1, okResp["matches"]!!.jsonPrimitive.content.toInt())

        val badResp = json.parseToJsonElement(
            (discover.execute(buildJsonObject {
                put("unknown_key", JsonNull)
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertFalse(badResp["ok"]!!.jsonPrimitive.boolean)
    }
}

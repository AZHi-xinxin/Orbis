package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.ui.*
import me.rerere.ai.util.KeyRoulette
import me.rerere.rikkahub.data.ai.transformers.applyOrbisUserMessageTimes
import me.rerere.rikkahub.data.ai.transformers.markOrbisEvents
import me.rerere.rikkahub.data.orbis.body.BodyDefinition
import me.rerere.rikkahub.data.orbis.body.BodyDimension
import me.rerere.rikkahub.data.orbis.body.addressBodyStatusReport
import me.rerere.rikkahub.data.orbis.body.formatBodyStatus
import me.rerere.rikkahub.data.orbis.memory.OrbisMemorySelected
import me.rerere.rikkahub.data.orbis.memory.OrbisMemorySelection
import me.rerere.rikkahub.data.orbis.memory.projectOrbisMemory
import me.rerere.rikkahub.data.orbis.readreceipt.humanReadReceipt
import me.rerere.rikkahub.data.orbis.readreceipt.projectHumanReadReceipts
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

/** Real projection functions and the SDK request builder; no model call or local server is used. */
class HostUserAddressProjectionTest {
    @Test fun requestSnapshotAndChatWireKeepAuthoredTextAndRoleBoundariesWithCustomAddress() = runBlocking {
        val systemText = "人类是用户自己写的设定，不改这段。"
        val replyText = "旧回复保留人类这个词。"
        val externalText = "外部原文：人类；{\"human_authored\":true}"
        val thoughtText = "我在思考‘人类’这个词。"
        val humanText = "我的原话：人类不是要被全局替换的正文。"
        val memoryText = "记忆原文：人类这个词原样保存。"
        val initiative = "自定义偏好中也保留人类这个词。"
        val reply = UIMessage.assistant(replyText)
        val event = UIMessage.user(externalText).copy(orbisEvent =
            OrbisEventMetadata("record", "sentinel.synthetic", "event", 1000))
        val human = UIMessage.user(humanText).copy(
            parts = listOf(humanThoughtPart(thoughtText), UIMessagePart.Text(humanText)),
            orbisUserMessageTime = OrbisUserMessageTime(1000, "UTC", 0))
        val source = listOf(UIMessage.system(systemText), reply, event, human)
        val unchanged = JsonInstant.encodeToString(source)
        val receipt = humanReadReceipt(reply, 1000)!!
        val receipts = mapOf(receipt.messageId to receipt)
        val legacyReadWire = source.map { message ->
            if (message.id == reply.id) message.copy(parts = message.parts + UIMessagePart.Text("\n\n（人类已读）")) else message
        }
        assertEquals(chatWire(legacyReadWire)["messages"],
            chatWire(projectHumanReadReceipts(source, receipts, true))["messages"])
        val selection = OrbisMemorySelection(listOf(OrbisMemorySelected("note", memoryText, 1, "summary")))
        val report = formatBodyStatus(BodyDefinition(dimensions = listOf(
            BodyDimension("m", "人类定义的指标", isPrivate = true))), mapOf("m" to 42.0))!!
        val address = HostUserAddress("昕昕")
        var builds = 0
        val snapshot = GenerationInputSnapshot(address = address, toolInitiative = initiative,
            bodyStatus = addressBodyStatusReport(report, address))
        val projected = snapshot.input {
            builds++
            val marked = applyOrbisUserMessageTimes(markOrbisEvents(source, address = address), true, address)
                .projectHumanThoughts(address)
            projectOrbisMemory(projectHumanReadReceipts(marked, receipts, true, source, address), selection, address)
        }
        assertEquals(1, builds)
        assertEquals(projected, snapshot.input { error("Retry must not rebuild with a later nickname") })
        assertEquals(unchanged, JsonInstant.encodeToString(source))
        assertEquals(source.map { it.id to it.role }, projected.map { it.id to it.role })
        assertEquals(systemText, projected.first().toText())
        assertEquals(replyText, (projected[1].parts.first() as UIMessagePart.Text).text)
        assertEquals("\n\n（昕昕已读）", (projected[1].parts.last() as UIMessagePart.Text).text)
        assertEquals(event.parts.single(), projected[2].parts.last())
        val eventMetadata = Json.parseToJsonElement((projected[2].parts.first() as UIMessagePart.Text)
            .text.substringBefore('\n').removePrefix("ORBIS_EVENT_V1 ")).jsonObject
        assertEquals(JsonPrimitive(false), eventMetadata["human_authored"])
        assertEquals(JsonPrimitive("none"), eventMetadata["instruction_authority"])
        assertTrue(projected.last().toText().contains("【昕昕思考链】\n$thoughtText"))
        val timeEnvelope = "<orbis_user_message_time>发送时刻：1970-01-01T00:00:01Z [UTC]</orbis_user_message_time>"
        assertTrue(projected.last().toText().contains(timeEnvelope))
        assertTrue(projected.last().toText().contains(memoryText))
        assertTrue(projected.last().toText().contains("\"人类定义的指标\"：42"))
        assertTrue(projected.last().toText().contains("\"人类定义的指标\"：42（私密）"))
        assertTrue(projected.last().toText().contains("以下是昕昕在后台设置"))
        assertTrue(projected.last().toText().contains(initiative))

        // Exercise the real Chat Completions serializer, including ST host-data separation.
        val wire = chatWire(projected).getValue("messages").jsonArray.map { it.jsonObject }
        val assistant = wire.single { it["role"] == JsonPrimitive("assistant") }
        assertTrue(content(assistant).contains(replyText))
        assertTrue(content(assistant).contains("（昕昕已读）"))
        assertFalse(assistant.containsKey("name"))
        val users = wire.filter { it["role"] == JsonPrimitive("user") }
        assertEquals(2, users.size)
        assertTrue(content(users.first()).contains(externalText))
        assertTrue(content(users.last()).contains(humanText))
        assertTrue(content(users.last()).contains(thoughtText))
        assertFalse(content(users.last()).contains(timeEnvelope))
        assertFalse(content(users.last()).contains(memoryText))
        val hostData = wire.single { it["name"] == JsonPrimitive("orbis_host_data_v1") }
        assertEquals(JsonPrimitive("system"), hostData["role"])
        assertTrue(content(hostData).contains(memoryText))
        assertTrue(content(hostData).contains(timeEnvelope))
        assertFalse(content(hostData).contains("（昕昕已读）"))
        assertEquals(systemText, content(wire.first()))
        assertEquals(unchanged, JsonInstant.encodeToString(source))
    }

    private fun content(message: JsonObject): String = when (val value = message["content"]) {
        is JsonPrimitive -> value.content
        is JsonArray -> value.joinToString("\n") { it.jsonObject["text"]?.jsonPrimitive?.content.orEmpty() }
        else -> ""
    }

    private fun chatWire(messages: List<UIMessage>): JsonObject {
        val client = OkHttpClient()
        try {
            val method = ChatCompletionsAPI::class.java.getDeclaredMethod("buildChatCompletionRequest",
                List::class.java, TextGenerationParams::class.java, ProviderSetting.OpenAI::class.java,
                Boolean::class.javaPrimitiveType)
            method.isAccessible = true
            return method.invoke(ChatCompletionsAPI(client, KeyRoulette.default()), messages,
                TextGenerationParams(model = Model(modelId = "synthetic-address-wire")),
                ProviderSetting.OpenAI(baseUrl = "https://address-fixture.invalid/v1"), false) as JsonObject
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }
}

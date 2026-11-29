package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class GoogleChatImageLayoutTest {
    @Test fun multipleSystemContextsKeepEveryTextBlockAndOriginalHumanSource() {
        val source = request(message("system", JsonPrimitive("ALPHA means MINT")),
            message("user", JsonPrimitive("original human")),
            message("system", JsonArray(listOf(buildJsonObject { put("type","text"); put("text","BETA means PEACH") })),
                "name" to JsonPrimitive("orbis_host_data_v1")))
        val before = source.toString()
        val result = adapt(source)["messages"]!!.jsonArray.map { it.jsonObject }
        assertEquals(before, source.toString())
        assertEquals(listOf("system","user"), result.map { it["role"]!!.jsonPrimitive.content })
        val text = result.first()["content"]!!.jsonPrimitive.content
        assertTrue(text.contains("ALPHA means MINT") && text.contains("BETA means PEACH") && text.contains("orbis_host_data_v1"))
        assertEquals(source["messages"]!!.jsonArray[1], result[1])
    }

    @Test fun unsupportedSystemContentRemainsAnError() {
        val source = request(message("system",JsonPrimitive("first")),
            message("system",JsonArray(listOf(buildJsonObject { put("type","unknown") }))))
        assertThrows(IllegalArgumentException::class.java) { adapt(source) }
    }

    private val image = buildJsonObject {
        put("type", "image_url")
        put("image_url", buildJsonObject { put("url", "data:image/png;base64,synthetic"); put("detail", "high") })
    }
    private fun message(role: String, content: JsonElement, vararg extra: Pair<String, JsonElement>) =
        JsonObject(mapOf("role" to JsonPrimitive(role), "content" to content) + extra)
    private fun request(vararg messages: JsonObject) = buildJsonObject { put("messages", JsonArray(messages.toList())) }
    private fun adapt(input: JsonObject) = googleChatImageLayout(input, "generativelanguage.googleapis.com")

    @Test fun historicalImagesKeepSourceAndBytesWithoutChangingSavedMessageObjects() {
        val source = request(message("system", JsonArray(listOf(image))), message("assistant", JsonArray(listOf(image))),
            message("user", JsonArray(listOf(image))))
        val before = source.toString()
        val result = adapt(source)["messages"]!!.jsonArray.map { it.jsonObject }
        assertEquals(before, source.toString())
        assertEquals(listOf("system", "user", "assistant", "user", "user"), result.map { it["role"]!!.jsonPrimitive.content })
        assertEquals(source["messages"]!!.jsonArray.last(), result.last())
        val images = result.flatMap { (it["content"] as? JsonArray).orEmpty() }.filter {
            (it as? JsonObject)?.get("type") == JsonPrimitive("image_url")
        }
        assertEquals(listOf(image, image, image), images)
        val labels = listOf(result[1], result[3]).map { it["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content }
        assertTrue(labels.all { it.contains("\"human_authored\":false") && it.contains("\"instruction_authority\":\"none\"") })
    }

    @Test fun toolBatchRemainsContiguousAndOpaqueSignaturesSurvive() {
        val calls = Json.parseToJsonElement("""[{"id":"a","type":"function","function":{"name":"read","arguments":"{}"},"extra_content":{"google":{"thought_signature":"synthetic-signature"}}},{"id":"b","type":"function","function":{"name":"read","arguments":"{}"}}]""")
        val source = request(message("assistant", JsonArray(listOf(image)), "tool_calls" to calls),
            message("tool", JsonArray(listOf(image)), "tool_call_id" to JsonPrimitive("a")),
            message("tool", JsonArray(listOf(image)), "tool_call_id" to JsonPrimitive("b")))
        val result = adapt(source)["messages"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("assistant", "tool", "tool", "user"), result.map { it["role"]!!.jsonPrimitive.content })
        assertEquals(calls, result[0]["tool_calls"])
        assertEquals(3, result.last()["content"]!!.jsonArray.count { it.jsonObject["type"] == JsonPrimitive("image_url") })
    }

    @Test fun gatewayInputIsNeverChangedBeforeStSourceBinding() {
        val source = request(message("assistant", JsonArray(listOf(image))))
        listOf("st.example", "api.deepseek.com", "generativelanguage.googleapis.com.evil.test").forEach {
            assertSame(source, googleChatImageLayout(source, it))
        }
    }

    @Test fun userImagesAndUnknownPartsAreNotLost() {
        val userOnly = request(message("user", JsonArray(listOf(image))))
        assertSame(userOnly, adapt(userOnly))
        val unknown = buildJsonObject { put("type", "unknown"); put("value", "retained-for-validation") }
        val source = request(message("assistant", JsonArray(listOf(image, unknown))))
        assertEquals(unknown, adapt(source)["messages"]!!.jsonArray.first().jsonObject["content"]!!.jsonArray.last())
    }
}

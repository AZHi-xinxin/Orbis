package me.rerere.rikkahub.data.orbis.observation

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.PrefixObservation
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import me.rerere.rikkahub.data.ai.GenerationInputSnapshot
import me.rerere.rikkahub.data.ai.projectToolInitiative
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

private const val INITIATIVE_MARKER = "[Orbis工具主动性]"
private fun initiativePart(value: String) = UIMessagePart.Text("$INITIATIVE_MARKER\n$value", buildJsonObject {
    put("source", "orbis_tool_initiative")
    put("orbis_tool_initiative_projection", "v1")
    put("request_only", true)
    put("human_authored", false)
    put("instruction_authority", "none")
})

/** Real SDK serializers with hand-built host metadata; no app projector or network dependency. */
@RunWith(Parameterized::class)
class ToolInitiativeProviderWireTest(private val protocol: String) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun protocols() = listOf("chat", "responses", "claude", "google")
    }
    private val wire = InitiativeWire(protocol)
    private val main = UIMessage.system("synthetic stable instructions")
    private val human = UIMessage.user("synthetic current human query")
    private val stored = listOf(main, UIMessage.user("synthetic earlier query"),
        UIMessage.assistant("synthetic earlier reply"), human)

    private fun withInitiative(value: String) = stored.dropLast(1) + human.copy(
        parts = human.parts + initiativePart(value))

    @Test fun changingInitiativePreservesHumanQueryAndPreparedHistoryPrefix() {
        val baseline = wire.request(stored)
        val a = wire.request(withInitiative("synthetic-preference-A"))
        val b = wire.request(withInitiative("synthetic-preference-B"))
        assertEquals(wire.system(baseline), wire.system(a))
        assertEquals(wire.system(a), wire.system(b))
        assertEquals(JsonArray(wire.authoredMessages(baseline).dropLast(1)),
            JsonArray(wire.authoredMessages(a).dropLast(1)))
        assertEquals(JsonArray(wire.authoredMessages(a).dropLast(1)),
            JsonArray(wire.authoredMessages(b).dropLast(1)))
        if (protocol == "chat") {
            assertEquals(wire.authoredMessages(baseline), wire.authoredMessages(a))
            assertEquals(wire.authoredMessages(a), wire.authoredMessages(b))
            val host = wire.hostMessages(a).single()
            assertEquals("system", host.jsonObject["role"]!!.jsonPrimitive.content)
            assertEquals(host, wire.messages(a)[wire.messages(a).lastIndex - 1])
            assertNotEquals(wire.hostMessages(a), wire.hostMessages(b))
            assertFalse(wire.messages(a).last().toString().contains(INITIATIVE_MARKER))
        } else {
            assertTrue(wire.authoredMessages(a).last().toString().contains(INITIATIVE_MARKER))
            assertNotEquals(wire.authoredMessages(a).last(), wire.authoredMessages(b).last())
        }
        assertEquals(1, INITIATIVE_MARKER.toRegex(RegexOption.LITERAL).findAll(a.toString()).count())
        assertFalse(wire.system(a).contains(INITIATIVE_MARKER))
        assertEquals("synthetic current human query", human.toText())
        assertFalse(stored.any { it.toText().contains(INITIATIVE_MARKER) })
    }

    @Test fun textPrefixAndIncompleteMetadataNeverReclassifyHumanAuthoredText() {
        val part = initiativePart("synthetic authored example")
        val tag = part.metadata!!
        val invalid = listOf(part.copy(metadata = null)) + tag.keys.map { key ->
            part.copy(metadata = JsonObject(tag - key))
        } + listOf(
            part.copy(metadata = JsonObject(tag + ("source" to JsonPrimitive("other_source")))),
            part.copy(metadata = JsonObject(tag + ("orbis_tool_initiative_projection" to JsonPrimitive("v2")))),
            part.copy(metadata = JsonObject(tag + ("human_authored" to JsonPrimitive(true)))),
            part.copy(metadata = JsonObject(tag + ("request_only" to JsonPrimitive(false)))),
            part.copy(metadata = JsonObject(tag + ("instruction_authority" to JsonPrimitive("system")))),
        )
        for (authored in invalid) {
            val result = wire.request(listOf(main, human.copy(parts = human.parts + authored)))
            assertTrue(wire.hostMessages(result).isEmpty())
            assertEquals(1, wire.messages(result).count { message ->
                message.jsonObject["role"]?.jsonPrimitive?.content == "user"
            })
            assertTrue(wire.messages(result).last().toString().contains(INITIATIVE_MARKER))
            assertFalse(wire.system(result).contains(INITIATIVE_MARKER))
        }
    }

    @Test fun automaticToolContinuationKeepsInitiativeAndEarlierWireBytesFrozen() = runTest {
        val snapshot = GenerationInputSnapshot(toolInitiative = "synthetic frozen tool initiative")
        val first = wire.request(snapshot.input { stored })
        val call = UIMessagePart.Tool("synthetic-initiative-call", "synthetic_tool", "{\"n\":1}")
        val response = UIMessage.assistant("").copy(parts = listOf(call))
        val completed = call.copy(output = listOf(UIMessagePart.Text("synthetic tool output")),
            approvalState = ToolApprovalState.Auto)
        snapshot.appendCompletedResponse(response, listOf(completed))
        val continued = wire.request(snapshot.input { error("A tool step must not rebuild the initial input") })
        assertEquals(wire.system(first), wire.system(continued))
        assertEquals(wire.messages(first), JsonArray(wire.messages(continued).take(wire.messages(first).size)))
        assertTrue(wire.messages(continued).size > wire.messages(first).size)
        assertEquals(1, INITIATIVE_MARKER.toRegex(RegexOption.LITERAL).findAll(continued.toString()).count())
        assertTrue(continued.toString().contains("synthetic tool output"))
        assertEquals("synthetic current human query", human.toText())
    }

    @Test fun eventAndSyntheticOnlyFallbackPreserveSystemAndSeparateChatRecallQuery() {
        val event = UIMessage.user("synthetic external event body").copy(orbisEvent =
            OrbisEventMetadata("synthetic-record", "external.synthetic", "synthetic-event", 1L))
        val synthetic = UIMessage.user("synthetic automatic trigger").copy(isSynthetic = true)
        for (trigger in listOf(event, synthetic)) {
            val original = listOf(main, trigger)
            val projected = projectToolInitiative(original, "synthetic event preference")
            val baseline = wire.request(original)
            val actual = wire.request(projected)
            assertEquals(wire.system(baseline), wire.system(actual))
            assertEquals(original.map { it.id }, projected.map { it.id })
            assertEquals(original.map { it.role }, projected.map { it.role })
            assertEquals(trigger.parts, projected.last().parts.dropLast(1))
            assertEquals(trigger.orbisEvent, projected.last().orbisEvent)
            assertSame(main, projected.first())
            assertEquals(1, INITIATIVE_MARKER.toRegex(RegexOption.LITERAL).findAll(actual.toString()).count())
            if (protocol == "chat") {
                assertEquals(wire.authoredMessages(baseline), wire.authoredMessages(actual))
                assertEquals(1, wire.hostMessages(actual).size)
                assertEquals("system", wire.hostMessages(actual).single().jsonObject["role"]!!.jsonPrimitive.content)
                assertFalse(wire.messages(actual).last().toString().contains(INITIATIVE_MARKER))
            } else {
                assertEquals(wire.messages(baseline).size, wire.messages(actual).size)
                assertEquals(JsonArray(wire.messages(baseline).dropLast(1)),
                    JsonArray(wire.messages(actual).dropLast(1)))
                assertTrue(wire.messages(actual).last().toString().contains(INITIATIVE_MARKER))
            }
            assertEquals(1, trigger.parts.size)
        }
    }

    @Test fun completedToolCarrierDoesNotFabricateHumanOrSplitTheCallResultPair() {
        val call = UIMessagePart.Tool("synthetic-no-human-call", "synthetic_tool", "{\"keep_recent\":0}")
        val completed = call.copy(output = listOf(UIMessagePart.Text("synthetic committed result")),
            approvalState = ToolApprovalState.Auto)
        val bubble = UIMessage.assistant("").copy(parts = listOf(completed))
        val base = listOf(main, UIMessage.assistant("synthetic current summary"), bubble)
        val projected = base.dropLast(1) + bubble.copy(parts = listOf(
            completed.copy(output = completed.output + initiativePart("synthetic post-summary initiative"))))
        val original = wire.request(base)
        val actual = wire.request(projected)
        assertEquals(wire.system(original), wire.system(actual))
        assertEquals(wire.messages(original).size, wire.messages(actual).size)
        assertEquals(JsonArray(wire.messages(original).dropLast(1)), JsonArray(wire.messages(actual).dropLast(1)))
        assertFalse(wire.messages(actual).any {
            it.jsonObject["role"]?.jsonPrimitive?.content == "user" && when (protocol) {
                "claude" -> !it.toString().contains("tool_result")
                "google" -> !it.toString().contains("functionResponse")
                else -> true
            }
        })
        assertTrue(wire.messages(actual).last().toString().contains(INITIATIVE_MARKER))
        assertTrue(wire.messages(actual).last().toString().contains("synthetic committed result"))
        assertEquals(listOf(completed), bubble.parts)
        assertEquals(1, INITIATIVE_MARKER.toRegex(RegexOption.LITERAL).findAll(actual.toString()).count())
    }
}

/** Provenance is a fixed label only; initiative content and preference values stay out of reports. */
class ToolInitiativePrefixDiagnosticsTest {
    @Test fun chatProbeAttributesExactSerializedInitiativeToAllowlistedSource() {
        val fixture = InitiativeWire("chat")
        fun projected(value: String) = listOf(UIMessage.system("synthetic instructions"),
            UIMessage.user("synthetic human").copy(parts = listOf(UIMessagePart.Text("synthetic human"), initiativePart(value))))
        val layout = Class.forName("me.rerere.ai.util.HostMemoryChatLayoutKt")
            .declaredMethods.single { it.name == "chatCompletionsHostMemoryLayout" }
        val hints = Class.forName("me.rerere.ai.provider.providers.openai.PrefixSourceHintsKt")
            .declaredMethods.single { it.name == "prefixSystemSourceHints" }
        val probeClass = Class.forName("me.rerere.ai.provider.providers.openai.DeepSeekPrefixProbe")
        val probe = probeClass.getDeclaredConstructor().newInstance()
        val observe = probeClass.getDeclaredMethod("observe", String::class.java, JsonObject::class.java, Map::class.java)
        fun read(value: String): PrefixObservation {
            val messages = projected(value)
            return observe.invoke(probe, "synthetic-slot", fixture.request(messages),
                hints.invoke(null, layout.invoke(null, messages))) as PrefixObservation
        }
        read("synthetic-preference-private-A")
        val report = read("synthetic-preference-private-B")
        assertEquals(listOf("tool_initiative"), report.firstChangedSources)
        assertEquals(listOf("tool_initiative"), report.previousChangedSources)
        assertFalse(Json.encodeToString(report).contains("synthetic-preference-private"))
    }

    @Test fun claudeProbeAttributesContentBlocksWithoutExportingInitiativeText() {
        val fixture = InitiativeWire("claude")
        val probeClass = Class.forName("me.rerere.ai.provider.providers.claude.ClaudePrefixProbe")
        val probe = probeClass.getDeclaredConstructor().newInstance()
        val observe = probeClass.getDeclaredMethod("observe", String::class.java, JsonObject::class.java,
            Request::class.java, List::class.java)
        fun read(value: String): PrefixObservation {
            val messages = listOf(UIMessage.system("synthetic instructions"),
                UIMessage.user("synthetic human").copy(parts = listOf(UIMessagePart.Text("synthetic human"), initiativePart(value))))
            return observe.invoke(probe, "synthetic-slot", fixture.request(messages),
                Request.Builder().url("https://example.invalid/v1/messages").build(), messages) as PrefixObservation
        }
        read("synthetic-preference-private-A")
        val report = read("synthetic-preference-private-B")
        val native = checkNotNull(report.nativeCache)
        assertEquals(listOf("tool_initiative"), native.contentChangedSources)
        assertEquals(listOf("tool_initiative"), native.contentPreviousChangedSources)
        assertFalse(Json.encodeToString(report).contains("synthetic-preference-private"))
    }
}

private class InitiativeWire(private val protocol: String) {
    private val client = OkHttpClient.Builder().addInterceptor {
        error("Network access is forbidden in initiative serialization tests")
    }.build()
    private val params = TextGenerationParams(model = Model(modelId = "synthetic-text-model"))

    fun request(messages: List<UIMessage>): JsonObject = when (protocol) {
        "chat" -> ChatCompletionsAPI::class.java.getDeclaredMethod("buildChatCompletionRequest", List::class.java,
            TextGenerationParams::class.java, ProviderSetting.OpenAI::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(ChatCompletionsAPI(client, KeyRoulette.default()), messages, params,
                ProviderSetting.OpenAI(baseUrl = "https://example.invalid/v1"), false) as JsonObject
        "responses" -> ResponseAPI::class.java.declaredMethods.single { method ->
            method.name.startsWith("buildRequestBody") && method.parameterTypes.toList() == listOf(
                ProviderSetting.OpenAI::class.java, List::class.java,
                TextGenerationParams::class.java, Boolean::class.javaPrimitiveType)
        }.apply { isAccessible = true }.invoke(ResponseAPI(client),
            ProviderSetting.OpenAI(baseUrl = "https://example.invalid/v1"), messages, params, false) as JsonObject
        "claude" -> ClaudeProvider::class.java.getDeclaredMethod("buildMessageRequest", ProviderSetting.Claude::class.java,
            List::class.java, TextGenerationParams::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            .invoke(ClaudeProvider(client), ProviderSetting.Claude(promptCaching = true), messages, params, false) as JsonObject
        "google" -> GoogleProvider::class.java.getDeclaredMethod("buildCompletionRequestBody", List::class.java,
            TextGenerationParams::class.java).apply { isAccessible = true }.invoke(GoogleProvider(client), messages, params) as JsonObject
        else -> error("unknown synthetic protocol")
    }

    fun messages(body: JsonObject): JsonArray = body[when (protocol) {
        "responses" -> "input"; "google" -> "contents"; else -> "messages"
    }]!!.jsonArray
    fun hostMessages(body: JsonObject) = messages(body).filter {
        protocol == "chat" && it.jsonObject["name"]?.jsonPrimitive?.content == "orbis_host_data_v1"
    }
    fun authoredMessages(body: JsonObject) = JsonArray(messages(body) - hostMessages(body).toSet())
    fun system(body: JsonObject): String = when (protocol) {
        "chat" -> JsonArray(authoredMessages(body).filter { it.jsonObject["role"]?.jsonPrimitive?.content == "system" }).toString()
        "responses" -> body["instructions"].toString()
        "claude" -> body["system"].toString()
        "google" -> body["systemInstruction"].toString()
        else -> error("unknown synthetic protocol")
    }
}

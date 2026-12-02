package me.rerere.rikkahub.data.ai.checkpoint

import io.modelcontextprotocol.kotlin.sdk.types.McpException
import kotlinx.serialization.json.*
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import me.rerere.rikkahub.data.ai.*
import me.rerere.rikkahub.data.ai.mcp.*
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

/** Real journal serialization/recovery and provider request serialization. No Android or network. */
class McpFailureCheckpointTest {
    private class Store : GenerationCheckpointStore {
        val data = mutableMapOf<Uuid, ByteArray>()
        override fun read(conversationId: Uuid) = data[conversationId]?.copyOf()
        override fun writeAtomic(conversationId: Uuid, bytes: ByteArray) { data[conversationId] = bytes.copyOf() }
        override fun delete(conversationId: Uuid) { data.remove(conversationId) }
    }
    private fun call(id: String) = UIMessagePart.Tool(id, "synthetic_tool", "{\"synthetic\":true}")
    private fun error() = classifyMcpToolFailure(McpException(-32031,
        "bare-secret 订单未支付", buildJsonObject { put("private", "DATA_SECRET") }), 400, listOf("bare-secret"))
    private fun payload(tool: UIMessagePart.Tool) = Json.parseToJsonElement((tool.output.single() as UIMessagePart.Text).text).jsonObject

    private class Fixture {
        val store = Store()
        val base = Conversation(assistantId = Uuid.random(), messageNodes = listOf(UIMessage.user("synthetic human").toMessageNode()))
        val journal = GenerationCheckpointJournal(store)
        val handle = journal.begin(base)
        val calls = listOf("completed", "failed", "not-dispatched").map { UIMessagePart.Tool(it, "synthetic_tool", "{}") }
        var response = UIMessage.assistant("").copy(parts = calls)
        var receiptsBeforeDiagnostic: JsonArray? = null
        fun checkpoint(transition: GenerationToolTransition? = null) = journal.checkpoint(handle, base.assistantId, 0,
            base.messageNodes + response.toMessageNode(), transition)
    }

    private fun prepared(): Fixture = Fixture().apply {
        checkpoint(GenerationToolTransition("completed", "synthetic_tool", GenerationToolStatus.STARTED))
        response = response.copy(parts = response.parts.map { if (it is UIMessagePart.Tool && it.toolCallId == "completed")
            it.copy(output = listOf(UIMessagePart.Text("synthetic successful result"))) else it })
        checkpoint(GenerationToolTransition("completed", "synthetic_tool", GenerationToolStatus.COMPLETED))
        checkpoint(GenerationToolTransition("failed", "synthetic_tool", GenerationToolStatus.STARTED))
        receiptsBeforeDiagnostic = Json.parseToJsonElement(store.data.getValue(base.id).toString(Charsets.UTF_8))
            .jsonObject.getValue("record").jsonObject.getValue("tools").jsonArray
        response = response.withMcpFailureDiagnostic("failed", "synthetic_tool", error())
        checkpoint() // diagnostic snapshot only; no second STARTED or invented COMPLETED
    }

    @Test fun `restart retains failure only on exact call and recovery matches live finalization`() {
        val f = prepared()
        val stored = f.store.data.getValue(f.base.id).toString(Charsets.UTF_8)
        assertFalse(stored.contains("bare-secret")); assertFalse(stored.contains("DATA_SECRET"))
        val statuses = Json.parseToJsonElement(stored).jsonObject.getValue("record").jsonObject.getValue("tools").jsonArray
        // Adding diagnostics must preserve every receipt, including inputHash and STARTED state.
        assertEquals(f.receiptsBeforeDiagnostic, statuses)
        assertEquals("STARTED", statuses.single { it.jsonObject["callId"]!!.jsonPrimitive.content == "failed" }.jsonObject["status"]!!.jsonPrimitive.content)
        assertFalse(f.response.getTools().single { it.toolCallId == "failed" }.isExecuted)
        val restored = GenerationCheckpointJournal(f.store).recover(f.base)!!
        assertEquals(setOf("failed"), restored.unknownToolIds)
        val tools = restored.conversation.currentMessages.last().getTools()
        assertEquals("synthetic successful result", (tools[0].output.single() as UIMessagePart.Text).text)
        assertEquals(HostToolFailure.INTERRUPTED, tools[1].hostToolFailure())
        assertFalse(tools[1].canResumeExecution)
        assertEquals(-32031, payload(tools[1])["rpc_code"]!!.jsonPrimitive.int)
        assertEquals(JsonNull, payload(tools[1])["execution_performed"])
        assertFalse(payload(tools[1])["automatic_retry"]!!.jsonPrimitive.boolean)
        assertTrue(payload(tools[1])["rpc_message"]!!.jsonPrimitive.content.contains("订单未支付"))
        assertFalse(payload(tools[2]).containsKey("rpc_code"))
        val live = f.response.finishInterruptedHostTools()
        val recovered = restored.conversation.currentMessages.last()
        assertNotNull(live.finishedAt)
        assertNull(recovered.finishedAt) // Recovery retains the original unfinished message time.
        // Finish time belongs to live finalization, not journal recovery. All other fields,
        // including identity, inputs, outputs, metadata and unknown outcomes, must match exactly.
        assertEquals(live.copy(finishedAt = recovered.finishedAt), recovered)
        var held = false
        assertFalse(f.journal.preserveAfterDurableContinuation(restored.conversation, mayRetire = { true }, beforeRetire = { held = true }))
        assertTrue(held)
        assertFalse(f.journal.hasCheckpoint(f.base.id))
    }

    @Test fun `unknown diagnostic remains compatible with direct durable retirement`() {
        val f = prepared()
        val restored = GenerationCheckpointJournal(f.store).recover(f.base)!!
        f.journal.clearAfterDurableCommit(restored.handle, restored.conversation)
        assertFalse(f.journal.hasCheckpoint(f.base.id))
        // Reading/retiring a journal does not have any dispatch callback to replay the call.
        assertFalse(restored.conversation.currentMessages.last().getTools()[1].canResumeExecution)
    }

    @Test fun `next request serializes the safe reason in tool output but not internal marker or data`() {
        val f = prepared()
        val restored = GenerationCheckpointJournal(f.store).recover(f.base)!!.conversation
        val client = OkHttpClient.Builder().addInterceptor { error("No network in serializer test") }.build()
        val api = ChatCompletionsAPI(client, KeyRoulette.default())
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod("buildChatCompletionRequest", List::class.java,
            TextGenerationParams::class.java, ProviderSetting.OpenAI::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val wire = method.invoke(api, restored.currentMessages + UIMessage.user("synthetic next turn"),
            TextGenerationParams(model = Model(modelId = "synthetic")),
            ProviderSetting.OpenAI(baseUrl = "https://example.invalid/v1"), false) as JsonObject
        val message = wire.getValue("messages").jsonArray.map { it.jsonObject }
            .single { it["role"]?.jsonPrimitive?.content == "tool" && it["tool_call_id"]?.jsonPrimitive?.content == "failed" }
        val output = Json.parseToJsonElement(message.getValue("content").jsonPrimitive.content).jsonObject
        assertEquals(-32031, output["rpc_code"]!!.jsonPrimitive.int)
        assertTrue(output["rpc_message"]!!.jsonPrimitive.content.contains("订单未支付"))
        assertEquals(JsonNull, output["execution_performed"])
        listOf(MCP_FAILURE_DIAGNOSTIC_KEY, "bare-secret", "DATA_SECRET").forEach { assertFalse(wire.toString().contains(it)) }
    }

    @Test fun `untrusted markers cannot grant execution or cross call binding and are cleaned again`() {
        val original = call("one")
        val marked = UIMessage.assistant("").copy(parts = listOf(original))
            .withMcpFailureDiagnostic("one", original.toolName, error()).getTools().single()
        val details = marked.metadata!!.getValue(MCP_FAILURE_DIAGNOSTIC_KEY).jsonObject
        val invalid = listOf(details + ("version" to JsonPrimitive(2)), details + ("call_id" to JsonPrimitive("other")),
            details + ("tool_name" to JsonPrimitive("other")), details + ("execution_performed" to JsonPrimitive(false)),
            details + ("reason_code" to JsonPrimitive("upstream arbitrary content")), details + ("rpc_code" to JsonPrimitive("-32031")))
        invalid.forEach { value ->
            val tool = marked.copy(metadata = buildJsonObject { put(MCP_FAILURE_DIAGNOSTIC_KEY, JsonObject(value)) })
            val settled = tool.withHostToolFailure(HostToolFailure.INTERRUPTED)
            assertFalse(payload(settled).containsKey("rpc_code"))
            assertEquals(JsonNull, payload(settled)["execution_performed"])
            assertFalse(settled.canResumeExecution)
        }
        val unsafe = marked.copy(metadata = buildJsonObject { put(MCP_FAILURE_DIAGNOSTIC_KEY,
            JsonObject(details + ("rpc_message" to JsonPrimitive("token=synthetic-private 请先支付")))) })
        assertFalse(payload(unsafe.withHostToolFailure(HostToolFailure.INTERRUPTED)).toString().contains("synthetic-private"))
        assertFalse(payload(marked.copy(approvalState = ToolApprovalState.Pending)
            .withHostToolFailure(HostToolFailure.APPROVAL_CANCELLED)).containsKey("rpc_code"))
        val completed = marked.copy(output = listOf(UIMessagePart.Text("original result")))
        assertSame(completed, completed.withHostToolFailure(HostToolFailure.INTERRUPTED))
    }
}

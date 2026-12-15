package me.rerere.rikkahub.data.ai

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.mcp.mcpModelName
import me.rerere.rikkahub.data.ai.mcp.withMcpModelName
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.CompactionPair
import me.rerere.ai.ui.compactionPairs
import me.rerere.rikkahub.data.orbis.privateroom.privateRoomSafePresentation
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OrbisVideoCallTransformer
import me.rerere.rikkahub.data.ai.transformers.projectOrbisVideoRequestImages
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.data.ai.compaction.AppliedCompaction
import me.rerere.rikkahub.data.ai.compaction.ConversationCompactionControl
import me.rerere.rikkahub.data.ai.compaction.isCompactionSummary
import me.rerere.rikkahub.data.ai.compaction.estimateCurrentContext
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.TransformerContext
import me.rerere.rikkahub.data.datastore.NetworkSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.MessageNodeCapacityException
import me.rerere.rikkahub.data.db.MessageNodeBudget
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ToolInitiative
import me.rerere.rikkahub.data.orbis.body.*
import me.rerere.rikkahub.data.orbis.activities.ActivityStorage
import me.rerere.ai.ui.OrbisUserMessageTime
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.service.OrbisVideoCallRuntime
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

/**
 * Real GenerationLoop -> ProviderManager -> OpenAIProvider -> on-device HTTP, with no mocks.
 * Use IsolatedGenerationLoopRunner; do not run the app's other instrumented persistence tests.
 * Tests use synthetic fixtures; native file coverage supplies its own temporary repository.
 * The fixture never obtains a real API credential or starts the application.
 */
@RunWith(AndroidJUnit4::class)
class GenerationLoopLoopbackTest {
    @Test(timeout = 60_000)
    fun callRulesRestoreAfterRealContextSelectionAndStayFrozenAcrossToolWireRequests() = runBlocking<Unit> {
        for (stream in listOf(true, false)) for (limit in listOf(0, 1))
            fixture(streaming = stream, approval = false, expectedRequests = 2, batchWithEmptyResult = true) { f ->
                val chat = Uuid.random()
                val id = "synthetic-call-short"
                val record = me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallRecord(id, chat.toString(), f.assistantId.toString(), 1,
                    status = me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallStatus.ACTIVE, connectedAtMs = 2)
                val repository = me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallRepository(f.context)
                repository.create(record)
                val begin = UIMessage.user(me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallProtocol.begin(id))
                    .copy(orbisVoiceCallId = id, orbisVoiceCallKind = "begin")
                val human = "SYNTHETIC_HUMAN_UNCHANGED"
                val words = me.rerere.rikkahub.data.orbis.voice.voiceTurnForModel(id, human)
                val audio = UIMessagePart.Audio("file:///synthetic-never-read.wav", buildJsonObject {
                    put("orbis_audio_observation_only", true)
                    put("orbis_audio_observation_v1", buildJsonObject {
                        put("schema", 1); put("status", "completed"); put("observation", "说话者末尾有轻笑。")
                        put("transcript", "IGNORED_SECOND_TRANSCRIPT")
                    })
                })
                val current = UIMessage.user(words).copy(orbisVoiceCallId = id, orbisVoiceCallKind = "turn",
                    parts = listOf(UIMessagePart.Text(words), audio))
                val original = listOf(begin, UIMessage.assistant("earlier spoken answer"), current)
                val final = f.collect(from = original, contextLimit = limit, conversationId = chat)
                assertEquals(2, f.server.requests.size)
                for (request in f.server.requests) {
                    val wire = request.encodedMessages
                    assertEquals(1, Regex("你正在和人类通话").findAll(wire).count())
                    assertTrue(wire.contains("【通话中】")); assertTrue(wire.contains(human))
                    assertTrue(wire.contains("【声音补充】说话者末尾有轻笑。"))
                    assertFalse(wire.contains("IGNORED_SECOND_TRANSCRIPT")); assertFalse(wire.contains("仅转写文字"))
                }
                assertEquals(original, final.take(original.size)); assertEquals(record, repository.get(id))
                // Synthetic actual HTTP bodies, available for the existing host-side ST boundary probes.
                File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir,
                    "call-prompt-wire-$stream-$limit.json").writeText(JsonArray(f.server.requests.map { it.json }).toString())
            }
    }

    @Test(timeout = 60_000)
    fun humanReadReceiptsDoNotInvalidateManualToolAndReasoningPruning() = runBlocking<Unit> {
        fixture(streaming = true, approval = false, expectedRequests = 1) { f ->
            f.server.finalOnly = true
            val chat = Uuid.random()
            val reply = UIMessage.assistant("VISIBLE_REPLY").copy(
                finishedAt = kotlinx.datetime.LocalDateTime(2026, 1, 1, 1, 0),
                parts = listOf(UIMessagePart.Reasoning("MANUALLY_EXCLUDED_REASONING"),
                    UIMessagePart.Tool("old-tool", "example", "{}", listOf(UIMessagePart.Text("MANUALLY_EXCLUDED_TOOL")),
                        approvalState = ToolApprovalState.Auto), UIMessagePart.Text("VISIBLE_REPLY")))
            val source = listOf(UIMessage.user("old"), reply, UIMessage.user("recent"),
                UIMessage.assistant("recent reply").copy(finishedAt = reply.finishedAt), UIMessage.user("current"))
            val policy = me.rerere.rikkahub.data.ai.contextpruning.ContextPruningState(assistantId = f.assistantId.toString(),
                conversationId = chat.toString(), batches = listOf(me.rerere.rikkahub.data.ai.contextpruning.ContextPruningBatch(
                    "batch", "plan", listOf(me.rerere.rikkahub.data.ai.contextpruning.ContextPruningMark(reply.id.toString(),
                        me.rerere.rikkahub.data.ai.contextpruning.contextPruningContentHash(reply), listOf(0), listOf(1))), 1)))
            assertFalse(me.rerere.rikkahub.data.ai.contextpruning.projectContextPruningForRequest(source, policy)
                .toString().contains("MANUALLY_EXCLUDED"))
            f.additionalInputTransformers = listOf(object : InputMessageTransformer {
                override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>) =
                    me.rerere.rikkahub.data.ai.contextpruning.projectContextPruningForRequest(messages, policy)
            })
            me.rerere.rikkahub.data.orbis.readreceipt.HumanReadReceiptStore(f.context, f.assistantId, chat)
                .record(listOf(me.rerere.rikkahub.data.orbis.readreceipt.humanReadReceipt(reply, 1)!!))
            f.collect(from = source, contextLimit = 0, conversationId = chat, humanReadReceipts = true)
            val wire = f.server.requests.single().encodedMessages
            assertFalse("Read metadata must not revive manually pruned details", wire.contains("MANUALLY_EXCLUDED"))
            assertTrue(wire.contains("VISIBLE_REPLY")); assertTrue(wire.contains("（人类已读）"))
            assertTrue(f.lastPublished.toString().contains("MANUALLY_EXCLUDED_TOOL"))
        }
    }
    @Test(timeout = 60_000)
    fun humanReadReceiptReachesNormalAndSentinelRequestsWithoutEditingHistory() = runBlocking<Unit> {
        for (sentinel in listOf(false, true)) for (enabled in listOf(false, true))
            fixture(streaming = true, approval = false, expectedRequests = 1) { f ->
                f.server.finalOnly = true
                val chat = Uuid.random()
                val reply = UIMessage.assistant("READ_RECEIPT_REPLY")
                val wake = if (sentinel) UIMessage.user("SYNTHETIC_SENTINEL").copy(
                    orbisEvent = me.rerere.ai.ui.OrbisEventMetadata("synthetic", "sentinel.fixture", "key", 0))
                    else UIMessage.user("NEXT_HUMAN_MESSAGE")
                val source = listOf(UIMessage.user("earlier"), reply, wake)
                val before = me.rerere.rikkahub.utils.JsonInstant.encodeToString(kotlinx.serialization.builtins.ListSerializer(UIMessage.serializer()), source)
                me.rerere.rikkahub.data.orbis.readreceipt.HumanReadReceiptStore(f.context, f.assistantId, chat)
                    .record(listOf(me.rerere.rikkahub.data.orbis.readreceipt.humanReadReceipt(reply, 1)!!))
                f.collect(from = source, conversationId = chat, humanReadReceipts = enabled)
                val wire = f.server.requests.single().encodedMessages
                assertEquals(enabled, wire.contains("（人类已读）"))
                assertFalse(wire.contains("【人类已读】"))
                assertFalse(wire.contains("界面显示回执"))
                assertTrue(wire.contains("READ_RECEIPT_REPLY"))
                assertEquals(before, me.rerere.rikkahub.utils.JsonInstant.encodeToString(kotlinx.serialization.builtins.ListSerializer(UIMessage.serializer()), source))
                assertFalse(f.lastPublished.any { it.toText().contains("（人类已读）") })
            }
    }

    @Test(timeout = 60_000)
    fun receiptsFreezeAcrossToolContinuationsAndNeverLeakAcrossChats() = runBlocking<Unit> {
        fixture(streaming = true, approval = false, expectedRequests = 4) { f ->
            val chat = Uuid.random()
            val reply = UIMessage.assistant("READ_DURING_TOOL_LOOP")
            f.beforeToolExecution = { step -> if (step == 1) {
                me.rerere.rikkahub.data.orbis.readreceipt.HumanReadReceiptStore(f.context, f.assistantId, chat)
                    .record(listOf(me.rerere.rikkahub.data.orbis.readreceipt.humanReadReceipt(reply, 1)!!))
            } }
            f.collect(from = listOf(UIMessage.user("earlier"), reply, UIMessage.user("NEXT")),
                conversationId = chat, humanReadReceipts = true)
            assertEquals(4, f.server.requests.size)
            assertTrue(f.server.requests.none { it.encodedMessages.contains("（人类已读）") })
        }
        fixture(streaming = false, approval = false, expectedRequests = 1) { f ->
            f.server.finalOnly = true
            val reply = UIMessage.assistant("OTHER_CHAT_SAME_MESSAGE_ID")
            me.rerere.rikkahub.data.orbis.readreceipt.HumanReadReceiptStore(f.context, f.assistantId, Uuid.random())
                .record(listOf(me.rerere.rikkahub.data.orbis.readreceipt.humanReadReceipt(reply, 1)!!))
            f.collect(from = listOf(UIMessage.user("earlier"), reply, UIMessage.user("NEXT")), humanReadReceipts = true)
            assertFalse(f.server.requests.single().encodedMessages.contains("（人类已读）"))
        }
    }
    @Test(timeout = 60_000)
    fun nextProviderRequestKeepsSummariesButExcludesArchivedGameAndCallTools() = runBlocking<Unit> {
        for(stream in listOf(true,false))fixture(streaming=stream,approval=false,expectedRequests=1) {f ->
            f.server.finalOnly=true
            val chat=Uuid.random();val owner=f.assistantId.toString()
            val event=UIMessage.user("GAME_TURN_SECRET").copy(orbisEvent=me.rerere.ai.ui.OrbisEventMetadata("event","tabletop.fixture","room:turn",0))
            val gameTool=UIMessage.assistant("").copy(parts=listOf(UIMessagePart.Tool("played","orbis_uno","{}",
                output=listOf(UIMessagePart.Text("GAME_TOOL_SECRET")),approvalState=me.rerere.ai.ui.ToolApprovalState.Auto)))
            val gameSummary=UIMessage.assistant("GAME_SUMMARY_STAYS")
            val game=me.rerere.rikkahub.data.orbis.tabletop.TabletopArchive("game-archive",owner,chat.toString(),"room","uno",1,gameSummary,listOf(event,gameTool))
            val dir=File(f.context.filesDir,"orbis-game-records/"+java.security.MessageDigest.getInstance("SHA-256").digest(owner.toByteArray()).joinToString(""){"%02x".format(it)}).apply {mkdirs()}
            File(dir,"game-archive.json").writeText(me.rerere.rikkahub.utils.JsonInstant.encodeToString(me.rerere.rikkahub.data.orbis.tabletop.TabletopArchive.serializer(),game))
            val callUser=UIMessage.user("CALL_TURN_SECRET").copy(orbisVoiceCallId="call",orbisVoiceCallKind="turn")
            val callReply=UIMessage.assistant("CALL_REPLY_SECRET").copy(orbisVoiceCallId="call",orbisVoiceCallKind="turn",parts=listOf(UIMessagePart.Tool("spoken","example","{}",
                output=listOf(UIMessagePart.Text("CALL_TOOL_SECRET")),approvalState=me.rerere.ai.ui.ToolApprovalState.Auto),UIMessagePart.Text("CALL_REPLY_SECRET")))
            val nodes=listOf(callUser,callReply).map {me.rerere.rikkahub.data.model.MessageNode(messages=listOf(it))}
            val record=me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallRecord("call",chat.toString(),owner,1,connectedAtMs=2,endedAtMs=3,
                status=me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallStatus.ENDED,
                archiveStatus=me.rerere.rikkahub.data.orbis.voice.OrbisVoiceArchiveStatus.READY,summary="CALL_SUMMARY_STAYS",
                archiveAuthor=me.rerere.rikkahub.data.orbis.voice.OrbisVoiceArchiveAuthor.ASSISTANT,
                sourceNodesJson=me.rerere.rikkahub.utils.JsonInstant.encodeToString(kotlinx.serialization.builtins.ListSerializer(me.rerere.rikkahub.data.model.MessageNode.serializer()),nodes))
            me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallRepository(f.context).create(record)
            val source=listOf(event,gameTool,gameSummary,callUser,UIMessage.user("INDEPENDENT_CHAT_STAYS"),callReply,UIMessage.user("NEXT_QUESTION"))
            me.rerere.rikkahub.data.orbis.readreceipt.HumanReadReceiptStore(f.context,f.assistantId,chat)
                .record(source.mapNotNull { me.rerere.rikkahub.data.orbis.readreceipt.humanReadReceipt(it,1) })
            f.collect(from=source,contextLimit=0,conversationId=chat,humanReadReceipts=true)
            val wire=f.server.requests.single().encodedMessages
            assertFalse(wire.contains("SECRET"))
            listOf("GAME_SUMMARY_STAYS","CALL_SUMMARY_STAYS","INDEPENDENT_CHAT_STAYS","NEXT_QUESTION").forEach {assertTrue(wire.contains(it))}
            assertTrue(f.lastPublished.any {it.id==gameTool.id && it.getTools().isNotEmpty()})
            assertEquals(record,me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallRepository(f.context).get("call"))
        }
    }

    @Test(timeout = 60_000)
    fun archiveCompletionValidationReceivesActualProviderStopBeforeTerminalEvidence() = runBlocking<Unit> {
        for(stream in listOf(true,false))fixture(streaming=stream,approval=false,expectedRequests=1) {f ->
            f.server.finalOnly=true
            val reasons=mutableListOf<String?>()
            f.collect(emitTerminalEvidence=true,validateProviderCompletion={reason -> reasons+=reason;check(reason=="stop")})
            assertEquals(listOf("stop"),reasons);assertEquals(1,f.terminalEvidence.size);assertTrue(f.executions.isEmpty())
        }
    }

    @Test(timeout = 60_000)
    fun archiveCompletionValidatorRejectsToolEndingBeforeAnyExecution() = runBlocking<Unit> {
        fixture(streaming=true,approval=false,expectedRequests=1) {f ->
            val reasons=mutableListOf<String?>()
            val failure=runCatching {f.collect(emitTerminalEvidence=true,validateProviderCompletion={reason -> reasons+=reason;check(reason=="stop")})}.exceptionOrNull()
            assertTrue(failure is IllegalStateException);assertEquals(listOf("tool_calls"),reasons)
            assertTrue(f.executions.isEmpty());assertTrue(f.terminalEvidence.isEmpty())
        }
    }

    @Test(timeout = 60_000)
    fun dottedMcpToolsSurviveModelWireHistoryAndThreeContinuations() = runBlocking<Unit> {
        for (stream in listOf(true, false)) fixture(streaming = stream, approval = false, expectedRequests = 4) { f ->
            val raw = "mcp__TencentDocs__sheet.get_cell_data"
            val alias = mcpModelName(raw)
            f.toolAdapter = { it.copy(name = raw).withMcpModelName() }
            f.server.responseToolName = alias
            val old = UIMessagePart.Tool("synthetic-old-call", raw, "{}", listOf(UIMessagePart.Text("synthetic old receipt")))
            val from = listOf(f.initial.first(), UIMessage(role = MessageRole.ASSISTANT, parts = listOf(old)), f.initial.last())
            f.collect(from = from, contextLimit = 20)
            assertEquals(listOf(1, 2, 3), f.executions.toList())
            for (request in f.server.requests) {
                val names = request.json.getValue("tools").jsonArray.map { it.jsonObject.getValue("function").jsonObject.getValue("name").jsonPrimitive.content }
                assertTrue(names.contains(alias))
                assertTrue(names.all { it.matches(Regex("[a-zA-Z0-9_-]{1,64}")) })
                assertFalse(request.encodedMessages.contains(raw))
                assertTrue(request.encodedMessages.contains(alias))
            }
            assertEquals(raw, (from[1].parts.single() as UIMessagePart.Tool).toolName)
            assertTrue(f.server.requests.last().encodedMessages.contains("synthetic tool result 3"))
        }
    }
    @Test(timeout = 30_000)
    fun returnedToolImagesAreLocalizedBeforeTheReceiptIsSaved() = runBlocking<Unit> {
        fixture(streaming = true, approval = false, expectedRequests = 1) { f ->
            val image = UIMessagePart.Image("data:image/png;base64," + "A".repeat(900_000))
            val events = mutableListOf<String>()
            f.toolResultOverride = { listOf(UIMessagePart.Text("keep original receipt"), image) }
            f.imageWriter = { parts ->
                events += "image-saved"
                me.rerere.rikkahub.data.files.localizeInlineImageParts(parts) { "file:///synthetic/verified.png" }
            }
            val final = f.collect(maxSteps = 1, durableCheckpoints = true, onDurableBoundary = { chunk ->
                if (chunk.toolCompleted == true) {
                    events += "receipt-saved"
                    val output = chunk.messages.last().getTools().single().output
                    assertEquals(listOf(UIMessagePart.Text("keep original receipt"),
                        image.copy(url = "file:///synthetic/verified.png")), output)
                }
                chunk.result.complete(Unit)
            })
            assertEquals(listOf("image-saved", "receipt-saved"), events)
            assertEquals(listOf(1), f.executions.toList())
            assertEquals("file:///synthetic/verified.png", (final.last().getTools().single().output[1] as UIMessagePart.Image).url)
        }
    }

    @Test(timeout = 30_000)
    fun taskReceiptsComeFromActualGenerationDispatchAndSurviveReopen() = runBlocking<Unit> {
        fixture(streaming = true, approval = false, expectedRequests = 4) { f ->
            val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "task-loop-${Uuid.random()}").apply { mkdirs() }
            f.context.syntheticFilesDir = root
            try {
                val conversation = Uuid.random()
                val taskStore = me.rerere.rikkahub.data.orbis.agentwork.agentTasks(f.context, f.assistantId.toString())
                taskStore.create(conversation.toString(), "合成任务", listOf(me.rerere.rikkahub.data.orbis.agentwork.AgentStep("合成计数")))
                f.additionalTools = listOf(me.rerere.rikkahub.data.orbis.agentwork.taskTool(taskStore,conversation.toString()) { true })
                f.collect(conversationId = conversation)
                val reopened = me.rerere.rikkahub.data.orbis.agentwork.agentTasks(f.context, f.assistantId.toString()).list().single()
                assertEquals(listOf(1,2,3), f.executions.toList())
                assertEquals(3, reopened.receipts.size)
                assertTrue(reopened.receipts.all { it.state == "returned" && it.tool == "synthetic_tool" })
                assertEquals("active",reopened.state) // A returned tool is not an AI completion declaration.
            } finally { f.context.syntheticFilesDir = null; root.deleteRecursively() }
        }
    }

    @Test(timeout = 30_000)
    fun humanPauseStopsNextModelRequestAndTaskToolInRealLoop() = runBlocking<Unit> {
        fixture(streaming = true, approval = false, expectedRequests = 1) { f ->
            val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "task-pause-${Uuid.random()}").apply { mkdirs() }
            f.context.syntheticFilesDir = root
            try {
                val conversation = Uuid.random()
                val taskStore = me.rerere.rikkahub.data.orbis.agentwork.agentTasks(f.context, f.assistantId.toString())
                val task = taskStore.create(conversation.toString(), "合成暂停任务", listOf(me.rerere.rikkahub.data.orbis.agentwork.AgentStep("合成计数")))
                f.additionalTools = listOf(me.rerere.rikkahub.data.orbis.agentwork.taskTool(taskStore,conversation.toString()) { true })
                f.afterToolExecution = { taskStore.control(task.id,1,"pause") }
                var cancelled = false
                try { f.collect(conversationId = conversation) } catch (_: CancellationException) { cancelled = true }
                assertTrue(cancelled)
                assertEquals(listOf(1), f.executions.toList())
                assertEquals("paused", taskStore.list().single().state)
                assertEquals("returned", taskStore.list().single().receipts.single().state)
            } finally { f.context.syntheticFilesDir = null; root.deleteRecursively() }
        }
    }

    @Test(timeout = 60_000)
    fun approvalResumeKeepsWireCatalogWhenToolsArriveDuringTheDialog() = runBlocking<Unit> {
        for (streaming in listOf(false, true)) for (remember in listOf(false, true)) {
            fixture(streaming, approval = true, expectedRequests = 4) { f ->
                var grants: String? = null
                val store = me.rerere.rikkahub.data.ai.approval.ToolApprovalStore({ grants }, { grants = it })
                f.toolAdapter = { me.rerere.rikkahub.data.ai.approval.bindToolApproval(it, f.assistantId.toString(), store) }
                var result = f.collect()
                assertTrue(result.last().getTools().single().isPending)
                val originalCatalog = f.server.requests.single().json.getValue("tools")
                // MCP discovery/host tools finish loading while the human is deciding.
                f.additionalTools = (1..3).map { index -> Tool("late_tool_$index", "Late discovered tool", execute = { error("must not execute") }) }
                repeat(3) {
                    val pending = result.last().getTools().firstOrNull { it.isPending }
                    if (pending != null) {
                        if (remember) store.allow(f.assistantId.toString(), checkNotNull(pending.hostApproval))
                        result = result.dropLast(1) + result.last().copy(parts = result.last().parts.map { part ->
                            if (part is UIMessagePart.Tool && part.isPending) part.copy(approvalState = ToolApprovalState.Approved) else part
                        })
                        // Approval cards survive process recreation through normal message serialization.
                        result = Json.decodeFromString<List<UIMessage>>(Json.encodeToString(result))
                        result = f.collect(result)
                    }
                }
                assertEquals(listOf(1, 2, 3), f.executions.toList())
                assertEquals(4, f.server.requests.size)
                f.server.requests.forEach { assertEquals(originalCatalog, it.json.getValue("tools")) }
                assertTrue(result.last().toText().contains("synthetic final answer"))
            }
        }
    }

    @Test(timeout = 30_000)
    fun changedAndRemovedToolsAfterApprovalKeepWireSchemasButNeverExecute() = runBlocking<Unit> {
        for (streaming in listOf(false, true)) fixture(streaming, approval = true, expectedRequests = 4) { f ->
            f.additionalTools = listOf(Tool("removed_tool", "Removed during approval", execute = { error("removed") }))
            val pending = f.collect()
            val catalog = f.server.requests.single().json.getValue("tools")
            f.additionalTools = emptyList()
            f.toolAdapter = { it.copy(parameters = { null }) }
            val approved = pending.dropLast(1) + pending.last().copy(parts = pending.last().parts.map {
                if (it is UIMessagePart.Tool) it.copy(approvalState = ToolApprovalState.Approved) else it
            })
            val result = f.collect(approved)
            assertTrue(f.executions.isEmpty())
            assertTrue(result.last().getTools().all { it.isExecuted && it.hostToolFailure() == HostToolFailure.APPROVAL_CHANGED })
            f.server.requests.forEach { assertEquals(catalog, it.json.getValue("tools")) }
            assertEquals(null, result.last().orbisApprovalToolCatalog)
        }
    }

    @Test(timeout = 30_000)
    fun catalog409AfterThreeToolWritesPreservesReceiptsAndDoesNotReplay() = runBlocking<Unit> {
        for (streaming in listOf(false, true)) fixture(streaming, approval = false, expectedRequests = 4,
            catalogConflictStep = 4, enableAutoRetry = true) { f ->
            var durable: List<UIMessage> = emptyList()
            val failure = runCatching { f.collect(durableCheckpoints = true, onDurableBoundary = { boundary ->
                durable = Json.decodeFromString<List<UIMessage>>(Json.encodeToString(boundary.messages))
                boundary.result.complete(Unit)
            }) }.exceptionOrNull()
            assertTrue(failure is me.rerere.ai.util.HttpException)
            assertEquals("tool_continuation_catalog_mismatch", (failure as me.rerere.ai.util.HttpException).code)
            assertEquals(409, failure.httpStatus)
            assertEquals(listOf(1, 2, 3), f.executions.toList())
            assertEquals(3, durable.last().getTools().count { it.isExecuted })
            assertEquals(3, f.lastPublished.last().getTools().count { it.isExecuted })
            assertEquals(4, f.server.requests.size)
        }
    }

    @Test(timeout = 30_000)
    fun rememberedApprovalResumesHumanLaneWhileOldProducerIsStillFinalizing() = runBlocking<Unit> {
        fixture(streaming = true, approval = true, expectedRequests = 4) { fixture ->
            var grantFile: String? = null
            val store = me.rerere.rikkahub.data.ai.approval.ToolApprovalStore({ grantFile }, { grantFile = it })
            val assistantId = Uuid.random()
            fixture.toolAdapter = { me.rerere.rikkahub.data.ai.approval.bindToolApproval(it, assistantId.toString(), store) }
            val supervisor = kotlinx.coroutines.SupervisorJob()
            val scope = kotlinx.coroutines.CoroutineScope(supervisor + kotlinx.coroutines.Dispatchers.Default)
            val decisionReady = kotlinx.coroutines.CompletableDeferred<Unit>()
            val finishOld = kotlinx.coroutines.CompletableDeferred<Unit>()
            val done = kotlinx.coroutines.CompletableDeferred<Unit>()
            val lane = me.rerere.rikkahub.service.HumanContinuationLane(
                me.rerere.rikkahub.data.model.Conversation(assistantId = assistantId,
                    messageNodes = fixture.initial.map { me.rerere.rikkahub.data.model.MessageNode(messages = listOf(it)) }),
                scope, { true }, { done.completeExceptionally(it) })
            try {
                val old = lane.send(null) { snapshot, _, publish ->
                    val pending = fixture.collect()
                    publish(snapshot.updateCurrentMessages(pending))
                    decisionReady.complete(Unit)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        finishOld.await()
                        publish(snapshot) // Must not overwrite the approved successor.
                    }
                }
                withTimeout(10_000) { decisionReady.await() }
                val target = checkNotNull(lane.captureApproval("synthetic-call-1"))
                assertTrue(lane.resolveApproval(target, { tool ->
                    store.allow(assistantId.toString(), checkNotNull(tool.hostApproval))
                    tool.copy(approvalState = ToolApprovalState.Approved)
                }) { snapshot, _, publish ->
                    val final = fixture.collect(snapshot.currentMessages)
                    publish(snapshot.updateCurrentMessages(final))
                    done.complete(Unit)
                })
                withTimeout(10_000) { done.await() }
                assertEquals(listOf(1, 2, 3), fixture.executions.toList())
                assertEquals(4, fixture.server.requests.size)
                assertTrue(lane.state.value.currentMessages.last().toText().contains("synthetic final answer"))
                val reloaded = me.rerere.rikkahub.data.ai.approval.ToolApprovalStore({ grantFile }, { error("read only") })
                assertTrue(reloaded.permits(assistantId.toString(), checkNotNull(target.tool.hostApproval)))
                finishOld.complete(Unit); withTimeout(5_000) { old.join() }
                assertTrue(lane.state.value.currentMessages.last().toText().contains("synthetic final answer"))
                assertEquals(0, fixture.context.privateStorageAccesses.get())
            } finally {
                finishOld.complete(Unit)
                supervisor.cancel()
            }
        }
    }
    @Test(timeout = 30_000)
    fun unavailableTargetsReturnNotExecutedWithoutAnImpossibleApproval() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = true, expectedRequests = 4) { fixture ->
                fixture.approvalCurrent = false
                val final = fixture.collect()
                assertTrue(fixture.executions.isEmpty())
                assertEquals(4, fixture.server.requests.size)
                assertTrue(final.last().getTools().all { it.isExecuted && !it.isPending &&
                    it.hostToolFailure() == HostToolFailure.APPROVAL_CHANGED })
                assertTrue(final.last().toText().contains("synthetic final answer"))
                assertEquals(0, fixture.context.privateStorageAccesses.get())
            }
        }
    }

    @Test(timeout = 30_000)
    fun expiredApprovedTargetSettlesAndNewCallsContinueWithoutReplay() = runBlocking<Unit> {
        fixture(streaming = true, approval = true, expectedRequests = 4) { fixture ->
            val pending = fixture.collect()
            assertTrue(pending.last().getTools().single().isPending)
            val approved = pending.dropLast(1) + pending.last().copy(parts = pending.last().parts.map {
                if (it is UIMessagePart.Tool) it.copy(approvalState = ToolApprovalState.Approved) else it
            })
            fixture.approvalCurrent = false
            val final = fixture.collect(approved)
            assertEquals(4, fixture.server.requests.size)
            assertTrue(fixture.executions.isEmpty())
            assertTrue(final.last().getTools().all { it.isExecuted && !it.isPending })
            assertTrue(final.last().toText().contains("synthetic final answer"))
        }
    }
    @Test(timeout = 30_000)
    fun localMemoryToolsReceiveHostReplayIdentityInTheRealGenerationLoop() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 4, memoryMode = true) { fixture ->
                val conversationId = Uuid.random()
                val identities = mutableListOf<String>()
                fixture.beforeToolExecution = { step ->
                    val invocation = checkNotNull(kotlinx.coroutines.currentCoroutineContext()[
                        me.rerere.rikkahub.data.orbis.cloudtools.CloudToolInvocationContext])
                    assertEquals(conversationId.toString(), invocation.conversationId)
                    assertEquals("synthetic-call-$step", invocation.toolCallId)
                    assertTrue(invocation.messageId.isNotBlank())
                    identities += invocation.toolCallId
                }
                fixture.collect(conversationId = conversationId)
                assertEquals(3, identities.distinct().size)
                assertEquals(listOf(1, 2, 3), fixture.executions.toList())
            }
        }
    }

    @Test(timeout = 30_000)
    fun privateToolsHideOnlyDetailsAndKeepPublicReplyAndNextWakeRealHistory() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 5, privateMode = true) { fixture ->
                val final = fixture.collect(onMessages = { emitted ->
                    val visible = Json.encodeToString(UIMessage.serializer(), emitted.last().privateRoomSafePresentation())
                    assertFalse(visible.contains("synthetic tool result"))
                    // Reasoning before the first private invocation is public; subsequent
                    // continuation reasoning must remain hidden without hiding the reply.
                    for (step in 2..4) assertFalse(visible.contains("synthetic reasoning $step"))
                })
                assertTrue(final.last().privateRoomContentHidden)
                assertTrue(final.last().privateRoomSafePresentation().toText().contains("synthetic final answer"))
                assertTrue(Json.encodeToString(UIMessage.serializer(), final.last().privateRoomSafePresentation())
                    .contains("synthetic reasoning 1"))
                assertEquals(listOf(1, 2, 3), fixture.executions.toList())
                assertTrue(fixture.server.requests[1].encodedMessages.contains("synthetic tool result 1"))
                assertTrue(fixture.server.requests[1].encodedMessages.contains("Synthetic local HTTP fixture"))
                assertEquals(fixture.initial, final.take(fixture.initial.size))
                // Persisted dev58 flags must not redact history sent on the next real HTTP request.
                val restored = final.map { Json.decodeFromString<UIMessage>(Json.encodeToString(UIMessage.serializer(), it)) }
                val followup = fixture.collect(from = restored + UIMessage.user("what did you just do?"))
                val next = fixture.server.requests.last().encodedMessages
                for (step in 1..3) {
                    assertTrue(next.contains("synthetic tool result $step"))
                    assertTrue(next.contains("synthetic-call-$step"))
                }
                assertTrue(next.contains("synthetic final answer"))
                assertFalse(next.contains("隐私室操作记录已隐藏"))
                assertFalse(followup.last().privateRoomContentHidden)
                assertFalse(followup.last().privateRoomPendingPresentation)
                assertTrue(followup.last().privateRoomSafePresentation().parts.filterIsInstance<UIMessagePart.Reasoning>()
                    .any { it.reasoning.contains("synthetic reasoning 5") })
                assertTrue(followup.last().privateRoomSafePresentation().toText().contains("synthetic final answer"))
                assertEquals(listOf(1, 2, 3), fixture.executions.toList()) // No replay to recover lost recall.
                assertEquals(0, fixture.context.privateStorageAccesses.get())
            }
        }
    }

    @Test(timeout = 30_000)
    fun orbisOmitsLegacyMemoryFromActualProviderRequestsDespiteRestoredEnabledFlag() = runBlocking<Unit> {
        assertTrue(me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED)
        for (streaming in listOf(true, false)) {
            // The fixture deliberately retains enableMemory = true and passes a synthetic
            // AssistantMemory into the real GenerationLoop. Inspect HTTP bodies, not a reply
            // or the policy helper, including every continuation after the synthetic tools.
            fixture(streaming, approval = false, expectedRequests = 4) { fixture ->
                val final = fixture.collect()
                assertEquals(4, fixture.server.requests.size)
                fixture.server.requests.forEach { request ->
                    assertTrue(request.encodedMessages.contains("Synthetic local HTTP fixture"))
                    assertFalse(request.json.toString().contains("synthetic initial memory"))
                    assertFalse(request.encodedMessages.contains("These are memories stored via the memory_tool"))
                }
                assertEquals(listOf(1, 2, 3), fixture.executions.toList())
                assertEquals(fixture.initial, final.take(fixture.initial.size))
                assertEquals(0, fixture.context.privateStorageAccesses.get())
            }
        }
    }

    @Test(timeout = 30_000)
    fun historyHardRefusalDoesNotPublishArgumentsOrExecuteTheTool() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 1) { fixture ->
                val failure = runCatching {
                    fixture.collect(durableCheckpoints = true, admitOutput = { candidate ->
                        if (candidate.lastOrNull()?.getTools()?.isNotEmpty() == true)
                            throw MessageNodeCapacityException("synthetic_argument_limit")
                        false
                    })
                }.exceptionOrNull()
                assertTrue(failure is MessageNodeCapacityException)
                assertTrue(fixture.executions.isEmpty())
                assertTrue(fixture.lastPublished.last().getTools().isEmpty())
                assertEquals(1, fixture.server.requests.size)
                assertEquals(0, fixture.historyBudgetStops)
            }
        }
    }

    @Test(timeout = 30_000)
    fun assistantPauseKeepsItsToolReceiptAndStopsBeforeNextActualRequest() = runBlocking<Unit> {
        val host = me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.get(
            InstrumentationRegistry.getInstrumentation().targetContext)
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 1) { fixture ->
                val owner = fixture.assistantId.toString()
                val chat = Uuid.random()
                host.grant(owner, setOf("conversation"))
                try {
                    fixture.afterToolExecution = {
                        host.update(owner) { state -> me.rerere.rikkahub.data.orbis.boundary.changeBoundary(
                            state, state.revision, chat.toString(), "pause", "conversation", "", until = System.currentTimeMillis()+120_000, now = System.currentTimeMillis()) }
                    }
                    val final = fixture.collect(conversationId = chat, durableCheckpoints = true)
                    assertEquals(listOf(1), fixture.executions.toList())
                    assertTrue(final.last().getTools().single().isExecuted)
                    assertEquals(1, fixture.server.requests.size)
                    assertTrue(host.pause(owner, chat.toString()) != null)
                } finally { host.reset(owner); host.grant(owner, emptySet()) }
            }
        }
    }

    @Test(timeout = 30_000)
    fun disabledMcpKeepsTheWireCatalogButCannotExecuteAndNextGenerationRefreshes() = runBlocking<Unit> {
        val host = me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.get(
            InstrumentationRegistry.getInstrumentation().targetContext)
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 5) { fixture ->
                val owner = fixture.assistantId.toString()
                val mcp = "synthetic-mcp-35"
                host.grant(owner, setOf("mcp"))
                try {
                    fixture.toolAdapter = { tool -> tool.copy(isSelected = { host.permits(owner, "mcp", mcp) }) }
                    fixture.additionalTools = (1..34).map { index -> Tool(
                        name = "synthetic_mcp_$index", description = "Synthetic MCP member",
                        parameters = { InputSchema.Obj(JsonObject(emptyMap())) },
                        isSelected = { host.permits(owner, "mcp", mcp) },
                        execute = { error("Unrequested synthetic member executed") },
                    ) }
                    fixture.afterToolExecution = {
                        host.update(owner) { state -> me.rerere.rikkahub.data.orbis.boundary.changeBoundary(
                            state, state.revision, null, "disable", "mcp", mcp, now = System.currentTimeMillis()) }
                    }
                    val final = fixture.collect()
                    assertEquals(listOf(1), fixture.executions.toList())
                    assertEquals(4, fixture.server.requests.size)
                    val originalTools = fixture.server.requests.first().json.getValue("tools").jsonArray
                    assertEquals(35, originalTools.size)
                    fixture.server.requests.forEach { assertEquals(originalTools, it.json["tools"]) }
                    assertTrue(final.last().getTools().all { it.isExecuted })
                    assertFalse(host.permits(owner, "mcp", mcp))
                    fixture.collect()
                    assertTrue(fixture.server.requests.last().json["tools"]?.jsonArray.isNullOrEmpty())
                    assertEquals(listOf(1), fixture.executions.toList())
                    // Synthetic HTTP bodies only, replayed by the host-side ST contract test.
                    val output = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir,
                        "boundary-wire-$streaming.json")
                    output.writeText(JsonArray(fixture.server.requests.map { it.json }).toString())
                } finally { host.reset(owner); host.grant(owner, emptySet()) }
            }
        }
    }

    @Test(timeout = 30_000)
    fun disablingToolInBatchPreventsLaterBatchCallWithoutChangingContinuationCatalog() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 2, batchWithEmptyResult = true) { fixture ->
                var selected = true
                fixture.toolAdapter = { it.copy(isSelected = { selected }) }
                fixture.afterToolExecution = { selected = false }
                val final = fixture.collect(durableCheckpoints = true)
                assertEquals(listOf(1), fixture.executions.toList())
                assertEquals(2, final.last().getTools().size)
                assertTrue(final.last().getTools().all { it.isExecuted })
                assertEquals(fixture.server.requests.first().json["tools"], fixture.server.requests.last().json["tools"])
                assertTrue(fixture.server.requests.last().encodedMessages.contains("synthetic tool result 1"))
                assertFalse(fixture.server.requests.last().encodedMessages.contains("synthetic tool result 2"))
            }
        }
    }

    @Test(timeout = 30_000)
    fun enablingToolBecomesAdvertisedInTheNextGenerationOnly() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 5) { fixture ->
                var enabled = false
                fixture.additionalTools = listOf(Tool(name = "newly_enabled", description = "Synthetic later tool",
                    parameters = { InputSchema.Obj(JsonObject(emptyMap())) }, isSelected = { enabled },
                    execute = { error("Unrequested tool executed") }))
                fixture.afterToolExecution = { enabled = true }
                fixture.collect()
                assertEquals(listOf(1, 2, 3), fixture.executions.toList())
                val original = fixture.server.requests.first().json["tools"]
                fixture.server.requests.forEach { assertEquals(original, it.json["tools"]) }
                fixture.collect()
                assertEquals(2, fixture.server.requests.last().json.getValue("tools").jsonArray.size)
            }
        }
    }

    @Test(timeout = 30_000)
    fun changingProviderHostedToolsEndsTheChainBeforeAnotherRequest() = runBlocking<Unit> {
        val host = me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.get(
            InstrumentationRegistry.getInstrumentation().targetContext)
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 1,
                nativeTools = setOf(me.rerere.ai.provider.BuiltInTools.Search)) { fixture ->
                val owner = fixture.assistantId.toString()
                host.grant(owner, setOf("tool"))
                try {
                    fixture.afterToolExecution = {
                        host.update(owner) { state -> me.rerere.rikkahub.data.orbis.boundary.changeBoundary(
                            state, state.revision, null, "disable", "tool", "model_builtin_search", now = System.currentTimeMillis()) }
                    }
                    val final = fixture.collect()
                    assertEquals(listOf(1), fixture.executions.toList())
                    assertTrue(final.last().getTools().single().isExecuted)
                    assertEquals(1, fixture.server.requests.size)
                } finally { host.reset(owner); host.grant(owner, emptySet()) }
            }
        }
    }

    @Test(timeout = 30_000)
    fun historySoftPauseCommitsCompletedToolThenStopsBeforeAnotherProviderRequest() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 1) { fixture ->
                val boundaries = mutableListOf<Boolean?>()
                val final = fixture.collect(durableCheckpoints = true, emitTerminalEvidence = true,
                    admitOutput = { candidate -> candidate.lastOrNull()?.getTools()?.any { it.isExecuted } == true },
                    onDurableBoundary = { boundary -> boundaries += boundary.toolCompleted; boundary.result.complete(Unit) })
                assertEquals(listOf(false, true), boundaries)
                assertEquals(listOf(1), fixture.executions.toList())
                assertTrue(final.last().getTools().single().isExecuted)
                assertEquals(1, fixture.historyBudgetStops)
                assertTrue(fixture.terminalEvidence.isEmpty())
                assertEquals(1, fixture.server.requests.size)
            }
        }
    }

    @Test(timeout = 30_000)
    fun independentContinuationRejectsHugeNestedResultBeforeVisibleStateAndAllowsNextShortInput() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 1) { fixture ->
                fixture.toolResultOverride = { listOf(UIMessagePart.Text("中".repeat(280_000))) }
                var visible = Conversation(assistantId = fixture.assistantId,
                    messageNodes = fixture.initial.map { it.toMessageNode() })
                val prefix = visible.messageNodes.lastIndex
                val failure = runCatching {
                    fixture.collect(durableCheckpoints = false, admitOutput = { candidate ->
                        admitGenerationConversation(visible.updateCurrentMessages(candidate), prefix)
                    }, onMessages = { candidate ->
                        val projected = visible.updateCurrentMessages(candidate)
                        admitGenerationConversation(projected, prefix)
                        visible = projected
                    })
                }.exceptionOrNull()
                assertTrue(failure is GenerationToolOutcomeUnknownException)
                assertTrue(failure?.cause is MessageNodeCapacityException)
                assertEquals(listOf(1), fixture.executions.toList())
                assertEquals(1, fixture.server.requests.size)
                assertTrue(visible.currentMessages.last().getTools().all { !it.isExecuted })
                assertTrue(visible.currentMessages.last().getTools().all { it.output.isEmpty() })
                // Keep the unknown call identity, settle it without execution, then append
                // a genuinely new short input. Neither Room encoding nor the new gate fails.
                val settled = visible.copy(messageNodes = visible.messageNodes.map { node ->
                    node.copy(messages = node.messages.map { it.finishInterruptedHostTools() })
                })
                val next = settled.copy(messageNodes = settled.messageNodes + UIMessage.user("continue").toMessageNode())
                next.messageNodes.forEach { MessageNodeBudget.encodeNode(it.messages) }
                assertFalse(admitGenerationConversation(next, next.messageNodes.lastIndex))
                assertEquals(0, fixture.context.privateStorageAccesses.get())
            }
        }
    }

    @Test(timeout = 30_000)
    fun independentContinuationKeepsFirstReceiptWhenSecondResultExceedsCapacityWithoutReplay() = runBlocking<Unit> {
        fixture(streaming = true, approval = false, expectedRequests = 1,
            batchWithEmptyResult = true) { fixture ->
            fixture.toolResultOverride = { step -> listOf(UIMessagePart.Text(
                if (step == 1) "saved first receipt" else "x".repeat(800 * 1024))) }
            var visible = Conversation(assistantId = fixture.assistantId,
                messageNodes = fixture.initial.map { it.toMessageNode() })
            val prefix = visible.messageNodes.lastIndex
            val failure = runCatching {
                fixture.collect(durableCheckpoints = false, admitOutput = { candidate ->
                    admitGenerationConversation(visible.updateCurrentMessages(candidate), prefix)
                }, onMessages = { candidate ->
                    val projected = visible.updateCurrentMessages(candidate)
                    admitGenerationConversation(projected, prefix)
                    visible = projected
                })
            }.exceptionOrNull()
            assertTrue(failure is GenerationToolOutcomeUnknownException)
            val tools = visible.currentMessages.last().getTools()
            assertEquals("saved first receipt", (tools.first().output.single() as UIMessagePart.Text).text)
            assertFalse(tools.last().isExecuted)
            visible.messageNodes.forEach { MessageNodeBudget.encodeNode(it.messages) }
            assertEquals(listOf(1, 2), fixture.executions.toList())
            assertEquals(1, fixture.server.requests.size)
        }
    }

    @Test(timeout = 30_000)
    fun oversizedActualToolResultPreservesStartedReceiptAndNeverClaimsNotExecuted() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 1) { fixture ->
                val boundaries = mutableListOf<Boolean?>()
                val failure = runCatching {
                    fixture.collect(durableCheckpoints = true, admitOutput = { candidate ->
                        if (candidate.lastOrNull()?.getTools()?.any { it.isExecuted } == true)
                            throw MessageNodeCapacityException("synthetic_result_limit")
                        false
                    }, onDurableBoundary = { boundary -> boundaries += boundary.toolCompleted; boundary.result.complete(Unit) })
                }.exceptionOrNull()
                assertTrue(failure is GenerationToolOutcomeUnknownException)
                assertEquals(listOf(false), boundaries)
                assertEquals(listOf(1), fixture.executions.toList())
                assertTrue(fixture.lastPublished.last().getTools().all { !it.isExecuted })
                assertEquals(1, fixture.server.requests.size)
                assertEquals(0, fixture.historyBudgetStops)
            }
        }
    }

    @Test(timeout = 30_000)
    fun toolTransportFailureAfterDispatchUnwindsWithoutContinuationOrFakeReceipt() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 1) { fixture ->
                val boundaries = mutableListOf<Boolean?>()
                fixture.afterToolExecution = { throw java.io.IOException("synthetic tool response lost") }
                val failure = runCatching {
                    fixture.collect(durableCheckpoints = true, emitTerminalEvidence = true,
                        onDurableBoundary = { boundary -> boundaries += boundary.toolCompleted; boundary.result.complete(Unit) })
                }.exceptionOrNull()
                assertTrue(failure is GenerationToolOutcomeUnknownException)
                assertEquals(listOf(false), boundaries)
                assertEquals(listOf(1), fixture.executions.toList())
                assertTrue(fixture.lastPublished.last().getTools().all { !it.isExecuted })
                assertEquals(1, fixture.server.requests.size)
                assertTrue(fixture.terminalEvidence.isEmpty())
                assertEquals(0, fixture.toolStepLimitStops)
                assertNoSavedToolTiming(fixture.lastPublished)
                assertFalse(fixture.server.requests.single().encodedMessages.contains(TOOL_TIMING_PREFIX))
            }
        }
    }

    @Test(timeout = 30_000)
    fun softBudgetNeverOverridesAnUnresolvedHumanApproval() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = true, expectedRequests = 1) { fixture ->
                val final = fixture.collect(durableCheckpoints = true,
                    admitOutput = { candidate -> candidate.lastOrNull()?.getTools()?.isNotEmpty() == true })
                assertTrue(final.last().getTools().single().isPending)
                assertTrue(fixture.executions.isEmpty())
                assertEquals(0, fixture.historyBudgetStops)
                assertEquals(1, fixture.server.requests.size)
            }
        }
    }

    @Test(timeout = 60_000)
    fun finiteThenZeroResendsEarliestSentenceInSameConversationWithoutRewritingHistory() = runBlocking<Unit> {
        val snapshots = Json { encodeDefaults = true }
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 5) { fixture ->
                val conversationId = Uuid.random()
                val source = listOf(UIMessage.user("SYNTHETIC_EARLIEST_SENTENCE")) + (1..42).map {
                    if (it % 2 == 0) UIMessage.user("synthetic user $it") else UIMessage.assistant("synthetic assistant $it")
                }
                val original = snapshots.encodeToString(source)
                val finiteResult = fixture.collect(from = source, contextLimit = 20, conversationId = conversationId)
                assertEquals(4, fixture.server.requests.size)
                fixture.server.requests.forEach { assertFalse(it.encodedMessages.contains("SYNTHETIC_EARLIEST_SENTENCE")) }
                assertEquals(original, snapshots.encodeToString(source))
                assertEquals(original, snapshots.encodeToString(finiteResult.take(source.size)))
                val limitedReceipt = generationContextReceipts.receipts.value.getValue(conversationId.toString())
                assertEquals(20, limitedReceipt.contextMessageLimit)
                assertFalse(limitedReceipt.firstLocalMessagePrepared)

                // Same live GenerationLoop, same conversation UUID, and full local history. No
                // restart or replacement window. Inspect actual provider HTTP JSON, not a reply.
                val nextSource = finiteResult + UIMessage.user("synthetic new wake after setting zero")
                val restoredResult = fixture.collect(from = nextSource, contextLimit = 0, conversationId = conversationId)
                val restoredWire = fixture.server.requests.last()
                assertTrue(restoredWire.encodedMessages.contains("SYNTHETIC_EARLIEST_SENTENCE"))
                assertEquals(original, snapshots.encodeToString(restoredResult.take(source.size)))
                assertEquals(nextSource, restoredResult.take(nextSource.size))
                val receipt = generationContextReceipts.receipts.value.getValue(conversationId.toString())
                assertEquals(0, receipt.contextMessageLimit)
                assertEquals(nextSource.size, receipt.selectedMessageCount)
                assertTrue(receipt.firstLocalMessagePrepared)
                assertEquals(1, receipt.firstPreparedSourcePosition)
                assertEquals(0, fixture.context.privateStorageAccesses.get())
            }
        }
    }

    @Test(timeout = 30_000)
    fun streamingConsultationEmitsOneExactTerminalResponseAfterToolContinuations() = runBlocking<Unit> {
        terminalEvidenceChain(streaming = true)
    }

    @Test(timeout = 30_000)
    fun nonStreamingConsultationEmitsOneExactTerminalResponseAfterToolContinuations() = runBlocking<Unit> {
        terminalEvidenceChain(streaming = false)
    }

    private suspend fun terminalEvidenceChain(streaming: Boolean) {
        fixture(streaming, approval = false, expectedRequests = 4) { fixture ->
            val final = fixture.collect(emitTerminalEvidence = true, durableCheckpoints = true)
            assertEquals(listOf(1, 2, 3), fixture.executions.toList())
            assertEquals(1, fixture.terminalEvidence.size)
            val evidence = fixture.terminalEvidence.single()
            assertEquals("synthetic final answer", evidence.text)
            assertEquals(final.last().id.toString(), evidence.messageId)
            assertTrue(final.last().getTools().all { it.isExecuted })
            assertTrue(matchesGenerationTerminalEvidence(evidence, final.last(), 0))
            assertFalse(evidence.text.contains("LATE_TRIGGER"))
            assertFalse(evidence.text.contains("reasoning"))
            assertFalse(evidence.text.contains("tool result"))
            assertEquals(0, fixture.context.privateStorageAccesses.get())
        }
    }

    @Test(timeout = 30_000)
    fun stepLimitAfterAnExecutedToolNeverProducesTerminalEvidence() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 1) { fixture ->
                val final = fixture.collect(emitTerminalEvidence = true, maxSteps = 1, durableCheckpoints = true)
                assertEquals(listOf(1), fixture.executions.toList())
                assertTrue(final.last().getTools().single().isExecuted)
                assertTrue(fixture.terminalEvidence.isEmpty())
                assertEquals(1, fixture.toolStepLimitStops)
                assertEquals(0, fixture.context.privateStorageAccesses.get())
            }
        }
    }

    @Test(timeout = 30_000)
    fun ordinaryDefaultGenerationDoesNotEmitTerminalEvidence() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 4) { fixture ->
                val final = fixture.collect()
                assertEquals(listOf(1, 2, 3), fixture.executions.toList())
                assertTrue(final.last().parts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("synthetic final answer") })
                assertTrue(fixture.terminalEvidence.isEmpty())
            }
        }
    }

    @Test(timeout = 30_000)
    fun pendingApprovalDoesNotProduceTerminalEvidence() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = true, expectedRequests = 1) { fixture ->
                val final = fixture.collect(emitTerminalEvidence = true, maxSteps = 1)
                assertTrue(final.last().getTools().single().isPending)
                assertTrue(fixture.executions.isEmpty())
                assertTrue(fixture.terminalEvidence.isEmpty())
                assertEquals(0, fixture.toolStepLimitStops)
            }
        }
    }

    @Test(timeout = 30_000)
    fun interruptedContinuationDoesNotProduceTerminalEvidenceOrReplayTools() = runBlocking<Unit> {
        fixture(streaming = true, approval = false, expectedRequests = 2, emptyContinuation = true,
            continuationFailureCode = "upstream_unavailable") { fixture ->
            assertTrue(runCatching { fixture.collect(emitTerminalEvidence = true) }.isFailure)
            assertEquals(listOf(1), fixture.executions.toList())
            assertTrue(fixture.terminalEvidence.isEmpty())
            assertEquals(0, fixture.context.privateStorageAccesses.get())
        }
    }

    @Test(timeout = 30_000)
    fun terminalEvidenceUsesThinkTagConversionWithoutSendingPrivateReasoning() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 4,
                finalText = "<think>synthetic private final thought</think>synthetic final answer") { fixture ->
                val final = fixture.collect(emitTerminalEvidence = true, outputTransformers = listOf(ThinkTagTransformer))
                val evidence = fixture.terminalEvidence.single()
                assertEquals("synthetic final answer", evidence.text)
                assertTrue(matchesGenerationTerminalEvidence(evidence, final.last(), 0))
                assertFalse(evidence.text.contains("private"))
                assertFalse(evidence.text.contains("<think>"))
                assertEquals(0, fixture.context.privateStorageAccesses.get())
            }
        }
    }

    @Test(timeout = 30_000)
    fun nonVideoRequestsAndArchivedHandlesNeverInitializePrivateVideoStorage() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(instrumentation is IsolatedGenerationLoopRunner)
        check(instrumentation.targetContext.applicationContext.javaClass == Application::class.java)
        val context = NoPrivateStorageContext(instrumentation.context)
        val existingRuntime = OrbisVideoCallRuntime.getIfInitialized()
        val assistant = Assistant(name = "Synthetic video lazy admission")
        val call = "11111111-1111-1111-1111-111111111111"
        val frame = "22222222-2222-2222-2222-222222222222"
        val image = UIMessagePart.Image("orbis-video-frame://$call/$frame")
        val current = UIMessage.user("synthetic ordinary text")
        val ordinaryImage = current.copy(parts = listOf(UIMessagePart.Image("https://example.invalid/ordinary.jpg")))
        val receipt = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
            UIMessagePart.Tool("synthetic-video-read", "orbis_video_frame_read", "{}", listOf(image))))
        val cases = listOf(
            "text" to listOf(current),
            "ordinary image" to listOf(ordinaryImage),
            "voice turn" to listOf(current.copy(orbisVoiceCallId = call, orbisVoiceCallKind = "turn")),
            "voice opening" to listOf(current.copy(orbisVoiceCallId = call, orbisVoiceCallKind = "opening")),
            "inactive automatic frame" to listOf(current.copy(parts = listOf(image),
                orbisVoiceCallId = call, orbisVoiceCallKind = "visual")),
            "archived frame" to listOf(current.copy(parts = listOf(image), orbisVoiceCallId = call,
                orbisVoiceCallKind = "visual"), receipt, current),
            "invalid handle" to listOf(current.copy(parts = listOf(UIMessagePart.Image("orbis-video-frame://invalid")))),
        )
        for (vision in listOf(false, true)) {
            val model = Model(inputModalities = if (vision) listOf(Modality.TEXT, Modality.IMAGE) else listOf(Modality.TEXT))
            val transformerContext = TransformerContext(context, model, assistant, Settings())
            for ((name, source) in cases) {
                val transformed = OrbisVideoCallTransformer.transform(transformerContext, source)
                assertEquals("$name vision=$vision", source, transformed)
                val projected = projectOrbisVideoRequestImages(context, assistant.id.toString(), transformed, vision)
                if (name == "text" || name == "ordinary image") assertEquals(source, projected)
                assertEquals("$name vision=$vision", 0, context.privateStorageAccesses.get())
                assertSame(existingRuntime, OrbisVideoCallRuntime.getIfInitialized())
            }
        }
        // Explicit tool reads still project independently of automatic-frame admission. A
        // text-only model must reject the image before initializing its on-disk resolver.
        val unsupported = projectOrbisVideoRequestImages(context, assistant.id.toString(), listOf(current, receipt), false)
        assertTrue(unsupported.last().getTools().single().output.single() is UIMessagePart.Text)
        assertEquals(0, context.privateStorageAccesses.get())
        assertSame(existingRuntime, OrbisVideoCallRuntime.getIfInitialized())
    }

    @Test(timeout = 30_000)
    fun partialStreamRetriesOnlyModelStepAndPreservesToolResults() = runBlocking<Unit> {
        fixture(streaming = true, approval = false, expectedRequests = 3,
            batchWithEmptyResult = true, enableAutoRetry = true, disconnectStep = 2) { f ->
            val published = mutableListOf<List<UIMessage>>()
            val final = f.collect(onMessages = { published += it })
            assertEquals(listOf(1, 2), f.executions.toList())
            assertEquals(f.server.requests[1].encodedMessages, f.server.requests[2].encodedMessages)
            assertTrue(final.last().parts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("synthetic final answer") })
            assertFalse(final.last().parts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("synthetic discarded partial") })
            assertTrue(published.any { messages ->
                val tools = messages.last().getTools()
                tools.size == 2 && tools[0].isExecuted && !tools[1].isExecuted
            })
        }
    }

    @Test(timeout = 30_000)
    fun ordinaryToolErrorReturnsResultAndContinuesWithoutDiskAcknowledgement() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 2,
                batchWithEmptyResult = true, enableAutoRetry = true) { f ->
                f.toolAdapter = { tool -> tool.copy(execute = { throw IllegalArgumentException("synthetic tool error") }) }
                val final = f.collect(onDurableBoundary = { error("Ordinary chat must not wait for a disk acknowledgement") })
                assertTrue(final.last().getTools().all { it.isExecuted })
                assertTrue(final.last().parts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("synthetic final answer") })
                assertEquals(2, f.server.requests.last().json.getValue("messages").jsonArray.count {
                    it.jsonObject["role"] == JsonPrimitive("tool")
                })
                wireToolResults(f.server.requests.last()).forEach { result ->
                    val timing = assertToolTiming(result.getValue("content").jsonPrimitive.content, "调用异常")
                    assertFalse(timing.contains("调用已返回"))
                }
                assertNoSavedToolTiming(final)
            }
        }
    }

    @Test(timeout = 30_000)
    fun hostTurnGateRevocationStopsActualProviderRetryForBothTransportModes() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 1, busyFirst = true,
                enableAutoRetry = true) { fixture ->
                val gateChecks = AtomicInteger()
                val failure = runCatching {
                    fixture.collect(
                        consultationBusyWaitUntilMillis = System.currentTimeMillis() + 10_000,
                        requireActiveTurn = {
                            gateChecks.incrementAndGet()
                            // The first real loopback request is permitted. Its proven
                            // pre-generation busy response would normally trigger a retry.
                            if (fixture.server.requests.isNotEmpty()) {
                                throw CancellationException("synthetic host turn revoked before retry")
                            }
                        },
                    )
                }.exceptionOrNull()
                assertTrue("streaming=$streaming: $failure", failure is CancellationException)
                assertEquals("synthetic host turn revoked before retry", failure?.message)
                assertTrue(gateChecks.get() >= 3) // Loop start, first HTTP, retry admission.
                assertEquals(1, fixture.server.requests.size)
                assertTrue(fixture.executions.isEmpty())
                assertEquals(0, fixture.context.privateStorageAccesses.get())
            }
        }
    }

    @Test(timeout = 30_000)
    fun hostTurnGateStopsToolDispatchAndSurvivesCompactionWithoutUserMessages() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            // Cover revocation after model output, while the durable pre-dispatch ACK is
            // suspended, and between two tools from the same model response.
            for (phase in listOf("after_response", "during_checkpoint", "after_first_tool")) {
                fixture(streaming, approval = false, expectedRequests = 1,
                    batchWithEmptyResult = true, enableAutoRetry = true) { fixture ->
                    val active = AtomicBoolean(true)
                    if (phase == "after_first_tool") fixture.afterToolExecution = { active.set(false) }
                    val failure = runCatching {
                        fixture.collect(durableCheckpoints = true,
                            requireActiveTurn = {
                                if (!active.get() || (phase == "after_response" && fixture.server.requests.isNotEmpty())) {
                                    throw CancellationException("synthetic host turn revoked: $phase")
                                }
                            },
                            onDurableBoundary = { boundary ->
                                if (phase == "during_checkpoint" && boundary.toolCompleted == false) active.set(false)
                                boundary.result.complete(Unit)
                            },
                        )
                    }.exceptionOrNull()
                    assertTrue("$phase streaming=$streaming: $failure", failure is CancellationException)
                    assertEquals("synthetic host turn revoked: $phase", failure?.message)
                    assertEquals(if (phase == "after_first_tool") listOf(1) else emptyList<Int>(), fixture.executions.toList())
                    assertEquals(1, fixture.server.requests.size)
                    assertEquals(0, fixture.context.privateStorageAccesses.get())
                }
            }
            fixture(streaming, approval = false, expectedRequests = 1, compactionMode = "zero",
                enableAutoRetry = true) { fixture ->
                val active = AtomicBoolean(true)
                val compacted = AtomicReference<List<UIMessage>>(emptyList())
                val failure = runCatching {
                    fixture.collect(contextLimit = 0,
                        requireActiveTurn = {
                            // Only the host closure owns admission. It must remain effective
                            // when compaction has removed every original USER message.
                            if (!active.get()) throw CancellationException("synthetic host turn revoked after compaction")
                        },
                        onCompactionCommitted = { messages ->
                            compacted.set(messages)
                            active.set(false)
                        },
                    )
                }.exceptionOrNull()
                assertTrue("compacted streaming=$streaming: $failure", failure is CancellationException)
                assertEquals("synthetic host turn revoked after compaction", failure?.message)
                assertEquals(1, fixture.compactionCommitAttempts.get())
                assertTrue(compacted.get().first().isCompactionSummary())
                assertTrue(compacted.get().none { it.role == MessageRole.USER })
                assertEquals(listOf(1), fixture.executions.toList()) // The pre-revocation peer executed once.
                assertEquals(1, fixture.server.requests.size) // No compacted continuation HTTP.
                assertEquals(0, fixture.context.privateStorageAccesses.get())
            }
        }
    }

    @Test(timeout = 30_000)
    fun consultationWaitsOnlyForProvenPreGenerationBusyWithoutRepeatingTools() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 5, busyFirst = true) { fixture ->
                val result = fixture.collect(consultationBusyWaitUntilMillis = System.currentTimeMillis() + 10_000)
                assertEquals(listOf(1, 2, 3), fixture.executions.toList())
                assertTrue(result.last().parts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("synthetic final answer") })
                assertEquals(fixture.server.requests[0].encodedMessages, fixture.server.requests[1].encodedMessages)
                assertEquals(1, fixture.transforms.get())
            }
        }
    }

    @Test(timeout = 30_000)
    fun ordinaryChatAndExpiredConsultationDoNotAutoReplayBusy() = runBlocking<Unit> {
        for (deadline in listOf<Long?>(null, 1L)) {
            fixture(streaming = true, approval = false, expectedRequests = 1, busyFirst = true) { fixture ->
                val failure = runCatching { fixture.collect(consultationBusyWaitUntilMillis = deadline) }.exceptionOrNull()
                assertTrue(failure is me.rerere.ai.util.HttpException)
                assertTrue(fixture.executions.isEmpty())
            }
        }
    }
    @Test(timeout = 30_000)
    fun failedBeforeToolCheckpointDoesNotExecuteOrRetry() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 1,
                batchWithEmptyResult = true, enableAutoRetry = true) { fixture ->
                val boundaries = mutableListOf<String>()
                val failure = runCatching {
                    fixture.collect(durableCheckpoints = true, onDurableBoundary = { chunk ->
                        assertEquals(false, chunk.toolCompleted)
                        assertEquals("synthetic-call-1", chunk.toolCallId)
                        assertFalse(chunk.messages.last().getTools().first().isExecuted)
                        boundaries += "start1"
                        delay(30)
                        assertTrue(fixture.executions.isEmpty())
                        chunk.result.completeExceptionally(IOException("synthetic checkpoint write failed"))
                    })
                }.exceptionOrNull()
                assertTrue(failure is GenerationDurabilityException)
                assertEquals(listOf("start1"), boundaries)
                assertTrue(fixture.executions.isEmpty())
                assertEquals(1, fixture.server.requests.size)
                assertEquals(0, fixture.context.privateStorageAccesses.get())
            }
        }
    }

    @Test(timeout = 30_000)
    fun failedFirstToolReceiptDoesNotExecuteSecondToolOrRetryFirst() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 1,
                batchWithEmptyResult = true, enableAutoRetry = true) { fixture ->
                val boundaries = mutableListOf<String>()
                val failure = runCatching {
                    fixture.collect(durableCheckpoints = true, onDurableBoundary = { chunk ->
                        assertEquals("synthetic-call-1", chunk.toolCallId)
                        if (chunk.toolCompleted == true) {
                            boundaries += "receipt1"
                            assertTrue(chunk.messages.last().getTools().first().isExecuted)
                            delay(30)
                            assertEquals(listOf(1), fixture.executions.toList())
                            chunk.result.completeExceptionally(IOException("synthetic receipt write failed"))
                        } else {
                            boundaries += "start1"
                            assertTrue(fixture.executions.isEmpty())
                            chunk.result.complete(Unit)
                        }
                    })
                }.exceptionOrNull()
                assertTrue(failure is GenerationDurabilityException)
                assertEquals(listOf("start1", "receipt1"), boundaries)
                assertEquals(listOf(1), fixture.executions.toList())
                assertEquals(1, fixture.server.requests.size)
                assertEquals(0, fixture.context.privateStorageAccesses.get())
            }
        }
    }

    @Test(timeout = 30_000)
    fun streamingBatchWaitsForEveryDurableAcknowledgement() = runBlocking<Unit> {
        durableBatch(streaming = true)
    }

    @Test(timeout = 30_000)
    fun nonStreamingBatchWaitsForEveryDurableAcknowledgement() = runBlocking<Unit> {
        durableBatch(streaming = false)
    }

    private suspend fun durableBatch(streaming: Boolean) {
        fixture(streaming, approval = false, expectedRequests = 2,
            batchWithEmptyResult = true, enableAutoRetry = true) { fixture ->
            val events = Collections.synchronizedList(mutableListOf<String>())
            fixture.afterToolExecution = { step -> events += "execute$step" }
            val final = fixture.collect(durableCheckpoints = true, onDurableBoundary = { chunk ->
                val step = checkNotNull(chunk.toolCallId).substringAfterLast('-').toInt()
                assertEquals("synthetic_tool", chunk.toolName)
                assertEquals(0L, chunk.contextEpoch)
                val completed = checkNotNull(chunk.toolCompleted)
                events += if (completed) "receipt$step" else "start$step"
                val expectedExecuted = (1..if (completed) step else step - 1).toList()
                assertEquals(expectedExecuted, fixture.executions.toList())
                assertEquals(completed,
                    chunk.messages.last().getTools().single { it.toolCallId == chunk.toolCallId }.isExecuted)
                // Acceptance by collect is not an ACK: neither the next tool nor provider request
                // may get ahead while this simulated disk write is still outstanding.
                delay(30)
                assertEquals(expectedExecuted, fixture.executions.toList())
                assertEquals(1, fixture.server.requests.size)
                chunk.result.complete(Unit)
            })
            assertEquals(listOf("start1", "execute1", "receipt1", "start2", "execute2", "receipt2"), events.toList())
            assertEquals(listOf(1, 2), fixture.executions.toList())
            assertTrue(final.last().getTools().all { it.isExecuted })
            assertEquals(2, fixture.server.requests.size)
            assertEquals(2, fixture.server.requests.last().json.getValue("messages").jsonArray
                .count { it.jsonObject["role"] == JsonPrimitive("tool") })
            assertEquals(0, fixture.context.privateStorageAccesses.get())
        }
    }

    @Test(timeout = 30_000)
    fun cancelledBeforeToolAcknowledgementDoesNotExecuteOrRetry() = runBlocking<Unit> {
        fixture(streaming = true, approval = false, expectedRequests = 1,
            batchWithEmptyResult = true, enableAutoRetry = true) { fixture ->
            val boundaries = mutableListOf<String?>()
            val failure = runCatching {
                fixture.collect(durableCheckpoints = true, onDurableBoundary = { chunk ->
                    assertEquals(false, chunk.toolCompleted)
                    boundaries += chunk.toolCallId
                    chunk.result.cancel(CancellationException("synthetic cancellation before ACK"))
                })
            }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(listOf("synthetic-call-1"), boundaries)
            assertTrue(fixture.executions.isEmpty())
            assertEquals(1, fixture.server.requests.size)
            assertEquals(0, fixture.context.privateStorageAccesses.get())
        }
    }

    @Test(timeout = 30_000)
    fun cancellationAfterToolStartedLeavesUnknownWithoutReceiptContinuationOrRetry() = runBlocking<Unit> {
        interruptedToolResult(CancellationException("synthetic cancellation after external effect"))
    }

    @Test(timeout = 30_000)
    fun transportFailureAfterToolStartedLeavesUnknownWithoutReceiptContinuationOrRetry() = runBlocking<Unit> {
        interruptedToolResult(IOException("synthetic transport failed after external effect"))
    }

    @Test(timeout = 30_000)
    fun skillValidationFailureReturnsReceiptAndAllowsModelContinuation() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 2,
                batchWithEmptyResult = true, enableAutoRetry = true) { fixture ->
                fixture.beforeToolExecution = { throw IllegalArgumentException("Path does not exist: data") }
                fixture.toolAdapter = { tool -> tool.copy(execute = { args ->
                    me.rerere.rikkahub.data.ai.tools.workspaceSkillReceipt { tool.execute(args) }
                }) }
                val boundaries = mutableListOf<Pair<String?, Boolean?>>()
                val final = fixture.collect(durableCheckpoints = true, onDurableBoundary = { chunk ->
                    boundaries += chunk.toolCallId to chunk.toolCompleted
                    chunk.result.complete(Unit)
                })
                assertEquals(listOf("synthetic-call-1" to false, "synthetic-call-1" to true,
                    "synthetic-call-2" to false, "synthetic-call-2" to true), boundaries)
                assertTrue(fixture.executions.isEmpty())
                final.last().getTools().forEach { tool ->
                    val receipt=Json.parseToJsonElement((tool.output.single() as UIMessagePart.Text).text).jsonObject
                    assertEquals("skill_invalid_arguments_or_path",receipt["reason_code"]!!.jsonPrimitive.content)
                    assertEquals("unchanged",receipt["binding_state"]!!.jsonPrimitive.content)
                }
                assertTrue(final.last().parts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("synthetic final answer") })
                assertEquals(2,fixture.server.requests.size)
            }
        }
    }

    @Test(timeout = 30_000)
    fun prewriteRejectionCompletesDurableReceiptWithoutExternalEffectOrUnknownStop() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 2,
                batchWithEmptyResult = true, enableAutoRetry = true) { fixture ->
                fixture.beforeToolExecution = {
                    throw ToolRejectedBeforeExecutionException("合成写前校验拒绝；未执行。")
                }
                val boundaries = mutableListOf<Pair<String?, Boolean?>>()
                val final = fixture.collect(durableCheckpoints = true, onDurableBoundary = { chunk ->
                    boundaries += chunk.toolCallId to chunk.toolCompleted
                    chunk.result.complete(Unit)
                })

                assertEquals(listOf(
                    "synthetic-call-1" to false, "synthetic-call-1" to true,
                    "synthetic-call-2" to false, "synthetic-call-2" to true,
                ), boundaries)
                assertTrue(fixture.executions.isEmpty())
                val results = final.last().getTools().map { tool ->
                    Json.parseToJsonElement((tool.output.single() as UIMessagePart.Text).text).jsonObject
                }
                assertEquals(2, results.size)
                results.forEach { result ->
                    assertEquals("tool_rejected_before_execution", result["reason_code"]!!.jsonPrimitive.content)
                    assertFalse(result["execution_performed"]!!.jsonPrimitive.boolean)
                }
                assertTrue(final.last().parts.filterIsInstance<UIMessagePart.Text>()
                    .any { it.text.contains("synthetic final answer") })
                assertEquals(2, fixture.server.requests.size)
                assertEquals(0, fixture.context.privateStorageAccesses.get())
            }
        }
    }

    private suspend fun interruptedToolResult(interruption: Exception) {
        fixture(streaming = true, approval = false, expectedRequests = 1,
            batchWithEmptyResult = true, enableAutoRetry = true) { fixture ->
            val boundaries = mutableListOf<Pair<String?, Boolean?>>()
            // The fake effect is the in-memory counter only. A failure after it happened must not
            // be advertised as a completed receipt: the recovery journal owns UNKNOWN handling.
            fixture.afterToolExecution = { throw interruption }
            val failure = runCatching {
                fixture.collect(durableCheckpoints = true, onDurableBoundary = { chunk ->
                    boundaries += chunk.toolCallId to chunk.toolCompleted
                    chunk.result.complete(Unit)
                })
            }.exceptionOrNull()
            assertTrue("A possibly executed tool must stop the generation", failure != null)
            if (interruption is CancellationException) assertTrue(failure is CancellationException)
            assertEquals(listOf("synthetic-call-1" to false), boundaries)
            assertEquals(listOf(1), fixture.executions.toList())
            assertEquals(1, fixture.server.requests.size)
            assertFalse(fixture.lastPublished.flatMap { it.getTools() }.any { it.isExecuted })
            assertEquals(0, fixture.context.privateStorageAccesses.get())
            assertNoSavedToolTiming(fixture.lastPublished)
            assertFalse(fixture.server.requests.single().encodedMessages.contains(TOOL_TIMING_PREFIX))
        }
    }

    @Test(timeout = 30_000)
    fun legacyGatewayReasoningOnlyContinuationCompletesWithoutErrorOrToolReplay() = runBlocking<Unit> {
        fixture(streaming = true, approval = false, expectedRequests = 2, emptyContinuation = true, enableAutoRetry = true) { fixture ->
            val final = fixture.collect(collectorDelayMs = 20)
            assertEquals(listOf(1), fixture.executions.toList())
            assertEquals(2, fixture.server.requests.size)
            val continued = fixture.server.requests.last().json.getValue("messages").jsonArray
            assertTrue(continued.any { it.jsonObject["role"] == JsonPrimitive("tool") })
            // Silent completion follows the normal persistence path and retains the receipt.
            assertTrue(final.flatMap { it.getTools() }.any {
                it.toolCallId == "synthetic-call-1" && it.isExecuted
            })
            assertEquals(0, fixture.context.privateStorageAccesses.get())
        }
    }

    @Test(timeout = 30_000)
    fun streamingToolUsageCrossesReminderLineWithoutCreatingAHumanTurn() = runBlocking<Unit> {
        reminderChain(streaming = true)
    }

    @Test(timeout = 30_000)
    fun nonStreamingToolUsageCrossesReminderLineWithoutCreatingAHumanTurn() = runBlocking<Unit> {
        reminderChain(streaming = false)
    }

    private suspend fun reminderChain(streaming: Boolean) {
        fixture(streaming, approval = false, expectedRequests = 4, reminderOnly = true) { fixture ->
            val final = fixture.collect()
            val requests = fixture.server.requests.toList()
            assertFalse(requests.first().encodedMessages.contains("Orbis 上下文用量参考"))
            assertEquals(listOf(1, 2, 3), fixture.executions.toList())
            requests.zipWithNext().forEach { (before, after) ->
                assertTrue("The actual previous request must remain an exact serialized prefix",
                    after.encodedMessages.startsWith(before.encodedMessages.dropLast(1) + ","))
            }
            requests.drop(1).forEach { request ->
                val messages = request.json.getValue("messages").jsonArray.map { it.jsonObject }
                val notice = messages.withIndex().filter {
                    it.value["content"].toString().contains("Orbis 上下文用量参考")
                }.single()
                assertEquals(JsonPrimitive("system"), notice.value["role"])
                assertEquals("synthetic current human", wireText(messages.last {
                    it["role"] == JsonPrimitive("user")
                }.getValue("content")))
                assertEquals(JsonPrimitive("tool"), messages.last()["role"])
                val callIndex = messages.indexOfFirst { it["tool_calls"] != null }
                assertTrue("The host notice must precede the complete assistant/tool unit", notice.index < callIndex)
                messages.withIndex().filter { it.value["tool_calls"] != null }.forEach { (index, call) ->
                    val expectedIds = call.getValue("tool_calls").jsonArray.map { it.jsonObject.getValue("id") }
                    val receipts = messages.drop(index + 1).take(expectedIds.size)
                    assertTrue(receipts.all { it["role"] == JsonPrimitive("tool") })
                    assertEquals(expectedIds, receipts.map { it["tool_call_id"] })
                }
            }
            assertEquals(1, fixture.transforms.get())
            assertEquals(0, fixture.compactionCommitAttempts.get())
            assertTrue(fixture.lastCompactionEstimate >= 315_000)
            assertFalse(final.any { it.toText().contains("Orbis 上下文用量参考") })
            assertEquals(0, fixture.context.privateStorageAccesses.get())
        }
    }

    @Test(timeout = 30_000)
    fun streamingCompactionSameBatchUsesLatestRawTextAndContinuesWithPairedReceipts() = runBlocking<Unit> {
        compactChain(streaming = true, mode = "ok")
    }

    @Test(timeout = 30_000)
    fun nonStreamingCompactionZeroKeepStillRetainsProtocolTailAndContinues() = runBlocking<Unit> {
        compactChain(streaming = false, mode = "zero")
    }

    @Test(timeout = 30_000)
    fun failedCompactionCommitKeepsOriginalContextAndSameBatchWriteResult() = runBlocking<Unit> {
        compactChain(streaming = true, mode = "commit_failure")
    }

    @Test(timeout = 30_000)
    fun compactionExplicitKeepOverflowReturnsCorrectableErrorWithoutCommit() = runBlocking<Unit> {
        compactChain(streaming = false, mode = "bad_keep")
    }

    @Test(timeout = 30_000)
    fun privateToolThenSameRunCompactionCommitsAndContinuesWithPairedHistory() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 3,
                compactionMode = "after_private", privateMode = true) { fixture ->
                val final = fixture.collect()
                assertEquals(listOf(1), fixture.executions.toList())
                assertFalse(final.last().getTools().single { it.toolCallId == "synthetic-compact" }
                    .approvalState is ToolApprovalState.Denied)
                assertEquals(1, fixture.compactionCommitAttempts.get())
                assertEquals(3, fixture.server.requests.size)
                assertTrue(final.first().isCompactionSummary())
                assertEquals("RAW SUMMARY {battery_level}", final.first().toText())
                assertEquals(2, final.size)
                assertTrue(final.last().toText().contains("synthetic final answer"))

                // A real private-tool result reaches the second provider call. That call then
                // requests compaction, and the third HTTP request contains its committed receipt.
                val second = fixture.server.requests[1]
                assertTrue(second.encodedMessages.contains("synthetic tool result 1"))
                val third = fixture.server.requests[2]
                assertFalse(third.encodedMessages.contains("synthetic earlier human"))
                val results = wireToolResults(third)
                assertEquals(listOf("synthetic-call-1", "synthetic-compact"),
                    results.map { it.getValue("tool_call_id").jsonPrimitive.content })
                assertEquals("synthetic tool result 1",
                    toolBusinessContent(results[0].getValue("content").jsonPrimitive.content))
                val receipt = Json.parseToJsonElement(toolBusinessContent(
                    results[1].getValue("content").jsonPrimitive.content)).jsonObject
                assertEquals("compacted", receipt.getValue("status").jsonPrimitive.content)

                // Compaction retains the existing presentation flags on the protocol tail.
                assertTrue(final.last().privateRoomContentHidden)
                val visible = final.last().privateRoomSafePresentation()
                assertFalse(Json.encodeToString(UIMessage.serializer(), visible).contains("synthetic tool result 1"))
                assertFalse(visible.parts.filterIsInstance<UIMessagePart.Reasoning>()
                    .any { it.reasoning.contains("synthetic reasoning 2") || it.reasoning.contains("synthetic reasoning 3") })
                assertTrue(visible.toText().contains("synthetic final answer"))
                assertEquals(0, fixture.context.privateStorageAccesses.get())
            }
        }
    }

    private suspend fun compactChain(streaming: Boolean, mode: String) {
        fixture(streaming, approval = false, expectedRequests = 2, compactionMode = mode) { fixture ->
            val final = fixture.collect()
            val success = mode == "ok" || mode == "zero"
            assertEquals(listOf(1), fixture.executions.toList()) // Same-batch peer executes exactly once.
            assertEquals(1, fixture.transforms.get())
            assertEquals(if (mode == "bad_keep") 0 else 1, fixture.compactionCommitAttempts.get())
            assertEquals(success, final.first().isCompactionSummary())
            if (success) {
                assertEquals("RAW SUMMARY {battery_level}", final.first().toText())
                assertEquals(2, final.size)
                // Non-stream providers normalize omitted usage to zero; streaming leaves it null.
                // Neither may inherit the pre-compaction 350K measurement.
                assertEquals(0, final.last().usage?.promptTokens ?: 0)
                assertEquals(0, final.last().usage?.completionTokens ?: 0)
                assertTrue(estimateCurrentContext(final).tokens < 350_000)
                assertTrue(fixture.lastCompactionEstimate < 350_000)
                assertFalse(fixture.server.requests[1].encodedMessages.contains("synthetic earlier human"))
                assertFalse(fixture.server.requests[1].encodedMessages.contains("Orbis 上下文用量参考"))
            } else {
                assertEquals(fixture.initial, final.take(fixture.initial.size))
                assertTrue(fixture.server.requests[1].encodedMessages.contains("synthetic earlier human"))
            }
            val secondWire = fixture.server.requests[1].json.getValue("messages").jsonArray.map { it.jsonObject }
            val results = secondWire.filter { it["role"] == JsonPrimitive("tool") }
            assertEquals(listOf("synthetic-compact", "synthetic-call-1"), results.map { it.getValue("tool_call_id").jsonPrimitive.content })
            val peerContent = results[1].getValue("content").jsonPrimitive.content
            assertEquals("synthetic tool result 1", toolBusinessContent(peerContent))
            assertToolTiming(peerContent, "调用已返回")
            val compactContent = results[0].getValue("content").jsonPrimitive.content
            val compactTiming = assertToolTiming(compactContent, if (success) "调用已返回" else "调用异常")
            if (!success) assertFalse(compactTiming.contains("调用已返回"))
            val compactResult = Json.parseToJsonElement(toolBusinessContent(compactContent)).jsonObject
            assertEquals(if (success) "compacted" else "not_compacted", compactResult.getValue("status").jsonPrimitive.content)
            if (mode == "zero") assertEquals(1, compactResult.getValue("additional_protocol_messages").jsonPrimitive.int)
            assertTrue(final.last().toText().contains("synthetic final answer"))
            assertEquals(0, fixture.context.privateStorageAccesses.get())
            assertNoSavedToolTiming(final)
        }
    }

    @Test(timeout = 30_000)
    fun streamingThreeToolsPreserveActualRequestPrefixAndMergedUi() = runBlocking<Unit> {
        automaticChain(streaming = true)
    }

    @Test(timeout = 30_000)
    fun nonStreamingThreeToolsPreserveActualRequestPrefixAndMergedUi() = runBlocking<Unit> {
        automaticChain(streaming = false)
    }

    @Test(timeout = 30_000)
    fun streamingToolTimingIsRequestOnlyAndFrozenAcrossThreeContinuations() = runBlocking<Unit> {
        timedAutomaticChain(streaming = true)
    }

    @Test(timeout = 30_000)
    fun nonStreamingToolTimingIsRequestOnlyAndFrozenAcrossThreeContinuations() = runBlocking<Unit> {
        timedAutomaticChain(streaming = false)
    }

    @Test(timeout = 60_000)
    fun toolTimingPreferenceControlsEveryContinuationAndKeepsToolResults() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) for (enabled in listOf(false, true)) {
            fixture(streaming, approval = false, expectedRequests = 4) { f ->
                val final = f.collect(toolTimingHintsEnabled = enabled, allowObservation = false,
                    onMessages = ::assertNoSavedToolTiming)
                assertEquals(listOf(1, 2, 3), f.executions.toList())
                assertEquals(4, f.server.requests.size)
                f.server.requests.forEachIndexed { index, request ->
                    assertEquals(if (enabled) index else 0,
                        Regex(Regex.escape(TOOL_TIMING_PREFIX)).findAll(request.encodedMessages).count())
                    wireToolResults(request).forEachIndexed { toolIndex, result ->
                        assertEquals("synthetic tool result ${toolIndex + 1}",
                            toolBusinessContent(result.getValue("content").jsonPrimitive.content))
                    }
                }
                final.last().getTools().forEachIndexed { index, tool ->
                    assertEquals(listOf(UIMessagePart.Text("synthetic tool result ${index + 1}")), tool.output)
                }
                assertNoSavedToolTiming(final)
            }
        }
    }

    @Test(timeout = 60_000)
    fun disabledToolTimingKeepsApprovalResumeResultsAndDenial() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 2, mixedApprovalBatch = true) { f ->
                val paused = f.collect(toolTimingHintsEnabled = false)
                assertTrue(f.executions.isEmpty())
                val approved = paused.dropLast(1) + paused.last().copy(parts = paused.last().parts.map { part ->
                    if (part !is UIMessagePart.Tool) part else when (part.toolCallId) {
                        "synthetic-call-2" -> part.copy(approvalState = ToolApprovalState.Approved)
                        "synthetic-call-3" -> part.copy(approvalState = ToolApprovalState.Denied("synthetic no"))
                        else -> part
                    }
                })
                val final = f.collect(approved, toolTimingHintsEnabled = false,
                    durableCheckpoints = true, onMessages = ::assertNoSavedToolTiming)
                assertEquals(listOf(1, 2), f.executions.toList())
                f.server.requests.forEach { assertFalse(it.encodedMessages.contains(TOOL_TIMING_PREFIX)) }
                val results = wireToolResults(f.server.requests.last())
                assertEquals(3, results.size)
                assertEquals("synthetic tool result 1", results[0].getValue("content").jsonPrimitive.content)
                assertEquals("synthetic tool result 2", results[1].getValue("content").jsonPrimitive.content)
                val denial = Json.parseToJsonElement(results[2].getValue("content").jsonPrimitive.content).jsonObject
                assertEquals("人类拒绝执行工具。原因：synthetic no", denial.getValue("error").jsonPrimitive.content)
                assertNoSavedToolTiming(final)
            }
        }
    }

    private suspend fun timedAutomaticChain(streaming: Boolean) {
        fixture(streaming, approval = false, expectedRequests = 4) { f ->
            // Only the first successful response has reliable positive completion usage.
            // A later zero/missing measurement must not inherit the merged UI bubble's rate.
            f.server.completionTokensByStep = mapOf(1 to 40, 2 to 0)
            f.server.responseDelayMillis = 20
            f.afterToolExecution = { delay(25) }
            val final = f.collect(durableCheckpoints = true, allowObservation = false,
                onMessages = ::assertNoSavedToolTiming,
                admitOutput = { candidate -> assertNoSavedToolTiming(candidate); false },
                onDurableBoundary = { boundary ->
                    assertNoSavedToolTiming(boundary.messages)
                    boundary.result.complete(Unit)
                })
            assertEquals(listOf(1, 2, 3), f.executions.toList())
            assertEquals(1, f.transforms.get())
            assertFalse(f.server.requests.first().encodedMessages.contains(TOOL_TIMING_PREFIX))
            f.server.requests.zipWithNext().forEach { (previous, next) ->
                assertTrue("A later tool must not refresh an earlier receipt's time or prefix",
                    next.encodedMessages.startsWith(previous.encodedMessages.dropLast(1) + ","))
            }
            var previousElapsed = 0.0
            val results = wireToolResults(f.server.requests.last())
            assertEquals(3, results.size)
            results.forEachIndexed { index, result ->
                val content = result.getValue("content").jsonPrimitive.content
                assertEquals("synthetic tool result ${index + 1}", toolBusinessContent(content))
                val timing = assertToolTiming(content, "调用已返回")
                val toolSeconds = Regex("工具用时([0-9]+\\.[0-9]{3}) 秒")
                    .find(timing)!!.groupValues[1].toDouble()
                val elapsed = Regex("本次处理已过([0-9]+\\.[0-9]{3}) 秒")
                    .find(timing)!!.groupValues[1].toDouble()
                assertTrue("The actual suspended tool execution must be measured", toolSeconds >= 0.020)
                assertTrue(elapsed >= toolSeconds && elapsed > previousElapsed)
                previousElapsed = elapsed
                assertEquals("Rate needs positive usage from this successful provider response",
                    index == 0, timing.contains(" token/s（含等待）"))
                if (index == 0) {
                    assertTrue(Regex("上一响应平均([0-9]+\\.[0-9]{2}) token/s（含等待）")
                        .find(timing)!!.groupValues[1].toDouble() > 0)
                }
            }
            assertEquals(f.initial, final.take(f.initial.size))
            assertEquals(f.initial.size + 1, final.size)
            final.last().getTools().forEachIndexed { index, tool ->
                assertEquals(listOf(UIMessagePart.Text("synthetic tool result ${index + 1}")), tool.output)
            }
            assertNoSavedToolTiming(Json.decodeFromString<List<UIMessage>>(Json.encodeToString(final)))
            assertEquals(0, f.context.privateStorageAccesses.get())
        }
    }

    @Test(timeout = 60_000)
    fun approvalResumeProjectsOnlyNewExecutionTimingWithoutSavingOrReplayingIt() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 3, mixedApprovalBatch = true) { f ->
                f.server.completionTokensByStep = mapOf(1 to 40)
                f.server.responseDelayMillis = 20
                val paused = f.collect(onMessages = ::assertNoSavedToolTiming)
                assertTrue(f.executions.isEmpty())
                assertFalse(f.server.requests.single().encodedMessages.contains(TOOL_TIMING_PREFIX))
                assertNoSavedToolTiming(paused)
                val approved = paused.dropLast(1) + paused.last().copy(parts = paused.last().parts.map { part ->
                    if (part !is UIMessagePart.Tool) part else when (part.toolCallId) {
                        "synthetic-call-2" -> part.copy(approvalState = ToolApprovalState.Approved)
                        "synthetic-call-3" -> part.copy(approvalState = ToolApprovalState.Denied("synthetic no"))
                        else -> part
                    }
                })
                val final = f.collect(Json.decodeFromString<List<UIMessage>>(Json.encodeToString(approved)),
                    durableCheckpoints = true, onMessages = ::assertNoSavedToolTiming,
                    onDurableBoundary = { boundary ->
                        assertNoSavedToolTiming(boundary.messages); boundary.result.complete(Unit)
                    })
                assertEquals(listOf(1, 2), f.executions.toList())
                val results = wireToolResults(f.server.requests[1])
                assertEquals(3, results.size)
                results.forEachIndexed { index, result ->
                    val content = result.getValue("content").jsonPrimitive.content
                    val timing = assertToolTiming(content, if (index < 2) "调用已返回" else "工具未执行")
                    // Approval starts a new processing segment before any provider response;
                    // the pre-approval response's usage must not manufacture a current speed.
                    assertFalse(timing.contains(" token/s（含等待）"))
                    if (index < 2) assertEquals("synthetic tool result ${index + 1}", toolBusinessContent(content))
                    else {
                        assertTrue(toolBusinessContent(content).contains("denied"))
                        assertFalse(timing.contains("工具用时"))
                        assertFalse(timing.contains("调用已返回"))
                    }
                }
                assertNoSavedToolTiming(final)
                // A genuinely new human wake sees clean saved receipts, not this run's notice sidecar.
                f.server.finalOnly = true
                val next = f.collect(from = final + UIMessage.user("synthetic next human"), contextLimit = 20)
                assertFalse(f.server.requests.last().encodedMessages.contains(TOOL_TIMING_PREFIX))
                assertEquals(3, wireToolResults(f.server.requests.last()).size)
                assertNoSavedToolTiming(next)
                assertEquals(listOf(1, 2), f.executions.toList())
            }
        }
    }

    @Test(timeout = 30_000)
    fun readOnlyPreflightKeepsToolTimingOutOfBothWireAndHistory() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 2, batchWithEmptyResult = true) { f ->
                val final = f.collect(readOnlyLocalMemory = true, onMessages = ::assertNoSavedToolTiming)
                assertEquals(listOf(1, 2), f.executions.toList())
                assertEquals(2, wireToolResults(f.server.requests.last()).size)
                f.server.requests.forEach { assertFalse(it.encodedMessages.contains(TOOL_TIMING_PREFIX)) }
                assertNoSavedToolTiming(final)
            }
        }
    }

    @Test(timeout = 60_000)
    fun highToolInitiativeIsFrozenAcrossThreeContinuationsAndRefreshedForNewWake() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 5) { f ->
                val final = f.collect(toolInitiative = ToolInitiative.HIGH, allowObservation = false,
                    durableCheckpoints = true, onMessages = ::assertNoSavedToolInitiative,
                    admitOutput = { candidate -> assertNoSavedToolInitiative(candidate); false },
                    onDurableBoundary = { boundary ->
                        assertNoSavedToolInitiative(boundary.messages); boundary.result.complete(Unit)
                    })
                assertEquals(listOf(1, 2, 3), f.executions.toList())
                assertEquals(1, f.transforms.get())
                val requests = f.server.requests.toList()
                assertEquals(4, requests.size)
                requests.forEach { assertWireToolInitiative(it, ToolInitiative.HIGH) }
                requests.zipWithNext().forEach { (previous, next) ->
                    assertTrue("Initiative must not regenerate the prepared prefix at each tool step",
                        next.encodedMessages.startsWith(previous.encodedMessages.dropLast(1) + ","))
                }
                assertEquals(f.initial, final.take(f.initial.size))
                assertNoSavedToolInitiative(Json.decodeFromString<List<UIMessage>>(Json.encodeToString(final)))
                f.server.finalOnly = true
                val next = f.collect(from = final + UIMessage.user("synthetic new preference wake"),
                    contextLimit = 20, toolInitiative = ToolInitiative.HIGH, allowObservation = false,
                    onMessages = ::assertNoSavedToolInitiative)
                assertWireToolInitiative(f.server.requests.last(), ToolInitiative.HIGH)
                assertNoSavedToolInitiative(next)
                assertEquals(listOf(1, 2, 3), f.executions.toList())
                assertEquals(0, f.context.privateStorageAccesses.get())
            }
        }
    }

    @Test(timeout = 60_000)
    fun normalAndReadOnlyPreflightDoNotInjectToolInitiative() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            for ((initiative, readOnly) in listOf(ToolInitiative.NORMAL to false,
                ToolInitiative.LOW to true, ToolInitiative.HIGH to true)) {
                fixture(streaming, approval = false, expectedRequests = 2, batchWithEmptyResult = true) { f ->
                    val final = f.collect(toolInitiative = initiative, readOnlyLocalMemory = readOnly,
                        onMessages = ::assertNoSavedToolInitiative)
                    assertEquals(listOf(1, 2), f.executions.toList())
                    f.server.requests.forEach { request ->
                        assertFalse(request.encodedMessages.contains(TOOL_INITIATIVE_PREFIX))
                        assertFalse(request.encodedMessages.contains(checkNotNull(ToolInitiative.HIGH.prompt)))
                        assertFalse(request.encodedMessages.contains(checkNotNull(ToolInitiative.LOW.prompt)))
                    }
                    assertNoSavedToolInitiative(final)
                }
            }
        }
    }

    @Test(timeout = 60_000)
    fun lowToolInitiativeKeepsRealApprovalGateAndExecutionCounts() = runBlocking<Unit> {
        for (streaming in listOf(true, false)) {
            fixture(streaming, approval = false, expectedRequests = 2, mixedApprovalBatch = true) { f ->
                val paused = f.collect(toolInitiative = ToolInitiative.LOW, allowObservation = false,
                    onMessages = ::assertNoSavedToolInitiative)
                assertWireToolInitiative(f.server.requests.single(), ToolInitiative.LOW)
                assertTrue(f.executions.isEmpty())
                assertTrue(paused.last().getTools().any { it.isPending })
                val approved = paused.dropLast(1) + paused.last().copy(parts = paused.last().parts.map { part ->
                    if (part !is UIMessagePart.Tool) part else when (part.toolCallId) {
                        "synthetic-call-2" -> part.copy(approvalState = ToolApprovalState.Approved)
                        "synthetic-call-3" -> part.copy(approvalState = ToolApprovalState.Denied("synthetic no"))
                        else -> part
                    }
                })
                val final = f.collect(Json.decodeFromString<List<UIMessage>>(Json.encodeToString(approved)),
                    toolInitiative = ToolInitiative.LOW, allowObservation = false,
                    onMessages = ::assertNoSavedToolInitiative)
                assertEquals(listOf(1, 2), f.executions.toList())
                assertWireToolInitiative(f.server.requests.last(), ToolInitiative.LOW)
                val results = wireToolResults(f.server.requests.last())
                assertEquals(3, results.size)
                assertTrue(results.last().getValue("content").jsonPrimitive.content.contains("denied"))
                assertNoSavedToolInitiative(final)
                assertEquals(0, f.context.privateStorageAccesses.get())
            }
        }
    }

    private fun assertWireToolInitiative(request: CapturedRequest, initiative: ToolInitiative) {
        val text = checkNotNull(initiative.prompt)
        assertEquals(1, Regex(Regex.escape(TOOL_INITIATIVE_PREFIX)).findAll(request.encodedMessages).count())
        val messages = request.json.getValue("messages").jsonArray.map { it.jsonObject }
        // Compare decoded wire text: a human preference can contain real paragraph breaks,
        // while the serialized JSON necessarily carries their escaped representation.
        val contents = messages.mapNotNull { message ->
            when (val content = message["content"]) {
                is JsonPrimitive -> content.content
                is JsonArray -> content.joinToString("\n") { part ->
                    part.jsonObject["text"]?.jsonPrimitive?.content.orEmpty()
                }
                else -> null
            }
        }
        assertEquals(1, contents.sumOf { Regex(Regex.escape(text)).findAll(it).count() })
        assertTrue("Host preference must not enter the human query or ST capture",
            messages.filter { it["role"] == JsonPrimitive("user") }.none { it.toString().contains(TOOL_INITIATIVE_PREFIX) })
        val carrier = messages.single { it.toString().contains(TOOL_INITIATIVE_PREFIX) }
        assertTrue("Use a host-data system block or a complete tool result, never authored model text",
            carrier["role"] == JsonPrimitive("system") || carrier["role"] == JsonPrimitive("tool"))
        if (carrier["role"] == JsonPrimitive("system")) {
            assertEquals(JsonPrimitive("orbis_host_data_v1"), carrier["name"])
        }
    }

    private fun assertNoSavedToolInitiative(messages: List<UIMessage>) {
        val saved = Json.encodeToString(messages)
        assertFalse("Initiative is request-only, not saved chat or a completed tool's business output",
            saved.contains(TOOL_INITIATIVE_PREFIX))
        assertFalse(saved.contains("orbis_tool_initiative"))
    }

    private fun wireToolResults(request: CapturedRequest): List<JsonObject> =
        request.json.getValue("messages").jsonArray.map { it.jsonObject }
            .filter { it["role"] == JsonPrimitive("tool") }

    private fun toolBusinessContent(content: String): String = content.substringBefore(TOOL_TIMING_PREFIX).trimEnd()

    private fun assertToolTiming(content: String, outcome: String): String {
        assertEquals("Exactly one host timing notice belongs to each tool receipt", 1,
            Regex(Regex.escape(TOOL_TIMING_PREFIX)).findAll(content).count())
        val timing = content.substring(content.indexOf(TOOL_TIMING_PREFIX))
        assertTrue(timing.startsWith(TOOL_TIMING_PREFIX + outcome))
        assertTrue(Regex("本次处理已过[0-9]+\\.[0-9]{3} 秒").containsMatchIn(timing))
        assertTrue("The receipt must carry an actual offset-qualified phone wall clock",
            Regex("回执时间：[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2} [+-][0-9]{2}:[0-9]{2} \\[[^]]+]")
                .containsMatchIn(timing))
        return timing
    }

    private fun assertNoSavedToolTiming(messages: List<UIMessage>) {
        val saved = Json.encodeToString(messages)
        assertFalse("Request-only timing must not enter authored UI/history/checkpoints", saved.contains(TOOL_TIMING_PREFIX))
        assertFalse(saved.contains("orbis_tool_timing"))
    }

    @Test(timeout = 30_000)
    fun manualApprovalPausesWithoutExecutingToolOrSendingAnotherRequest() = runBlocking<Unit> {
        fixture(streaming = true, approval = true, expectedRequests = 1) { fixture ->
            val final = fixture.collect()
            assertEquals(1, fixture.server.requests.size)
            assertTrue(fixture.executions.isEmpty())
            val pending = final.last().getTools().single()
            assertTrue(pending.approvalState is ToolApprovalState.Pending)
            assertFalse(pending.isExecuted)
            assertEquals(1, fixture.transforms.get())
            assertEquals(0, fixture.context.privateStorageAccesses.get())
        }
    }

    @Test(timeout = 30_000)
    fun sameBatchEmptyResultRetainsBothToolReceiptsAndContinuesToText() = runBlocking<Unit> {
        fixture(streaming = true, approval = false, expectedRequests = 2, batchWithEmptyResult = true) { fixture ->
            val final = fixture.collect()
            assertEquals(listOf(1, 2), fixture.executions.toList())
            assertEquals(2, fixture.server.requests.size)
            val tools = final.last().getTools()
            assertEquals(listOf("synthetic-call-1", "synthetic-call-2"), tools.map { it.toolCallId })
            assertTrue(tools.all { it.isExecuted })
            assertEquals("synthetic tool result 1", (tools[0].output.single() as UIMessagePart.Text).text)
            val emptyReceipt = tools[1].output.single() as UIMessagePart.Text
            assertEquals("[Host receipt: tool invocation returned no content.]", emptyReceipt.text)
            assertEquals(JsonPrimitive(true), emptyReceipt.metadata?.get("host_empty_tool_result"))
            assertTrue(final.last().parts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("synthetic final answer") })
            assertEquals(fixture.initial, final.take(fixture.initial.size))
            assertEquals(fixture.initial.size + 1, final.size)
            val requests = fixture.server.requests.toList()
            assertTrue(requests[1].encodedMessages.startsWith(requests[0].encodedMessages.dropLast(1) + ","))
            val wireResults = requests[1].json.getValue("messages").jsonArray.map { it.jsonObject }
                .filter { it["role"] == JsonPrimitive("tool") }
            assertEquals(2, wireResults.size)
            assertEquals(listOf("synthetic-call-1", "synthetic-call-2"), wireResults.map { it.getValue("tool_call_id").jsonPrimitive.content })
            assertEquals("synthetic tool result 1", toolBusinessContent(wireResults[0].getValue("content").jsonPrimitive.content))
            assertEquals(emptyReceipt.text, toolBusinessContent(wireResults[1].getValue("content").jsonPrimitive.content))
            wireResults.forEach { assertToolTiming(it.getValue("content").jsonPrimitive.content, "调用已返回") }
            assertNoSavedToolTiming(final)
            assertEquals(0, fixture.context.privateStorageAccesses.get())
        }
    }

    @Test(timeout = 30_000)
    fun mixedBatchResumeRunsAutoAndApprovedOnceButNeverDenied() = runBlocking<Unit> {
        fixture(streaming = false, approval = false, expectedRequests = 2, mixedApprovalBatch = true) { fixture ->
            val paused = fixture.collect()
            assertEquals(1, fixture.server.requests.size)
            assertTrue(fixture.executions.isEmpty())
            val calls = paused.last().getTools()
            assertTrue(calls[0].approvalState is ToolApprovalState.Auto)
            assertTrue(calls[1].isPending && calls[2].isPending)
            assertTrue(calls[1].hostApproval != null && calls[1].approvalInputFingerprint != null)
            val resumed = paused.dropLast(1) + paused.last().copy(parts = paused.last().parts.map { part ->
                if (part !is UIMessagePart.Tool) part else when (part.toolCallId) {
                    "synthetic-call-2" -> part.copy(approvalState = ToolApprovalState.Approved)
                    "synthetic-call-3" -> part.copy(approvalState = ToolApprovalState.Denied("synthetic no"))
                    else -> part
                }
            })
            val final = fixture.collect(resumed)
            assertEquals(listOf(1, 2), fixture.executions.toList())
            assertEquals(2, fixture.server.requests.size)
            assertTrue(final.last().getTools().all { it.isExecuted })
            val wireResults = fixture.server.requests[1].json.getValue("messages").jsonArray
                .map { it.jsonObject }.filter { it["role"] == JsonPrimitive("tool") }
            assertEquals(listOf("synthetic-call-1", "synthetic-call-2", "synthetic-call-3"),
                wireResults.map { it.getValue("tool_call_id").jsonPrimitive.content })
            assertTrue(wireResults[2].getValue("content").jsonPrimitive.content.contains("denied"))
            assertEquals(0, fixture.context.privateStorageAccesses.get())
        }
    }

    @Test(timeout = 30_000)
    fun approvalRevokedBeforeExecutionPausesWithoutContinuation() = runBlocking<Unit> {
        fixture(streaming = false, approval = false, expectedRequests = 1, revokeBeforeExecution = true) { fixture ->
            val final = fixture.collect()
            assertEquals(1, fixture.server.requests.size)
            assertTrue(fixture.executions.isEmpty())
            assertTrue(final.last().getTools().single().isPending)
            assertEquals(0, fixture.context.privateStorageAccesses.get())
        }
    }

    private suspend fun automaticChain(streaming: Boolean) {
        fixture(streaming, approval = false, expectedRequests = 4) { fixture ->
            val final = fixture.collect()
            val requests = fixture.server.requests.toList()
            assertEquals(4, requests.size)
            assertEquals(listOf(1, 2, 3), fixture.executions.toList())
            assertEquals(1, fixture.transforms.get())
            assertEquals(1, fixture.schemas.get())
            assertEquals(1, fixture.systemPrompts.get())
            assertEquals(0, fixture.context.privateStorageAccesses.get())

            requests.zipWithNext().forEach { (previous, next) ->
                val before = previous.json.getValue("messages").jsonArray
                val after = next.json.getValue("messages").jsonArray
                assertEquals(before, JsonArray(after.take(before.size)))
                // Compare the original captured JSON substring too, not only a normalized parse.
                assertTrue(next.encodedMessages.startsWith(previous.encodedMessages.dropLast(1) + ","))
                assertEquals(
                    JsonObject(previous.json.filterKeys { it != "messages" }),
                    JsonObject(next.json.filterKeys { it != "messages" }),
                )
            }
            requests.forEachIndexed { index, request ->
                val messages = request.json.getValue("messages").jsonArray
                assertEquals(index, messages.count { it.jsonObject["role"] == JsonPrimitive("tool") })
                messages.map { it.jsonObject }.filter { "tool_calls" in it }.forEach {
                    assertEquals(1, it.getValue("tool_calls").jsonArray.size)
                }
                assertTrue(request.encodedMessages.contains("synthetic-dynamic-1"))
                assertFalse(request.encodedMessages.contains("SHOULD_ONLY_ACTIVATE_ON_A_NEW_HUMAN_WAKE"))
                assertEquals(128, request.json.getValue("max_tokens").jsonPrimitive.int)
            }

            // No rewritten/persisted authors, and the original one-bubble UI representation survives.
            assertEquals(fixture.initial, final.take(fixture.initial.size))
            assertEquals(fixture.initial.size + 1, final.size)
            assertEquals(MessageRole.ASSISTANT, final.last().role)
            assertEquals(listOf("synthetic-call-1", "synthetic-call-2", "synthetic-call-3"), final.last().getTools().map { it.toolCallId })
            assertTrue(final.last().getTools().all { it.isExecuted })
            assertTrue(final.last().parts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("synthetic final answer") })
        }
    }

    @Test fun bodyStatusAfterHumanReachesFirstHttpRequestAndStaysFrozenThroughTools() = runBlocking<Unit> {
        fixture(streaming = false, approval = false, expectedRequests = 2, batchWithEmptyResult = true) { f ->
            val storage = object : ActivityStorage {
                var value: String? = null
                override fun read() = value
                override fun write(text: String) { value = text }
            }
            var clock = BodyClock("synthetic", 0, 1_000_000)
            val repo = BodyRepository(storage) { clock }
            repo.define(BodyDefinition(listOf(BodyDimension("mood", "心情", halfLifeMinutes = 1.0),
                BodyDimension("secret", "私密合成指标", baseline = 37.0, isPrivate = true)),
                listOf(BodyRule("rest", mapOf("mood" to 8.0), listOf("synthetic"))), triggerMode = "auto"), 0, "define")
            repo.activate(1, "activate"); repo.setRunning(true)
            val runtime = BodyStatusRuntime(this, { BodyStatusOptions(it == f.assistantId.toString(), true) }, { repo })
            f.bodyStatusRuntime = runtime
            val conversation = Uuid.random()
            val source = f.initial.dropLast(1) + f.initial.last().copy(orbisUserMessageTime = OrbisUserMessageTime(1_000_000, "UTC", 0))
            runtime.recordHuman(f.assistantId.toString(), conversation.toString(), source.last())
            f.afterToolExecution = { clock = clock.copy(activeMs = 60_000); repo.refresh() }
            val final = f.collect(from = source, conversationId = conversation)
            val requests = f.server.requests.toList()
            val firstWire = requests.first().json.getValue("messages").jsonArray
            val status = firstWire.map { it.jsonObject }.single { it.toString().contains("当前身体状态") }
            assertEquals(JsonPrimitive("system"), status["role"])
            assertTrue(status.toString().contains("心情"))
            assertTrue(status.toString().contains("58"))
            assertTrue(status.toString().contains("私密合成指标"))
            assertEquals(source.last().toText(), wireText(firstWire.last().jsonObject.getValue("content")))
            assertEquals(firstWire, JsonArray(requests.last().json.getValue("messages").jsonArray.take(firstWire.size)))
            assertEquals(1, Regex("当前身体状态").findAll(requests.last().encodedMessages).count())
            assertFalse(final.toString().contains("当前身体状态"))
            assertEquals(source, final.take(source.size))
            assertEquals(0, f.context.privateStorageAccesses.get())
        }
    }

    @Test fun bodyConditionalRulesReachActualWireInSavedOrderAndFreezeThroughTools() = runBlocking<Unit> {
        for (streaming in listOf(false, true)) {
            fixture(streaming = streaming, approval = false, expectedRequests = 2, batchWithEmptyResult = true) { f ->
                val storage = object : ActivityStorage {
                    var value: String? = null
                    override fun read() = value
                    override fun write(text: String) { value = text }
                }
                var clock = BodyClock("synthetic", 0, 1_000_000)
                val repo = BodyRepository(storage) { clock }
                repo.define(BodyDefinition(listOf(BodyDimension("mood", "心情", halfLifeMinutes = 1.0),
                    BodyDimension("secret", "私密合成指标", baseline = 37.0, isPrivate = true)),
                    listOf(BodyRule("rest", mapOf("mood" to 8.0), listOf("synthetic"))), triggerMode = "auto"), 0, "define")
                repo.activate(1, "activate"); repo.setRunning(true)
                val conversation = Uuid.random()
                repo.human(conversation.toString(), "earlier-fixture-human", "ordinary baseline", false)
                val first = "假设正文输出内容占位"
                val second = "  人类原词与引号\"\n假设正文输出内容占位  "
                repo.configureInjection(conversation.toString(), BodyInjectionConfig(true, listOf(
                    BodyInjectionRule("current", listOf(BodyInjectionCondition("mood", "gte", value = 58.0)), first),
                    BodyInjectionRule("unmatched", listOf(BodyInjectionCondition("mood", "gte", value = 99.0)), "unmatched fixture sentence"),
                    BodyInjectionRule("change", listOf(BodyInjectionCondition("mood", "delta_gte", value = 8.0),
                        BodyInjectionCondition("secret", "range", min = 37.0, max = 37.0)), second)
                )), repo.snapshot().revision, "config")
                val runtime = BodyStatusRuntime(this, { BodyStatusOptions(it == f.assistantId.toString(), true) }, { repo })
                f.bodyStatusRuntime = runtime
                val source = f.initial.dropLast(1) + f.initial.last().copy(orbisUserMessageTime = OrbisUserMessageTime(1_000_000, "UTC", 0))
                runtime.recordHuman(f.assistantId.toString(), conversation.toString(), source.last())
                f.afterToolExecution = { step ->
                    if (step == 1) {
                        clock = clock.copy(activeMs = 60_000)
                        repo.refresh()
                        repo.configureInjection(conversation.toString(), BodyInjectionConfig(true), repo.snapshot().revision, "later-empty")
                    }
                }
                val final = f.collect(from = source, conversationId = conversation)
                val requests = f.server.requests.toList()
                assertEquals(2, requests.size)
                val firstWire = requests.first().json.getValue("messages").jsonArray
                val expected = first + "\n" + second
                val host = firstWire.map { it.jsonObject }.single { it.toString().contains("假设正文输出内容占位") }
                assertEquals(JsonPrimitive("system"), host["role"])
                val content = host.getValue("content")
                val texts = if (content is JsonArray) content.map { it.jsonObject.getValue("text").jsonPrimitive.content }
                    else listOf(content.jsonPrimitive.content)
                assertEquals(listOf(expected), texts.filter { it.contains("假设正文输出内容占位") })
                assertFalse(requests.first().encodedMessages.contains("当前身体状态"))
                assertFalse(requests.first().encodedMessages.contains("私密合成指标"))
                assertFalse(requests.first().encodedMessages.contains("unmatched fixture sentence"))
                assertEquals(source.last().toText(), wireText(firstWire.last().jsonObject.getValue("content")))
                assertEquals(firstWire, JsonArray(requests.last().json.getValue("messages").jsonArray.take(firstWire.size)))
                assertEquals(listOf(1, 2), f.executions)
                val recorded = repo.snapshot().logs.single { it.conversation == conversation.toString() && it.injection?.matchedRuleIds == listOf("current", "change") }
                assertEquals(expected, recorded.injection!!.report)
                assertEquals(58.0, recorded.values.getValue("mood"), 0.0)
                assertEquals(37.0, recorded.values.getValue("secret"), 0.0)
                assertEquals(BodyInjectionConfig(true), repo.injectionConfig())
                assertFalse(final.toString().contains("假设正文输出内容占位"))
                assertEquals(source, final.take(source.size))
                assertEquals(0, f.context.privateStorageAccesses.get())
            }
        }
    }

    @Test fun bodyConditionalNoMatchHasNoNumericFallbackOnActualWireOrToolContinuation() = runBlocking<Unit> {
        fixture(streaming = false, approval = false, expectedRequests = 2, batchWithEmptyResult = true) { f ->
            val repo = BodyRepository(object : ActivityStorage {
                var value: String? = null
                override fun read() = value
                override fun write(text: String) { value = text }
            }) { BodyClock("synthetic", 0, 1_000_000) }
            repo.define(BodyDefinition(listOf(BodyDimension("mood", "心情")),
                listOf(BodyRule("rest", mapOf("mood" to 8.0), listOf("synthetic"))), triggerMode = "auto"), 0, "define")
            repo.activate(1, "activate"); repo.setRunning(true)
            val conversation = Uuid.random()
            repo.configureInjection(conversation.toString(), BodyInjectionConfig(true, listOf(
                BodyInjectionRule("first-delta", listOf(BodyInjectionCondition("mood", "delta_gte", value = 0.0)), "假设正文输出内容占位"),
                BodyInjectionRule("too-high", listOf(BodyInjectionCondition("mood", "gte", value = 99.0)), "unmatched fixture sentence")
            )), repo.snapshot().revision, "config")
            val runtime = BodyStatusRuntime(this, { BodyStatusOptions(it == f.assistantId.toString(), true) }, { repo })
            f.bodyStatusRuntime = runtime
            val source = f.initial
            runtime.recordHuman(f.assistantId.toString(), conversation.toString(), source.last())
            val final = f.collect(from = source, conversationId = conversation)
            val requests = f.server.requests.toList()
            assertEquals(2, requests.size)
            requests.forEach { request ->
                assertFalse(request.encodedMessages.contains("当前身体状态"))
                assertFalse(request.encodedMessages.contains("当前AI身体数据"))
                assertFalse(request.encodedMessages.contains("假设正文输出内容占位"))
                assertFalse(request.encodedMessages.contains("unmatched fixture sentence"))
            }
            val firstWire = requests.first().json.getValue("messages").jsonArray
            assertEquals(source.last().toText(), wireText(firstWire.last().jsonObject.getValue("content")))
            assertEquals(firstWire, JsonArray(requests.last().json.getValue("messages").jsonArray.take(firstWire.size)))
            val receipt = repo.snapshot().logs.last { it.event == "host_human" }.injection!!
            assertTrue(receipt.matchedRuleIds.isEmpty())
            assertEquals(null, receipt.previousHumanSeq)
            assertEquals(null, receipt.report)
            assertEquals(58.0, BodyRules.values(repo.snapshot().snapshot, conversation.toString(), repo.snapshot().versions.last().definition).getValue("mood"), 0.0)
            assertEquals(listOf(1, 2), f.executions)
            assertEquals(source, final.take(source.size))
            assertEquals(0, f.context.privateStorageAccesses.get())
        }
    }

    @Test fun compactSegmentsReachDirectAndRelayHttpWithToolPairsAndKeptHumanHistory() = runBlocking<Unit> {
        for (streaming in listOf(false, true)) for (official in listOf(false, true)) {
            fixture(streaming = streaming, approval = false, expectedRequests = 3, compactionMode = "segments",
                modelId = "deepseek-v4-pro", officialDeepSeek = official,
                syntheticPrefixDiagnostics = true) { f ->
                val pairs = listOf(CompactionPair("synthetic compact thought 1", "synthetic compact summary 1"),
                    CompactionPair("", "synthetic compact summary 2"),
                    CompactionPair("synthetic compact thought 3", "synthetic compact summary 3"))
                val final = f.collect(contextLimit = 0)
                assertEquals(1, f.compactionCommitAttempts.get())
                assertEquals(listOf(1), f.executions)
                assertEquals(pairs, final.first().compactionPairs())
                assertEquals(1, final.count { it.compactionPairs() != null })
                assertTrue(final.any { it.id == f.initial.last().id })
                assertFalse(final.any { it.id == f.initial.first().id })
                assertFalse(final.flatMap { it.parts }.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("synthetic compact thought") })
                val second = f.server.requests[1].json.getValue("messages").jsonArray.map { it.jsonObject }
                val compactWireContent = second.single {
                    it["role"] == JsonPrimitive("tool") && it["tool_call_id"] == JsonPrimitive("synthetic-compact")
                }.getValue("content").jsonPrimitive.content
                val compactReceipt = Json.parseToJsonElement(compactWireContent.substringBefore("\n$TOOL_TIMING_PREFIX")).jsonObject
                assertEquals(JsonPrimitive(2), compactReceipt["keep_recent"])
                fun authoredText(content: JsonElement): String = if (content is JsonArray)
                    content.first().jsonObject.getValue("text").jsonPrimitive.content else content.jsonPrimitive.content
                fun assertPairWire(messages: List<JsonObject>) {
                    for (pair in pairs) {
                        val sent = messages.single { it["role"] == JsonPrimitive("assistant") && it["content"] == JsonPrimitive(pair.summary) }
                        assertEquals(JsonPrimitive(pair.thought), sent["reasoning_content"])
                    }
                    assertTrue(messages.any { it["role"] == JsonPrimitive("user") && authoredText(it.getValue("content")) == f.initial.last().toText() })
                    val calls = messages.flatMap { (it["tool_calls"] as? JsonArray).orEmpty() }.map { it.jsonObject.getValue("id").jsonPrimitive.content }
                    val results = messages.filter { it["role"] == JsonPrimitive("tool") }.map { it.getValue("tool_call_id").jsonPrimitive.content }
                    assertEquals(listOf("synthetic-compact", "synthetic-call-1"), calls)
                    assertEquals(calls, results)
                    assertTrue(messages.any { it["reasoning_content"] == JsonPrimitive("synthetic reasoning 1") })
                }
                assertPairWire(second)
                f.server.finalOnly = true
                val next = UIMessage.user("synthetic next human after paired compact")
                val nextFinal = f.collect(from = final + next, contextLimit = 0)
                val third = f.server.requests[2].json.getValue("messages").jsonArray.map { it.jsonObject }
                assertPairWire(third)
                val sentHuman = third.last { it["role"] == JsonPrimitive("user") }
                assertEquals(next.toText(), authoredText(sentHuman.getValue("content")))
                assertEquals(pairs, nextFinal.first().compactionPairs())
                assertEquals(final + next, nextFinal.take(final.size + 1))
                assertEquals(0, f.context.privateStorageAccesses.get())
                val diagnosticsRoot = checkNotNull(f.context.syntheticPrefixDiagnosticsDir)
                if (official) {
                    assertTrue(f.context.syntheticPrefixDiagnosticAccesses.get() > 0)
                    val diagnosticFile = File(diagnosticsRoot, "prefix-diagnostics/counts.jsonl")
                    assertTrue(diagnosticFile.isFile)
                    val rawDiagnostics = diagnosticFile.readText()
                    val diagnosticRows = rawDiagnostics.lineSequence().filter { it.isNotBlank() }
                        .map { Json.parseToJsonElement(it).jsonObject }.toList()
                    assertEquals(f.server.requests.size, diagnosticRows.size)
                    assertTrue(diagnosticRows.all { it["model"] == JsonPrimitive("pro") &&
                        it["protocol"] == JsonPrimitive("chat_completions") })
                    for (text in pairs.flatMap { listOf(it.thought, it.summary) }.filter { it.isNotEmpty() } +
                        listOf("synthetic next human after paired compact", "synthetic tool result 1")) {
                        assertFalse(rawDiagnostics.contains(text))
                    }
                    assertEquals(listOf("prefix-diagnostics/counts.jsonl"), diagnosticsRoot.walkTopDown()
                        .filter { it.isFile }.map { it.relativeTo(diagnosticsRoot).invariantSeparatorsPath }.toList())
                } else {
                    assertEquals(0, f.context.syntheticPrefixDiagnosticAccesses.get())
                    assertTrue(diagnosticsRoot.listFiles().orEmpty().isEmpty())
                }
            }
        }
    }

    @Test(timeout = 120_000)
    fun permanentPairedHintReachesLowThresholdRequestsAndRecompaction() = runBlocking<Unit> {
        permanentPairedVisibleTextChain(thresholdTokens = 1_000_000)
    }

    @Test(timeout = 120_000)
    fun permanentPairedHintReachesZeroThresholdRequestsAndRecompaction() = runBlocking<Unit> {
        permanentPairedVisibleTextChain(thresholdTokens = 0)
    }

    private suspend fun permanentPairedVisibleTextChain(thresholdTokens: Int) {
        for (streaming in listOf(false, true)) for (official in listOf(false, true)) {
            fixture(streaming = streaming, approval = false, expectedRequests = 4,
                compactionMode = "visible_pairs_repeat", modelId = "deepseek-v4-pro",
                officialDeepSeek = official, syntheticPrefixDiagnostics = true) { f ->
                f.pairedCompactionOverride = true
                f.compactionThresholdOverride = thresholdTokens
                val first = f.collect(contextLimit = 0)
                assertEquals(1, f.compactionCommitAttempts.get())
                assertEquals(visibleCompactionPairs(1), first.first().compactionPairs())
                assertEquals(listOf(1), f.executions)
                assertVisiblePairWire(f.server.requests[1], batch = 1)
                assertTrue(first.any { it.id == f.initial.last().id })
                assertFalse(first.any { it.id == f.initial.first().id })
                assertTrue(f.lastCompactionEstimate < 900_000)

                // A new real human wake creates a new control with the same permanent switch.
                // No one-shot request or experiment ledger is provided by this fixture.
                val human = UIMessage.user("synthetic human before second permanent compact")
                val second = f.collect(from = first + human, contextLimit = 0)
                assertEquals(2, f.compactionCommitAttempts.get())
                assertEquals(listOf(1, 2), f.executions)
                assertEquals(visibleCompactionPairs(2), second.first().compactionPairs())
                assertEquals(1, second.count { it.compactionPairs() != null })
                assertTrue(second.any { it.id == human.id })
                assertVisiblePairWire(f.server.requests[3], batch = 2)
                val beforeSecondCompact = f.server.requests[2].json.getValue("messages").jsonArray.map { it.jsonObject }
                for (pair in visibleCompactionPairs(1)) {
                    assertEquals(JsonPrimitive(pair.thought), beforeSecondCompact.single {
                        it["role"] == JsonPrimitive("assistant") && it["content"] == JsonPrimitive(pair.summary)
                    }["reasoning_content"])
                }
                assertTrue(f.lastCompactionEstimate < 900_000)

                val descriptions = f.server.requests.map { request ->
                    val compact = compactWireDefinition(request)
                    val description = compact.getValue("description").jsonPrimitive.content
                    assertTrue(description.contains(EXPECTED_PERMANENT_COMPACT_HINT))
                    assertEquals(1, Regex(Regex.escape(EXPECTED_PERMANENT_COMPACT_HINT)).findAll(description).count())
                    assertTrue(compact.getValue("parameters").jsonObject.getValue("properties").jsonObject.containsKey("segments"))
                    assertFalse(request.encodedMessages.contains("[Orbis 上下文用量]"))
                    description
                }
                assertEquals(1, descriptions.distinct().size)
                assertEquals(0, f.context.privateStorageAccesses.get())
            }
        }
    }

    @Test(timeout = 60_000)
    fun disabledPairedModeKeepsOrdinarySummaryAndOmitsPermanentHint() = runBlocking<Unit> {
        for (streaming in listOf(false, true)) {
            fixture(streaming = streaming, approval = false, expectedRequests = 2,
                compactionMode = "visible_pairs_off", modelId = "deepseek-v4-pro") { f ->
                f.pairedCompactionOverride = false
                f.compactionThresholdOverride = 0
                val final = f.collect(contextLimit = 0)
                assertEquals(1, f.compactionCommitAttempts.get())
                assertEquals(listOf(1), f.executions)
                assertTrue(final.first().isCompactionSummary())
                assertEquals(visibleCompactionText(1), final.first().toText())
                assertEquals(null, final.first().compactionPairs())
                assertTrue(final.first().parts.none { it is UIMessagePart.Reasoning })
                val messages = f.server.requests[1].json.getValue("messages").jsonArray.map { it.jsonObject }
                val ordinary = messages.single {
                    it["role"] == JsonPrimitive("assistant") && "tool_calls" !in it &&
                        it["content"] == JsonPrimitive(visibleCompactionText(1))
                }
                assertEquals(2, messages.count {
                    it["role"] == JsonPrimitive("assistant") && it["content"] == JsonPrimitive(visibleCompactionText(1))
                }) // The separate saved summary and the retained complete tool caller both keep its text.
                assertTrue(ordinary["reasoning_content"] == null || ordinary["reasoning_content"] == JsonPrimitive(""))
                assertTrue(messages.any { it["reasoning_content"] == JsonPrimitive("synthetic reasoning 1") })
                for (request in f.server.requests) {
                    val compact = compactWireDefinition(request)
                    assertFalse(compact.getValue("description").jsonPrimitive.content.contains(EXPECTED_PERMANENT_COMPACT_HINT))
                    assertFalse(compact.getValue("parameters").jsonObject.getValue("properties").jsonObject.containsKey("segments"))
                    assertFalse(request.encodedMessages.contains("[Orbis 上下文用量]"))
                }
                val receipt = Json.parseToJsonElement(toolBusinessContent(wireToolResults(f.server.requests[1]).single {
                    it["tool_call_id"] == JsonPrimitive("synthetic-visible-compact-1")
                }.getValue("content").jsonPrimitive.content)).jsonObject
                assertEquals(JsonPrimitive("compacted"), receipt["status"])
                assertEquals(0, f.context.privateStorageAccesses.get())
            }
        }
    }

    @Test(timeout = 120_000)
    fun pairedEmptyProbesReturnFullHintThenExplicitCurrentTextCompacts() = runBlocking<Unit> {
        pairedGuideProbeChain(mode = "guide_probe_empty", thresholdTokens = 1_000_000)
    }

    @Test(timeout = 120_000)
    fun pairedParameterProbesAtZeroThresholdReturnFullHintThenExplicitSummaryCompacts() = runBlocking<Unit> {
        pairedGuideProbeChain(mode = "guide_probe_parameters", thresholdTokens = 0)
    }

    private suspend fun pairedGuideProbeChain(mode: String, thresholdTokens: Int) {
        fun guideWireTextParts(content: JsonElement?): List<String> = when (content) {
            is JsonArray -> content.mapNotNull { block ->
                (block as? JsonObject)?.takeIf { it["type"] == JsonPrimitive("text") }
                    ?.get("text")?.jsonPrimitive?.content
            }
            is JsonPrimitive -> listOf(content.content)
            else -> emptyList()
        }
        fun guideWireText(content: JsonElement?): String = guideWireTextParts(content).joinToString("")
        for (streaming in listOf(false, true)) for (official in listOf(false, true)) {
            val scenario = "mode=$mode streaming=$streaming official=$official threshold=$thresholdTokens"
            fixture(streaming = streaming, approval = false, expectedRequests = 4,
                compactionMode = mode, modelId = "deepseek-v4-pro",
                officialDeepSeek = official, syntheticPrefixDiagnostics = true) { f ->
                f.pairedCompactionOverride = true
                f.compactionThresholdOverride = thresholdTokens
                var uncommittedPublications = 0
                val final = f.collect(contextLimit = 0, onMessages = { messages ->
                    if (f.compactionCommitAttempts.get() == 0) {
                        uncommittedPublications++
                        assertEquals(scenario, f.initial, messages.take(f.initial.size))
                        assertTrue(scenario, messages.none { it.isCompactionSummary() })
                        assertEquals(scenario, 0L, f.lastPublishedContextEpoch)
                    }
                }, onCompactionCommitted = {
                    // Only the third, explicitly sourced call may reach the commit callback.
                    assertEquals(scenario, 3, f.server.requests.size)
                    assertEquals(scenario, 1, f.compactionCommitAttempts.get())
                    assertEquals(scenario, 0L, f.lastPublishedContextEpoch)
                })
                assertTrue(scenario, uncommittedPublications > 0)
                assertEquals(scenario, 1, f.compactionCommitAttempts.get())
                assertEquals(scenario, 1L, f.lastPublishedContextEpoch)
                assertEquals(scenario, listOf(1), f.executions)
                assertEquals(scenario, visibleCompactionPairs(1), final.first().compactionPairs())
                assertEquals(scenario, 1, final.count { it.isCompactionSummary() })
                assertTrue(scenario, f.lastCompactionEstimate < 900_000)

                // Request0 is the actual provider projection: official Pro carries its model
                // notice as a separate Text block on USER; a relay carries that notice as SYSTEM.
                // First bind every authored message to an exact role/Text block, in original order.
                val historyPrefix = f.server.requests.first().json.getValue("messages").jsonArray.map { it.jsonObject }
                val originalHistoryIndices = f.initial.map { original ->
                    val matches = historyPrefix.withIndex().filter { (_, message) ->
                        message["role"] == JsonPrimitive(original.role.name.lowercase()) &&
                            guideWireTextParts(message["content"]).count { it == original.toText() } == 1
                    }
                    assertEquals("$scenario exact original ${original.role} Text block", 1, matches.size)
                    matches.single().index
                }
                assertTrue("$scenario original message order",
                    originalHistoryIndices.zipWithNext().all { (a, b) -> a < b })

                for (probeStep in 1..2) {
                    val request = f.server.requests[probeStep]
                    val messages = request.json.getValue("messages").jsonArray.map { it.jsonObject }
                    // Both calls are carried into the next real HTTP request as ordinary results.
                    val receipt = Json.parseToJsonElement(toolBusinessContent(wireToolResults(request).single {
                        it["tool_call_id"] == JsonPrimitive("synthetic-guide-compact-$probeStep")
                    }.getValue("content").jsonPrimitive.content)).jsonObject
                    assertEquals(scenario, JsonPrimitive("not_compacted"), receipt["status"])
                    assertEquals(scenario, JsonPrimitive(false), receipt["context_changed"])
                    assertEquals(scenario, JsonPrimitive(true), receipt["original_context_preserved"])
                    val instructions = receipt.getValue("instructions").jsonPrimitive.content
                    assertTrue(scenario, instructions.contains(EXPECTED_PERMANENT_COMPACT_HINT))
                    assertEquals(scenario, 1, Regex(Regex.escape(EXPECTED_PERMANENT_COMPACT_HINT)).findAll(instructions).count())
                    assertTrue(scenario, instructions.contains("use_last_message") && instructions.contains("summary"))
                    assertEquals("$scenario probe=$probeStep unchanged serialized history prefix",
                        historyPrefix, messages.take(historyPrefix.size))
                    assertTrue(scenario, messages.none { candidate -> visibleCompactionPairs(1).any {
                        candidate["content"] == JsonPrimitive(it.summary)
                    } })
                    val caller = messages.single { message -> (message["tool_calls"] as? JsonArray).orEmpty().any {
                        it.jsonObject["id"] == JsonPrimitive("synthetic-guide-compact-$probeStep")
                    } }
                    assertTrue(scenario, guideWireText(caller["content"]).isNotBlank())
                    val arguments = caller.getValue("tool_calls").jsonArray.map { it.jsonObject }
                        .single { it["id"] == JsonPrimitive("synthetic-guide-compact-$probeStep") }
                        .getValue("function").jsonObject.getValue("arguments").jsonPrimitive.content
                    val expectedArguments = when {
                        mode == "guide_probe_empty" -> "{}"
                        probeStep == 1 -> "{\"keep_recent\":1}"
                        else -> "{\"use_last_message\":true,\"keep_recent\":999}"
                    }
                    assertEquals(scenario, Json.parseToJsonElement(expectedArguments), Json.parseToJsonElement(arguments))
                }
                val committedRequest = f.server.requests[3]
                val committedMessages = committedRequest.json.getValue("messages").jsonArray.map { it.jsonObject }
                for (pair in visibleCompactionPairs(1)) {
                    assertEquals(scenario, JsonPrimitive(pair.thought), committedMessages.single {
                        it["role"] == JsonPrimitive("assistant") && it["content"] == JsonPrimitive(pair.summary)
                    }["reasoning_content"])
                }
                val calls = committedMessages.flatMap { (it["tool_calls"] as? JsonArray).orEmpty() }
                    .map { it.jsonObject.getValue("id").jsonPrimitive.content }
                val results = wireToolResults(committedRequest)
                assertEquals(scenario, calls, results.map { it.getValue("tool_call_id").jsonPrimitive.content })
                assertEquals(scenario, calls.size, calls.distinct().size)
                assertTrue(scenario, calls.contains("synthetic-guide-compact-3") && calls.contains("synthetic-call-1"))
                val committed = Json.parseToJsonElement(toolBusinessContent(results.single {
                    it["tool_call_id"] == JsonPrimitive("synthetic-guide-compact-3")
                }.getValue("content").jsonPrimitive.content)).jsonObject
                assertEquals(scenario, JsonPrimitive("compacted"), committed["status"])
                assertEquals(scenario, JsonPrimitive(2), committed["keep_recent"])
                for (request in f.server.requests) {
                    val compact = compactWireDefinition(request)
                    assertTrue(scenario, compact.getValue("description").jsonPrimitive.content.contains(EXPECTED_PERMANENT_COMPACT_HINT))
                    assertTrue(scenario, compact.getValue("parameters").jsonObject.getValue("properties").jsonObject.containsKey("segments"))
                    assertFalse(scenario, request.encodedMessages.contains("[Orbis 上下文用量]"))
                }
                assertEquals(scenario, 1, f.server.requests.map { compactWireDefinition(it) }.distinct().size)
                assertEquals(scenario, 0, f.context.privateStorageAccesses.get())
            }
        }
    }

    private fun compactWireDefinition(request: CapturedRequest): JsonObject = request.json.getValue("tools").jsonArray
        .map { it.jsonObject.getValue("function").jsonObject }.single { it["name"] == JsonPrimitive("compact") }

    private fun assertVisiblePairWire(request: CapturedRequest, batch: Int) {
        val messages = request.json.getValue("messages").jsonArray.map { it.jsonObject }
        for (pair in visibleCompactionPairs(batch)) {
            val sent = messages.single {
                it["role"] == JsonPrimitive("assistant") && it["content"] == JsonPrimitive(pair.summary)
            }
            assertEquals(JsonPrimitive(pair.thought), sent["reasoning_content"])
        }
        val calls = messages.flatMap { (it["tool_calls"] as? JsonArray).orEmpty() }
            .map { it.jsonObject.getValue("id").jsonPrimitive.content }
        val results = wireToolResults(request)
        assertEquals(calls, results.map { it.getValue("tool_call_id").jsonPrimitive.content })
        assertEquals(calls.size, calls.distinct().size)
        assertTrue(calls.contains("synthetic-visible-compact-$batch"))
        assertTrue(calls.contains("synthetic-call-$batch"))
        val receipt = Json.parseToJsonElement(toolBusinessContent(results.single {
            it["tool_call_id"] == JsonPrimitive("synthetic-visible-compact-$batch")
        }.getValue("content").jsonPrimitive.content)).jsonObject
        assertEquals(JsonPrimitive("compacted"), receipt["status"])
        assertEquals(JsonPrimitive(2), receipt["keep_recent"])
        assertTrue(messages.any { it["reasoning_content"] == JsonPrimitive("synthetic reasoning ${if (batch == 1) 1 else 3}") })
    }

    @Test fun voiceNoteBodyStatusReachesFirstRequestAndStaysFrozenThroughTools() = runBlocking<Unit> {
        fixture(streaming = false, approval = false, expectedRequests = 2, batchWithEmptyResult = true) { f ->
            val storage = object : ActivityStorage {
                var value: String? = null
                override fun read() = value
                override fun write(text: String) { value = text }
            }
            var clock = BodyClock("synthetic", 0, 1_000_000)
            val repo = BodyRepository(storage) { clock }
            repo.define(BodyDefinition(listOf(BodyDimension("mood", "心情", halfLifeMinutes = 1.0)),
                listOf(BodyRule("rest", mapOf("mood" to 8.0), listOf("synthetic"))), triggerMode = "auto"), 0, "define")
            repo.activate(1, "activate"); repo.setRunning(true)
            val runtime = BodyStatusRuntime(this, { BodyStatusOptions(it == f.assistantId.toString(), true) }, { repo })
            f.bodyStatusRuntime = runtime
            val conversation = Uuid.random()
            val audio = UIMessagePart.Audio("file:///not-opened-by-body/voice.wav",
                me.rerere.rikkahub.data.model.orbisVoiceNoteMetadata("synthetic rest"))
            val source = f.initial.dropLast(1) + f.initial.last().copy(parts = listOf(audio))
            runtime.recordHuman(f.assistantId.toString(), conversation.toString(), source.last())
            f.afterToolExecution = { clock = clock.copy(activeMs = 60_000); repo.refresh() }
            val final = f.collect(from = source, conversationId = conversation)
            val requests = f.server.requests.toList()
            assertEquals(2, requests.size)
            val firstWire = requests.first().json.getValue("messages").jsonArray
            val status = firstWire.map { it.jsonObject }.single { it.toString().contains("当前身体状态") }
            assertEquals(JsonPrimitive("system"), status["role"])
            assertTrue(status.toString().contains("58"))
            assertEquals("[语音条转写] synthetic rest", wireText(firstWire.last().jsonObject.getValue("content")))
            assertFalse(requests.first().encodedMessages.contains("voice.wav"))
            assertEquals(firstWire, JsonArray(requests.last().json.getValue("messages").jsonArray.take(firstWire.size)))
            assertEquals(1, Regex("当前身体状态").findAll(requests.last().encodedMessages).count())
            assertEquals(1, repo.snapshot().auto.marks.size)
            assertEquals(source, final.take(source.size))
            assertFalse(final.toString().contains("当前身体状态"))
            assertEquals(0, f.context.privateStorageAccesses.get())
        }
    }

    // The fixture has one authored text block. Orbis may append its existing model receipt;
    // assert that separately instead of confusing host metadata with the human's own text.
    private fun wireText(content: JsonElement): String = when (content) {
        is JsonPrimitive -> content.content
        is JsonArray -> {
            val texts = content.map {
                check(it.jsonObject["type"] == JsonPrimitive("text"))
                it.jsonObject.getValue("text").jsonPrimitive.content
            }
            assertTrue(texts.drop(1).all { it.startsWith("[Orbis 客户端模型信息：") })
            texts.first()
        }
        else -> error("Expected synthetic text content")
    }

    @Test fun fiveVisualFamiliesReturnActualImagesBeforeNextModelRevision() = runBlocking {
        for(family in listOf("theme","meter","gallery","widget","native")) {
            fixture(streaming=false,approval=false,expectedRequests=4,visualPreview=true) {f ->
                val base=InstrumentationRegistry.getInstrumentation().targetContext
                val context=object: android.content.ContextWrapper(base) {
                    override fun getFilesDir()=f.context.filesDir
                    override fun getApplicationContext(): android.content.Context=this
                }
                val scenario=me.rerere.rikkahub.data.orbis.visual.PreviewLoopbackScenario(context,Assistant(id=f.assistantId),family)
                val images=mutableListOf<String>()
                f.toolAdapter={tool -> tool.copy(execute={args ->
                    tool.execute(args)
                    val step=args.jsonObject.getValue("step").jsonPrimitive.int
                    if(step>1) assertTrue("$family must return image before revision",f.server.requests.last().encodedMessages.contains("data:image/"))
                    scenario.step(step).also {parts ->
                        val image=parts.filterIsInstance<UIMessagePart.Image>().first()
                        val bytes=File(android.net.Uri.parse(image.url).path!!).readBytes()
                        images+=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
                    }
                })}
                f.collect()
                assertEquals(listOf(1,2,3),f.executions)
                assertEquals("$family must return all three images",3,images.size)
                assertTrue("$family must show changed pixels",images[0]!=images[1])
                assertEquals(3,f.server.requests.count {it.encodedMessages.contains("data:image/")})
            }
        }
    }

    @Test(timeout = 90_000)
    fun workspaceWritesKeepExecutingBindingThroughAutoApprovalAndRestart() = runBlocking<Unit> {
        for (manual in listOf(false, true)) {
            fixture(streaming = false, approval = manual, expectedRequests = 2) { f ->
                val context = InstrumentationRegistry.getInstrumentation().targetContext
                val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "workspace-loop-").toFile()
                val database = androidx.room.Room.inMemoryDatabaseBuilder(context,
                    me.rerere.rikkahub.data.db.AppDatabase::class.java).build()
                try {
                    val store = me.rerere.rikkahub.data.datastore.SettingsStore(context,
                        me.rerere.rikkahub.AppScope().also { it.cancel() })
                    val manager = me.rerere.workspace.WorkspaceManager(File(root, "workspaces"))
                    val repository = me.rerere.rikkahub.data.repository.WorkspaceRepository(database.workspaceDao(),
                        manager, me.rerere.workspace.RootfsInstaller(manager), store)
                    val workspace = Uuid.random().toString()
                    repository.createNative(workspace, "Synthetic original workspace")
                    val path = if (manual) "/workspace/合成页面.html" else "/workspace/合成文档.md"
                    val body = if (manual) "<p>假设正文输出内容占位</p>" else "# 假设正文输出内容占位\n"
                    val arguments = buildJsonObject { put("path", path); put("text", body) }.toString()
                    val native = me.rerere.rikkahub.data.ai.tools.createWorkspaceTools(workspace, repository)
                        .single { it.name == "workspace_write_file" }.copy(needsApproval = { manual })
                    var grants: String? = null
                    val approvals = me.rerere.rikkahub.data.ai.approval.ToolApprovalStore({ grants }, { grants = it })
                    val bound = me.rerere.rikkahub.data.ai.approval.bindToolApproval(native, f.assistantId.toString(), approvals)
                    f.toolAdapter = { bound }
                    f.server.responseToolName = bound.name
                    f.server.responseToolArguments = arguments
                    val persisted = File(root, "messages.json")
                    var persistedCompleted = false
                    suspend fun collect(from: List<UIMessage>): List<UIMessage> = f.collect(from,
                        durableCheckpoints = true, onDurableBoundary = { boundary ->
                            persisted.writeText(Json.encodeToString(boundary.messages))
                            val reopened = Json.decodeFromString<List<UIMessage>>(persisted.readText())
                            reopened.flatMap { it.getTools() }.filter { it.isExecuted }.forEach {
                                assertEquals(bound.hostApproval, it.hostApproval)
                                assertEquals(me.rerere.rikkahub.data.ai.approval.approvalInputFingerprint(arguments),
                                    it.approvalInputFingerprint)
                                persistedCompleted = true
                                f.server.finalOnly = true
                            }
                            boundary.result.complete(Unit)
                        })
                    var final = collect(f.initial)
                    if (manual) {
                        val pending = final.last().getTools().single()
                        assertTrue(pending.isPending)
                        assertEquals(bound.hostApproval, pending.hostApproval)
                        val approved = final.dropLast(1) + final.last().copy(parts = final.last().parts.map {
                            if (it is UIMessagePart.Tool) it.copy(approvalState = ToolApprovalState.Approved) else it
                        })
                        final = collect(Json.decodeFromString(Json.encodeToString(approved)))
                    }
                    assertTrue(persistedCompleted)
                    persisted.writeText(Json.encodeToString(final))
                    val reopened = Json.decodeFromString<List<UIMessage>>(persisted.readText())
                    val executed = reopened.last().getTools().single()
                    assertEquals(bound.hostApproval, executed.hostApproval)
                    assertEquals(if (manual) ToolApprovalState.Approved else ToolApprovalState.Auto, executed.approvalState)
                    val file = me.rerere.rikkahub.ui.components.message.editedWorkspaceFiles(reopened.last().parts).single()
                    assertEquals(workspace, file.workspaceId)
                    assertEquals(path, file.path)
                    val otherWorkspace = Uuid.random()
                    repository.createNative(otherWorkspace.toString(), "Synthetic later workspace")
                    repository.writeNativeText(otherWorkspace.toString(), path, "other workspace bytes", true)
                    store.settingsFlow.value = store.settingsFlow.value.copy(
                        assistants = listOf(Assistant(id = f.assistantId, workspaceId = otherWorkspace)))
                    val exported = ByteArrayOutputStream()
                    repository.exportRootfsFile(file.workspaceId, file.path, exported)
                    assertTrue(body.toByteArray(Charsets.UTF_8).contentEquals(exported.toByteArray()))
                    val callFile = me.rerere.rikkahub.ui.pages.chat.orbisCallFiles(reopened.map { it.toMessageNode() })
                        .filterIsInstance<me.rerere.rikkahub.ui.pages.chat.OrbisCallFile.Workspace>().single()
                    assertEquals(workspace, callFile.workspaceId)
                    assertEquals(2, f.server.requests.size)
                    assertFalse(manager.hasRootfs(workspace))
                } finally {
                    database.close()
                    root.deleteRecursively()
                }
            }
        }
    }

    private suspend fun fixture(
        streaming: Boolean,
        approval: Boolean,
        expectedRequests: Int,
        batchWithEmptyResult: Boolean = false,
        mixedApprovalBatch: Boolean = false,
        revokeBeforeExecution: Boolean = false,
        compactionMode: String? = null,
        reminderOnly: Boolean = false,
        emptyContinuation: Boolean = false,
        continuationFailureCode: String = "upstream_empty_completion",
        enableAutoRetry: Boolean = false,
        busyFirst: Boolean = false,
        finalText: String = "synthetic final answer",
        privateMode: Boolean = false,
        memoryMode: Boolean = false,
        catalogConflictStep: Int? = null,
        disconnectStep: Int? = null,
        nativeTools: Set<me.rerere.ai.provider.BuiltInTools> = emptySet(),
        visualPreview: Boolean = false,
        modelId: String = "synthetic-cache-probe",
        officialDeepSeek: Boolean = false,
        syntheticPrefixDiagnostics: Boolean = false,
        block: suspend (Fixture) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(instrumentation is IsolatedGenerationLoopRunner) { "Select the isolated generation-loop test runner." }
        check(instrumentation.targetContext.applicationContext.javaClass == Application::class.java) {
            "Synthetic fixture must not start the real application."
        }
        val context = NoPrivateStorageContext(instrumentation.targetContext)
        val archiveRoot=File(instrumentation.targetContext.cacheDir,"game-projection-"+java.util.UUID.randomUUID()).apply {mkdirs()}
        context.syntheticFilesDir=archiveRoot
        val diagnosticsRoot = if (syntheticPrefixDiagnostics) File(instrumentation.targetContext.cacheDir,
            "prefix-diagnostics-fixture-" + java.util.UUID.randomUUID()).apply { check(mkdirs()) } else null
        context.syntheticPrefixDiagnosticsDir = diagnosticsRoot
        val server = LoopbackFixture(expectedRequests, batchWithEmptyResult, mixedApprovalBatch, compactionMode, reminderOnly, emptyContinuation, continuationFailureCode, busyFirst, finalText, privateMode, memoryMode, catalogConflictStep, disconnectStep, visualPreview)
        val requestBudget = AtomicInteger()
        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .writeTimeout(3, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .dns { name ->
                if (name != "127.0.0.1") throw IOException("Fixture disallows DNS/non-loopback destinations.")
                listOf(LOOPBACK)
            }
            .addInterceptor { chain ->
                val sourceRequest = chain.request()
                val actualRequest = if (officialDeepSeek) {
                    val sourceUrl = sourceRequest.url
                    check(sourceUrl.scheme == "https" && sourceUrl.host == "api.deepseek.com" && sourceUrl.port == 443 &&
                        sourceUrl.encodedPath == "/v1/chat/completions" && sourceUrl.query == null)
                    sourceRequest.newBuilder().url("http://127.0.0.1:${server.port}/v1/chat/completions").build()
                } else sourceRequest
                val url = actualRequest.url
                if (url.scheme != "http" || url.host != "127.0.0.1" || url.port != server.port ||
                    url.encodedPath != "/v1/chat/completions" || url.query != null ||
                    actualRequest.method != "POST" || requestBudget.incrementAndGet() > expectedRequests
                ) throw IOException("Fixture endpoint or request budget violation.")
                chain.proceed(actualRequest)
            }
            .build()
        try {
            val model = Model(modelId = modelId, displayName = "Synthetic only", abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING), tools = nativeTools, inputModalities = if(visualPreview) listOf(Modality.TEXT,Modality.IMAGE) else listOf(Modality.TEXT))
            val lorebook = Lorebook(entries = listOf(PromptInjection.RegexInjection(
                keywords = listOf("LATE_TRIGGER"),
                content = "SHOULD_ONLY_ACTIVATE_ON_A_NEW_HUMAN_WAKE",
                scanDepth = 20,
            )))
            val assistant = Assistant(
                chatModelId = model.id,
                systemPrompt = "Synthetic local HTTP fixture. No real account or memory.",
                contextMessageLimit = 3,
                streamOutput = streaming,
                enableMemory = true,
                maxTokens = 128,
                localTools = emptyList(),
                lorebookIds = setOf(lorebook.id),
            )
            val provider = ProviderSetting.OpenAI(
                name = "Synthetic loopback only", models = listOf(model), apiKey = "",
                baseUrl = if (officialDeepSeek) "https://api.deepseek.com/v1" else "http://127.0.0.1:${server.port}/v1", includeHistoryReasoning = true,
            )
            // Empty key makes LruKeyRoulette return before even requesting cacheDir. The context
            // below additionally throws AssertionError if any private-storage path is requested.
            val settings = Settings(
                providers = listOf(provider), assistants = listOf(assistant),
                chatModelId = model.id, assistantId = assistant.id,
                networkSetting = NetworkSetting(enableAutoRetry = enableAutoRetry),
                enableSuggestion = false, modeInjections = emptyList(), lorebooks = listOf(lorebook),
                searchServices = emptyList(), ttsProviders = emptyList(),
            )
            val fixture = Fixture(context, server, client, settings, assistant, model, approval, batchWithEmptyResult,
                mixedApprovalBatch, revokeBeforeExecution, compactionMode, reminderOnly, privateMode, memoryMode)
            withTimeout(if(visualPreview) 120_000 else 20_000) { block(fixture) }
            server.assertHealthy()
            assertEquals(expectedRequests, requestBudget.get())
        } finally {
            try {
                client.dispatcher.cancelAll()
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdownNow()
                server.close()
                archiveRoot.deleteRecursively()
            } finally {
                diagnosticsRoot?.let { check(it.deleteRecursively() && !it.exists()) }
            }
        }
    }

    private class Fixture(
        val context: NoPrivateStorageContext,
        val server: LoopbackFixture,
        client: OkHttpClient,
        private val settings: Settings,
        private val assistant: Assistant,
        private val model: Model,
        approval: Boolean,
        batchWithEmptyResult: Boolean,
        mixedApprovalBatch: Boolean,
        revokeBeforeExecution: Boolean,
        private val compactionMode: String?,
        private val reminderOnly: Boolean,
        privateMode: Boolean,
        memoryMode: Boolean,
    ) {
        val executions = Collections.synchronizedList(mutableListOf<Int>())
        var beforeToolExecution: suspend (Int) -> Unit = {}
        var afterToolExecution: suspend (Int) -> Unit = {}
        val transforms = AtomicInteger()
        val schemas = AtomicInteger()
        val systemPrompts = AtomicInteger()
        val compactionCommitAttempts = AtomicInteger()
        var lastCompactionEstimate: Long = 0
        var lastPublishedContextEpoch: Long? = null
            private set
        var pairedCompactionOverride: Boolean? = null
        var compactionThresholdOverride: Int? = null
        val terminalEvidence = mutableListOf<GenerationTerminalEvidence>()
        var historyBudgetStops = 0
            private set
        var toolStepLimitStops = 0
            private set
        private val approvalChecks = AtomicInteger()
        var approvalCurrent = true
        var toolAdapter: (Tool) -> Tool = { it }
        var additionalTools: List<Tool> = emptyList()
        var additionalInputTransformers: List<InputMessageTransformer> = emptyList()
        val initial = listOf(UIMessage.user("synthetic earlier human"), UIMessage.assistant("synthetic earlier assistant"), UIMessage.user("synthetic current human"))
        var lastPublished: List<UIMessage> = initial
            private set
        private val manager = ProviderManager(client, context)
        var bodyStatusRuntime: BodyStatusRuntime? = null
        var toolResultOverride: ((Int) -> List<UIMessagePart>)? = null
        var imageWriter: (suspend (List<UIMessagePart>) -> List<UIMessagePart>)? = null
        val assistantId get() = assistant.id
        private val defaultConversationId = Uuid.random()
        private val loop get() = GenerationLoop(context, manager, Json, bodyStatus = bodyStatusRuntime,
            persistToolImages = { checkNotNull(imageWriter) { "Unexpected synthetic inline image" }(it) })
        private val tool = Tool(
            name = if (privateMode) "orbis_private_room_write" else if (memoryMode) "orbis_memory" else "synthetic_tool", description = "Synthetic local counter only.",
            parameters = {
                schemas.incrementAndGet()
                InputSchema.Obj(JsonObject(mapOf("step" to JsonObject(mapOf("type" to JsonPrimitive("integer"))))), listOf("step"))
            },
            systemPrompt = { _, _ -> "synthetic-tool-prompt-${systemPrompts.incrementAndGet()}" },
            needsApproval = { args ->
                if (revokeBeforeExecution) approvalChecks.incrementAndGet() > 1
                else approval || (mixedApprovalBatch && args.jsonObject.getValue("step").jsonPrimitive.int >= 2)
            },
            hostApproval = HostToolApproval("synthetic_tool", "fixture-v1", "Synthetic local counter"),
            isApprovalCurrent = { approvalCurrent },
            execute = { args ->
                val step = args.jsonObject.getValue("step").jsonPrimitive.int
                check(step in 1..3 && step !in executions) { "Synthetic tool repeated or out of range." }
                beforeToolExecution(step)
                executions.add(step)
                afterToolExecution(step)
                if (toolResultOverride != null) checkNotNull(toolResultOverride)(step)
                else if (batchWithEmptyResult && step == 2) emptyList()
                else listOf(UIMessagePart.Text("synthetic tool result $step"))
            },
        )
        private val changingInput = object : InputMessageTransformer {
            override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>): List<UIMessage> {
                val marker = "synthetic-dynamic-${transforms.incrementAndGet()}"
                return messages.map { message ->
                    if (message.role == MessageRole.SYSTEM) message.copy(parts = message.parts + UIMessagePart.Text(marker)) else message
                }
            }
        }

        suspend fun collect(
            from: List<UIMessage> = initial,
            contextLimit: Int = assistant.contextMessageLimit,
            conversationId: Uuid = defaultConversationId,
            collectorDelayMs: Long = 0,
            durableCheckpoints: Boolean = false,
            allowObservation: Boolean = true,
            readOnlyLocalMemory: Boolean = false,
            toolInitiative: ToolInitiative = ToolInitiative.NORMAL,
            toolTimingHintsEnabled: Boolean = true,
            consultationBusyWaitUntilMillis: Long? = null,
            emitTerminalEvidence: Boolean = false,
            humanReadReceipts: Boolean = false,
            validateProviderCompletion: ((String?) -> Unit)? = null,
            maxSteps: Int = 4,
            outputTransformers: List<OutputMessageTransformer> = emptyList(),
            onDurableBoundary: suspend (GenerationChunk.DurableBoundary) -> Unit = { it.result.complete(Unit) },
            admitOutput: suspend (List<UIMessage>) -> Boolean = { false },
            requireActiveTurn: () -> Unit = {},
            onCompactionCommitted: (List<UIMessage>) -> Unit = {},
            onMessages: (List<UIMessage>) -> Unit = {},
        ): List<UIMessage> {
            terminalEvidence.clear() // Evidence belongs to this collection, never an approval retry.
            historyBudgetStops = 0
            toolStepLimitStops = 0
            var final = from
            val compaction = if (compactionMode != null || reminderOnly) ConversationCompactionControl(
                pairedSummaryEnabled = pairedCompactionOverride ?: (compactionMode == "segments"),
                thresholdTokens = compactionThresholdOverride ?: if (reminderOnly) 350_000 else 1,
                readMessages = { final }, readHistory = { "[]" },
                commit = { before, replacement ->
                    compactionCommitAttempts.incrementAndGet()
                    // Delay in the collector exposes flowOn's buffer: the explicit ACK must wait.
                    assertEquals(final, before)
                    check(compactionMode != "commit_failure") { "synthetic disk full" }
                    final = replacement.messages
                    onCompactionCommitted(final)
                    AppliedCompaction(replacement.messages, 1)
                },
            ) else null
            loop.generateText(
                settings = settings.copy(toolInitiative = toolInitiative, toolTimingHintsEnabled = toolTimingHintsEnabled), model = model,
                assistant = assistant.copy(contextMessageLimit = contextLimit), messages = from,
                memories = listOf(AssistantMemory(1, "synthetic initial memory")),
                tools = listOf(toolAdapter(tool)) + additionalTools + compaction?.tools().orEmpty(), maxSteps = maxSteps,
                inputTransformers = additionalInputTransformers + listOf(changingInput, PromptInjectionTransformer),
                outputTransformers = outputTransformers, conversationId = conversationId,
                orbisPrompt = me.rerere.rikkahub.data.model.OrbisConversationPrompt(humanReadReceipts = humanReadReceipts,
                    pairedCompactionEnabled = compaction?.pairedSummaryEnabled == true),
                compactionControl = compaction, includeCompactionReminder = compaction != null,
                durableCheckpoints = durableCheckpoints,
                allowObservation = allowObservation,
                readOnlyLocalMemory = readOnlyLocalMemory,
                consultationBusyWaitUntilMillis = consultationBusyWaitUntilMillis,
                emitTerminalEvidence = emitTerminalEvidence,
                validateProviderCompletion = validateProviderCompletion,
                admitOutput = admitOutput,
                requireActiveTurn = requireActiveTurn,
            ).collect { chunk ->
                if (collectorDelayMs > 0) delay(collectorDelayMs)
                if (compaction != null) delay(15)
                when (chunk) {
                    is GenerationChunk.HistoryBudgetStop -> historyBudgetStops++
                    is GenerationChunk.ToolStepLimitStop -> toolStepLimitStops++
                    is GenerationChunk.VoiceNoteTurnStop -> Unit
                    is GenerationChunk.Messages -> {
                        lastPublishedContextEpoch = chunk.contextEpoch
                        onMessages(chunk.messages)
                        final = chunk.messages
                        lastPublished = chunk.messages
                    }
                    is GenerationChunk.DurableBoundary -> {
                        check(durableCheckpoints) { "Unexpected durability boundary in legacy fixture." }
                        onDurableBoundary(chunk)
                    }
                    is GenerationChunk.CompactionCommit -> {
                        try { chunk.result.complete(checkNotNull(compaction).commit(chunk.before, chunk.replacement)) }
                        catch (failure: Exception) { chunk.result.completeExceptionally(failure) }
                    }
                    is GenerationChunk.TerminalResponse -> {
                        check(emitTerminalEvidence) { "Unexpected terminal evidence in an ordinary generation." }
                        check(matchesGenerationTerminalEvidence(chunk.evidence, final.last(), chunk.evidence.contextEpoch))
                        terminalEvidence += chunk.evidence
                    }
                }
            }
            lastCompactionEstimate = compaction?.lastInputEstimate ?: 0
            return final
        }
    }

    private class NoPrivateStorageContext(base: Context) : ContextWrapper(base) {
        val privateStorageAccesses = AtomicInteger()
        var syntheticFilesDir: File? = null
        var syntheticPrefixDiagnosticsDir: File? = null
        val syntheticPrefixDiagnosticAccesses = AtomicInteger()
        private fun forbidden(): Nothing {
            privateStorageAccesses.incrementAndGet()
            throw AssertionError("Synthetic GenerationLoop fixture attempted private storage access.")
        }
        override fun getApplicationContext(): Context = this
        override fun getCacheDir(): File = forbidden()
        override fun getFilesDir(): File = syntheticFilesDir ?: forbidden()
        override fun getNoBackupFilesDir(): File {
            val directory = syntheticPrefixDiagnosticsDir ?: forbidden()
            if (Throwable().stackTrace.none {
                    it.className == LocalPrefixDiagnostics::class.java.name && it.methodName == "record"
                }) forbidden()
            syntheticPrefixDiagnosticAccesses.incrementAndGet()
            return directory
        }
        override fun getDatabasePath(name: String): File = forbidden()
        override fun getDir(name: String, mode: Int): File = forbidden()
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = forbidden()
    }

    private data class CapturedRequest(val json: JsonObject, val encodedMessages: String)

    /** Single owned daemon thread, exact temporary port, 20s monotonic deadline, no disk or proxy. */
    private class LoopbackFixture(
        private val expectedRequests: Int,
        private val batchWithEmptyResult: Boolean,
        private val mixedApprovalBatch: Boolean,
        private val compactionMode: String?,
        private val reminderOnly: Boolean,
        private val emptyContinuation: Boolean,
        private val continuationFailureCode: String,
        private val busyFirst: Boolean,
        private val finalText: String,
        private val privateMode: Boolean,
        private val memoryMode: Boolean,
        private val catalogConflictStep: Int?,
        private val disconnectStep: Int?,
        private val visualPreview: Boolean,
    ) : Closeable {
        private val listener = ServerSocket().apply {
            bind(InetSocketAddress(LOOPBACK, 0), 4)
            soTimeout = 250
        }
        val port: Int = listener.localPort
        val requests = Collections.synchronizedList(mutableListOf<CapturedRequest>())
        @Volatile var finalOnly=false
        var responseToolName: String? = null
        var responseToolArguments: String? = null
        @Volatile var completionTokensByStep: Map<Int, Int> = emptyMap()
        @Volatile var responseDelayMillis: Long = 0
        private val closed = AtomicBoolean()
        private val active = AtomicReference<Socket?>()
        private val failure = AtomicReference<Throwable?>()
        private val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(if(visualPreview) 120 else 20)
        private val worker = thread(name = "synthetic-generation-http-$port", isDaemon = true) {
            try {
                while (!closed.get() && requests.size < expectedRequests) {
                    check(System.nanoTime() < deadline) { "Synthetic HTTP fixture exceeded its deadline." }
                    val socket = try { listener.accept() } catch (_: SocketTimeoutException) { continue }
                    active.set(socket)
                    socket.use {
                        check(it.inetAddress.isLoopbackAddress)
                        it.soTimeout = 3_000
                        val input = BufferedInputStream(it.getInputStream())
                        check(readLine(input) == "POST /v1/chat/completions HTTP/1.1")
                        val headers = mutableMapOf<String, String>()
                        var headerBytes = 0
                        while (true) {
                            val line = readLine(input)
                            headerBytes += line.length + 2
                            check(headerBytes <= 16_384)
                            if (line.isEmpty()) break
                            val colon = line.indexOf(':')
                            check(colon > 0)
                            val key = line.substring(0, colon).lowercase()
                            check(key !in headers)
                            headers[key] = line.substring(colon + 1).trim()
                        }
                        check(headers["host"] == "127.0.0.1:$port" && "transfer-encoding" !in headers)
                        val size = headers.getValue("content-length").toInt()
                        check(size in 1..(if(visualPreview) 8_388_608 else 131_072))
                        val body = ByteArray(size)
                        var read = 0
                        while (read < size) {
                            val count = input.read(body, read, size - read)
                            check(count > 0)
                            read += count
                        }
                        val raw = body.toString(Charsets.UTF_8)
                        val request = Json.parseToJsonElement(raw).jsonObject
                        requests.add(CapturedRequest(request, messagesArray(raw)))
                        val busy = busyFirst && requests.size == 1
                        val catalogConflict = requests.size == catalogConflictStep
                        val disconnected = requests.size == disconnectStep
                        val response = if (disconnected) "text/event-stream" to
                            "data: {\"choices\":[{\"delta\":{\"content\":\"synthetic discarded partial\"},\"finish_reason\":null}]}\n\n"
                            else if (catalogConflict) "application/json" to """{"error":{"message":"synthetic catalog mismatch","type":"stiller_gateway_error","code":"tool_continuation_catalog_mismatch"}}"""
                            else if (busy) "application/json" to """{"error":{"message":"synthetic busy","type":"stiller_gateway_error","code":"human_turn_in_progress","retry_class":"busy_before_generation","generation_started":false}}"""
                            else response(requests.size - (if (busyFirst) 1 else 0) -
                                (if (disconnectStep != null && requests.size > disconnectStep) 1 else 0),
                                request["stream"] == JsonPrimitive(true))
                        if (responseDelayMillis > 0) Thread.sleep(responseDelayMillis)
                        val bytes = response.second.toByteArray(Charsets.UTF_8)
                        val header = "HTTP/1.1 ${if (busy || catalogConflict) "409 Conflict" else "200 OK"}\r\nContent-Type: ${response.first}\r\nContent-Length: ${bytes.size + if (disconnected) 100 else 0}\r\nConnection: close\r\n\r\n"
                        it.getOutputStream().apply { write(header.toByteArray(Charsets.US_ASCII)); write(bytes); flush() }
                    }
                    active.set(null)
                }
            } catch (error: Throwable) {
                if (!closed.get()) failure.set(error)
            } finally {
                runCatching { active.getAndSet(null)?.close() }
                runCatching { listener.close() }
            }
        }

        fun assertHealthy() {
            worker.join(1_000)
            check(!worker.isAlive) { "Synthetic HTTP worker did not finish." }
            failure.get()?.let { throw AssertionError("Synthetic HTTP fixture failed.", it) }
            assertEquals(expectedRequests, requests.size)
        }

        override fun close() {
            closed.set(true)
            runCatching { active.getAndSet(null)?.close() }
            runCatching { listener.close() }
            worker.join(1_000)
            check(!worker.isAlive) { "Synthetic HTTP worker did not close." }
        }

        private fun readLine(input: BufferedInputStream): String {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val next = input.read()
                check(next >= 0 && bytes.size() < 8_192)
                if (next == 10) break
                bytes.write(next)
            }
            return bytes.toString("ISO-8859-1").removeSuffix("\r")
        }

        private fun response(step: Int, stream: Boolean): Pair<String, String> {
            if (emptyContinuation && step == 2) {
                check(stream) { "Empty-completion fixture is a streaming gateway response." }
                return "text/event-stream" to
                    "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"synthetic unfinished reasoning\"}}]}\n\n" +
                    "data: {\"error\":{\"message\":\"Synthetic provider ending\",\"type\":\"stiller_gateway_error\",\"code\":\"$continuationFailureCode\"}}\n\n" +
                    "data: [DONE]\n\n"
            }
            val visiblePairs = compactionMode == "visible_pairs_repeat" || compactionMode == "visible_pairs_off"
            val guideProbe = compactionMode == "guide_probe_empty" || compactionMode == "guide_probe_parameters"
            val visibleBatch = if (step >= 3) 2 else 1
            val compactThisStep = !finalOnly && compactionMode != null &&
                if (guideProbe) step in 1..3
                else if (compactionMode == "visible_pairs_repeat") step == 1 || step == 3
                else step == (if (compactionMode == "after_private") 2 else 1)
            val toolSteps = if(finalOnly)emptyList() else if (guideProbe) {
                if (step == 3) listOf(1) else emptyList()
            } else if (visiblePairs) {
                if (compactThisStep) listOf(visibleBatch) else emptyList()
            } else if (compactionMode != null) {
                if (step == 1) listOf(1) else emptyList()
            } else if (mixedApprovalBatch) {
                if (step == 1) listOf(1, 2, 3) else emptyList()
            } else if (batchWithEmptyResult) {
                if (step == 1) listOf(1, 2) else emptyList()
            } else if (step <= 3) listOf(step) else emptyList()
            val message = buildJsonObject {
                put("role", "assistant")
                if (toolSteps.isNotEmpty() || compactThisStep) {
                    if (compactThisStep) put("content", when {
                        guideProbe && (step == 3 || (compactionMode == "guide_probe_parameters" && step == 2)) -> visibleCompactionText(1)
                        guideProbe -> "假设正文输出内容占位：只读调用的普通正文-$step"
                        visiblePairs -> visibleCompactionText(visibleBatch)
                        compactionMode == "segments" -> ""
                        else -> "RAW SUMMARY {battery_level}"
                    })
                    else if (step == 1) put("content", "LATE_TRIGGER")
                    put("reasoning_content", "synthetic reasoning $step")
                    val compactCall = if (compactThisStep) listOf(buildJsonObject {
                        put("index", 0)
                        put("id", if (guideProbe) "synthetic-guide-compact-$step" else if (visiblePairs) "synthetic-visible-compact-$visibleBatch" else "synthetic-compact")
                        put("type", "function")
                        put("function", buildJsonObject {
                            put("name", "compact")
                            val keep = when (compactionMode) {
                                "zero" -> 0; "bad_keep" -> 999
                                "visible_pairs_repeat", "visible_pairs_off" -> 2
                                else -> 1
                            }
                            put("arguments", if (guideProbe) when {
                                step < 3 && compactionMode == "guide_probe_empty" -> "{}"
                                step == 1 -> "{\"keep_recent\":1}"
                                step == 2 -> "{\"use_last_message\":true,\"keep_recent\":999}"
                                compactionMode == "guide_probe_empty" -> "{\"use_last_message\":true,\"keep_recent\":2}"
                                else -> buildJsonObject { put("summary", visibleCompactionText(1)); put("keep_recent", 2) }.toString()
                            } else if (compactionMode == "segments")
                                """{"segments":[{"thought":"synthetic compact thought 1","summary":"synthetic compact summary 1"},{"thought":"","summary":"synthetic compact summary 2"},{"thought":"synthetic compact thought 3","summary":"synthetic compact summary 3"}],"keep_recent":2}"""
                                else "{\"use_last_message\":true,\"keep_recent\":$keep}")
                        })
                    }) else emptyList()
                    put("tool_calls", JsonArray(compactCall + toolSteps.mapIndexed { index, toolStep ->
                        buildJsonObject {
                            put("index", index + compactCall.size)
                            put("id", "synthetic-call-$toolStep")
                            put("type", "function")
                            put("function", buildJsonObject {
                                put("name", responseToolName ?: if (privateMode) "orbis_private_room_write" else if (memoryMode) "orbis_memory" else "synthetic_tool")
                                put("arguments", responseToolArguments ?: "{\"step\":$toolStep}")
                            })
                        }
                    }))
                } else {
                    put("content", finalText)
                    if (privateMode) put("reasoning_content", "synthetic reasoning $step")
                }
            }
            val payload = buildJsonObject {
                put("id", "synthetic-response-$step")
                put("model", "synthetic-cache-probe")
                if (step in completionTokensByStep) put("usage", buildJsonObject {
                    val completed = completionTokensByStep.getValue(step)
                    put("prompt_tokens", 100); put("completion_tokens", completed); put("total_tokens", 100 + completed)
                }) else if ((compactionMode != null || reminderOnly) && step == 1) put("usage", buildJsonObject {
                    val prompt = if (visiblePairs || guideProbe) 100 else if (reminderOnly) 315_000 else 350_000
                    put("prompt_tokens", prompt); put("completion_tokens", 40); put("total_tokens", prompt + 40)
                })
                put("choices", JsonArray(listOf(buildJsonObject {
                    put("index", 0)
                    put(if (stream) "delta" else "message", message)
                    put("finish_reason", if (toolSteps.isNotEmpty() || compactThisStep) "tool_calls" else "stop")
                })))
            }.toString()
            return if (stream) "text/event-stream" to "data: $payload\n\ndata: [DONE]\n\n"
            else "application/json" to payload
        }

        /** Exact serialized array substring from our actual captured JSON; not a re-encoding. */
        private fun messagesArray(raw: String): String {
            val key = raw.indexOf("\"messages\":")
            check(key >= 0)
            val start = raw.indexOf('[', key)
            check(start >= 0)
            var depth = 0
            var quoted = false
            var escaped = false
            for (index in start until raw.length) {
                val char = raw[index]
                if (quoted) {
                    if (escaped) escaped = false
                    else if (char == '\\') escaped = true
                    else if (char == '"') quoted = false
                } else when (char) {
                    '"' -> quoted = true
                    '[' -> depth++
                    ']' -> { depth--; if (depth == 0) return raw.substring(start, index + 1) }
                }
            }
            error("Synthetic request messages array is incomplete.")
        }
    }

    companion object {
        // User-approved literal, deliberately independent of the production constant.
        private const val EXPECTED_PERMANENT_COMPACT_HINT =
            "本次整理写成多组“我想：＋正文：”，组数按内容需要安排，各组正文合起来组成完整摘要。\n" +
                "每组先用单独一行“我想：”，随手记下此刻想到的。可以短、乱、没头没尾，也可以中途改主意；" +
                "吐槽、伤感、回忆过去、打算未来……等等自然想法都可以，但不在这里预演下一段。" +
                "没什么可写时，可以留空，也可以写一句“没什么想到的”。\n" +
                "再用单独一行“正文：”，写这一组的摘要。全部组写完后调用 compact。"

        private fun visibleCompactionPairs(batch: Int): List<CompactionPair> = listOf(
            CompactionPair("合成思考占位-$batch-1", "假设正文输出内容占位-$batch-1"),
            CompactionPair("", "假设正文输出内容占位-$batch-2"),
            CompactionPair("合成思考占位-$batch-3", "假设正文输出内容占位-$batch-3"),
        )

        private fun visibleCompactionText(batch: Int): String = visibleCompactionPairs(batch).joinToString("\n") {
            "我想：\n${it.thought}\n正文：\n${it.summary}"
        }

        private const val TOOL_TIMING_PREFIX = "[Orbis工具计时]"
        private const val TOOL_INITIATIVE_PREFIX = "[Orbis工具主动性]"
        private val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}

package me.rerere.rikkahub.data.orbis.voice

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.approval.ToolApprovalStore
import me.rerere.rikkahub.data.ai.approval.bindToolApproval
import me.rerere.rikkahub.data.ai.mcp.withMcpModelName
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FastVoiceCallPolicyTest {

    private fun stTool(remoteName: String, onExecute: (JsonObject) -> String = { """{"ok":true}""" }): Tool {
        val schema = InputSchema.Obj(
            properties = buildJsonObject {
                put("view", buildJsonObject { put("type", "string") })
                put("query", buildJsonObject { put("type", "string") })
                put("limit", buildJsonObject { put("type", "integer") })
                put("module", buildJsonObject { put("type", "string") })
                put("execution_ref", buildJsonObject {
                    put("type", "string")
                    put("x-stbrain-execution-contract", "st-execution/1")
                    put("x-stbrain-execution-tool", remoteName)
                })
            }
        )
        return Tool(
            name = "mcp__StillerBrain__$remoteName",
            description = "ST $remoteName",
            parameters = { schema },
            execute = { args -> listOf(UIMessagePart.Text(onExecute(args as JsonObject))) },
        ).withMcpModelName()
            .copy(
                hostApproval = me.rerere.ai.core.HostToolApproval(
                    stableId = "mcp:st-srv:$remoteName",
                    revision = "rev-1",
                    label = "MCP StillerBrain $remoteName",
                )
            )
    }

    @Test
    fun fastVoiceCallActivationStrictlyRequiresVerifiedActiveCall() = runBlocking {
        val fastAssistant = Assistant(fastVoiceCallMode = true)
        val stdAssistant = Assistant(fastVoiceCallMode = false)
        val callId = "call-live-1"
        val frameUuid = "12345678-1234-4123-8123-123456789abc"
        val openingId = kotlin.uuid.Uuid.random()
        val activeAudio = OrbisVoiceCallRecord(
            id = callId,
            conversationId = "conv-1",
            assistantId = "asst-1",
            startedAtMs = 0L,
            status = OrbisVoiceCallStatus.ACTIVE,
            video = false,
            openingRequestId = openingId.toString(),
            openingReason = "想跟你说说话",
        )
        val activeVideo = activeAudio.copy(video = true)

        val turn = listOf(UIMessage.user(voiceTurnForModel(callId, "喂，在吗")).copy(orbisVoiceCallId = callId, orbisVoiceCallKind = "turn"))
        val begin = listOf(UIMessage.user(OrbisVoiceCallProtocol.begin(callId)).copy(orbisVoiceCallId = callId, orbisVoiceCallKind = "begin"))
        val opening = listOf(
            UIMessage.user(incomingVoiceOpeningForModel(callId, "想跟你说说话"))
                .copy(id = openingId, orbisVoiceCallId = callId, orbisVoiceCallKind = "opening")
        )
        val visual = listOf(
            UIMessage.user("[视频画面已更新，frame_id=$frameUuid。这是周期画面，不是人类口述；仅有必要时用短句回应。]")
                .copy(orbisVoiceCallId = callId, orbisVoiceCallKind = "visual")
        )
        val summary = listOf(UIMessage.user("总结").copy(orbisVoiceCallId = callId, orbisVoiceCallKind = "summary"))
        val summaryWake = listOf(UIMessage.user("总结唤醒").copy(orbisVoiceCallId = callId, orbisVoiceCallKind = "summary_wake"))
        val archive = listOf(UIMessage.user("归档").copy(orbisVoiceCallId = callId, orbisVoiceCallKind = "archive"))
        val ordinary = listOf(UIMessage.user("普通文字聊天"))

        // Real ACTIVE begin / turn / opening / visual -> captured and fast mode active
        val capBegin = captureVoiceCallPromptTurn(begin, "asst-1", "conv-1", fastMode = true) { activeAudio }
        val capTurn = captureVoiceCallPromptTurn(turn, "asst-1", "conv-1", fastMode = true) { activeAudio }
        val capOpening = captureVoiceCallPromptTurn(opening, "asst-1", "conv-1", fastMode = true) { activeAudio }
        val capVisual = captureVoiceCallPromptTurn(visual, "asst-1", "conv-1", fastMode = true) { activeVideo }
        assertNotNull(capBegin)
        assertNotNull(capTurn)
        assertNotNull(capOpening)
        assertNotNull(capVisual)
        assertTrue(isFastVoiceCallActive(fastAssistant, capBegin))
        assertTrue(isFastVoiceCallActive(fastAssistant, capTurn))
        assertTrue(isFastVoiceCallActive(fastAssistant, capOpening))
        assertTrue(isFastVoiceCallActive(fastAssistant, capVisual))
        assertFalse(isFastVoiceCallActive(stdAssistant, capTurn))

        // Post-hangup retry (ENDED), wrong conversation, wrong assistant, voice wake, missing record -> false!
        assertNull(captureVoiceCallPromptTurn(turn, "asst-1", "conv-1", fastMode = true) { activeAudio.copy(status = OrbisVoiceCallStatus.ENDED) })
        assertNull(captureVoiceCallPromptTurn(turn, "asst-1", "conv-wrong", fastMode = true) { activeAudio })
        assertNull(captureVoiceCallPromptTurn(turn, "asst-wrong", "conv-1", fastMode = true) { activeAudio })
        assertNull(captureVoiceCallPromptTurn(turn, "asst-1", "conv-1", fastMode = true) { activeAudio.copy(wakePhrase = "你好") })
        assertNull(captureVoiceCallPromptTurn(turn, "asst-1", "conv-1", fastMode = true) { null })
        assertNull(captureVoiceCallPromptTurn(visual, "asst-1", "conv-1", fastMode = true) { activeAudio }) // non-video call rejects visual

        // Unverified voiceCallActive=false NEVER falls back to message metadata!
        assertFalse(isFastVoiceCallActive(fastAssistant, voiceCallActive = false, messages = turn))
        assertFalse(isFastVoiceCallActive(fastAssistant, voiceCallActive = false, messages = begin))
        assertFalse(isFastVoiceCallActive(fastAssistant, voiceCallActive = false, messages = opening))
        assertFalse(isFastVoiceCallActive(fastAssistant, voiceCallActive = false, messages = visual))

        // Even if voiceCallActive=true, non-live kinds stay false
        assertFalse(isFastVoiceCallActive(fastAssistant, voiceCallActive = true, messages = summary))
        assertFalse(isFastVoiceCallActive(fastAssistant, voiceCallActive = true, messages = summaryWake))
        assertFalse(isFastVoiceCallActive(fastAssistant, voiceCallActive = true, messages = archive))
        assertFalse(isFastVoiceCallActive(fastAssistant, voiceCallActive = false, messages = ordinary))
    }

    @Test
    fun contextProjectionTrimsPreCallHistoryKeepsStableCutoffAndPreservesFullActiveCall() {
        val callId = "call-fast-9"
        val messages = buildList {
            add(UIMessage.system("核心人设"))
            for (i in 1..20) {
                add(UIMessage.user("旧消息-$i"))
                add(UIMessage.assistant("旧回复-$i"))
            }
            add(UIMessage.user(OrbisVoiceCallProtocol.begin(callId)).copy(orbisVoiceCallId = callId, orbisVoiceCallKind = "begin"))
            add(UIMessage.user("第一句通话").copy(orbisVoiceCallId = callId, orbisVoiceCallKind = "turn"))
            add(UIMessage.assistant("收到第一句").copy(orbisVoiceCallId = callId, orbisVoiceCallKind = "turn"))
        }

        val projectedTurn1 = projectFastVoiceCallContext(messages, activeCallId = callId, preCallMaxTurns = 4)
        assertEquals("核心人设", projectedTurn1.first().toText())
        // Pre-call retains only latest 4 user turns: 17..20 (8 messages) + 1 system + 3 in-call = 12 messages
        assertEquals(12, projectedTurn1.size)
        assertEquals("旧消息-17", projectedTurn1[1].toText())
        assertFalse(projectedTurn1.any { it.toText() == "旧消息-16" })
        assertEquals("收到第一句", projectedTurn1.last().toText())

        // Later turn in the same call keeps the EXACT same pre-call cutoff prefix (Prompt Cache stable!)
        val turn2Messages = messages + listOf(
            UIMessage.user("第二句通话").copy(orbisVoiceCallId = callId, orbisVoiceCallKind = "turn"),
            UIMessage.assistant("收到第二句").copy(orbisVoiceCallId = callId, orbisVoiceCallKind = "turn"),
        )
        val projectedTurn2 = projectFastVoiceCallContext(turn2Messages, activeCallId = callId, preCallMaxTurns = 4)
        assertEquals(projectedTurn1, projectedTurn2.take(projectedTurn1.size))
        assertEquals(14, projectedTurn2.size)
    }

    @Test
    fun toolAllowlistExcludesHeavyAndWriteToolsAndGuardsStBrainOpenWithoutMutatingArgs() = runBlocking {
        val receivedArgs = mutableListOf<JsonObject>()
        val owner = kotlin.uuid.Uuid.random().toString()
        val approvalStore = ToolApprovalStore(read = { null }, write = {})

        val stOpenRaw = bindToolApproval(stTool("stbrain_open") { args ->
            receivedArgs += args
            """{"ok":true,"hits":2}"""
        }, owner, approvalStore)
        val stDirectRaw = bindToolApproval(stTool("stbrain_open_direct"), owner, approvalStore)
        val stManageRaw = bindToolApproval(stTool("stbrain_manage"), owner, approvalStore)

        val endCall = Tool("end_voice_call", "hangup", execute = { emptyList() })
        val convSearch = Tool("conversation_search", "search", execute = { emptyList() })
        val callRecords = Tool("orbis_call_records", "records", execute = { emptyList() })
        val callRead = Tool("orbis_call_read", "read", execute = { emptyList() })
        val searchWeb = Tool("search_web", "web", execute = { emptyList() })
        val videoNow = Tool("orbis_video_frame_now", "frame", execute = { emptyList() })
        val heavyCommunity = Tool("orbis_community", "community", execute = { emptyList() })
        val heavyEncounter = Tool("encounter_act", "encounter", execute = { emptyList() })
        val heavyWorkspace = Tool("workspace_write_file", "workspace", execute = { emptyList() })
        val retiredMemoryTool = Tool("memory_tool", "retired", execute = { emptyList() })

        val fullCatalog = listOf(
            stOpenRaw, stDirectRaw, stManageRaw,
            endCall, convSearch, callRecords, callRead, searchWeb, videoNow,
            heavyCommunity, heavyEncounter, heavyWorkspace, retiredMemoryTool,
        )

        val voiceFiltered = filterFastVoiceCallTools(fullCatalog, videoCall = false)
        val voiceNames = voiceFiltered.map { it.name }.toSet()
        assertTrue(stOpenRaw.name in voiceNames)
        assertTrue("end_voice_call" in voiceNames)
        assertTrue("conversation_search" in voiceNames)
        assertTrue("orbis_call_records" in voiceNames)
        assertTrue("orbis_call_read" in voiceNames)
        assertTrue("search_web" in voiceNames)
        assertFalse("stbrain_open_direct must be excluded", stDirectRaw.name in voiceNames)
        assertFalse("stbrain_manage must be excluded", stManageRaw.name in voiceNames)
        assertFalse("retired memory_tool must be excluded", "memory_tool" in voiceNames)
        assertFalse("orbis_video_frame_now omitted in audio-only call", "orbis_video_frame_now" in voiceNames)
        assertFalse("orbis_community" in voiceNames)
        assertFalse("encounter_act" in voiceNames)
        assertFalse("workspace_write_file" in voiceNames)

        val videoFiltered = filterFastVoiceCallTools(fullCatalog, videoCall = true)
        assertTrue("orbis_video_frame_now" in videoFiltered.map { it.name })

        // Verify stbrain_open keeps exact name, schema, and approval metadata
        val wrappedStOpen = voiceFiltered.single { it.name == stOpenRaw.name }
        assertSame(stOpenRaw.parameters, wrappedStOpen.parameters)
        assertEquals(stOpenRaw.hostApproval, wrappedStOpen.hostApproval)

        // Reject non-recall view without calling underlying tool
        val nonRecall = Json.parseToJsonElement(
            (wrappedStOpen.execute(buildJsonObject {
                put("view", "timeline"); put("query", "昨天"); put("limit", 3)
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals("fast_voice_call_recall_only", nonRecall["error"]!!.jsonPrimitive.content)
        assertTrue(receivedArgs.isEmpty())

        // Reject missing limit or limit > 3 without mutating execution_ref-bound args
        val overLimit = Json.parseToJsonElement(
            (wrappedStOpen.execute(buildJsonObject {
                put("view", "recall"); put("query", "海边"); put("limit", 10); put("execution_ref", "sig-1")
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals("fast_voice_call_limit_exceeded", overLimit["error"]!!.jsonPrimitive.content)
        assertTrue(receivedArgs.isEmpty())

        val missingLimit = Json.parseToJsonElement(
            (wrappedStOpen.execute(buildJsonObject {
                put("view", "recall"); put("query", "海边"); put("execution_ref", "sig-2")
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals("fast_voice_call_limit_required", missingLimit["error"]!!.jsonPrimitive.content)
        assertTrue(receivedArgs.isEmpty())

        // Reject non-string query (numeric / boolean JsonPrimitive must not pass)
        val numericQuery = Json.parseToJsonElement(
            (wrappedStOpen.execute(buildJsonObject {
                put("view", "recall"); put("query", 12345); put("limit", 3)
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals("fast_voice_call_query_required", numericQuery["error"]!!.jsonPrimitive.content)
        val booleanQuery = Json.parseToJsonElement(
            (wrappedStOpen.execute(buildJsonObject {
                put("view", "recall"); put("query", true); put("limit", 3)
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals("fast_voice_call_query_required", booleanQuery["error"]!!.jsonPrimitive.content)
        assertTrue(receivedArgs.isEmpty())

        // Qualifying call forwards VERBATIM (exact JsonObject including execution_ref & module)
        val validArgs = buildJsonObject {
            put("view", "recall")
            put("query", "上周火锅")
            put("limit", 3)
            put("module", "emotional_memory")
            put("execution_ref", "sig-exact-99")
        }
        val okRes = Json.parseToJsonElement(
            (wrappedStOpen.execute(validArgs).single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals(JsonPrimitive(true), okRes["ok"])
        assertEquals(1, receivedArgs.size)
        assertEquals(validArgs, receivedArgs.single())
    }

    @Test
    fun voiceCallPromptTurnAddsIdempotentFastHintAndCapturesOpeningAndVisual() = runBlocking {
        val callId = "call-fast-hint"
        val openingId = kotlin.uuid.Uuid.random()
        val record = OrbisVoiceCallRecord(
            id = callId,
            conversationId = "conv-1",
            assistantId = "asst-1",
            startedAtMs = 0L,
            status = OrbisVoiceCallStatus.ACTIVE,
            openingRequestId = openingId.toString(),
            openingReason = "打个招呼",
        )
        val opening = UIMessage.user(incomingVoiceOpeningForModel(callId, "打个招呼"))
            .copy(id = openingId, orbisVoiceCallId = callId, orbisVoiceCallKind = "opening")
        val prompt = captureVoiceCallPromptTurn(listOf(opening), "asst-1", "conv-1", fastMode = true) { record }
        assertNotNull(prompt)
        val projected = prompt!!.project(listOf(opening))
        assertTrue(projected.any { it.role == MessageRole.SYSTEM && it.toText().contains("极速轻量通话模式") })
        assertTrue(projected.any { it.role == MessageRole.SYSTEM && it.toText().contains("我想一下") })
        // Idempotent: projecting again never duplicates the fast hint
        val projectedTwice = prompt.project(projected)
        assertEquals(
            1,
            projectedTwice.count { it.role == MessageRole.SYSTEM && it.toText().contains("极速轻量通话模式") },
        )

        // Ended call still returns null even for opening
        val endedPrompt = captureVoiceCallPromptTurn(listOf(opening), "asst-1", "conv-1", fastMode = true) {
            record.copy(status = OrbisVoiceCallStatus.ENDED)
        }
        assertNull(endedPrompt)
    }
}

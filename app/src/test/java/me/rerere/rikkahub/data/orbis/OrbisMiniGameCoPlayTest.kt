package me.rerere.rikkahub.data.orbis

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ORBIS_GAMES_COPLAY_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.applyOrbisToolGroupPolicy
import me.rerere.rikkahub.data.ai.tools.createOrbisMiniGameCoPlayTool
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.ui.pages.orbis.OrbisMiniGameCoPlayGate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class OrbisMiniGameCoPlayTest {
    @After
    fun tearDown() {
        OrbisMiniGameCoPlayBus.clearForTest()
    }

    @Test
    fun parseRequestAcceptsValidStringAndJsonObjectStateAndRejectsUnknownOrOversizedFields() {
        val parsedString = parseOrbisMiniGameAiTurnRequest(
            """{"request_id":"turn-1:a","state_summary":"X at center","legal_actions":["A1","B2","A1"],"prompt":"pick a corner"}""",
        )
        assertEquals("turn-1:a", parsedString.requestId)
        assertEquals("X at center", parsedString.stateSummary)
        assertEquals(listOf("A1", "B2"), parsedString.legalActions)
        assertEquals("pick a corner", parsedString.prompt)

        val parsedObj = parseOrbisMiniGameAiTurnRequest(
            """{"request_id":"r2","state_summary":{"board":[1,0,2],"turn":"ai"}}""",
        )
        assertEquals("r2", parsedObj.requestId)
        assertTrue(parsedObj.stateSummary.contains("\"turn\":\"ai\""))
        assertTrue(parsedObj.legalActions.isEmpty())

        val invalidPayloads = listOf(
            """{"request_id":"bad id with space","state_summary":"ok"}""",
            """{"request_id":"r3","state_summary":"ok","extra":"boom"}""",
            """{"request_id":"r3"}""",
            """{"request_id":"r3","state_summary":123}""",
            """{"request_id":"r3","state_summary":"ok","legal_actions":["ok",42]}""",
            """{"request_id":"r3","state_summary":"ok","prompt":"${"x".repeat(ORBIS_MINIGAME_COPLAY_MAX_PROMPT_CHARS + 1)}"}""",
        )
        for (bad in invalidPayloads) {
            try {
                parseOrbisMiniGameAiTurnRequest(bad)
                fail("Expected parse failure for $bad")
            } catch (_: IllegalArgumentException) {
                // Expected.
            }
        }
    }

    @Test
    fun parseReplyUnwrapsCodeFencesEnforcesLegalActionsAndTruncatesComment() {
        val fenced = "```json\n{\"action\":\"B2\",\"comment\":\"${"好".repeat(250)}\"}\n```"
        val result = parseOrbisMiniGameAiTurnReply(fenced, "t1", listOf("A1", "B2"))
        assertEquals("t1", result.requestId)
        assertEquals("B2", result.action)
        assertEquals(ORBIS_MINIGAME_COPLAY_MAX_COMMENT_CHARS, result.comment.length)

        try {
            parseOrbisMiniGameAiTurnReply("""{"action":"C3","comment":"cheat"}""", "t2", listOf("A1", "B2"))
            fail("Expected illegal action rejection")
        } catch (error: IllegalArgumentException) {
            assertEquals("coplay_model_illegal_action", error.message)
        }
    }

    @Test
    fun customEventScriptSafelyEscapesHtmlAndLineSeparatorsAndRejectsUnknownEvents() {
        val detail = """{"ok":true,"comment":"</script><img src=x>\u2028\u2029"}"""
        val script = buildOrbisMiniGameCustomEventScript(ORBIS_MINIGAME_EVENT_AI_TURN, detail)
        assertTrue(script.contains("new CustomEvent('orbis:ai-turn'"))
        assertTrue(script.contains("JSON.parse("))
        assertFalse(script.contains("</script>"))
        assertTrue(script.contains("\\u003c/script\\u003e"))

        try {
            buildOrbisMiniGameCustomEventScript("orbis:evil", "{}")
            fail("Expected unknown event rejection")
        } catch (error: IllegalArgumentException) {
            assertEquals("coplay_invalid_event_name", error.message)
        }
    }

    @Test
    fun gateDefaultsOffEnforcesSingleInFlightBudgetCancelAndDisableNotifications() {
        val started = mutableListOf<OrbisMiniGameAiTurnRequest>()
        val delivered = mutableListOf<Pair<String, JsonObject>>()
        val gate = OrbisMiniGameCoPlayGate(
            maxCalls = 2,
            onRequestTurn = { started += it },
            onDeliverEvent = { name, json -> delivered += name to Json.parseToJsonElement(json).jsonObject },
        )

        // Default OFF: untrusted page cannot trigger model calls.
        val statusOff = Json.parseToJsonElement(gate.status()).jsonObject
        assertFalse(statusOff.getValue("enabled").jsonPrimitive.boolean)
        val deniedOff = Json.parseToJsonElement(
            gate.requestTurn("""{"request_id":"r1","state_summary":"s1"}"""),
        ).jsonObject
        assertFalse(deniedOff.getValue("ok").jsonPrimitive.boolean)
        assertEquals("coplay_disabled_by_human", deniedOff.getValue("error").jsonPrimitive.content)
        assertTrue(started.isEmpty())

        // Human turns ON -> accepts first request, blocks concurrent 2nd request.
        gate.setEnabled(true)
        val first = Json.parseToJsonElement(
            gate.requestTurn("""{"request_id":"r1","state_summary":"s1","legal_actions":["A1","B2"]}"""),
        ).jsonObject
        assertTrue(first.getValue("ok").jsonPrimitive.boolean)
        assertEquals(1, first.getValue("calls_used").jsonPrimitive.int)
        assertEquals(1, first.getValue("remaining").jsonPrimitive.int)
        assertEquals(1, started.size)

        val concurrent = Json.parseToJsonElement(
            gate.requestTurn("""{"request_id":"r2","state_summary":"s2"}"""),
        ).jsonObject
        assertFalse(concurrent.getValue("ok").jsonPrimitive.boolean)
        assertEquals("coplay_turn_already_running", concurrent.getValue("error").jsonPrimitive.content)

        // Completing turn delivers orbis:ai-turn and frees the lock.
        assertTrue(gate.completeTurn(OrbisMiniGameAiTurnResult("r1", "B2", "看我占中！")))
        assertEquals(1, delivered.size)
        assertEquals(ORBIS_MINIGAME_EVENT_AI_TURN, delivered[0].first)
        assertEquals("B2", delivered[0].second.getValue("action").jsonPrimitive.content)
        assertEquals("看我占中！", delivered[0].second.getValue("comment").jsonPrimitive.content)

        // Second request uses remaining budget; toggling OFF mid-turn emits disabled event cleanly.
        val second = Json.parseToJsonElement(
            gate.requestTurn("""{"request_id":"r2","state_summary":"s2"}"""),
        ).jsonObject
        assertTrue(second.getValue("ok").jsonPrimitive.boolean)
        assertEquals(2, second.getValue("calls_used").jsonPrimitive.int)
        gate.setEnabled(false)
        assertEquals(2, delivered.size)
        assertEquals("coplay_disabled_by_human", delivered[1].second.getValue("error").jsonPrimitive.content)
        assertFalse(gate.completeTurn(OrbisMiniGameAiTurnResult("r2", "A1")))

        // Re-enabling still respects per-session call budget (2/2 exhausted).
        gate.setEnabled(true)
        val exhausted = Json.parseToJsonElement(
            gate.requestTurn("""{"request_id":"r3","state_summary":"s3"}"""),
        ).jsonObject
        assertFalse(exhausted.getValue("ok").jsonPrimitive.boolean)
        assertEquals("coplay_budget_exhausted", exhausted.getValue("error").jsonPrimitive.content)

        // Chat action delivery works only while open & enabled.
        assertTrue(gate.deliverChatAction("move_left", "冲！", 4L))
        assertEquals(ORBIS_MINIGAME_EVENT_AI_ACTION, delivered.last().first)
        assertEquals("move_left", delivered.last().second.getValue("action").jsonPrimitive.content)
        assertEquals(4L, delivered.last().second.getValue("revision").jsonPrimitive.long)

        gate.close()
        assertFalse(gate.deliverChatAction("move_right", "", 4L))
        val closedErr = Json.parseToJsonElement(
            gate.requestTurn("""{"request_id":"r4","state_summary":"s4"}"""),
        ).jsonObject
        assertEquals("game_frame_closed", closedErr.getValue("error").jsonPrimitive.content)
    }

    @Test
    fun modelRunnerIsolatesRequestStripsStSessionHeadersAndRejectsToolCalls() = runBlocking {
        val model = Model(
            modelId = "gpt-test",
            displayName = "Test",
            type = ModelType.CHAT,
            customHeaders = listOf(
                CustomHeader("X-ST-Session", "secret"),
                CustomHeader("X-Orbis-Conversation-Id", "conv-1"),
                CustomHeader("X-Custom-Safe", "yes"),
            ),
            customBodies = listOf(
                CustomBody("temperature", JsonPrimitive(0.6)),
                CustomBody("tools", JsonArray(emptyList())),
            ),
        )
        val provider = ProviderSetting.OpenAI(
            name = "Test",
            enabled = true,
            apiKey = "k",
            baseUrl = "https://example.invalid/v1",
            models = listOf(model),
        )
        val assistant = Assistant(
            name = "测试助手",
            systemPrompt = "你性格温和。",
            chatModelId = model.id,
        )
        val settings = Settings(
            providers = listOf(provider),
            assistants = listOf(assistant),
            assistantId = assistant.id,
            chatModelId = model.id,
        )

        var captured: GomokuModelRequest? = null
        val runner = OrbisMiniGameModelRunner(
            settings = { settings },
            generate = { req ->
                captured = req
                UIMessage.assistant("""{"action":"drop_col_3","comment":"堵你一步"}""")
            },
        )
        val turn = runner.chooseTurn(
            assistantId = assistant.id.toString(),
            gameTitle = "四子棋",
            request = OrbisMiniGameAiTurnRequest("t-1", "human played col 3", listOf("drop_col_2", "drop_col_3")),
        )
        assertEquals("drop_col_3", turn.action)
        assertEquals("堵你一步", turn.comment)
        val req = requireNotNull(captured)
        assertEquals(ReasoningLevel.OFF, req.params.reasoningLevel)
        assertEquals(256, req.params.maxTokens)
        assertTrue(req.params.tools.isEmpty())
        assertNull(req.params.sessionId)
        assertNull(req.params.orbisConversationId)
        assertEquals(0, req.params.maxAutomaticContinuations)
        assertEquals(listOf("X-Custom-Safe"), req.params.customHeaders.map { it.name })
        assertEquals(listOf("temperature"), req.params.customBody.map { it.key })

        // Model trying to invoke a tool must be rejected immediately.
        val badRunner = OrbisMiniGameModelRunner(
            settings = { settings },
            generate = {
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Tool("c1", "orbis_help", "{}")),
                )
            },
        )
        try {
            badRunner.chooseTurn(assistant.id.toString(), "四子棋", OrbisMiniGameAiTurnRequest("t-2", "state"))
            fail("Expected tool call rejection")
        } catch (error: IllegalArgumentException) {
            assertEquals("coplay_model_unexpected_tool", error.message)
        }
    }

    @Test
    fun chatCoPlayToolEnforcesOptInPrivacyRevisionLockAndToolGroupPolicy() = runBlocking {
        val assistant = Assistant(name = "合成助手")
        val assistantId = assistant.id.toString()
        val storedSession = OrbisMiniGameSession(
            id = "sess-1",
            gameId = "game-1",
            gameTitle = "井字棋",
            gameSha256 = "abc123",
            startedAt = 100L,
            finishedAt = null,
            checkpointRevision = 3L,
            checkpoint = """{"board":["X","","","","O","","","",""]}""",
        )
        val snapshot = OrbisMiniGameState(games = emptyList(), sessions = listOf(storedSession))
        val dispatched = mutableListOf<Triple<String, String, Long>>()
        var enabled = false

        OrbisMiniGameCoPlayBus.register(
            OrbisMiniGameLiveCoPlaySession(
                sessionId = "sess-1",
                gameId = "game-1",
                gameTitle = "井字棋",
                assistantId = assistantId,
                coPlayEnabled = false,
                callsUsed = 0,
                maxCalls = 30,
                busy = false,
                dispatchChatAction = { move, comment, rev ->
                    dispatched += Triple(move, comment, rev)
                    enabled
                },
            ),
        )

        val tool = createOrbisMiniGameCoPlayTool(
            assistantId = assistantId,
            address = HostUserAddress(),
            readLibrary = { snapshot },
        )
        assertEquals(ORBIS_GAMES_COPLAY_TOOL_NAME, tool.name)

        // When coPlayEnabled == false: status hides private checkpoint JSON and submit_action is denied.
        val statusDisabled = Json.parseToJsonElement(
            (tool.execute(buildJsonObject { put("action", "status") }).single() as UIMessagePart.Text).text,
        ).jsonObject
        val rowDisabled = statusDisabled.getValue("active_live_sessions").jsonArray.single().jsonObject
        assertFalse(rowDisabled.getValue("coplay_enabled").jsonPrimitive.boolean)
        assertNull(rowDisabled["checkpoint"])
        assertTrue(rowDisabled.getValue("checkpoint_available").jsonPrimitive.boolean)

        val submitDisabled = Json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("action", "submit_action")
                put("session_id", "sess-1")
                put("expected_revision", 3)
                put("move", "cell_0")
            }).single() as UIMessagePart.Text).text,
        ).jsonObject
        assertFalse(submitDisabled.getValue("ok").jsonPrimitive.boolean)
        assertEquals("coplay_disabled_by_human", submitDisabled.getValue("error").jsonPrimitive.content)
        assertTrue(dispatched.isEmpty())

        // Human flips AI 同局 ON -> checkpoint visible, stale revision rejected, matching revision delivered.
        enabled = true
        OrbisMiniGameCoPlayBus.register(
            OrbisMiniGameCoPlayBus.get("sess-1")!!.copy(coPlayEnabled = true),
        )
        val statusEnabled = Json.parseToJsonElement(
            (tool.execute(buildJsonObject { put("action", "status") }).single() as UIMessagePart.Text).text,
        ).jsonObject
        val rowEnabled = statusEnabled.getValue("active_live_sessions").jsonArray.single().jsonObject
        assertTrue(rowEnabled.getValue("coplay_enabled").jsonPrimitive.boolean)
        assertNotNull(rowEnabled["checkpoint"])
        assertEquals(3L, rowEnabled.getValue("checkpoint_revision").jsonPrimitive.long)

        val staleRev = Json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("action", "submit_action")
                put("session_id", "sess-1")
                put("expected_revision", 2)
                put("move", "cell_0")
            }).single() as UIMessagePart.Text).text,
        ).jsonObject
        assertFalse(staleRev.getValue("ok").jsonPrimitive.boolean)
        assertEquals("coplay_revision_mismatch", staleRev.getValue("error").jsonPrimitive.content)

        val okSubmit = Json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("action", "submit_action")
                put("session_id", "sess-1")
                put("expected_revision", 3)
                put("move", "cell_0")
                put("comment", "落左上角！")
            }).single() as UIMessagePart.Text).text,
        ).jsonObject
        assertTrue(okSubmit.getValue("ok").jsonPrimitive.boolean)
        assertTrue(okSubmit.getValue("delivered").jsonPrimitive.boolean)
        assertEquals(listOf(Triple("cell_0", "落左上角！", 3L)), dispatched)

        // Tool group policy: stopping "games" deselects and blocks execution of orbis_games_coplay.
        val stoppedAssistant = assistant.copy(stoppedToolGroups = setOf("games"))
        val wrapped = applyOrbisToolGroupPolicy(
            tools = listOf(tool),
            ownerId = assistantId,
            readAssistant = { stoppedAssistant },
        ).single()
        assertFalse(wrapped.isSelected())
        val blocked = Json.parseToJsonElement(
            (wrapped.execute(buildJsonObject { put("action", "status") }).single() as UIMessagePart.Text).text,
        ).jsonObject
        assertFalse(blocked.getValue("ok").jsonPrimitive.boolean)
        assertEquals("tool_group_stopped", blocked.getValue("code").jsonPrimitive.content)
    }

    @Test
    fun automatedCoPlayBlocksWhenAutomaticWakeHoldActiveAndNeverAcknowledgesSafetyHold() {
        val blocked = evaluateAutomatedCoPlayAdmission(
            sessionInitialized = true,
            reasoningOptimizing = false,
            hasActiveTurnOrWrite = false,
            hasPendingToolApproval = false,
            hasEditingQueuedMessage = false,
            queuePaused = false,
            hasUnheldQueuedMessages = false,
            boundaryBlocked = false,
            recoveryBlockedWithoutLane = false,
            gatewayBlockedWithoutLane = false,
            automaticWakeHoldBlocked = true,
        )
        assertTrue(blocked is AutomatedCoPlayAdmission.Blocked)

        val queue = me.rerere.rikkahub.service.MessageQueue()
        queue.enqueue(
            parts = listOf(UIMessagePart.Text("[小游戏实时同局] 落子")),
            answer = true,
            automatedCoPlayTurn = true,
        )
        val queued = queue.takeNext()
        assertNotNull(queued)
        assertTrue(queued!!.automatedCoPlayTurn)
        assertFalse("Automated co-play turn must never clear human automatic safety hold", queued.acknowledgeSafetyHold)
    }
}

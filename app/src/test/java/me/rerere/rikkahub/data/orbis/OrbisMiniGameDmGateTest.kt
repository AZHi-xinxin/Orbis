package me.rerere.rikkahub.data.orbis

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.orbis.soup.SoupModelSelection
import me.rerere.rikkahub.ui.pages.orbis.OrbisMiniGameDmGate
import me.rerere.rikkahub.ui.pages.orbis.OrbisMiniGameDmRefreshGuard
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class OrbisMiniGameDmGateTest {
    @Test fun requestParsingValidatesFieldsAndResponseFormat() {
        val parsed = parseOrbisMiniGameDmRequest(
            """{"request_id":"dm-1","system_prompt":"规则说明","scene_state":"古宅大厅","player_input":"打开木门","response_format":"json"}"""
        )
        assertEquals("dm-1", parsed.requestId)
        assertEquals("json", parsed.responseFormat)
        assertEquals("古宅大厅", parsed.sceneState)

        // Unknown fields, empty scene+input, invalid format, bad request_id all fail closed.
        assertThrows(IllegalArgumentException::class.java) {
            parseOrbisMiniGameDmRequest("""{"request_id":"dm-1","scene_state":"ok","api_key":"leak"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseOrbisMiniGameDmRequest("""{"request_id":"dm-1"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseOrbisMiniGameDmRequest("""{"request_id":"dm-1","player_input":"hi","response_format":"xml"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseOrbisMiniGameDmRequest("""{"request_id":"bad id!","player_input":"hi"}""")
        }
    }

    @Test fun messagesAndParamsStayStrictlyIsolatedWithoutToolsOrChatSession() {
        val req = OrbisMiniGameDmRequest(
            requestId = "d1",
            systemPrompt = "严格公平裁定",
            sceneState = "密室1",
            playerInput = "检查抽屉",
            responseFormat = "json",
        )
        val messages = buildOrbisMiniGameDmMessages("暗夜密室", req)
        assertEquals(2, messages.size)
        assertTrue(messages[0].toText().contains("独立 DM / 主持人"))
        assertTrue(messages[0].toText().contains("任何工具权限"))
        assertTrue(messages[1].toText().contains("检查抽屉"))

        val id = Uuid.random()
        val sel = SoupModelSelection(
            model = Model(id = id, modelId = "dm-model", displayName = "DM"),
            provider = ProviderSetting.OpenAI(id = id, name = "DM", apiKey = "secret", baseUrl = "https://api.example.com/v1"),
            endpoint = "https://api.example.com/v1",
            label = "DM",
        )
        val params = buildOrbisMiniGameDmParams(sel)
        assertTrue(params.tools.isEmpty())
        assertEquals(ReasoningLevel.OFF, params.reasoningLevel)
        assertNull(params.sessionId)
        assertNull(params.orbisConversationId)
        assertEquals(0, params.maxAutomaticContinuations)

        val jsonReply = parseOrbisMiniGameDmReply(req, "```json\n{\"result\":\"found_key\",\"hp\":10}\n```")
        assertNotNull(jsonReply.structuredJson)
        assertTrue(jsonReply.structuredJson!!.contains("found_key"))
    }

    @Test fun gateEnforcesHumanOptInConfigCooldownBudgetAndCancellation() {
        var now = 10_000L
        val dispatched = mutableListOf<OrbisMiniGameDmRequest>()
        val delivered = mutableListOf<Pair<String, JsonObject>>()
        val gate = OrbisMiniGameDmGate(
            maxCalls = 2,
            minIntervalMs = 3_000L,
            elapsedClock = { now },
            onRequestDm = { dispatched += it },
            onDeliverEvent = { name, json ->
                delivered += name to Json.parseToJsonElement(json).jsonObject
            },
        )

        // Default unconfigured + disabled -> rejected cleanly
        val unconfigured = Json.parseToJsonElement(gate.requestDm("""{"request_id":"r1","player_input":"go"}""")).jsonObject
        assertFalse(unconfigured.getValue("ok").jsonPrimitive.boolean)
        assertEquals("dm_not_configured", unconfigured.getValue("error").jsonPrimitive.content)
        assertFalse(gate.setEnabled(true)) // cannot enable before configured!

        // Configure, still disabled until human opts in
        gate.setConfigured(true)
        val disabled = Json.parseToJsonElement(gate.requestDm("""{"request_id":"r1","player_input":"go"}""")).jsonObject
        assertEquals("dm_disabled_by_human", disabled.getValue("error").jsonPrimitive.content)

        // Enable -> first call succeeds
        assertTrue(gate.setEnabled(true))
        val first = Json.parseToJsonElement(gate.requestDm("""{"request_id":"r1","player_input":"go"}""")).jsonObject
        assertTrue(first.getValue("ok").jsonPrimitive.boolean)
        assertEquals(1, dispatched.size)

        // Concurrent second call rejected while in flight
        val concurrent = Json.parseToJsonElement(gate.requestDm("""{"request_id":"r2","player_input":"go2"}""")).jsonObject
        assertEquals("dm_turn_already_running", concurrent.getValue("error").jsonPrimitive.content)

        // Complete first turn -> event delivered
        assertTrue(gate.completeTurn(OrbisMiniGameDmResult("r1", "门缓缓打开了")))
        assertEquals(ORBIS_MINIGAME_EVENT_DM_TURN, delivered.last().first)
        assertEquals("门缓缓打开了", delivered.last().second.getValue("narrative").jsonPrimitive.content)

        // Immediate second call hits 3s cooldown
        now += 1_000L
        val cooling = Json.parseToJsonElement(gate.requestDm("""{"request_id":"r2","player_input":"go2"}""")).jsonObject
        assertEquals("dm_cooldown", cooling.getValue("error").jsonPrimitive.content)

        // After cooldown passes, second call accepted (reaches budget 2/2)
        now += 2_500L
        val second = Json.parseToJsonElement(gate.requestDm("""{"request_id":"r2","player_input":"go2"}""")).jsonObject
        assertTrue(second.getValue("ok").jsonPrimitive.boolean)
        assertTrue(gate.completeTurn(OrbisMiniGameDmResult("r2", "发现一张纸条")))

        // Third call hits session budget exhausted
        now += 5_000L
        val exhausted = Json.parseToJsonElement(gate.requestDm("""{"request_id":"r3","player_input":"go3"}""")).jsonObject
        assertEquals("dm_budget_exhausted", exhausted.getValue("error").jsonPrimitive.content)

        // Close gate rejects any further calls
        gate.close()
        val closed = Json.parseToJsonElement(gate.requestDm("""{"request_id":"r4","player_input":"go4"}""")).jsonObject
        assertEquals("game_frame_closed", closed.getValue("error").jsonPrimitive.content)
    }

    @Test fun repositoryPersistsDmBudgetAcrossReopenAndGateRejectsStaleTurnTokens() {
        val storage = object : OrbisGameStorage {
            private var raw: String? = null
            override fun read(): String? = raw
            override fun write(value: String) { raw = value }
        }
        val repo1 = OrbisMiniGameRepository(storage, now = { 1_000L })
        val game = repo1.install("assistant-1", "浮光", "密室逃脱", "测试", "<html><body>hi</body></html>")
        val session = repo1.start(game.id)
        repo1.saveCheckpoint(session.id, 0L, """{"room":1}""")

        var clock = 10_000L
        val delivered1 = mutableListOf<JsonObject>()
        val dispatched1 = mutableListOf<OrbisMiniGameDmRequest>()
        val gate1 = OrbisMiniGameDmGate(
            maxCalls = 2,
            minIntervalMs = 3_000L,
            initialCallsUsed = session.dmCallsUsed,
            reservePersistentCall = { repo1.reserveDmCall(session.id, 2) },
            elapsedClock = { clock },
            onRequestDm = { dispatched1 += it },
            onDeliverEvent = { _, raw -> delivered1 += Json.parseToJsonElement(raw).jsonObject },
        )
        gate1.setConfigured(true)
        assertTrue(gate1.setEnabled(true))

        val r1 = Json.parseToJsonElement(gate1.requestDm("""{"request_id":"same-id","player_input":"look"}""")).jsonObject
        assertTrue(r1.getValue("ok").jsonPrimitive.boolean)
        val firstReq = dispatched1.single()
        assertTrue(firstReq.turnToken > 0L)
        assertTrue(gate1.isRequestActive(firstReq.requestId, firstReq.turnToken))

        // Cancel in-flight turn -> old turnToken is immediately invalidated and late completion is dropped!
        assertTrue(gate1.cancelInFlight())
        assertFalse(gate1.isRequestActive(firstReq.requestId, firstReq.turnToken))
        val eventsAfterCancel = delivered1.size
        assertFalse(gate1.completeTurn(OrbisMiniGameDmResult("same-id", "迟到的旧旁白"), expectedTurnToken = firstReq.turnToken))
        assertFalse(gate1.failTurn("same-id", "dm_request_failed", expectedTurnToken = firstReq.turnToken))
        assertEquals(eventsAfterCancel, delivered1.size)

        // Simulate exiting & reopening the game from storage: dmCallsUsed=1 MUST persist!
        val repo2 = OrbisMiniGameRepository(storage, now = { 2_000L })
        val resumed = repo2.openSession(game.id, session.id)
        assertEquals(1, resumed.dmCallsUsed)

        val dispatched2 = mutableListOf<OrbisMiniGameDmRequest>()
        val gate2 = OrbisMiniGameDmGate(
            maxCalls = 2,
            minIntervalMs = 3_000L,
            initialCallsUsed = resumed.dmCallsUsed,
            reservePersistentCall = { repo2.reserveDmCall(resumed.id, 2) },
            elapsedClock = { clock },
            onRequestDm = { dispatched2 += it },
            onDeliverEvent = { _, _ -> },
        )
        gate2.setConfigured(true)
        assertTrue(gate2.setEnabled(true))

        // Only 1 call remains across the resumed session (total 2/2).
        clock += 5_000L
        val r2 = Json.parseToJsonElement(gate2.requestDm("""{"request_id":"same-id","player_input":"open"}""")).jsonObject
        assertTrue(r2.getValue("ok").jsonPrimitive.boolean)
        val secondReq = dispatched2.single()
        assertTrue(gate2.completeTurn(OrbisMiniGameDmResult("same-id", "门开了"), expectedTurnToken = secondReq.turnToken))

        // 3rd call must be rejected with dm_budget_exhausted even after reopening!
        clock += 5_000L
        val r3 = Json.parseToJsonElement(gate2.requestDm("""{"request_id":"r3","player_input":"again"}""")).jsonObject
        assertFalse(r3.getValue("ok").jsonPrimitive.boolean)
        assertEquals("dm_budget_exhausted", r3.getValue("error").jsonPrimitive.content)
        assertEquals(2, repo2.readSnapshot().sessions.single().dmCallsUsed)
    }

    @Test fun resolveSourceFromStateNeverSilentlyFallsBackAndDisclosesRealBillingSource() {
        val id = Uuid.random()
        val customSel = SoupModelSelection(
            model = Model(id = id, modelId = "dm-custom", displayName = "CustomDM"),
            provider = ProviderSetting.OpenAI(id = id, name = "CustomDM", apiKey = "k", baseUrl = "https://dm.example/v1"),
            endpoint = "https://dm.example/v1",
            label = "CustomDM",
        )
        val directSel = SoupModelSelection(
            model = Model(id = id, modelId = "app-direct", displayName = "AppModel"),
            provider = ProviderSetting.OpenAI(id = id, name = "AppModel", apiKey = "k2", baseUrl = "https://app.example/v1"),
            endpoint = "https://app.example/v1",
            label = "AppModel",
        )

        // Explicit soupHostId missing/deleted MUST fail closed (null), never silently fall back to customId!
        val missingExplicit = OrbisMiniGameDmRunner.resolveSourceFromState(
            soupHostLookup = OrbisMiniGameSoupHostLookup.Known("deleted-model-id"),
            customId = "custom-dm-id",
            resolveCustom = { customSel },
            resolveDirectModel = { null },
        )
        assertNull(missingExplicit)

        // Storage read failure on soupHostId MUST fail closed (null), never silently fall back to customId!
        val readError = OrbisMiniGameDmRunner.resolveSourceFromState(
            soupHostLookup = OrbisMiniGameSoupHostLookup.ReadError,
            customId = "custom-dm-id",
            resolveCustom = { customSel },
            resolveDirectModel = { directSel },
        )
        assertNull(readError)

        // Explicit soupHostId matching customId discloses custom DM API billing.
        val customResolved = OrbisMiniGameDmRunner.resolveSourceFromState(
            soupHostLookup = OrbisMiniGameSoupHostLookup.Known("custom-dm-id"),
            customId = "custom-dm-id",
            resolveCustom = { if (it == "custom-dm-id") customSel else null },
            resolveDirectModel = { null },
        )
        assertNotNull(customResolved)
        assertTrue(customResolved!!.usesCustomDmApi)
        assertTrue(customResolved.disclosureLabel.contains("独立 DM API"))

        // Explicit soupHostId resolving to direct app model discloses direct model billing.
        val directResolved = OrbisMiniGameDmRunner.resolveSourceFromState(
            soupHostLookup = OrbisMiniGameSoupHostLookup.Known("app-model-id"),
            customId = "custom-dm-id",
            resolveCustom = { customSel },
            resolveDirectModel = { if (it == "app-model-id") directSel else null },
        )
        assertNotNull(directResolved)
        assertFalse(directResolved!!.usesCustomDmApi)
        assertTrue(directResolved.disclosureLabel.contains("直连无记忆模型"))

        // Blank soupHostId uses configured customId.
        val fallbackWhenUnset = OrbisMiniGameDmRunner.resolveSourceFromState(
            soupHostLookup = OrbisMiniGameSoupHostLookup.Known(null),
            customId = "custom-dm-id",
            resolveCustom = { if (it == "custom-dm-id") customSel else null },
            resolveDirectModel = { null },
        )
        assertNotNull(fallbackWhenUnset)
        assertTrue(fallbackWhenUnset!!.usesCustomDmApi)

        // Switching shared DM source from A (custom) to B (direct) or changing endpoint/model MUST fail verification!
        assertEquals(
            customResolved,
            OrbisMiniGameDmRunner.verifyExpectedSource(customResolved, customResolved.sourceId, customResolved.configFingerprint),
        )
        val switchedErr = assertThrows(IllegalStateException::class.java) {
            OrbisMiniGameDmRunner.verifyExpectedSource(directResolved, customResolved.sourceId, customResolved.configFingerprint)
        }
        assertEquals("dm_source_changed", switchedErr.message)

        val mutatedCustomSel = customSel.copy(
            endpoint = "https://other-provider.example/v1",
            provider = ProviderSetting.OpenAI(id = id, name = "CustomDM", apiKey = "k", baseUrl = "https://other-provider.example/v1"),
        )
        val mutatedResolved = OrbisMiniGameDmRunner.resolveSourceFromState(
            soupHostLookup = OrbisMiniGameSoupHostLookup.Known("custom-dm-id"),
            customId = "custom-dm-id",
            resolveCustom = { mutatedCustomSel },
            resolveDirectModel = { null },
        )!!
        assertNotEquals(customResolved.configFingerprint, mutatedResolved.configFingerprint)
        val mutatedErr = assertThrows(IllegalStateException::class.java) {
            OrbisMiniGameDmRunner.verifyExpectedSource(mutatedResolved, customResolved.sourceId, customResolved.configFingerprint)
        }
        assertEquals("dm_source_changed", mutatedErr.message)

        // Same display label on a different endpoint MUST produce a distinct disclosureLabel with host & modelId!
        assertTrue(customResolved.disclosureLabel.contains("dm.example"))
        assertTrue(customResolved.disclosureLabel.contains("dm-custom"))
        assertTrue(mutatedResolved.disclosureLabel.contains("other-provider.example"))
        assertNotEquals(customResolved.disclosureLabel, mutatedResolved.disclosureLabel)
    }

    @Test fun deferredAccountingDoesNotConsumeLastBudgetSlotOnSourceChangedAndPausesImmediately() {
        val storage = object : OrbisGameStorage {
            private var raw: String? = null
            override fun read(): String? = raw
            override fun write(value: String) { raw = value }
        }
        val repo = OrbisMiniGameRepository(storage, now = { 1_000L })
        val game = repo.install("assistant-1", "浮光", "推理屋", "测试", "<html><body>hi</body></html>")
        val session = repo.start(game.id)
        repo.saveCheckpoint(session.id, 0L, """{"step":1}""")
        // Burn 19 of 20 calls so only 1 slot remains!
        repeat(19) { repo.reserveDmCall(session.id, 20) }
        assertEquals(19, repo.readSnapshot().sessions.single().dmCallsUsed)

        val id = Uuid.random()
        val selA = SoupModelSelection(
            model = Model(id = id, modelId = "model-a", displayName = "SameLabel"),
            provider = ProviderSetting.OpenAI(id = id, name = "SameLabel", apiKey = "kA", baseUrl = "https://a.example/v1"),
            endpoint = "https://a.example/v1",
            label = "SameLabel",
        )
        val selB = SoupModelSelection(
            model = Model(id = id, modelId = "model-b", displayName = "SameLabel"),
            provider = ProviderSetting.OpenAI(id = id, name = "SameLabel", apiKey = "kB", baseUrl = "https://b.example/v1"),
            endpoint = "https://b.example/v1",
            label = "SameLabel",
        )
        val sourceA = OrbisMiniGameDmRunner.resolveSourceFromState(
            OrbisMiniGameSoupHostLookup.Known("id-a"), "id-a", { selA }, { null }
        )!!
        val sourceB = OrbisMiniGameDmRunner.resolveSourceFromState(
            OrbisMiniGameSoupHostLookup.Known("id-b"), "id-b", { selB }, { null }
        )!!

        var liveSource = sourceA
        var confirmedSource: OrbisMiniGameDmResolvedSource? = sourceA
        var upstreamCalls = 0
        var clock = 10_000L
        val events = mutableListOf<JsonObject>()
        lateinit var gate: OrbisMiniGameDmGate
        gate = OrbisMiniGameDmGate(
            maxCalls = 20,
            minIntervalMs = 3_000L,
            initialCallsUsed = repo.readSnapshot().sessions.single().dmCallsUsed,
            reservePersistentCall = { repo.reserveDmCall(session.id, 20) },
            deferCallAccountingToDispatch = true,
            elapsedClock = { clock },
            onRequestDm = { req ->
                val expected = confirmedSource
                try {
                    val verified = OrbisMiniGameDmRunner.verifyExpectedSource(liveSource, expected?.sourceId, expected?.configFingerprint)
                    gate.commitPersistentCall(req.requestId, req.turnToken)
                    upstreamCalls++
                    gate.completeTurn(OrbisMiniGameDmResult(req.requestId, "ok:${verified.selection.model.modelId}"), req.turnToken)
                } catch (e: Exception) {
                    val code = e.message ?: "dm_request_failed"
                    if (code == "dm_source_changed") {
                        assertTrue(gate.pauseAndFailTurn(req.requestId, code, req.turnToken))
                        confirmedSource = null
                    }
                }
            },
            onDeliverEvent = { _, raw -> events += Json.parseToJsonElement(raw).jsonObject },
        )
        gate.setConfigured(true)
        assertTrue(gate.setEnabled(true))

        // Switch live source to B right before turn #20 -> MUST fail with dm_source_changed, pause gate, and NOT consume slot 20!
        liveSource = sourceB
        val req1 = Json.parseToJsonElement(gate.requestDm("""{"request_id":"t20-a","player_input":"act"}""")).jsonObject
        assertTrue(req1.getValue("ok").jsonPrimitive.boolean)
        assertEquals(0, upstreamCalls)
        assertFalse(gate.snapshot().enabled)
        assertEquals("dm_source_changed", events.last().getValue("error").jsonPrimitive.content)
        assertEquals(19, OrbisMiniGameRepository(storage).openSession(game.id, session.id).dmCallsUsed)

        // Human re-confirms B -> last slot (20/20) MUST still succeed cleanly!
        confirmedSource = sourceB
        assertTrue(gate.setEnabled(true))
        clock += 5_000L
        val req2 = Json.parseToJsonElement(gate.requestDm("""{"request_id":"t20-b","player_input":"act"}""")).jsonObject
        assertTrue(req2.getValue("ok").jsonPrimitive.boolean)
        assertEquals(1, upstreamCalls)
        assertTrue(events.last().getValue("ok").jsonPrimitive.boolean)
        assertEquals("ok:model-b", events.last().getValue("narrative").jsonPrimitive.content)
        assertEquals(20, OrbisMiniGameRepository(storage).openSession(game.id, session.id).dmCallsUsed)
    }

    @Test fun cancelledOrSupersededRefreshNeverClobbersReconfirmedTurn() = runTest {
        var clock = 10_000L
        val events = mutableListOf<JsonObject>()
        val dispatched = mutableListOf<OrbisMiniGameDmRequest>()
        val gate = OrbisMiniGameDmGate(
            maxCalls = 20,
            minIntervalMs = 3_000L,
            deferCallAccountingToDispatch = true,
            elapsedClock = { clock },
            onRequestDm = { dispatched += it },
            onDeliverEvent = { _, raw -> events += Json.parseToJsonElement(raw).jsonObject },
        )
        gate.setConfigured(true)
        assertTrue(gate.setEnabled(true))

        val guard = OrbisMiniGameDmRefreshGuard()
        val refreshStarted = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<String?>()

        // Turn 1 hits dm_source_changed -> pauses immediately, then starts a slow suspended refresh.
        val r1 = Json.parseToJsonElement(gate.requestDm("""{"request_id":"req-1","player_input":"first"}""")).jsonObject
        assertTrue(r1.getValue("ok").jsonPrimitive.boolean)
        val t1 = dispatched.last()
        assertTrue(gate.pauseAndFailTurn(t1.requestId, "dm_source_changed", t1.turnToken))

        var staleApplyCalled = false
        val oldRefreshJob = launch {
            guard.runLatest(
                resolve = {
                    refreshStarted.complete(Unit)
                    releaseRefresh.await()
                },
                onApply = { value ->
                    staleApplyCalled = true
                    gate.setConfigured(value != null)
                },
            )
        }
        refreshStarted.await()

        // Human re-confirms source B -> invalidates older refresh & starts Turn 2 after cooldown, cancelling oldRefreshJob!
        guard.invalidatePending()
        assertTrue(gate.setEnabled(true))
        clock += 5_000L
        val r2 = Json.parseToJsonElement(gate.requestDm("""{"request_id":"req-2","player_input":"second"}""")).jsonObject
        assertTrue(r2.getValue("ok").jsonPrimitive.boolean)
        val t2 = dispatched.last()

        oldRefreshJob.cancel()
        oldRefreshJob.join()

        // Cancelled stale refresh MUST NOT swallow CancellationException into null or call setConfigured(false)!
        assertFalse(staleApplyCalled)
        assertTrue(gate.snapshot().configured)
        assertTrue(gate.snapshot().enabled)
        assertTrue(gate.isRequestActive(t2.requestId, t2.turnToken))
        assertTrue(events.none { it["error"]?.jsonPrimitive?.content == "dm_not_configured" })

        // Even a non-cancelled superseded refresh finishing late MUST NOT overwrite newer state.
        val slowStart = CompletableDeferred<Unit>()
        val slowRelease = CompletableDeferred<String?>()
        var supersededApplied = false
        val slowJob = launch {
            guard.runLatest(
                resolve = {
                    slowStart.complete(Unit)
                    slowRelease.await()
                },
                onApply = { supersededApplied = true },
            )
        }
        slowStart.await()
        guard.invalidatePending()
        slowRelease.complete(null)
        slowJob.join()
        assertFalse(supersededApplied)
        assertTrue(gate.completeTurn(OrbisMiniGameDmResult(t2.requestId, "新回合成功"), t2.turnToken))
    }
}

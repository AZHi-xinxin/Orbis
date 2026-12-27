package me.rerere.rikkahub.data.orbis.sentinel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.OrbisPatMetadata
import me.rerere.ai.ui.TaggedReasoningTiming
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ExecutedPatReceipt
import me.rerere.rikkahub.data.ai.tools.createOrbisPatTool
import me.rerere.rikkahub.data.model.ConsultationConversationBinding
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.OrbisConversationPrompt
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.orbis.pat.OrbisPatStore
import me.rerere.rikkahub.data.repository.SentinelSilentPatCommitResult
import me.rerere.rikkahub.data.repository.decodeConversationEntity
import me.rerere.rikkahub.data.repository.encodeConversationEntity
import me.rerere.rikkahub.data.repository.executeSentinelPatTransaction
import me.rerere.rikkahub.data.repository.matchesSentinelPersistedSnapshot
import me.rerere.rikkahub.data.repository.validateSentinelPatTargetMatch
import me.rerere.rikkahub.service.commitSentinelPatWithLock
import me.rerere.rikkahub.ui.pages.orbis.sentinelExecutionOutcomeDisplay
import me.rerere.rikkahub.ui.pages.orbis.sentinelRuleOutcomeDisplay
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.uuid.Uuid

class RefusableSentinelPatAndDiagnosticsTest {
    private val assistantId = Uuid.parse("22222222-2222-4222-8222-222222222222")
    private val otherAssistantId = Uuid.parse("33333333-3333-4333-8333-333333333333")
    private val conversationId = Uuid.parse("11111111-1111-4111-8111-111111111111")

    private fun baseConversation(
        id: Uuid = conversationId,
        owner: Uuid = assistantId,
        text: String = "synthetic hello",
        epoch: Long = 0L,
        updatedAt: Instant = Instant.ofEpochMilli(1_000L),
        consultation: ConsultationConversationBinding? = null,
    ): Conversation = Conversation(
        id = id,
        assistantId = owner,
        title = "Synthetic",
        messageNodes = listOf(UIMessage.user(text).toMessageNode()),
        createAt = Instant.ofEpochMilli(500L),
        updateAt = updatedAt,
        compactionEpoch = epoch,
        consultation = consultation,
    )

    private fun patStore(): Pair<OrbisPatStore, () -> String?> {
        var bytes: String? = null
        val store = OrbisPatStore(read = { bytes }, write = { bytes = it })
        return store to { bytes }
    }

    @Test
    fun lightweightPatGuardConvergesImmediatelyAfterFirstCommitWhilePreservingExternalChangeDetection() {
        var committed = false
        var externalChanged = false
        var stillChecks = 0

        // Before commit, no external change -> passes.
        guardLightweightPatTurn({ committed }) {
            stillChecks++
            if (externalChanged) error("external_change")
        }
        assertEquals(1, stillChecks)

        // Before commit, genuine external change -> MUST throw and abort.
        externalChanged = true
        val externalFailure = runCatching {
            guardLightweightPatTurn({ committed }) {
                stillChecks++
                if (externalChanged) error("external_change")
            }
        }.exceptionOrNull()
        assertNotNull(externalFailure)
        assertFalse(externalFailure is LightweightPatCommittedStop)
        assertEquals("external_change", externalFailure!!.message)

        // After first PAT commits, our own appended PAT changes displayedSnapshot (simulated by externalChanged = true),
        // yet guardLightweightPatTurn converges cleanly via LightweightPatCommittedStop without calling stillCurrent().
        committed = true
        val checksBefore = stillChecks
        val stop = runCatching {
            guardLightweightPatTurn({ committed }) {
                stillChecks++
                error("must_not_flag_own_committed_pat_as_external_change")
            }
        }.exceptionOrNull()
        assertTrue(stop is LightweightPatCommittedStop)
        assertEquals(checksBefore, stillChecks)
    }

    @Test
    fun patOnlyToolEnforcesSingleCommitAcrossMultipleCallsAndNeverRecordsWhenCommitRefused() = runBlocking {
        val (store, _) = patStore()
        val committedPats = mutableListOf<OrbisPatMetadata>()
        val receipts = mutableListOf<ExecutedPatReceipt>()
        val refusals = mutableListOf<String>()

        val tool = createOrbisPatTool(
            store = store,
            assistantId = assistantId.toString(),
            assistantName = "SyntheticAI",
            conversationId = conversationId.toString(),
            humanSuffix = { "" },
            humanWakeupMode = { OrbisWakeupRefusalMode.CAN_REFUSE },
            appendSilentPat = { error("must_use_commitSilentPat") },
            patOnlyMode = true,
            onPatExecuted = { receipts += it },
            commitSilentPat = { pat ->
                committedPats += pat
                null
            },
            onPatRefused = { refusals += it },
        )

        val args = buildJsonObject {
            put("action", "pat")
            put("target", "human")
            put("note", "synthetic gentle pat")
        }

        // First call commits cleanly.
        val firstRes = Json.parseToJsonElement((tool.execute(args).single() as UIMessagePart.Text).text).jsonObject
        assertEquals(true, firstRes["ok"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(1, committedPats.size)
        assertEquals(1, receipts.size)
        assertEquals(1, store.recentInConversation(assistantId.toString(), conversationId.toString(), 0, 10).first)

        // Second call in the same patOnly stage is skipped cleanly: no second DB write, no second patStore write, no second receipt.
        val secondRes = Json.parseToJsonElement((tool.execute(args).single() as UIMessagePart.Text).text).jsonObject
        assertEquals(false, secondRes["ok"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, secondRes["skipped"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("pat_only_stage_already_committed", secondRes["reason"]?.jsonPrimitive?.content)
        assertEquals(1, committedPats.size)
        assertEquals(1, receipts.size)
        assertEquals(1, store.recentInConversation(assistantId.toString(), conversationId.toString(), 0, 10).first)
        assertTrue(refusals.isEmpty())

        // Refused commits (deleted / owner_changed / concurrent_edit / protection_block) leave patStore & receipts untouched.
        for (refusalCode in listOf(
            "pat_target_deleted",
            "pat_target_owner_changed",
            "pat_target_concurrent_edit",
            "decision_mixed_queue_pause_protected",
        )) {
            val (refusedStore, _) = patStore()
            val refusedReceipts = mutableListOf<ExecutedPatReceipt>()
            val capturedRefusals = mutableListOf<String>()
            val refusedTool = createOrbisPatTool(
                store = refusedStore,
                assistantId = assistantId.toString(),
                assistantName = "SyntheticAI",
                conversationId = conversationId.toString(),
                humanSuffix = { "" },
                humanWakeupMode = { OrbisWakeupRefusalMode.CAN_REFUSE },
                appendSilentPat = { error("must_not_run") },
                patOnlyMode = true,
                onPatExecuted = { refusedReceipts += it },
                commitSilentPat = { refusalCode },
                onPatRefused = { capturedRefusals += it },
            )
            val res = Json.parseToJsonElement((refusedTool.execute(args).single() as UIMessagePart.Text).text).jsonObject
            assertEquals(false, res["ok"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(refusalCode, res["error"]?.jsonPrimitive?.content)
            assertEquals(listOf(refusalCode), capturedRefusals)
            assertTrue(refusedReceipts.isEmpty())
            assertEquals(0, refusedStore.recentInConversation(assistantId.toString(), conversationId.toString(), 0, 10).first)
        }
    }

    @Test
    fun normalInteractivePatToolRemainsUnaffectedByPatOnlySingleCommitGuard() = runBlocking {
        val (store, _) = patStore()
        val appended = mutableListOf<OrbisPatMetadata>()
        val tool = createOrbisPatTool(
            store = store,
            assistantId = assistantId.toString(),
            assistantName = "SyntheticAI",
            conversationId = conversationId.toString(),
            humanSuffix = { "" },
            humanWakeupMode = { OrbisWakeupRefusalMode.CAN_REFUSE },
            appendSilentPat = { appended += it },
            patOnlyMode = false,
        )
        val args = buildJsonObject {
            put("action", "pat")
            put("target", "human")
        }
        val r1 = Json.parseToJsonElement((tool.execute(args).single() as UIMessagePart.Text).text).jsonObject
        val r2 = Json.parseToJsonElement((tool.execute(args).single() as UIMessagePart.Text).text).jsonObject
        assertEquals(true, r1["ok"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, r2["ok"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(2, appended.size)
        assertEquals(2, store.recentInConversation(assistantId.toString(), conversationId.toString(), 0, 10).first)
    }

    @Test
    fun persistedSemanticSnapshotMatchesAcrossAllDisplayTransientAndModelInputCases() {
        val folderId = Uuid.parse("44444444-4444-4444-8444-444444444444")
        val modeA = Uuid.parse("55555555-5555-4555-8555-555555555555")
        val modeB = Uuid.parse("66666666-6666-4666-8666-666666666666")
        val loreA = Uuid.parse("77777777-7777-4777-8777-777777777777")
        val loreB = Uuid.parse("88888888-8888-4888-8888-888888888888")

        val expected = baseConversation(
            updatedAt = Instant.ofEpochSecond(1_700_000_500L, 987_654_321L),
        ).copy(
            createAt = Instant.ofEpochSecond(1_700_000_000L, 123_456_789L),
            modeInjectionIds = linkedSetOf(modeA, modeB),
            lorebookIds = linkedSetOf(loreA, loreB),
        )
        val expectedDigest = sentinelPersistedSnapshotDigest(expected)

        // 1. Pure display / UI / transient / sub-ms Room round-trip differences MUST match across all 3 layers.
        val roundTripped = decodeConversationEntity(encodeConversationEntity(expected), expected.messageNodes)
        val allowedCases = listOf(
            "control" to expected,
            "pinned" to expected.copy(isPinned = !expected.isPinned),
            "title" to expected.copy(title = "Renamed Display Title"),
            "chatSuggestions" to expected.copy(chatSuggestions = listOf("chip 1", "chip 2")),
            "folderId" to expected.copy(folderId = folderId),
            "transient_newConversation" to expected.copy(newConversation = true),
            "room_nanos_to_millis_roundtrip" to roundTripped,
            "room_roundtrip_plus_pinned_and_transient" to roundTripped.copy(isPinned = true, newConversation = true, title = "UI only"),
            "transient_node_favorite" to expected.copy(
                messageNodes = expected.messageNodes.map { it.copy(isFavorite = true) },
            ),
            "empty_vs_null_prompt_and_cwd" to expected.copy(customSystemPrompt = "", workspaceCwd = ""),
            "injection_set_order" to expected.copy(
                modeInjectionIds = linkedSetOf(modeB, modeA),
                lorebookIds = linkedSetOf(loreB, loreA),
            ),
        )
        for ((name, candidate) in allowedCases) {
            assertTrue("Expected persisted-semantic match for $name", matchesSentinelPersistedSnapshot(expected, candidate))
            assertNull("Expected PAT target match for $name", validateSentinelPatTargetMatch(expected, candidate, "pat-1"))
            assertEquals("Expected digest match for $name", expectedDigest, sentinelPersistedSnapshotDigest(candidate))
        }

        // 2. Deleted conversation -> pat_target_deleted (never resurrected).
        assertEquals("pat_target_deleted", validateSentinelPatTargetMatch(expected, null, "pat-1"))

        // 3. Reassigned owner or consultation -> pat_target_owner_changed.
        val ownerChanged = expected.copy(assistantId = otherAssistantId)
        val consultationChanged = expected.copy(consultation = ConsultationConversationBinding("s1", "subject"))
        for ((name, candidate) in listOf("owner" to ownerChanged, "consultation" to consultationChanged)) {
            assertFalse("Expected mismatch for $name", matchesSentinelPersistedSnapshot(expected, candidate))
            assertEquals("pat_target_owner_changed", validateSentinelPatTargetMatch(expected, candidate, "pat-1"))
            assertNotEquals("Expected digest mismatch for $name", expectedDigest, sentinelPersistedSnapshotDigest(candidate))
        }

        // 4. Real model-input / history / prompt / injection / workspace / epoch / ms-timestamp edits -> MUST block!
        val blockedCases = listOf(
            "message_added" to expected.copy(
                messageNodes = expected.messageNodes + UIMessage.user("synthetic concurrent edit").toMessageNode(),
            ),
            "selectIndex_changed" to expected.copy(
                messageNodes = listOf(
                    expected.messageNodes.single().copy(
                        messages = expected.messageNodes.single().messages + UIMessage.user("alt branch"),
                        selectIndex = 1,
                    ),
                ),
            ),
            "node_id_changed" to expected.copy(
                messageNodes = listOf(expected.messageNodes.single().copy(id = Uuid.parse("99999999-9999-4999-8999-999999999999"))),
            ),
            "compaction_epoch" to expected.copy(compactionEpoch = expected.compactionEpoch + 1),
            "updateAt_ms" to expected.copy(updateAt = expected.updateAt.plusMillis(1)),
            "orbisPrompt_text" to expected.copy(orbisPrompt = OrbisConversationPrompt(text = "synthetic prompt", enabled = true)),
            "orbisPrompt_worldBook" to expected.copy(orbisPrompt = OrbisConversationPrompt(worldBookText = "wb", worldBookEnabled = true)),
            "modeInjectionIds" to expected.copy(modeInjectionIds = setOf(modeA)),
            "lorebookIds" to expected.copy(lorebookIds = setOf(loreA)),
            "customSystemPrompt" to expected.copy(customSystemPrompt = "synthetic system override"),
            "workspaceCwd" to expected.copy(workspaceCwd = "/workspace/synthetic"),
        )
        for ((name, candidate) in blockedCases) {
            assertFalse("Expected persisted-semantic mismatch for $name", matchesSentinelPersistedSnapshot(expected, candidate))
            assertEquals("Expected concurrent edit refusal for $name", "pat_target_concurrent_edit", validateSentinelPatTargetMatch(expected, candidate, "pat-1"))
            assertNotEquals("Expected digest mismatch for $name", expectedDigest, sentinelPersistedSnapshotDigest(candidate))
        }

        // 5. Idempotent retry when the exact same patId is already present in the matching owner conversation -> allowed.
        val patMsg = UIMessage.assistant("[pat]").copy(
            orbisPat = OrbisPatMetadata(patId = "pat-1", actor = "ai", target = "human", createdAtMs = 1_500L),
        )
        val alreadyPresent = expected.copy(messageNodes = expected.messageNodes + MessageNode(messages = listOf(patMsg)))
        assertNull(validateSentinelPatTargetMatch(expected, alreadyPresent, "pat-1"))
    }

    @Serializable
    private data class Dev419RuleCompatDto(
        val id: String,
        val lastError: String? = null,
        val lastDiagnostic: OrbisSentinelDiagnostic? = null,
    )

    @Serializable
    private data class Dev419ExecutionCompatDto(
        val eventId: String,
        val status: OrbisSentinelExecutionStatus,
        val detail: String? = null,
        val diagnostic: OrbisSentinelDiagnostic? = null,
    )

    @Serializable
    private data class Dev419StateCompatDto(
        val version: Int = 1,
        val rules: List<Dev419RuleCompatDto> = emptyList(),
        val executions: List<Dev419ExecutionCompatDto> = emptyList(),
    )

    @Test
    fun dev419BackwardCompatibilityNewWriteOldReadAndSeparateNormalOutcomeDisplay() {
        // 1. Exact 41-code Dev419 baseline whitelist must remain unmodified (zero new non-Dev419 codes).
        val dev419BaselineCodes = setOf(
            "event_inbox_full", "event_inbox_too_large", "event_inbox_verify_failed", "event_inbox_recovery_required",
            "event_inbox_version_unsupported", "event_source_not_bound", "event_target_invalid", "event_target_changed",
            "event_assistant_missing", "event_id_conflict", "invalid_event_source", "invalid_event_text", "invalid_event_id",
            "sentinel_store_too_large", "sentinel_store_verify_failed", "sentinel_store_disappeared", "sentinel_store_version_unsupported",
            "sentinel_event_not_staged", "sentinel_event_text_conflict", "sentinel_event_blocked",
            "sentinel_event_pending", "sentinel_pending_event_mismatch", "sentinel_pending_receipt_mismatch", "sentinel_target_mismatch", "sentinel_rule_missing",
            "invalid_sentinel_event_text", "invalid_sentinel_completion_time", "screen_observation_not_staged",
            "screenshot_missing", "observation_unavailable", "sentinel_store_incomplete_write", "message_node_storage_limit", "message_node_capacity",
            "legacy_message_node_comparison_limit", "legacy_message_node_changed", "legacy_history_cache_limit",
            "local_io_failed", "local_data_invalid", "database_failed", "database_window_unavailable", "unexpected_exception",
        )
        assertEquals(41, dev419BaselineCodes.size)
        assertEquals(dev419BaselineCodes, sentinelDiagnosticCodes)

        var bytes: String? = null
        fun openStore() = OrbisSentinelRuleStore(read = { bytes }, write = { bytes = it })
        val binding = OrbisSentinelBinding(assistantId.toString(), conversationId.toString())
        val rule = OrbisSentinelRule(
            id = "agreement-rule-1",
            assistantId = binding.assistantId,
            conversationId = binding.conversationId,
            type = OrbisSentinelType.AGREEMENT,
            prompt = "synthetic agreement check",
            enabled = true,
            thresholdMs = 600_000L,
            cooldownMs = 0L,
            rearm = OrbisSentinelRearm.AFTER_COOLDOWN,
            createdAtMs = 1L,
        )

        val store = openStore()
        store.create(rule)

        // 2. Protection block -> separate decisionOutcome, lastDiagnostic remains null.
        store.reserveFire(rule.id, "ev-block", 1_000L)
        store.stageEventText(rule.id, "ev-block", "主动联系判断已结束；此项没有向聊天投递。")
        val blockOutcome = OrbisSentinelDecisionOutcome(1_010L, SentinelDecisionOutcomeKind.PROTECTION_BLOCKED, "decision_gateway_scope_conflict")
        store.completeFire(rule.id, "ev-block", 1_010L, skippedReason = "proactive_target_changed", decisionOutcome = blockOutcome)
        val afterBlock = openStore()
        assertEquals("proactive_target_changed", afterBlock.get(rule.id)!!.lastError)
        assertNull(afterBlock.get(rule.id)!!.lastDiagnostic)
        assertEquals(blockOutcome, afterBlock.get(rule.id)!!.lastDecisionOutcome)
        assertNull(afterBlock.executions().last().diagnostic)
        assertEquals(blockOutcome, afterBlock.executions().last().decisionOutcome)

        // 3. Autonomous PAT -> normal outcome, NOT a failure diagnostic, panel never displays as failure/error!
        afterBlock.reserveFire(rule.id, "ev-pat", 2_000L)
        afterBlock.stageEventText(rule.id, "ev-pat", "主动联系判断已结束；此项没有向聊天投递。")
        val patOutcome = OrbisSentinelDecisionOutcome(2_010L, SentinelDecisionOutcomeKind.AUTONOMOUS_PAT, "proactive_autonomous_pat")
        afterBlock.completeFire(rule.id, "ev-pat", 2_010L, skippedReason = "refusable_pat_only", decisionOutcome = patOutcome)
        val afterPat = openStore()
        val patRule = afterPat.get(rule.id)!!
        val patExec = afterPat.executions().last()
        assertNull(patRule.lastDiagnostic)
        assertNull(patExec.diagnostic)
        assertEquals(patOutcome, patRule.lastDecisionOutcome)
        assertEquals(patOutcome, patExec.decisionOutcome)
        val patRuleUi = sentinelRuleOutcomeDisplay(patRule)
        assertEquals("最近判断结果", patRuleUi.outcomeLabel)
        assertTrue(patRuleUi.outcomeValue!!.contains("AI 自主选择轻拍"))
        assertEquals("最近执行说明", patRuleUi.errorLabel)
        assertNull("Normal PAT must NOT render failure stage", patRuleUi.failureLabel)
        assertNull(patRuleUi.failureValue)
        val patExecUi = sentinelExecutionOutcomeDisplay(patExec)
        assertEquals("判断结果", patExecUi.outcomeLabel)
        assertTrue(patExecUi.outcomeValue!!.contains("AI 自主选择轻拍"))
        assertNull("Normal PAT execution must NOT render failure stage", patExecUi.failureLabel)

        // 4. Autonomous quiet -> normal outcome, NOT a failure diagnostic, panel never displays as failure/error!
        afterPat.reserveFire(rule.id, "ev-quiet", 3_000L)
        afterPat.stageEventText(rule.id, "ev-quiet", "主动联系判断已结束；此项没有向聊天投递。")
        val quietOutcome = OrbisSentinelDecisionOutcome(3_010L, SentinelDecisionOutcomeKind.AUTONOMOUS_QUIET, "proactive_autonomous_quiet")
        afterPat.completeFire(rule.id, "ev-quiet", 3_010L, skippedReason = "proactive_no_action", decisionOutcome = quietOutcome)
        val afterQuiet = openStore()
        val quietRule = afterQuiet.get(rule.id)!!
        val quietExec = afterQuiet.executions().last()
        assertNull(quietRule.lastDiagnostic)
        assertNull(quietExec.diagnostic)
        val quietRuleUi = sentinelRuleOutcomeDisplay(quietRule)
        assertEquals("最近判断结果", quietRuleUi.outcomeLabel)
        assertTrue(quietRuleUi.outcomeValue!!.contains("AI 自主选择保持安静"))
        assertEquals("最近执行说明", quietRuleUi.errorLabel)
        assertNull("Normal quiet must NOT render failure stage", quietRuleUi.failureLabel)
        val quietExecUi = sentinelExecutionOutcomeDisplay(quietExec)
        assertEquals("判断结果", quietExecUi.outcomeLabel)
        assertTrue(quietExecUi.outcomeValue!!.contains("AI 自主选择保持安静"))
        assertNull("Normal quiet execution must NOT render failure stage", quietExecUi.failureLabel)

        // 5. Real failure diagnostic still uses Dev419 41-code whitelist and displays under failure stage.
        afterQuiet.reserveFire(rule.id, "ev-fail", 4_000L)
        val realFailDiag = OrbisSentinelDiagnostic(4_005L, SentinelFailureStage.PROACTIVE, "database_failed")
        afterQuiet.recordFailure(rule.id, binding, "ev-fail", realFailDiag)
        val failRuleUi = sentinelRuleOutcomeDisplay(afterQuiet.get(rule.id)!!)
        assertEquals("最近失败阶段（非根因）", failRuleUi.failureLabel)
        assertTrue(failRuleUi.failureValue!!.contains("database_failed"))
        afterQuiet.stageEventText(rule.id, "ev-fail", "主动联系判断已结束；此项没有向聊天投递。")
        afterQuiet.completeFire(rule.id, "ev-fail", 4_010L, skippedReason = "proactive_failed_no_retry")
        val afterFailExec = openStore().executions().last()
        val failExecUi = sentinelExecutionOutcomeDisplay(afterFailExec)
        assertEquals("失败阶段（非根因）", failExecUi.failureLabel)
        assertTrue(failExecUi.failureValue!!.contains("database_failed"))

        // 6. True 新写旧读 compatibility: Dev419 decoder (ignoreUnknownKeys=true, NO decisionOutcome fields)
        //    parses v4-written JSON and validates every diagnostic against exact 41 Dev419 codes without rejecting!
        val v4WrittenJson = checkNotNull(bytes)
        assertTrue(v4WrittenJson.contains("\"decisionOutcome\""))
        val dev419Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val dev419Decoded = dev419Json.decodeFromString<Dev419StateCompatDto>(v4WrittenJson)
        assertEquals(1, dev419Decoded.version)
        assertEquals(1, dev419Decoded.rules.size)
        assertEquals(4, dev419Decoded.executions.size)
        dev419Decoded.rules.forEach { r ->
            r.lastDiagnostic?.let { d -> assertTrue("Dev419 must accept ${d.code}", d.code in dev419BaselineCodes) }
        }
        dev419Decoded.executions.forEach { e ->
            e.diagnostic?.let { d -> assertTrue("Dev419 must accept ${d.code}", d.code in dev419BaselineCodes) }
        }
        // True 旧写新读 compatibility: legacy JSON without lastDecisionOutcome/decisionOutcome keys loads cleanly in v4.
        val legacyJsonWithoutNewKeys = v4WrittenJson
            .replace(Regex(",\"lastDecisionOutcome\":(\\{[^}]*\\}|null)"), "")
            .replace(Regex(",\"decisionOutcome\":(\\{[^}]*\\}|null)"), "")
        assertFalse(legacyJsonWithoutNewKeys.contains("DecisionOutcome"))
        assertFalse(legacyJsonWithoutNewKeys.contains("decisionOutcome"))
        val loadedFromLegacy = OrbisSentinelRuleStore(read = { legacyJsonWithoutNewKeys }, write = {}).refresh()
        assertEquals(1, loadedFromLegacy.rules.size)
        assertNull(loadedFromLegacy.rules.single().lastDecisionOutcome)
        assertEquals(4, loadedFromLegacy.executions.size)
        assertTrue(loadedFromLegacy.executions.all { it.decisionOutcome == null })

        // 7. Forged/unlisted decision outcomes and forged create/update runtime fields are rejected.
        val afterFail = openStore()
        afterFail.reserveFire(rule.id, "ev-bad", 5_000L)
        afterFail.stageEventText(rule.id, "ev-bad", "主动联系判断已结束；此项没有向聊天投递。")
        val forgedOutcome = OrbisSentinelDecisionOutcome(5_010L, SentinelDecisionOutcomeKind.PROTECTION_BLOCKED, "UNLISTED_PRIVATE_REASON")
        assertTrue(
            runCatching {
                afterFail.completeFire(rule.id, "ev-bad", 5_010L, skippedReason = "proactive_target_changed", decisionOutcome = forgedOutcome)
            }.isFailure,
        )
        assertTrue(
            runCatching {
                openStore().create(rule.copy(id = "agreement-rule-forged", lastDecisionOutcome = patOutcome))
            }.isFailure,
        )
    }

    @Test
    fun cancellablePatEditLockAbortsOnDisableMasterChangeRuleChangeAndTimeoutWhileHeld() = runBlocking {
        var bytes: String? = null
        val store = OrbisSentinelRuleStore(read = { bytes }, write = { bytes = it })
        val binding = OrbisSentinelBinding(assistantId.toString(), conversationId.toString())
        val baseRule = OrbisSentinelRule(
            id = "agreement-lock-rule",
            assistantId = binding.assistantId,
            conversationId = binding.conversationId,
            type = OrbisSentinelType.AGREEMENT,
            prompt = "synthetic lock test",
            enabled = true,
            thresholdMs = 600_000L,
            cooldownMs = 0L,
            rearm = OrbisSentinelRearm.AFTER_COOLDOWN,
            createdAtMs = 1L,
        )
        store.create(baseRule)

        fun verifyAgainstStore(initial: OrbisSentinelRule, eventId: String): () -> String? = {
            val s = store.refresh()
            val cur = s.rules.firstOrNull { it.id == initial.id }
            when {
                !s.enabled ||
                    cur == null ||
                    !cur.enabled ||
                    cur.pendingBlocked ||
                    cur.pendingEventId != eventId ||
                    cur.updatedAtMs != initial.updatedAtMs ||
                    s.masterGeneration != initial.pendingMasterGeneration ->
                    "proactive_rule_changed_during_judgment"
                else -> null
            }
        }

        // Case A: 持锁 → 停用规则 → 释放 => refuses without writing.
        val reservedA = checkNotNull(store.reserveFire(baseRule.id, "ev-lock-a", 1_000L)).rule
        val mutexA = Mutex(locked = true)
        var writesA = 0
        val resultA = CompletableDeferred<String?>()
        val jobA = launch(start = CoroutineStart.UNDISPATCHED) {
            resultA.complete(
                commitSentinelPatWithLock(
                    editMutex = mutexA,
                    verifyCallerActive = verifyAgainstStore(reservedA, "ev-lock-a"),
                    checkAdmission = { null },
                    commitInTransaction = { writesA++; null },
                ),
            )
        }
        assertFalse(resultA.isCompleted)
        store.pause(baseRule.id, binding, 1_050L)
        mutexA.unlock()
        jobA.join()
        assertEquals("proactive_rule_changed_during_judgment", resultA.await())
        assertEquals(0, writesA)
        store.abandonPending(baseRule.id, "ev-lock-a", 1_100L, "rule_paused")
        store.resume(baseRule.id, binding, 1_150L)

        // Case B: 持锁 → 总开关关后再开（换代次 masterGeneration 0 -> 2）→ 释放 => refuses without writing.
        val reservedB = checkNotNull(store.reserveFire(baseRule.id, "ev-lock-b", 2_000L)).rule
        val mutexB = Mutex(locked = true)
        var writesB = 0
        val resultB = CompletableDeferred<String?>()
        val jobB = launch(start = CoroutineStart.UNDISPATCHED) {
            resultB.complete(
                commitSentinelPatWithLock(
                    editMutex = mutexB,
                    verifyCallerActive = verifyAgainstStore(reservedB, "ev-lock-b"),
                    checkAdmission = { null },
                    commitInTransaction = { writesB++; null },
                ),
            )
        }
        assertFalse(resultB.isCompleted)
        store.setHumanEnabled(false, 2_050L)
        store.setHumanEnabled(true, 2_060L)
        mutexB.unlock()
        jobB.join()
        assertEquals("proactive_rule_changed_during_judgment", resultB.await())
        assertEquals(0, writesB)
        store.abandonPending(baseRule.id, "ev-lock-b", 2_100L, "human_disabled")
        store.rearm(baseRule.id, 2_150L)

        // Case C: 持锁 → 规则版本 updatedAtMs 变更 → 释放 => refuses without writing.
        val reservedC = checkNotNull(store.reserveFire(baseRule.id, "ev-lock-c", 3_000L)).rule
        val mutexC = Mutex(locked = true)
        var writesC = 0
        val resultC = CompletableDeferred<String?>()
        val jobC = launch(start = CoroutineStart.UNDISPATCHED) {
            resultC.complete(
                commitSentinelPatWithLock(
                    editMutex = mutexC,
                    verifyCallerActive = verifyAgainstStore(reservedC, "ev-lock-c"),
                    checkAdmission = { null },
                    commitInTransaction = { writesC++; null },
                ),
            )
        }
        assertFalse(resultC.isCompleted)
        store.recordForcedDeadlineDate(baseRule.id, "2026-12-20", 3_050L)
        mutexC.unlock()
        jobC.join()
        assertEquals("proactive_rule_changed_during_judgment", resultC.await())
        assertEquals(0, writesC)
        store.abandonPending(baseRule.id, "ev-lock-c", 3_100L, "proactive_target_changed")
        store.rearm(baseRule.id, 3_150L)

        // Case D: 持锁 → 超时(withTimeout) → 释放 => cancels IMMEDIATELY while lock is still held, 0 writes even after release!
        val reservedD = checkNotNull(store.reserveFire(baseRule.id, "ev-lock-d", 4_000L)).rule
        val mutexD = Mutex(locked = true)
        var writesD = 0
        var admissionChecksD = 0
        val timedOut = runCatching {
            withTimeout(50L) {
                commitSentinelPatWithLock(
                    editMutex = mutexD,
                    verifyCallerActive = verifyAgainstStore(reservedD, "ev-lock-d"),
                    checkAdmission = { admissionChecksD++; null },
                    commitInTransaction = { writesD++; null },
                )
            }
        }.exceptionOrNull()
        assertTrue("Expected TimeoutCancellationException while lock is still held", timedOut is TimeoutCancellationException)
        assertTrue("Lock should still be held when timeout fired", mutexD.isLocked)
        mutexD.unlock()
        yield()
        assertEquals(0, admissionChecksD)
        assertEquals(0, writesD)

        // Case E: 持锁 → 外部取消任务 → 释放 => cancels immediately while lock is still held, 0 writes!
        val mutexE = Mutex(locked = true)
        var writesE = 0
        val jobE = launch(start = CoroutineStart.UNDISPATCHED) {
            commitSentinelPatWithLock(
                editMutex = mutexE,
                verifyCallerActive = verifyAgainstStore(reservedD, "ev-lock-d"),
                checkAdmission = { null },
                commitInTransaction = { writesE++; null },
            )
        }
        assertTrue(jobE.isActive)
        jobE.cancel(CancellationException("caller_cancelled"))
        jobE.join()
        assertTrue(jobE.isCancelled)
        assertTrue(mutexE.isLocked)
        mutexE.unlock()
        yield()
        assertEquals(0, writesE)

        // Case F: 持锁 → 未停用未超时未改动 → 释放 => commits cleanly exactly once.
        val mutexF = Mutex(locked = true)
        var writesF = 0
        val resultF = CompletableDeferred<String?>()
        val jobF = launch(start = CoroutineStart.UNDISPATCHED) {
            resultF.complete(
                commitSentinelPatWithLock(
                    editMutex = mutexF,
                    verifyCallerActive = verifyAgainstStore(reservedD, "ev-lock-d"),
                    checkAdmission = { null },
                    commitInTransaction = { writesF++; null },
                ),
            )
        }
        assertFalse(resultF.isCompleted)
        mutexF.unlock()
        jobF.join()
        assertNull(resultF.await())
        assertEquals(1, writesF)
    }

    @Test
    fun uiMessageTransientFieldsRoundTripThroughJsonInstantWhileProtectingSyntheticAndToolOutput() {
        val base = baseConversation(updatedAt = Instant.ofEpochMilli(1_000L))
        val nodeId = Uuid.parse("10000000-aaaa-4000-8000-000000000006")
        val template = UIMessage.assistant("synthetic")
        val t = kotlin.time.Instant.fromEpochMilliseconds(1_000L)

        fun buildMessage(
            stepIndex: Int,
            timing: TaggedReasoningTiming?,
            synthetic: Boolean,
            toolOutput: String,
        ): UIMessage = template.copy(
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "sample-id",
                    toolName = "example",
                    input = "{}",
                    output = listOf(UIMessagePart.Text(toolOutput)),
                    approvalState = ToolApprovalState.Auto,
                ),
                UIMessagePart.Text("done"),
            ),
            providerResponseStartIndex = stepIndex,
            taggedReasoningTiming = timing,
            isSynthetic = synthetic,
        )

        fun wrap(msg: UIMessage): Conversation = base.copy(
            messageNodes = listOf(MessageNode(id = nodeId, messages = listOf(msg), selectIndex = 0)),
        )

        val cases = listOf(
            "tool_control" to true,
            "step_index" to true,
            "timing" to true,
            "both" to true,
            "synthetic_flag" to false,
            "tool_output_changed" to false,
        )
        for ((label, expectedMatch) in cases) {
            val synthetic = label == "synthetic_flag"
            val stepIndex = if (label == "step_index" || label == "both") 1 else 0
            val timing = if (label == "timing" || label == "both") TaggedReasoningTiming(t, t, 1) else null
            val liveMsg = buildMessage(stepIndex, timing, synthetic, "record-A")
            var encoded = JsonInstant.encodeToString(UIMessage.serializer(), liveMsg)
            if (label == "tool_output_changed") {
                encoded = encoded.replace("record-A", "record-B")
            }
            val diskMsg = JsonInstant.decodeFromString(UIMessage.serializer(), encoded)
            val ramConv = wrap(liveMsg)
            val diskConv = wrap(diskMsg)

            assertEquals("hotMatch mismatch for $label", expectedMatch, matchesSentinelPersistedSnapshot(ramConv, diskConv))
            assertEquals("symmetric hotMatch mismatch for $label", expectedMatch, matchesSentinelPersistedSnapshot(diskConv, ramConv))
            assertEquals(
                "fingerprintMatch mismatch for $label",
                expectedMatch,
                sentinelPersistedSnapshotDigest(ramConv) == sentinelPersistedSnapshotDigest(diskConv),
            )
            val txReason = validateSentinelPatTargetMatch(ramConv, diskConv, "pat-tool-test")
            if (expectedMatch) {
                assertNull("Expected transaction allowed for $label", txReason)
            } else {
                assertEquals("Expected concurrent_edit for $label", "pat_target_concurrent_edit", txReason)
            }
        }
    }

    @Test
    fun roomTransactionQueueDisableMasterChangeMidReadDisableAndTimeoutAbortBeforeWrite() = runBlocking {
        var bytes: String? = null
        val store = OrbisSentinelRuleStore(read = { bytes }, write = { bytes = it })
        val binding = OrbisSentinelBinding(assistantId.toString(), conversationId.toString())
        val baseRule = OrbisSentinelRule(
            id = "agreement-tx-rule",
            assistantId = binding.assistantId,
            conversationId = binding.conversationId,
            type = OrbisSentinelType.AGREEMENT,
            prompt = "synthetic tx queue test",
            enabled = true,
            thresholdMs = 600_000L,
            cooldownMs = 0L,
            rearm = OrbisSentinelRearm.AFTER_COOLDOWN,
            createdAtMs = 1L,
        )
        store.create(baseRule)

        val expectedConv = baseConversation(updatedAt = Instant.ofEpochMilli(1_000L))
        val patMsg = UIMessage.assistant("[pat]").copy(
            orbisPat = OrbisPatMetadata(patId = "pat-tx-1", actor = "ai", target = "human", createdAtMs = 1_500L),
        )
        val patNode = MessageNode(messages = listOf(patMsg), selectIndex = 0)

        fun verifyAgainstStore(initial: OrbisSentinelRule, eventId: String): () -> String? = {
            val s = store.refresh()
            val cur = s.rules.firstOrNull { it.id == initial.id }
            when {
                !s.enabled ||
                    cur == null ||
                    !cur.enabled ||
                    cur.pendingBlocked ||
                    cur.pendingEventId != eventId ||
                    cur.updatedAtMs != initial.updatedAtMs ||
                    s.masterGeneration != initial.pendingMasterGeneration ->
                    "proactive_rule_changed_during_judgment"
                else -> null
            }
        }

        // Case G: Edit lock acquired, queued waiting for Room DB transaction -> rule disabled while queued ->
        //         after tx is acquired, in-tx verifyBeforeCommit aborts with 0 loads, 0 DB writes, 0 RAM mirrors.
        val reservedG = checkNotNull(store.reserveFire(baseRule.id, "ev-tx-g", 1_000L)).rule
        val editMutexG = Mutex()
        val txQueueMutexG = Mutex(locked = true)
        val enteredTxQueueG = CompletableDeferred<Unit>()
        var dbLoadsG = 0
        var dbWritesG = 0
        var ramMirrorsG = 0
        val resultG = CompletableDeferred<String?>()
        val jobG = launch(start = CoroutineStart.UNDISPATCHED) {
            resultG.complete(
                commitSentinelPatWithLock(
                    editMutex = editMutexG,
                    verifyCallerActive = verifyAgainstStore(reservedG, "ev-tx-g"),
                    checkAdmission = { null },
                    commitInTransaction = { verifyBeforeWrite ->
                        enteredTxQueueG.complete(Unit)
                        txQueueMutexG.withLock {
                            when (
                                val res = executeSentinelPatTransaction(
                                    expected = expectedConv,
                                    patNode = patNode,
                                    verifyBeforeCommit = verifyBeforeWrite,
                                    loadCurrent = { dbLoadsG++; expectedConv },
                                    writeCandidate = { candidate -> dbWritesG++; candidate },
                                )
                            ) {
                                is SentinelSilentPatCommitResult.Committed -> null
                                is SentinelSilentPatCommitResult.AlreadyPresent -> null
                                is SentinelSilentPatCommitResult.Refused -> res.code
                            }
                        }
                    },
                    onCommitted = { ramMirrorsG++ },
                ),
            )
        }
        enteredTxQueueG.await()
        assertTrue("Edit lock should already be held while queued on DB tx", editMutexG.isLocked)
        assertFalse(resultG.isCompleted)
        store.pause(baseRule.id, binding, 1_050L)
        txQueueMutexG.unlock()
        jobG.join()
        assertEquals("proactive_rule_changed_during_judgment", resultG.await())
        assertEquals(0, dbLoadsG)
        assertEquals(0, dbWritesG)
        assertEquals(0, ramMirrorsG)
        store.abandonPending(baseRule.id, "ev-tx-g", 1_100L, "rule_paused")
        store.resume(baseRule.id, binding, 1_150L)

        // Case H: Queued waiting for Room DB transaction -> master toggled OFF then ON (generation 0 -> 2) ->
        //         in-tx verifyBeforeCommit aborts with 0 DB writes and 0 RAM mirrors.
        val reservedH = checkNotNull(store.reserveFire(baseRule.id, "ev-tx-h", 2_000L)).rule
        val txQueueMutexH = Mutex(locked = true)
        val enteredTxQueueH = CompletableDeferred<Unit>()
        var dbWritesH = 0
        var ramMirrorsH = 0
        val resultH = CompletableDeferred<String?>()
        val jobH = launch(start = CoroutineStart.UNDISPATCHED) {
            resultH.complete(
                commitSentinelPatWithLock(
                    editMutex = Mutex(),
                    verifyCallerActive = verifyAgainstStore(reservedH, "ev-tx-h"),
                    checkAdmission = { null },
                    commitInTransaction = { verifyBeforeWrite ->
                        enteredTxQueueH.complete(Unit)
                        txQueueMutexH.withLock {
                            when (
                                val res = executeSentinelPatTransaction(
                                    expected = expectedConv,
                                    patNode = patNode,
                                    verifyBeforeCommit = verifyBeforeWrite,
                                    loadCurrent = { expectedConv },
                                    writeCandidate = { candidate -> dbWritesH++; candidate },
                                )
                            ) {
                                is SentinelSilentPatCommitResult.Committed -> null
                                is SentinelSilentPatCommitResult.AlreadyPresent -> null
                                is SentinelSilentPatCommitResult.Refused -> res.code
                            }
                        }
                    },
                    onCommitted = { ramMirrorsH++ },
                ),
            )
        }
        enteredTxQueueH.await()
        store.setHumanEnabled(false, 2_050L)
        store.setHumanEnabled(true, 2_060L)
        txQueueMutexH.unlock()
        jobH.join()
        assertEquals("proactive_rule_changed_during_judgment", resultH.await())
        assertEquals(0, dbWritesH)
        assertEquals(0, ramMirrorsH)
        store.abandonPending(baseRule.id, "ev-tx-h", 2_100L, "human_disabled")
        store.rearm(baseRule.id, 2_150L)

        // Case I: Queued waiting for Room DB transaction -> withTimeout fires while tx queue is still blocked ->
        //         cancels IMMEDIATELY (not wrapped in NonCancellable!), 0 DB writes, 0 RAM mirrors.
        val reservedI = checkNotNull(store.reserveFire(baseRule.id, "ev-tx-i", 3_000L)).rule
        val txQueueMutexI = Mutex(locked = true)
        var dbWritesI = 0
        var ramMirrorsI = 0
        val timedOutI = runCatching {
            withTimeout(50L) {
                commitSentinelPatWithLock(
                    editMutex = Mutex(),
                    verifyCallerActive = verifyAgainstStore(reservedI, "ev-tx-i"),
                    checkAdmission = { null },
                    commitInTransaction = { verifyBeforeWrite ->
                        txQueueMutexI.withLock {
                            when (
                                val res = executeSentinelPatTransaction(
                                    expected = expectedConv,
                                    patNode = patNode,
                                    verifyBeforeCommit = verifyBeforeWrite,
                                    loadCurrent = { expectedConv },
                                    writeCandidate = { candidate -> dbWritesI++; candidate },
                                )
                            ) {
                                is SentinelSilentPatCommitResult.Committed -> null
                                is SentinelSilentPatCommitResult.AlreadyPresent -> null
                                is SentinelSilentPatCommitResult.Refused -> res.code
                            }
                        }
                    },
                    onCommitted = { ramMirrorsI++ },
                )
            }
        }.exceptionOrNull()
        assertTrue("Expected TimeoutCancellationException while DB tx queue is still held", timedOutI is TimeoutCancellationException)
        assertTrue("DB tx queue should still be locked when timeout fired", txQueueMutexI.isLocked)
        txQueueMutexI.unlock()
        yield()
        assertEquals(0, dbWritesI)
        assertEquals(0, ramMirrorsI)

        // Case J: Rule disabled mid-transaction during loadCurrent() (after tx entry, before write) ->
        //         post-read verifyBeforeCommit refuses with 0 DB writes and 0 RAM mirrors.
        var dbWritesJ = 0
        var ramMirrorsJ = 0
        val resJ = commitSentinelPatWithLock(
            editMutex = Mutex(),
            verifyCallerActive = verifyAgainstStore(reservedI, "ev-tx-i"),
            checkAdmission = { null },
            commitInTransaction = { verifyBeforeWrite ->
                when (
                    val res = executeSentinelPatTransaction(
                        expected = expectedConv,
                        patNode = patNode,
                        verifyBeforeCommit = verifyBeforeWrite,
                        loadCurrent = {
                            store.pause(baseRule.id, binding, 3_050L)
                            expectedConv
                        },
                        writeCandidate = { candidate -> dbWritesJ++; candidate },
                    )
                ) {
                    is SentinelSilentPatCommitResult.Committed -> null
                    is SentinelSilentPatCommitResult.AlreadyPresent -> null
                    is SentinelSilentPatCommitResult.Refused -> res.code
                }
            },
            onCommitted = { ramMirrorsJ++ },
        )
        assertEquals("proactive_rule_changed_during_judgment", resJ)
        assertEquals(0, dbWritesJ)
        assertEquals(0, ramMirrorsJ)
        store.abandonPending(baseRule.id, "ev-tx-i", 3_100L, "rule_paused")
        store.resume(baseRule.id, binding, 3_150L)

        // Case K: Queued waiting for Room DB transaction -> released with rule still active ->
        //         commits cleanly once and mirrors to RAM once.
        val reservedK = checkNotNull(store.reserveFire(baseRule.id, "ev-tx-k", 4_000L)).rule
        val txQueueMutexK = Mutex(locked = true)
        val enteredTxQueueK = CompletableDeferred<Unit>()
        var dbWritesK = 0
        var ramMirrorsK = 0
        val resultK = CompletableDeferred<String?>()
        val jobK = launch(start = CoroutineStart.UNDISPATCHED) {
            resultK.complete(
                commitSentinelPatWithLock(
                    editMutex = Mutex(),
                    verifyCallerActive = verifyAgainstStore(reservedK, "ev-tx-k"),
                    checkAdmission = { null },
                    commitInTransaction = { verifyBeforeWrite ->
                        enteredTxQueueK.complete(Unit)
                        txQueueMutexK.withLock {
                            when (
                                val res = executeSentinelPatTransaction(
                                    expected = expectedConv,
                                    patNode = patNode,
                                    verifyBeforeCommit = verifyBeforeWrite,
                                    loadCurrent = { expectedConv },
                                    writeCandidate = { candidate -> dbWritesK++; candidate },
                                )
                            ) {
                                is SentinelSilentPatCommitResult.Committed -> null
                                is SentinelSilentPatCommitResult.AlreadyPresent -> null
                                is SentinelSilentPatCommitResult.Refused -> res.code
                            }
                        }
                    },
                    onCommitted = { ramMirrorsK++ },
                ),
            )
        }
        enteredTxQueueK.await()
        txQueueMutexK.unlock()
        jobK.join()
        assertNull(resultK.await())
        assertEquals(1, dbWritesK)
        assertEquals(1, ramMirrorsK)
    }

    @Test
    fun cancelSettlementPreservesLastAcceptedAndAgreementStreakWhileKeepingDev419DiagnosticCompat() {
        var bytes: String? = null
        val store = OrbisSentinelRuleStore(read = { bytes }, write = { bytes = it })
        val binding = OrbisSentinelBinding(assistantId = assistantId.toString(), conversationId = conversationId.toString())

        val agreementRule = store.create(
            OrbisSentinelRule(
                id = "agree-1",
                assistantId = binding.assistantId,
                conversationId = binding.conversationId,
                type = OrbisSentinelType.AGREEMENT,
                name = "晚安约定",
                prompt = "晚安提醒",
                enabled = true,
                thresholdMs = 1_800_000L,
                cooldownMs = 3_600_000L,
                rearm = OrbisSentinelRearm.AFTER_COOLDOWN,
                createdAtMs = 1_000L,
            ),
        )

        // Fire #1 cancelled/skipped (pre-judgment target changed): lastFiredAtMs updates for cooldown,
        // but lastAcceptedAtMs stays null and AGREEMENT policy.consecutiveCount stays 0 (even though pendingOrdinal was reserved as 1).
        val t1 = 1_000L + 1_800_000L + 1_000L
        val res1 = checkNotNull(
            store.evaluateAndReserve(
                id = agreementRule.id,
                eventId = "ev-skip-1",
                facts = OrbisSentinelObservation(nowMs = t1, lastHumanMessageMs = 1_000L, lastConversationActivityMs = 1_000L),
                randomBounded = { 0L },
            ),
        )
        assertEquals(1, res1.rule.policy.pendingOrdinal)
        store.stageEventText(agreementRule.id, "ev-skip-1", "synthetic staged event 1")
        val afterSkip = store.completeFire(
            id = agreementRule.id,
            eventId = "ev-skip-1",
            now = t1 + 1_000L,
            skippedReason = "proactive_target_changed",
            decisionOutcome = OrbisSentinelDecisionOutcome(
                atMs = t1 + 1_000L,
                kind = SentinelDecisionOutcomeKind.TARGET_CHANGED,
                code = "pre_judgment_conversation_missing",
            ),
        )
        assertEquals(t1 + 1_000L, afterSkip.lastFiredAtMs)
        assertNull(afterSkip.lastAcceptedAtMs)
        assertNull(afterSkip.effectiveLastAcceptedAtMs())
        assertEquals(0, afterSkip.policy.consecutiveCount)
        assertNull(afterSkip.policy.pendingOrdinal)
        assertEquals("proactive_target_changed", afterSkip.lastError)
        assertNull(afterSkip.lastDiagnostic)
        assertEquals("pre_judgment_conversation_missing", afterSkip.lastDecisionOutcome?.code)
        assertTrue(afterSkip.enabled)

        // During cooldown after cancelled settlement, evaluateAndReserve is properly gated by lastFiredAtMs.
        assertNull(
            store.evaluateAndReserve(
                id = agreementRule.id,
                eventId = "ev-cooldown-blocked",
                facts = OrbisSentinelObservation(nowMs = t1 + 10_000L, lastHumanMessageMs = 1_000L, lastConversationActivityMs = 1_000L),
                randomBounded = { 0L },
            ),
        )

        // Fire #2 genuinely ACCEPTED after cooldown: both lastFiredAtMs & lastAcceptedAtMs update and consecutiveCount increments to 1.
        val t2 = t1 + 1_000L + 3_600_000L + 1_000L
        val res2 = checkNotNull(
            store.evaluateAndReserve(
                id = agreementRule.id,
                eventId = "ev-ok-2",
                facts = OrbisSentinelObservation(nowMs = t2, lastHumanMessageMs = 1_000L, lastConversationActivityMs = 1_000L),
                randomBounded = { 0L },
            ),
        )
        assertEquals(1, res2.rule.policy.pendingOrdinal)
        store.stageEventText(agreementRule.id, "ev-ok-2", "synthetic staged event 2")
        val afterAccept = store.completeFire(
            id = agreementRule.id,
            eventId = "ev-ok-2",
            now = t2 + 1_000L,
            skippedReason = null,
        )
        assertEquals(t2 + 1_000L, afterAccept.lastFiredAtMs)
        assertEquals(t2 + 1_000L, afterAccept.lastAcceptedAtMs)
        assertEquals(t2 + 1_000L, afterAccept.effectiveLastAcceptedAtMs())
        assertEquals(1, afterAccept.policy.consecutiveCount)

        // Fire #3 post-judgment cancel after cooldown: cooldown anchor advances, lastAcceptedAtMs stays at t2+1000, streak stays 1.
        val t3 = t2 + 1_000L + 3_600_000L + 1_000L
        val res3 = checkNotNull(
            store.evaluateAndReserve(
                id = agreementRule.id,
                eventId = "ev-skip-3",
                facts = OrbisSentinelObservation(nowMs = t3, lastHumanMessageMs = 1_000L, lastConversationActivityMs = 1_000L),
                randomBounded = { 0L },
            ),
        )
        assertEquals(2, res3.rule.policy.pendingOrdinal)
        store.stageEventText(agreementRule.id, "ev-skip-3", "synthetic staged event 3")
        val afterPostCancel = store.completeFire(
            id = agreementRule.id,
            eventId = "ev-skip-3",
            now = t3 + 1_000L,
            skippedReason = "proactive_target_changed",
            decisionOutcome = OrbisSentinelDecisionOutcome(
                atMs = t3 + 1_000L,
                kind = SentinelDecisionOutcomeKind.TARGET_CHANGED,
                code = "post_judgment_context_changed",
            ),
        )
        assertEquals(t3 + 1_000L, afterPostCancel.lastFiredAtMs)
        assertEquals(t2 + 1_000L, afterPostCancel.lastAcceptedAtMs)
        assertEquals(t2 + 1_000L, afterPostCancel.effectiveLastAcceptedAtMs())
        assertEquals(1, afterPostCancel.policy.consecutiveCount)
        assertNull(afterPostCancel.policy.pendingOrdinal)
        assertEquals("post_judgment_context_changed", afterPostCancel.lastDecisionOutcome?.code)

        // Dev419 backward compatibility: sentinelDiagnosticCodes stays strictly 41 codes,
        // while pre_judgment_* / post_judgment_* live only in sentinelDecisionOutcomeCodes.
        assertEquals(41, sentinelDiagnosticCodes.size)
        assertFalse("pre_judgment_conversation_missing" in sentinelDiagnosticCodes)
        assertFalse("post_judgment_context_changed" in sentinelDiagnosticCodes)
        assertTrue("pre_judgment_conversation_missing" in sentinelDecisionOutcomeCodes)
        assertTrue("post_judgment_context_changed" in sentinelDecisionOutcomeCodes)
    }

    @Test
    fun refusableSentinelReasoningOptimizationTransitionDefersCleanlyWithoutConsumingFireOrBypassingRealBlocks() {
        // 1. Idle (no reasoning optimization, no block, no change) -> PROCEED.
        assertEquals(
            RefusableSentinelReasoningAction.PROCEED,
            evaluateRefusableSentinelReasoningTransition(
                reasoningOptimizationRunning = false,
                nonReasoningRestriction = null,
                callerActiveError = null,
                snapshotChanged = false,
                onlyReasoningEdited = false,
                decidedChoice = null,
            ),
        )

        // 2. Pre-judgment while reasoning optimization is running -> DEFER_BEFORE_JUDGMENT (no completeFire).
        assertEquals(
            RefusableSentinelReasoningAction.DEFER_BEFORE_JUDGMENT,
            evaluateRefusableSentinelReasoningTransition(
                reasoningOptimizationRunning = true,
                nonReasoningRestriction = null,
                callerActiveError = null,
                snapshotChanged = false,
                onlyReasoningEdited = false,
                decidedChoice = null,
            ),
        )

        // 3. Post-judgment CONTINUE while reasoning optimization is running (even if a historical thought was polished)
        // -> DELIVER_TO_INBOX_DEFERRED_CONTINUE (queued once in inbox, held by queueOrbisEvent, never re-judged).
        assertEquals(
            RefusableSentinelReasoningAction.DELIVER_TO_INBOX_DEFERRED_CONTINUE,
            evaluateRefusableSentinelReasoningTransition(
                reasoningOptimizationRunning = true,
                nonReasoningRestriction = null,
                callerActiveError = null,
                snapshotChanged = true,
                onlyReasoningEdited = true,
                decidedChoice = HiddenWakeupChoice.CONTINUE,
            ),
        )

        // 4. Post-judgment PAT while reasoning optimization is running -> DEFER_AFTER_JUDGMENT_PAT (no completeFire, no re-judge).
        assertEquals(
            RefusableSentinelReasoningAction.DEFER_AFTER_JUDGMENT_PAT,
            evaluateRefusableSentinelReasoningTransition(
                reasoningOptimizationRunning = true,
                nonReasoningRestriction = null,
                callerActiveError = null,
                snapshotChanged = true,
                onlyReasoningEdited = true,
                decidedChoice = HiddenWakeupChoice.PAT,
            ),
        )

        // 5. Post-judgment NO_ACTION while reasoning optimization is running -> FINALIZE_NO_ACTION.
        assertEquals(
            RefusableSentinelReasoningAction.FINALIZE_NO_ACTION,
            evaluateRefusableSentinelReasoningTransition(
                reasoningOptimizationRunning = true,
                nonReasoningRestriction = null,
                callerActiveError = null,
                snapshotChanged = false,
                onlyReasoningEdited = false,
                decidedChoice = HiddenWakeupChoice.NO_ACTION,
            ),
        )

        // 6. Full optimization start->finish spanning hidden judgment (optimization already ended,
        //    commit sequence advanced, ONLY historical reasoning changed) -> PROCEED for CONTINUE and PAT!
        assertEquals(
            RefusableSentinelReasoningAction.PROCEED,
            evaluateRefusableSentinelReasoningTransition(
                reasoningOptimizationRunning = false,
                nonReasoningRestriction = null,
                callerActiveError = null,
                snapshotChanged = true,
                onlyReasoningEdited = true,
                decidedChoice = HiddenWakeupChoice.CONTINUE,
                reasoningOptimizationOccurred = true,
            ),
        )
        assertEquals(
            RefusableSentinelReasoningAction.PROCEED,
            evaluateRefusableSentinelReasoningTransition(
                reasoningOptimizationRunning = false,
                nonReasoningRestriction = null,
                callerActiveError = null,
                snapshotChanged = true,
                onlyReasoningEdited = true,
                decidedChoice = HiddenWakeupChoice.PAT,
                reasoningOptimizationOccurred = true,
            ),
        )
        // Unexplained edit (reasoningOptimizationOccurred = false) STILL fails closed!
        assertEquals(
            RefusableSentinelReasoningAction.BLOCK_REAL_PROTECTION,
            evaluateRefusableSentinelReasoningTransition(
                reasoningOptimizationRunning = false,
                nonReasoningRestriction = null,
                callerActiveError = null,
                snapshotChanged = true,
                onlyReasoningEdited = true,
                decidedChoice = HiddenWakeupChoice.CONTINUE,
                reasoningOptimizationOccurred = false,
            ),
        )

        // 7. Real protection blocks, caller/rule invalidations, and non-reasoning context edits ALWAYS fail closed.
        assertEquals(
            RefusableSentinelReasoningAction.BLOCK_REAL_PROTECTION,
            evaluateRefusableSentinelReasoningTransition(
                reasoningOptimizationRunning = true,
                nonReasoningRestriction = "decision_mixed_queue_pause_protected",
                callerActiveError = null,
                snapshotChanged = false,
                onlyReasoningEdited = false,
                decidedChoice = HiddenWakeupChoice.CONTINUE,
            ),
        )
        assertEquals(
            RefusableSentinelReasoningAction.BLOCK_REAL_PROTECTION,
            evaluateRefusableSentinelReasoningTransition(
                reasoningOptimizationRunning = true,
                nonReasoningRestriction = null,
                callerActiveError = "proactive_rule_changed_during_judgment",
                snapshotChanged = false,
                onlyReasoningEdited = false,
                decidedChoice = HiddenWakeupChoice.PAT,
            ),
        )
        assertEquals(
            RefusableSentinelReasoningAction.BLOCK_REAL_PROTECTION,
            evaluateRefusableSentinelReasoningTransition(
                reasoningOptimizationRunning = true,
                nonReasoningRestriction = null,
                callerActiveError = null,
                snapshotChanged = true,
                onlyReasoningEdited = false, // e.g., human sent a new message during judgment!
                decidedChoice = HiddenWakeupChoice.CONTINUE,
            ),
        )

        // 7. sentinelReasoningInvariantDigest stays invariant across historical reasoning polish + updateAt bump,
        //    yet changes immediately when human sends a message or prompt changes.
        val assistantMsg = UIMessage(
            role = me.rerere.ai.core.MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("原始机器思考"),
                UIMessagePart.Text("正文"),
            ),
            finishedAt = kotlinx.datetime.LocalDateTime(2026, 12, 24, 10, 0, 0),
        )
        val convBefore = baseConversation().copy(
            messageNodes = listOf(
                UIMessage.user("晚安").toMessageNode(),
                assistantMsg.toMessageNode(),
            ),
        )
        val polishedAssistant = me.rerere.rikkahub.data.ai.reasoning.applyShadowPolishEditsToMessage(
            message = assistantMsg,
            edits = listOf(
                me.rerere.rikkahub.data.ai.reasoning.ParsedPolishEdit(assistantMsg.id, 0, "润色后的自然心声")
            ),
            editorModelId = "deepseek-v4",
        )
        val convOnlyReasoningPolished = convBefore.copy(
            updateAt = Instant.ofEpochMilli(9_999L),
            messageNodes = listOf(
                convBefore.messageNodes[0],
                convBefore.messageNodes[1].copy(messages = listOf(polishedAssistant)),
            ),
        )
        assertNotEquals(
            sentinelPersistedSnapshotDigest(convBefore),
            sentinelPersistedSnapshotDigest(convOnlyReasoningPolished),
        )
        assertEquals(
            sentinelReasoningInvariantDigest(convBefore),
            sentinelReasoningInvariantDigest(convOnlyReasoningPolished),
        )
        val convWithNewHumanMsg = convOnlyReasoningPolished.copy(
            messageNodes = convOnlyReasoningPolished.messageNodes + UIMessage.user("我回来啦").toMessageNode(),
        )
        assertNotEquals(
            sentinelReasoningInvariantDigest(convBefore),
            sentinelReasoningInvariantDigest(convWithNewHumanMsg),
        )
    }

    @Test
    fun round3PatStep2ReconcilesAfterCompletedReasoningOptimizationOnHotAndColdPaths() = runBlocking {
        val assistantMsg = UIMessage(
            role = me.rerere.ai.core.MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("原始历史思考"),
                UIMessagePart.Text("正文不变"),
            ),
            finishedAt = kotlinx.datetime.LocalDateTime(2026, 12, 24, 11, 0, 0),
        )
        val expectedBefore = baseConversation(updatedAt = Instant.ofEpochMilli(1_000L)).copy(
            messageNodes = listOf(
                UIMessage.user("在吗").toMessageNode(),
                assistantMsg.toMessageNode(),
            ),
        )
        val polishedAssistant = me.rerere.rikkahub.data.ai.reasoning.applyShadowPolishEditsToMessage(
            message = assistantMsg,
            edits = listOf(
                me.rerere.rikkahub.data.ai.reasoning.ParsedPolishEdit(assistantMsg.id, 0, "润色后自然心声"),
            ),
            editorModelId = "deepseek-v4",
        )
        val polishedConv = expectedBefore.copy(
            updateAt = Instant.ofEpochMilli(2_000L),
            messageNodes = listOf(
                expectedBefore.messageNodes[0],
                expectedBefore.messageNodes[1].copy(messages = listOf(polishedAssistant)),
            ),
        )
        val humanEditedConv = polishedConv.copy(
            messageNodes = polishedConv.messageNodes + UIMessage.user("我发了新消息").toMessageNode(),
        )
        val patNode = MessageNode(
            messages = listOf(
                UIMessage(
                    role = me.rerere.ai.core.MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text("[拍一拍]")),
                    orbisPat = me.rerere.ai.ui.OrbisPatMetadata(
                        patId = "pat-round3-1",
                        actor = "ai",
                        target = "human",
                        createdAtMs = 3_000L,
                        silent = true,
                    ),
                ),
            ),
            selectIndex = 0,
        )

        // Case 1: Hot path — Step 2 crosses a COMPLETED reasoning optimization (commitSeq 0 -> 1, !running).
        var hotDb = polishedConv
        var hotMirroredAgainst: Conversation? = null
        val hotRefusal = me.rerere.rikkahub.service.reconcileAndCommitSentinelPat(
            expected = expectedBefore,
            assistantId = assistantId,
            reasoningCommitBaseline = 0L,
            editMutex = Mutex(),
            verifyCallerActive = { null },
            checkSessionLiveness = { null },
            isReasoningOptimizationRunning = { false },
            readReasoningCommitSequence = { 1L },
            checkNonReasoningRestriction = { snap ->
                if (snap != null && !me.rerere.rikkahub.data.repository.matchesSentinelPersistedSnapshot(snap, polishedConv)) {
                    "decision_target_invalid"
                } else null
            },
            readLiveConversation = { polishedConv },
            readPersistedConversation = { hotDb },
            commitOnce = { target, verify ->
                executeSentinelPatTransaction(
                    expected = target,
                    patNode = patNode,
                    verifyBeforeCommit = verify,
                    loadCurrent = { hotDb },
                    writeCandidate = { hotDb = it; it },
                )
            },
            onCommitted = { hotMirroredAgainst = it },
        )
        assertNull("Hot path PAT after completed reasoning polish must succeed, got $hotRefusal", hotRefusal)
        assertEquals(polishedConv, hotMirroredAgainst)
        assertEquals(3, hotDb.messageNodes.size)

        // Case 2: Cold path (no live session) — first transaction hits pat_target_concurrent_edit, reconciles against fresh polished DB row!
        var coldDb = polishedConv
        var coldAttempts = 0
        val coldRefusal = me.rerere.rikkahub.service.reconcileAndCommitSentinelPat(
            expected = expectedBefore,
            assistantId = assistantId,
            reasoningCommitBaseline = 0L,
            editMutex = null,
            verifyCallerActive = { null },
            checkSessionLiveness = { null },
            isReasoningOptimizationRunning = { false },
            readReasoningCommitSequence = { 1L },
            checkNonReasoningRestriction = { null },
            readLiveConversation = { null },
            readPersistedConversation = { coldDb },
            commitOnce = { target, verify ->
                coldAttempts++
                executeSentinelPatTransaction(
                    expected = target,
                    patNode = patNode,
                    verifyBeforeCommit = verify,
                    loadCurrent = { coldDb },
                    writeCandidate = { coldDb = it; it },
                )
            },
        )
        assertNull("Cold path PAT after completed reasoning polish must reconcile and commit, got $coldRefusal", coldRefusal)
        assertEquals(2, coldAttempts)
        assertEquals(3, coldDb.messageNodes.size)

        // Case 3: Optimization STILL running -> returns decision_reasoning_optimization_busy (0 writes) so PAT choice stays cached.
        var busyDb = polishedConv
        val busyRefusal = me.rerere.rikkahub.service.reconcileAndCommitSentinelPat(
            expected = expectedBefore,
            assistantId = assistantId,
            reasoningCommitBaseline = 0L,
            editMutex = Mutex(),
            verifyCallerActive = { null },
            checkSessionLiveness = { null },
            isReasoningOptimizationRunning = { true },
            readReasoningCommitSequence = { 1L },
            checkNonReasoningRestriction = { snap ->
                if (snap != null && !me.rerere.rikkahub.data.repository.matchesSentinelPersistedSnapshot(snap, polishedConv)) {
                    "decision_target_invalid"
                } else null
            },
            readLiveConversation = { polishedConv },
            readPersistedConversation = { busyDb },
            commitOnce = { _, _ -> error("must_not_commit_while_running") },
        )
        assertEquals("decision_reasoning_optimization_busy", busyRefusal)
        assertEquals(2, busyDb.messageNodes.size)

        // Case 4: Real human message added (non-reasoning changed) even with optimization commit -> FAIL CLOSED!
        var humanChangedDb = humanEditedConv
        val humanChangedRefusal = me.rerere.rikkahub.service.reconcileAndCommitSentinelPat(
            expected = expectedBefore,
            assistantId = assistantId,
            reasoningCommitBaseline = 0L,
            editMutex = null,
            verifyCallerActive = { null },
            checkSessionLiveness = { null },
            isReasoningOptimizationRunning = { false },
            readReasoningCommitSequence = { 1L },
            checkNonReasoningRestriction = { null },
            readLiveConversation = { null },
            readPersistedConversation = { humanChangedDb },
            commitOnce = { target, verify ->
                executeSentinelPatTransaction(
                    expected = target,
                    patNode = patNode,
                    verifyBeforeCommit = verify,
                    loadCurrent = { humanChangedDb },
                    writeCandidate = { humanChangedDb = it; it },
                )
            },
        )
        assertEquals("pat_target_concurrent_edit", humanChangedRefusal)
        assertEquals(3, humanChangedDb.messageNodes.size) // unchanged (no PAT appended)

        // Case 5: Manual reasoning edit WITHOUT any reasoning optimization commit (commitSeq == baseline) -> FAIL CLOSED!
        var manualDb = polishedConv
        val manualRefusal = me.rerere.rikkahub.service.reconcileAndCommitSentinelPat(
            expected = expectedBefore,
            assistantId = assistantId,
            reasoningCommitBaseline = 0L,
            editMutex = null,
            verifyCallerActive = { null },
            checkSessionLiveness = { null },
            isReasoningOptimizationRunning = { false },
            readReasoningCommitSequence = { 0L },
            checkNonReasoningRestriction = { null },
            readLiveConversation = { null },
            readPersistedConversation = { manualDb },
            commitOnce = { target, verify ->
                executeSentinelPatTransaction(
                    expected = target,
                    patNode = patNode,
                    verifyBeforeCommit = verify,
                    loadCurrent = { manualDb },
                    writeCandidate = { manualDb = it; it },
                )
            },
        )
        assertEquals("pat_target_concurrent_edit", manualRefusal)
        assertEquals(2, manualDb.messageNodes.size)

        // Case 6: Real protection active alongside optimization -> FAIL CLOSED with protection code!
        val protectedRefusal = me.rerere.rikkahub.service.reconcileAndCommitSentinelPat(
            expected = expectedBefore,
            assistantId = assistantId,
            reasoningCommitBaseline = 0L,
            editMutex = Mutex(),
            verifyCallerActive = { null },
            checkSessionLiveness = { null },
            isReasoningOptimizationRunning = { false },
            readReasoningCommitSequence = { 1L },
            checkNonReasoningRestriction = { snap ->
                if (snap == null) "decision_queue_paused" else "decision_target_invalid"
            },
            readLiveConversation = { polishedConv },
            readPersistedConversation = { polishedConv },
            commitOnce = { _, _ -> error("must_not_commit_under_real_protection") },
        )
        assertEquals("decision_queue_paused", protectedRefusal)
    }

    @Test
    fun round4BodyDriveTransactionalPatRefusesDeletedOrReassignedAndNeverInserts() = runBlocking {
        val base = baseConversation(updatedAt = Instant.ofEpochMilli(1_000L)).copy(
            messageNodes = listOf(UIMessage.user("晚安").toMessageNode()),
        )
        val patNode = MessageNode(
            messages = listOf(
                UIMessage(
                    role = me.rerere.ai.core.MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text("[拍一拍]")),
                    orbisPat = me.rerere.ai.ui.OrbisPatMetadata(
                        patId = "pat-body-r4",
                        actor = "ai",
                        target = "human",
                        createdAtMs = 2_000L,
                        silent = true,
                    ),
                ),
            ),
            selectIndex = 0,
        )

        // 1. Cold path: chat deleted before commit -> refuses with pat_target_deleted, 0 writes, 0 inserts, 0 patStore records!
        var coldDb: Conversation? = null
        var writes = 0
        val patStoreDir = java.nio.file.Files.createTempDirectory("orbis-body-pat-r4").toFile()
        try {
            val patStore = me.rerere.rikkahub.data.orbis.pat.OrbisPatStore(
                read = {
                    val f = java.io.File(patStoreDir, "pat.json")
                    if (f.exists()) f.readText() else null
                },
                write = { java.io.File(patStoreDir, "pat.json").writeText(it) },
            )
            var refusedCode: String? = null
            var executedReceipt: me.rerere.rikkahub.data.ai.tools.ExecutedPatReceipt? = null
            val toolDeleted = me.rerere.rikkahub.data.ai.tools.createOrbisPatTool(
                store = patStore,
                assistantId = assistantId.toString(),
                assistantName = "测试助手",
                conversationId = base.id.toString(),
                humanSuffix = { "" },
                humanWakeupMode = { OrbisWakeupRefusalMode.CAN_REFUSE },
                appendSilentPat = { error("strict_path_only") },
                patOnlyMode = true,
                onPatExecuted = { executedReceipt = it },
                commitSilentPat = { _ ->
                    me.rerere.rikkahub.service.reconcileAndCommitSentinelPat(
                        expected = base,
                        assistantId = assistantId,
                        reasoningCommitBaseline = 0L,
                        editMutex = null,
                        verifyCallerActive = { null },
                        checkSessionLiveness = { null },
                        isReasoningOptimizationRunning = { false },
                        readReasoningCommitSequence = { 0L },
                        checkNonReasoningRestriction = { null },
                        readLiveConversation = { null },
                        readPersistedConversation = { coldDb },
                        commitOnce = { target, verify ->
                            executeSentinelPatTransaction(
                                expected = target,
                                patNode = patNode,
                                verifyBeforeCommit = verify,
                                loadCurrent = { coldDb },
                                writeCandidate = { writes++; coldDb = it; it },
                            )
                        },
                    )
                },
                onPatRefused = { refusedCode = it },
            )
            val deletedOut = toolDeleted.execute(kotlinx.serialization.json.buildJsonObject {
                put("action", kotlinx.serialization.json.JsonPrimitive("pat"))
                put("target", kotlinx.serialization.json.JsonPrimitive("human"))
            }).filterIsInstance<UIMessagePart.Text>().single().text
            assertEquals("pat_target_deleted", refusedCode)
            assertNull(executedReceipt)
            assertEquals(0, writes)
            assertTrue(deletedOut.contains("\"ok\":false"))
            assertTrue("Deleted chat must record 0 PAT history entries", patStore.recentAiPats(assistantId.toString(), base.id.toString(), 5).isEmpty())

            // 2. Hot path: RAM session still existed, but DB row was deleted -> MUST refuse pat_target_deleted (NEVER insert!).
            var hotDeletedRefusal: String? = null
            val hotOut = me.rerere.rikkahub.data.ai.tools.createOrbisPatTool(
                store = patStore,
                assistantId = assistantId.toString(),
                assistantName = "测试助手",
                conversationId = base.id.toString(),
                humanSuffix = { "" },
                humanWakeupMode = { OrbisWakeupRefusalMode.CAN_REFUSE },
                appendSilentPat = { error("strict_path_only") },
                patOnlyMode = true,
                onPatExecuted = { executedReceipt = it },
                commitSilentPat = { _ ->
                    me.rerere.rikkahub.service.reconcileAndCommitSentinelPat(
                        expected = base,
                        assistantId = assistantId,
                        reasoningCommitBaseline = 0L,
                        editMutex = Mutex(),
                        verifyCallerActive = { null },
                        checkSessionLiveness = { null },
                        isReasoningOptimizationRunning = { false },
                        readReasoningCommitSequence = { 0L },
                        checkNonReasoningRestriction = { null },
                        readLiveConversation = { base },
                        readPersistedConversation = { null },
                        commitOnce = { target, verify ->
                            executeSentinelPatTransaction(
                                expected = target,
                                patNode = patNode,
                                verifyBeforeCommit = verify,
                                loadCurrent = { null },
                                writeCandidate = { writes++; it },
                            )
                        },
                    )
                },
                onPatRefused = { hotDeletedRefusal = it },
            ).execute(kotlinx.serialization.json.buildJsonObject {
                put("action", kotlinx.serialization.json.JsonPrimitive("pat"))
                put("target", kotlinx.serialization.json.JsonPrimitive("human"))
            }).filterIsInstance<UIMessagePart.Text>().single().text
            assertEquals("pat_target_deleted", hotDeletedRefusal)
            assertNull(executedReceipt)
            assertEquals(0, writes)
            assertTrue(hotOut.contains("\"ok\":false"))

            // 3. Reassigned owner -> refuses pat_target_owner_changed, 0 writes, 0 PAT history!
            val reassignedDb = base.copy(assistantId = Uuid.random())
            var ownerRefusal: String? = null
            me.rerere.rikkahub.data.ai.tools.createOrbisPatTool(
                store = patStore,
                assistantId = assistantId.toString(),
                assistantName = "测试助手",
                conversationId = base.id.toString(),
                humanSuffix = { "" },
                humanWakeupMode = { OrbisWakeupRefusalMode.CAN_REFUSE },
                appendSilentPat = { error("strict_path_only") },
                patOnlyMode = true,
                onPatExecuted = { executedReceipt = it },
                commitSilentPat = { _ ->
                    me.rerere.rikkahub.service.reconcileAndCommitSentinelPat(
                        expected = base,
                        assistantId = assistantId,
                        reasoningCommitBaseline = 0L,
                        editMutex = null,
                        verifyCallerActive = { null },
                        checkSessionLiveness = { null },
                        isReasoningOptimizationRunning = { false },
                        readReasoningCommitSequence = { 0L },
                        checkNonReasoningRestriction = { null },
                        readLiveConversation = { null },
                        readPersistedConversation = { reassignedDb },
                        commitOnce = { target, verify ->
                            executeSentinelPatTransaction(
                                expected = target,
                                patNode = patNode,
                                verifyBeforeCommit = verify,
                                loadCurrent = { reassignedDb },
                                writeCandidate = { writes++; it },
                            )
                        },
                    )
                },
                onPatRefused = { ownerRefusal = it },
            ).execute(kotlinx.serialization.json.buildJsonObject {
                put("action", kotlinx.serialization.json.JsonPrimitive("pat"))
                put("target", kotlinx.serialization.json.JsonPrimitive("human"))
            })
            assertEquals("pat_target_owner_changed", ownerRefusal)
            assertNull(executedReceipt)
            assertEquals(0, writes)
            assertTrue(patStore.recentAiPats(assistantId.toString(), base.id.toString(), 5).isEmpty())

            // 4. Intact target -> commits ONCE and records 1 PAT receipt!
            var okDb = base
            val okOut = me.rerere.rikkahub.data.ai.tools.createOrbisPatTool(
                store = patStore,
                assistantId = assistantId.toString(),
                assistantName = "测试助手",
                conversationId = base.id.toString(),
                humanSuffix = { "" },
                humanWakeupMode = { OrbisWakeupRefusalMode.CAN_REFUSE },
                appendSilentPat = { error("strict_path_only") },
                patOnlyMode = true,
                onPatExecuted = { executedReceipt = it },
                commitSilentPat = { _ ->
                    me.rerere.rikkahub.service.reconcileAndCommitSentinelPat(
                        expected = base,
                        assistantId = assistantId,
                        reasoningCommitBaseline = 0L,
                        editMutex = Mutex(),
                        verifyCallerActive = { null },
                        checkSessionLiveness = { null },
                        isReasoningOptimizationRunning = { false },
                        readReasoningCommitSequence = { 0L },
                        checkNonReasoningRestriction = { null },
                        readLiveConversation = { okDb },
                        readPersistedConversation = { okDb },
                        commitOnce = { target, verify ->
                            executeSentinelPatTransaction(
                                expected = target,
                                patNode = patNode,
                                verifyBeforeCommit = verify,
                                loadCurrent = { okDb },
                                writeCandidate = { writes++; okDb = it; it },
                            )
                        },
                    )
                },
            ).execute(kotlinx.serialization.json.buildJsonObject {
                put("action", kotlinx.serialization.json.JsonPrimitive("pat"))
                put("target", kotlinx.serialization.json.JsonPrimitive("human"))
            }).filterIsInstance<UIMessagePart.Text>().single().text
            assertTrue(okOut.contains("\"ok\":true"))
            assertNotNull(executedReceipt)
            assertEquals(1, writes)
            assertEquals(1, patStore.recentAiPats(assistantId.toString(), base.id.toString(), 5).size)
        } finally {
            patStoreDir.deleteRecursively()
        }
    }

    @Test
    fun round6AtomicLiveInvariantBlocksFourthStepNewHumanMessageAndAllowsReasoningOnlyBurst() {
        val assistantMsg = UIMessage(
            role = me.rerere.ai.core.MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("初始思考"), UIMessagePart.Text("正文")),
            finishedAt = kotlinx.datetime.LocalDateTime(2026, 12, 24, 15, 0, 0),
        )
        val initialConv = baseConversation(updatedAt = Instant.ofEpochMilli(1_000L)).copy(
            messageNodes = listOf(
                UIMessage.user("晚安").toMessageNode(),
                assistantMsg.toMessageNode(),
            ),
        )
        val expectedDigest = sentinelReasoningInvariantDigest(initialConv)

        // Simulate 4 consecutive reasoning-only commits: invariant digest remains strictly equal!
        var burstConv = initialConv
        repeat(4) { step ->
            val prevMsg = burstConv.messageNodes[1].currentMessage
            val nextMsg = me.rerere.rikkahub.data.ai.reasoning.applyShadowPolishEditsToMessage(
                message = prevMsg,
                edits = listOf(me.rerere.rikkahub.data.ai.reasoning.ParsedPolishEdit(prevMsg.id, 0, "第${step + 1}次润色思考")),
                editorModelId = "deepseek-v4",
            )
            burstConv = burstConv.copy(
                updateAt = Instant.ofEpochMilli(2_000L + step * 100L),
                messageNodes = listOf(
                    burstConv.messageNodes[0],
                    burstConv.messageNodes[1].copy(messages = listOf(nextMsg)),
                ),
            )
        }
        assertEquals(expectedDigest, sentinelReasoningInvariantDigest(burstConv))
        // Pure reasoning-only 4th commit (atomic lock confirms invariant + no real protection) -> PAT defers, CONTINUE delivers!
        assertEquals(
            RefusableSentinelReasoningAction.DEFER_AFTER_JUDGMENT_PAT,
            evaluateRefusableSentinelReasoningTransition(
                reasoningOptimizationRunning = true,
                nonReasoningRestriction = null,
                callerActiveError = null,
                snapshotChanged = true,
                onlyReasoningEdited = true,
                decidedChoice = HiddenWakeupChoice.PAT,
                reasoningOptimizationOccurred = true,
            ),
        )
        assertEquals(
            RefusableSentinelReasoningAction.DELIVER_TO_INBOX_DEFERRED_CONTINUE,
            evaluateRefusableSentinelReasoningTransition(
                reasoningOptimizationRunning = true,
                nonReasoningRestriction = null,
                callerActiveError = null,
                snapshotChanged = true,
                onlyReasoningEdited = true,
                decidedChoice = HiddenWakeupChoice.CONTINUE,
                reasoningOptimizationOccurred = true,
            ),
        )

        // 4th commit ALSO appends a new human message -> atomic live invariant digest mismatches -> BLOCK_REAL_PROTECTION for BOTH!
        val fourthWithHuman = burstConv.copy(
            messageNodes = burstConv.messageNodes + UIMessage.user("我发了新消息").toMessageNode(),
        )
        assertNotEquals(expectedDigest, sentinelReasoningInvariantDigest(fourthWithHuman))
        val atomicRestriction = if (sentinelReasoningInvariantDigest(fourthWithHuman) == expectedDigest) null else "decision_target_invalid"
        assertEquals("decision_target_invalid", atomicRestriction)
        for (choice in listOf(HiddenWakeupChoice.PAT, HiddenWakeupChoice.CONTINUE)) {
            assertEquals(
                RefusableSentinelReasoningAction.BLOCK_REAL_PROTECTION,
                evaluateRefusableSentinelReasoningTransition(
                    reasoningOptimizationRunning = false,
                    nonReasoningRestriction = atomicRestriction,
                    callerActiveError = null,
                    snapshotChanged = true,
                    onlyReasoningEdited = atomicRestriction == null,
                    decidedChoice = choice,
                    reasoningOptimizationOccurred = true,
                ),
            )
        }
    }
}

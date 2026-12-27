package me.rerere.rikkahub.data.orbis.body

import android.content.Context
import me.rerere.ai.ui.HostUserAddress
import android.util.AtomicFile
import kotlinx.coroutines.*
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.*
import me.rerere.rikkahub.data.orbis.sentinel.*
import me.rerere.rikkahub.service.ChatService
import org.koin.core.context.GlobalContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/** Private local scheduler. No rules/values/prompts are sent to the human sentinel UI. */
class BodyDriveHost private constructor(private val context: Context) {
    private val history = BodyDriveDecisionHistory.open(context)
    private val file = AtomicFile(File(context.noBackupFilesDir, "orbis-body-drives-v1.json"))
    val store = BodyDriveStore(
        read = { if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) file.openRead().use { it.readBytes().toString(Charsets.UTF_8) } else null },
        write = { text ->
            val out = file.startWrite()
            try { out.write(text.toByteArray(Charsets.UTF_8)); file.finishWrite(out) }
            catch (error: Throwable) { file.failWrite(out); throw error }
        },
    ).also { store ->
        store.recover()
        // Carry only still-verifiable terminal receipts across this upgrade. Unknown work is
        // never turned into a remembered choice, and deleted/overwritten receipts are not invented.
        store.snapshot().rules.filter { it.eventId != null && it.lastFiredAt != null &&
            it.outcome in setOf("quiet", "pat", "continue", "accepted") }
            .groupBy { Triple(it.assistantId, it.conversationId, it.eventId) }.values.forEach { claims ->
                if (claims.map { it.outcome }.distinct().size == 1) runCatching {
                    val dec = when (claims.first().outcome) {
                        "quiet" -> "NO_ACTION"
                        "pat" -> "PAT"
                        else -> "CONTINUE"
                    }
                    history.record(decisionMemory(claims, dec, legacy = true))
                }
            }
    }
    private fun decisionMemory(claims: List<BodyDriveRule>, decision: String, legacy: Boolean = false): BodyDriveDecisionMemory {
        val first = claims.first()
        val at = checkNotNull(first.lastFiredAt)
        return BodyDriveDecisionMemory(checkNotNull(first.eventId), first.assistantId, first.conversationId,
            at, decision, claims.map { BodyDriveReminder(it.id, it.prompt) },
            decidedAt = if (legacy) null else System.currentTimeMillis().takeIf { it >= at },
            origin = if (legacy) "existing_receipt" else "live")
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val deciding = ConcurrentHashMap.newKeySet<String>()
    private data class Permit(val rules: List<BodyDriveRule>, val prompt: String, val bodyVersion: Int, val generation: Long) {
        val first get() = rules.first()
        val actionPrompt get() = bodyDriveActionPrompt(prompt)
    }
    // Process-local evidence deliberately expires on restart. An old delivery cannot be replayed.
    private val permits = ConcurrentHashMap<String, Permit>()
    private val runner = ProactiveDecisionRunner(context)
    private fun body(rule: BodyDriveRule): BodyState? {
        val settings = GlobalContext.get().get<SettingsStore>().settingsFlow.value
        if (settings.init || settings.assistants.none { it.id.toString() == rule.assistantId && it.orbisBodyEnabled }) return null
        return OrbisBody.open(context, rule.assistantId).viewSnapshot().takeIf { it.running }
    }
    fun hasActiveRules(): Boolean = store.snapshot().rules.any { it.enabled && body(it) != null }

    /** Aggregate count only — never exposes private drive prompts, dimensions, or thresholds to human UI. */
    fun countEnabledDrivesOutsideConversation(owner: String, conversationId: String): Int =
        store.listOwned(owner).count { it.enabled && it.conversationId != conversationId }

    /** Opaque rule IDs for exact human-confirmed migration (never exposes prompts/dimensions/thresholds). */
    fun listEnabledDriveIdsOutsideConversation(owner: String, conversationId: String): Set<String> =
        store.listOwned(owner).filter { it.enabled && it.conversationId != conversationId }.map { it.id }.toSet()

    /** Human-confirmed migration of enabled drives from stale windows into [targetConversationId]. */
    fun migrateDrivesToConversation(
        owner: String,
        targetConversationId: String,
        ruleIds: Set<String>? = null,
    ): Int {
        val moved = store.rebindConversation(
            owner = owner,
            targetConversationId = targetConversationId,
            enabledOnly = true,
            ruleIds = ruleIds,
        )
        if (moved > 0) {
            permits.entries.removeAll { it.value.first.assistantId == owner }
        }
        return moved
    }
    private fun valid(p: Permit): Boolean {
        val master = OrbisSentinels.open(context).rules.refresh()
        return master.enabled && master.masterGeneration == p.generation && p.rules.all { claim ->
            val r = store.get(claim.id)
            r != null && r.enabled && r.revision == claim.revision && r.eventId == claim.eventId &&
                r.outcome in setOf("checking", "continue", "accepted")
        } && body(p.first)?.versions?.lastOrNull()?.version == p.bodyVersion
    }
    fun accepts(input: OrbisIncomingEvent, binding: OrbisEventBinding): Boolean {
        val p = permits[input.event_id] ?: return false
        return valid(p) && p.rules.all { store.get(it.id)?.outcome in setOf("continue", "accepted") } &&
            input.source == "body_drive.${p.first.id}" && input.text == p.actionPrompt && input.wake &&
            input.occurred_at == p.first.lastFiredAt && binding.assistantId == p.first.assistantId &&
            binding.conversationId == p.first.conversationId && input.localImage == null && input.workshopImages.isEmpty()
    }
    fun accepts(event: OrbisInboxEvent): Boolean = accepts(OrbisIncomingEvent(event.eventId, event.source,
        event.text, event.wake, event.occurredAt, event.localImage, event.workshopImages),
        OrbisEventBinding(event.assistantId, event.conversationId))

    fun tick(owner: OrbisSentinels, chat: ChatService) {
        permits.entries.removeAll { !valid(it.value) }
        val master = owner.rules.refresh()
        if (!master.enabled) return
        val deviceTimeline = OrbisBodyDeviceObserver.get(context).snapshot()
        val windows = store.snapshot().rules.filter { it.enabled }.groupBy { it.assistantId to it.conversationId }
        for (rules in windows.values) {
            val rule = rules.first()
            val state = body(rule) ?: continue
            val version = state.versions.lastOrNull() ?: continue
            val values = BodyRules.values(state.snapshot, rule.conversationId, version.definition)
            val now = System.currentTimeMillis()
            // Rearm below threshold even while busy; spent/cooling rules never occupy a window.
            rules.forEach { r -> values[r.dimension]?.let { if (!r.matches(it)) store.reserve(r.id, it, now) } }
            val due = rules.filter { r -> values[r.dimension]?.let { r.isDue(it, now, deviceTimeline) } == true }
            if (due.isEmpty()) continue
            if (!deciding.add(rule.conversationId)) continue
            scope.launch {
                var claims = emptyList<BodyDriveRule>()
                try {
                    var adapter = OrbisSentinelRule(id = rule.id, assistantId = rule.assistantId,
                        conversationId = rule.conversationId, type = OrbisSentinelType.INTERVAL, prompt = rule.prompt)
                    val convUuid = Uuid.parse(rule.conversationId)
                    val asstUuid = Uuid.parse(rule.assistantId)
                    // Sample reasoning commit sequence BEFORE reading conversation so any reasoning
                    // commit racing with the initial snapshot read is deterministically observed.
                    var reasoningCommitBefore = chat.reasoningOptimizationCommitSequence(convUuid)
                    var conversation: me.rerere.rikkahub.data.model.Conversation? = null
                    var preAttempt = 0
                    while (preAttempt < 3) {
                        preAttempt++
                        reasoningCommitBefore = chat.reasoningOptimizationCommitSequence(convUuid)
                        val candidate = chat.bodyDriveDecisionConversation(convUuid, asstUuid) ?: return@launch
                        if (chat.mayRunBodyDriveDecision(candidate.id, candidate.assistantId, candidate)) {
                            conversation = candidate
                            break
                        }
                        if (chat.isReasoningOptimizationRunning(convUuid) ||
                            chat.reasoningOptimizationCommitSequence(convUuid) == reasoningCommitBefore
                        ) return@launch
                    }
                    val initialConversation = conversation ?: return@launch
                    val fingerprint = runner.fingerprint(adapter, initialConversation) ?: return@launch
                    val invariantFingerprint = runner.reasoningInvariantFingerprint(adapter, initialConversation) ?: return@launch
                    val originalInvariantDigest = me.rerere.rikkahub.data.orbis.sentinel.sentinelReasoningInvariantDigest(initialConversation)
                    // Re-read after suspension; never reserve an edited rule, obsolete body version, or stale snapshot.
                    if (body(rule)?.versions?.lastOrNull()?.version != version.version) return@launch
                    if (!chat.mayRunBodyDriveDecision(initialConversation.id, initialConversation.assistantId, initialConversation)) return@launch
                    val conversationSnapshot = initialConversation
                    val live = body(rule) ?: return@launch
                    val currentValues = BodyRules.values(live.snapshot, rule.conversationId, version.definition)
                    val liveDevice = OrbisBodyDeviceObserver.get(context).snapshot()
                    val preReserveSnapshots = due.associateBy { it.id }
                    claims = store.reserveBatch(due, currentValues, System.currentTimeMillis(), liveDevice)
                    if (claims.isEmpty()) return@launch
                    val prompt = if (claims.size == 1) claims.single().prompt else
                        "以下 ${claims.size} 条私人驱动同轮触发，合并提醒一次；请综合决定是否行动。\n\n" +
                            claims.joinToString("\n\n") { "[驱动 ${it.id}]\n${it.prompt}" }
                    val p = Permit(claims, prompt, version.version, master.masterGeneration)
                    adapter = adapter.copy(id = p.first.id, prompt = p.prompt)
                    val eventId = checkNotNull(p.first.eventId)
                    permits[eventId] = p
                    val patStore = me.rerere.rikkahub.data.orbis.pat.OrbisPatStore.open(context)
                    val decisionStore = me.rerere.rikkahub.data.orbis.pat.OrbisWakeupDecisionStore.open(context)
                    val lastHumanMs = conversationSnapshot.currentMessages.lastOrNull {
                        it.role == me.rerere.ai.core.MessageRole.USER && it.orbisEvent == null && it.orbisPat == null &&
                            (it.orbisVoiceCallKind == null || it.orbisVoiceCallKind == "turn")
                    }?.createdAt?.toInstant(TimeZone.currentSystemDefault())?.toEpochMilliseconds()
                        ?: conversationSnapshot.createAt.toEpochMilli()
                    val nowDecision = System.currentTimeMillis()
                    val latestSnap = liveDevice.snapshotAt(nowDecision)
                    val stats = decisionStore.statsSince(rule.assistantId, rule.conversationId, lastHumanMs)
                    val judgmentFacts = HiddenJudgmentFacts(
                        nowMs = nowDecision,
                        screenState = latestSnap?.screen,
                        charging = latestSnap?.charging,
                        lastHumanMessageMs = lastHumanMs,
                        consecutiveQuietCount = decisionStore.consecutiveQuietCount(rule.assistantId, rule.conversationId, lastHumanMs),
                        recentAiPats = patStore.recentAiPats(rule.assistantId, rule.conversationId, 3).map {
                            RecentAiPatSnippet(it.createdAtMs, it.target, it.note)
                        },
                        spokeSinceLastHuman = stats.spokeCount,
                        patSinceLastHuman = stats.patCount,
                        quietSinceLastHuman = stats.quietCount,
                        allowedChoices = setOf(HiddenWakeupChoice.CONTINUE, HiddenWakeupChoice.PAT, HiddenWakeupChoice.NO_ACTION),
                        sourceKind = "body_drive",
                    )
                    fun verifyStillCurrent(allowCompletedReasoning: Boolean = true) {
                        check(valid(p)) { "body_drive_changed" }
                        if (chat.mayRunBodyDriveDecision(conversationSnapshot.id, conversationSnapshot.assistantId, conversationSnapshot)) return
                        val optRunning = chat.isReasoningOptimizationRunning(conversationSnapshot.id)
                        val optOccurred = optRunning ||
                            chat.reasoningOptimizationCommitSequence(conversationSnapshot.id) != reasoningCommitBefore
                        if (!optOccurred) error("body_drive_changed")
                        val verifiedLive = chat.mayRunBodyDriveDecisionIgnoringReasoningDiff(
                            conversationSnapshot.id, conversationSnapshot.assistantId, originalInvariantDigest
                        )
                        if (verifiedLive == null &&
                            !chat.mayRunBodyDriveDecision(conversationSnapshot.id, conversationSnapshot.assistantId, conversationSnapshot, ignoreReasoningOptimization = true)
                        ) {
                            error("body_drive_changed")
                        }
                        if (optRunning) throw BodyDriveDeferredForReasoningException()
                        if (!allowCompletedReasoning) error("body_drive_changed")
                    }
                    val choice = try {
                        withTimeout(90_000) {
                            runner.decideChoice(adapter, conversationSnapshot, judgmentFacts) {
                                verifyStillCurrent()
                            }
                        }
                    } catch (_: BodyDriveDeferredForReasoningException) {
                        val hasReceipt = chat.orbisEvents.inbox.receipt("body_drive.${p.first.id}", eventId) != null
                        if (!hasReceipt && store.deferBatchForReasoning(claims, preReserveSnapshots)) return@launch
                        store.finishBatch(claims, "changed")
                        return@launch
                    }
                    var reasoningCommitForExecution = chat.reasoningOptimizationCommitSequence(conversationSnapshot.id)
                    var current = chat.bodyDriveDecisionConversation(conversationSnapshot.id, conversationSnapshot.assistantId)
                    var optRunningAfter = chat.isReasoningOptimizationRunning(conversationSnapshot.id)
                    var optOccurredAfter = optRunningAfter ||
                        chat.reasoningOptimizationCommitSequence(conversationSnapshot.id) != reasoningCommitBefore
                    var nonReasoningPermitted = current != null &&
                        chat.mayRunBodyDriveDecision(conversationSnapshot.id, conversationSnapshot.assistantId, current, ignoreReasoningOptimization = true)
                    // Close the snapshot-read -> admission gap (including consecutive reasoning commits)
                    // when ONLY historical reasoning optimization raced between reading `current` and admission.
                    var postRetryCount = 0
                    while (current != null && !nonReasoningPermitted &&
                        (chat.isReasoningOptimizationRunning(conversationSnapshot.id) ||
                            chat.reasoningOptimizationCommitSequence(conversationSnapshot.id) != reasoningCommitForExecution) &&
                        postRetryCount < 3
                    ) {
                        postRetryCount++
                        reasoningCommitForExecution = chat.reasoningOptimizationCommitSequence(conversationSnapshot.id)
                        current = chat.bodyDriveDecisionConversation(conversationSnapshot.id, conversationSnapshot.assistantId)
                        optRunningAfter = chat.isReasoningOptimizationRunning(conversationSnapshot.id)
                        optOccurredAfter = optRunningAfter ||
                            chat.reasoningOptimizationCommitSequence(conversationSnapshot.id) != reasoningCommitBefore
                        nonReasoningPermitted = current != null &&
                            chat.mayRunBodyDriveDecision(conversationSnapshot.id, conversationSnapshot.assistantId, current, ignoreReasoningOptimization = true)
                    }
                    val reasoningStillRacingAfter = optRunningAfter ||
                        chat.reasoningOptimizationCommitSequence(conversationSnapshot.id) != reasoningCommitForExecution
                    if (!nonReasoningPermitted && reasoningStillRacingAfter) {
                        reasoningCommitForExecution = chat.reasoningOptimizationCommitSequence(conversationSnapshot.id)
                        val atomicLive = chat.mayRunBodyDriveDecisionIgnoringReasoningDiff(
                            conversationSnapshot.id, conversationSnapshot.assistantId, originalInvariantDigest
                        )
                        if (atomicLive != null) {
                            current = atomicLive
                            nonReasoningPermitted = true
                            optOccurredAfter = true
                            optRunningAfter = chat.isReasoningOptimizationRunning(conversationSnapshot.id)
                        }
                    }
                    val exactMatch = current != null && runner.fingerprint(adapter, current) == fingerprint
                    val onlyReasoningEdited = current != null && runner.reasoningInvariantFingerprint(adapter, current) == invariantFingerprint
                    val seqStillAdvancingAfter = chat.reasoningOptimizationCommitSequence(conversationSnapshot.id) != reasoningCommitForExecution
                    val transition = evaluateBodyDriveReasoningTransition(
                        ruleValid = valid(p),
                        nonReasoningPermitted = nonReasoningPermitted,
                        snapshotChanged = !exactMatch,
                        onlyReasoningEdited = onlyReasoningEdited,
                        reasoningOptimizationRunning = optRunningAfter || (seqStillAdvancingAfter && nonReasoningPermitted && !exactMatch),
                        reasoningOptimizationOccurred = optOccurredAfter,
                        choice = choice,
                    )
                    when (transition) {
                        BodyDriveReasoningAction.ABORT_CHANGED -> {
                            store.finishBatch(claims, "changed"); return@launch
                        }
                        BodyDriveReasoningAction.DEFER_BEFORE_COMMIT -> {
                            val hasReceipt = chat.orbisEvents.inbox.receipt("body_drive.${p.first.id}", eventId) != null
                            if (!hasReceipt && store.deferBatchForReasoning(claims, preReserveSnapshots)) return@launch
                            store.finishBatch(claims, "changed"); return@launch
                        }
                        BodyDriveReasoningAction.PROCEED -> Unit
                    }
                    val executionConv = current ?: conversationSnapshot
                    when (choice) {
                        HiddenWakeupChoice.NO_ACTION -> {
                            history.record(decisionMemory(claims, "NO_ACTION"))
                            decisionStore.record(me.rerere.rikkahub.data.orbis.pat.OrbisWakeupDecisionRecord(
                                eventId = eventId, assistantId = rule.assistantId, conversationId = rule.conversationId,
                                sourceKind = "body_drive", ruleId = p.first.id, atMs = p.first.lastFiredAt ?: nowDecision,
                                decision = "NO_ACTION", excerpt = p.prompt.take(64),
                            ))
                            if (!store.finishBatch(claims, "quiet")) store.finishBatch(claims, "changed")
                            return@launch
                        }
                        HiddenWakeupChoice.PAT -> {
                            var patCommitted = false
                            val patOutcome = try {
                                withTimeout(90_000) {
                                    val patTimeoutJob = coroutineContext[Job]
                                    runner.executeLightweightPatStrict(
                                        rule = adapter,
                                        conversation = executionConv,
                                        facts = judgmentFacts,
                                        commitSilentPat = { pat ->
                                            val refusal = chat.appendBodyDriveSilentPat(
                                                expected = executionConv,
                                                assistantId = conversationSnapshot.assistantId,
                                                pat = pat,
                                                verifyCallerActive = {
                                                    if (patTimeoutJob?.isActive != true) "body_drive_timeout_or_cancelled"
                                                    else if (!valid(p)) "body_drive_changed"
                                                    else null
                                                },
                                                reasoningCommitBaseline = reasoningCommitForExecution,
                                            )
                                            if (refusal == null) patCommitted = true
                                            refusal
                                        },
                                        stillCurrent = {
                                            verifyStillCurrent()
                                        },
                                    )
                                }
                            } catch (_: BodyDriveDeferredForReasoningException) {
                                if (!patCommitted && chat.orbisEvents.inbox.receipt("body_drive.${p.first.id}", eventId) == null &&
                                    store.deferBatchForReasoning(claims, preReserveSnapshots)
                                ) return@launch
                                store.finishBatch(claims, "changed")
                                return@launch
                            }
                            when (patOutcome) {
                                is me.rerere.rikkahub.data.orbis.sentinel.LightweightPatOutcome.Committed -> {
                                    history.record(decisionMemory(claims, "PAT"))
                                    decisionStore.record(me.rerere.rikkahub.data.orbis.pat.OrbisWakeupDecisionRecord(
                                        eventId = eventId, assistantId = rule.assistantId, conversationId = rule.conversationId,
                                        sourceKind = "body_drive", ruleId = p.first.id, atMs = p.first.lastFiredAt ?: nowDecision,
                                        decision = "PAT", patTarget = patOutcome.receipt.pat.target, patNote = patOutcome.receipt.pat.note,
                                        excerpt = p.prompt.take(64),
                                    ))
                                    if (!store.finishBatch(claims, "pat")) store.finishBatch(claims, "changed")
                                }
                                is me.rerere.rikkahub.data.orbis.sentinel.LightweightPatOutcome.Refused -> {
                                    if (patOutcome.reasonCode in setOf(
                                            "decision_reasoning_optimization_busy",
                                            "decision_reasoning_optimization_reconcile_retry",
                                        ) &&
                                        !patCommitted && chat.orbisEvents.inbox.receipt("body_drive.${p.first.id}", eventId) == null &&
                                        store.deferBatchForReasoning(claims, preReserveSnapshots)
                                    ) return@launch
                                    store.finishBatch(claims, "changed")
                                }
                                me.rerere.rikkahub.data.orbis.sentinel.LightweightPatOutcome.Empty -> {
                                    if (!store.finishBatch(claims, "unknown")) store.finishBatch(claims, "changed")
                                }
                            }
                            return@launch
                        }
                        HiddenWakeupChoice.CONTINUE -> {
                            history.record(decisionMemory(claims, "CONTINUE"))
                            decisionStore.record(me.rerere.rikkahub.data.orbis.pat.OrbisWakeupDecisionRecord(
                                eventId = eventId, assistantId = rule.assistantId, conversationId = rule.conversationId,
                                sourceKind = "body_drive", ruleId = p.first.id, atMs = p.first.lastFiredAt ?: nowDecision,
                                decision = "CONTINUE", excerpt = p.prompt.take(64),
                            ))
                        }
                        null -> {
                            if (!store.finishBatch(claims, "unknown")) store.finishBatch(claims, "changed")
                            return@launch
                        }
                    }
                    if (!store.finishBatch(claims, "continue")) { store.finishBatch(claims, "changed"); return@launch }
                    val source = "body_drive.${p.first.id}"
                    chat.bindOrbisEvents(setOf(source), OrbisEventBinding(rule.assistantId, rule.conversationId))
                    if (!valid(p)) { store.finishBatch(claims, "changed"); return@launch }
                    chat.acceptOrbisEvent(OrbisIncomingEvent(eventId, source, p.actionPrompt,
                        occurred_at = p.first.lastFiredAt), expectedSentinelGeneration = p.generation)
                    store.finishBatch(claims, "accepted")
                } catch (cancel: CancellationException) { store.finishBatch(claims, "unknown"); throw cancel }
                catch (_: Exception) { store.finishBatch(claims, "unknown") }
                finally { deciding.remove(rule.conversationId) }
            }
        }
    }

    fun tool(owner: String, conversation: String, action: String, args: JsonObject, invocationKey: String?, address: HostUserAddress = HostUserAddress()): JsonObject {
        if (action !in setOf("drive_rules", "drive_history")) require(invocationKey != null) { "body_invocation_missing" }
        fun text(name: String) = (args[name] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("body_parameters_invalid")
        fun revision() = (args["expected_revision"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: error("body_parameters_invalid")
        if (action == "drive_history") {
            fun number(name: String, default: Int) = args[name]?.let {
                (it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.intOrNull ?: error("body_parameters_invalid")
            } ?: default
            val page = history.page(owner, conversation, number("offset", 0), number("limit", 20), args["id"]?.let { text("id") })
            return buildJsonObject {
                put("ok", true); put("total", page.total); put("offset", page.offset)
                put("decisions", Json.encodeToJsonElement(page.records))
                put("policy", "本助手在本窗口的原始提醒和实际选择。CONTINUE表示选择继续行动。可分页或按id、短编号查询。")
            }
        }
        when (action) {
            "drive_set" -> {
                val spec = args["drive"] as? JsonObject ?: error("body_parameters_invalid")
                val definition = OrbisBody.open(context, owner).snapshot().versions.lastOrNull()?.definition ?: error("body_definition_empty")
                val defaultId = UUID.nameUUIDFromBytes(checkNotNull(invocationKey).toByteArray()).toString()
                store.put(parseBodyDriveRule(spec, owner, conversation, defaultId), revision(), definition)
            }
            "drive_delete" -> store.delete(text("id"), owner, conversation, revision())
            "drive_rules" -> Unit
            else -> error("body_parameters_invalid")
        }
        if (action != "drive_rules") OrbisSentinels.open(context).reschedule()
        val state = store.snapshot()
        return buildJsonObject {
            put("ok", true); put("revision", state.revision)
            put("rules", Json.encodeToJsonElement(state.rules.filter { it.assistantId == owner && it.conversationId == conversation }))
            put("policy", address.template("私人驱动设置仅供本窗口AI读取。可用原id修改阈值等完整配置，drive_delete只删驱动、保留身体设计。新增指标先发布身体定义再挂驱动。多档分档可填upperThreshold（仅direction=above，默认左闭右开[threshold,upperThreshold)，upperInclusive=true闭区间）实现互斥，避免高值时低档重复触发。同窗同轮多条触发合并一次、共享eventId；你可以选择NO_ACTION保持安静，quiet才是已确认的安静结果。默认跌回阈值或区间外才重新武装，不持续催促；after_cooldown须指定cooldownMinutes。身体暂停、模块关闭、哨兵总暂停均不触发。人类状态仅依已有上下文和约定判断。"))
        }
    }
    companion object {
        @Volatile private var instance: BodyDriveHost? = null
        fun get(context: Context): BodyDriveHost = instance ?: synchronized(this) {
            instance ?: BodyDriveHost(context.applicationContext).also { instance = it }
        }
    }
}

internal class BodyDriveDeferredForReasoningException : Exception("body_drive_deferred_for_reasoning")

internal enum class BodyDriveReasoningAction {
    PROCEED,
    DEFER_BEFORE_COMMIT,
    ABORT_CHANGED,
}

/**
 * Pure transition policy for a reserved body-drive batch overlapping historical reasoning
 * optimization. Real rule/context/busy changes ALWAYS abort (`ABORT_CHANGED`); when ONLY
 * historical reasoning optimization overlaps:
 * - `CONTINUE`: proceeds into `OrbisEventInbox` (held by `queueOrbisEvent` until optimization ends,
 *   delivered once without re-judging).
 * - `NO_ACTION`: proceeds to mark `quiet` (no conversation write).
 * - `PAT` while optimization is still active (or `choice == null` while active): defers cleanly
 *   via `BodyDriveStore.deferBatchForReasoning` before any commit so `after_reset` stays armed.
 * - `PAT` after optimization already finished (`!reasoningOptimizationRunning && reasoningOptimizationOccurred`):
 *   proceeds against the fresh conversation snapshot.
 */
internal fun evaluateBodyDriveReasoningTransition(
    ruleValid: Boolean,
    nonReasoningPermitted: Boolean,
    snapshotChanged: Boolean,
    onlyReasoningEdited: Boolean,
    reasoningOptimizationRunning: Boolean,
    reasoningOptimizationOccurred: Boolean,
    choice: HiddenWakeupChoice?,
): BodyDriveReasoningAction {
    if (!ruleValid || !nonReasoningPermitted) return BodyDriveReasoningAction.ABORT_CHANGED
    if (snapshotChanged && !(reasoningOptimizationOccurred && onlyReasoningEdited)) {
        return BodyDriveReasoningAction.ABORT_CHANGED
    }
    if (!reasoningOptimizationRunning) return BodyDriveReasoningAction.PROCEED
    return when (choice) {
        HiddenWakeupChoice.CONTINUE, HiddenWakeupChoice.NO_ACTION -> BodyDriveReasoningAction.PROCEED
        HiddenWakeupChoice.PAT, null -> BodyDriveReasoningAction.DEFER_BEFORE_COMMIT
    }
}

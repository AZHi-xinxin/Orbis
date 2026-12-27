package me.rerere.rikkahub.data.orbis.sentinel

import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.orbis.ORBIS_HISTORY_RECEIPT_RETENTION_DAYS
import me.rerere.rikkahub.data.orbis.OrbisHistoryCleanupReceipt
import me.rerere.rikkahub.data.orbis.OrbisHistoryPreview
import me.rerere.rikkahub.data.orbis.OrbisHistoryCompletion
import me.rerere.rikkahub.data.orbis.historyCutoff

data class SentinelProfileSwitchResult(
    val activeGroup: String,
    val enabledCount: Int,
    val disabledCount: Int,
    val untouchedCount: Int,
    val skippedExpiredOnceIds: List<String> = emptyList(),
    val switched: Boolean = enabledCount > 0,
)

/**
 * Pure rule/configuration and outbox ledger. No timers, device access, network, or model calls.
 * [write] must atomically replace durable storage; success is checked by reading it back before
 * publication. All instances sharing storage must share [lock] (the default is process-global).
 * Every operation rereads storage, including after a write threw after committing.
 * The caller decides whether a trigger has been observed; this store enforces enablement,
 * cooldown, rearming, and one pending identity. It cannot guarantee downstream exactly-once
 * execution: delivery must use the event inbox's source/event-ID deduplication.
 */
class OrbisSentinelRuleStore(
    private val read: () -> String?,
    private val write: (String) -> Unit,
    private val lock: Any = LOCK,
    private val fingerprint: (() -> Any?)? = null,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private var seenPersisted = false
    private var cachedFingerprint: Any? = null
    private var cachedRaw: String? = null
    private var cachedState: OrbisSentinelState? = null
    private val mutable = MutableStateFlow(synchronized(lock) { load() })
    val state = mutable.asStateFlow()

    fun refresh(): OrbisSentinelState = synchronized(lock) { current() }

    /** Human-only presentation preference. Does not cancel/rearm an existing occurrence. */
    fun setHumanAddress(enabled: Boolean, name: String): OrbisSentinelState = synchronized(lock) {
        validateSentinelAddress(name, allowEmpty = !enabled)
        val before = current()
        commitIfChanged(before, before.copy(addressSettings = SentinelAddressSettings(enabled, name)))
    }

    /** A wording-only edit must preserve the pending text, event identity and schedule. */
    fun setRuleAddress(id: String, binding: OrbisSentinelBinding, name: String?): OrbisSentinelRule = synchronized(lock) {
        name?.let { validateSentinelAddress(it) }
        val before = current()
        val old = owned(before, id, binding)
        val updated = old.copy(customAddress = name)
        if (updated != old) replace(before, updated)
        updated
    }

    fun get(id: String): OrbisSentinelRule? = synchronized(lock) {
        validateId(id)
        current().rules.firstOrNull { it.id == id }
    }

    /** One setting per assistant, shared by human and AI. Config revisions also revoke
     * queued events; sampling and accepted daily receipts survive repeated toggles. */
    fun configureTopicReminder(binding: OrbisSentinelBinding, enabled: Boolean, start: String, end: String,
        quietStart: String, quietEnd: String, changedBy: String, expectedRevision: Long, now: Long,
        random: (Long) -> Long = { java.util.concurrent.ThreadLocalRandom.current().nextLong(it) }): OrbisSentinelRule = synchronized(lock) {
        validateBinding(binding); validateTime(now)
        require(changedBy in setOf("human","ai"))
        require(sentinelMinute(start) < sentinelMinute(end,true)) { "话题时段须在同一天内，开始早于结束。" }
        val before=current(); val id=topicReminderId(binding.assistantId)
        val old=before.rules.singleOrNull { it.id==id }
        require(old==null || old.topicReminder) { "话题提醒身份冲突" }
        require((old?.topicRevision ?: 0)==expectedRevision) { "设置已被另一方更新，请刷新后再改。" }
        val base=old ?: OrbisSentinelRule(id=id,assistantId=binding.assistantId,conversationId=binding.conversationId,
            type=OrbisSentinelType.RITUAL,createdAtMs=now,updatedAtMs=now,scheduleSinceMs=now)
        val changedWindow=old!=null && (old.dailyAtLocal!=start || old.dailyWindowEndLocal!=end || old.quietStartLocal!=quietStart || old.quietEndLocal!=quietEnd)
        var updated=base.copy(conversationId=binding.conversationId,topicReminder=true,topicRevision=expectedRevision+1,
            topicChangedBy=changedBy,enabled=enabled,name="话题提醒",prompt=TOPIC_REMINDER_PROMPT,
            dailyAtLocal=start,dailyWindowEndLocal=end,quietStartLocal=quietStart,quietEndLocal=quietEnd,
            cooldownMs=20*60*60*1000L,armed=true,updatedAtMs=now,scheduleSinceMs=now,
            pendingEventId=null,pendingSinceMs=null,pendingText=null,pendingMasterGeneration=null,pendingBlocked=false,
            policy=base.policy.copy(pendingOrdinal=null,pendingScheduledAtMs=null),lastError=null,lastDiagnostic=null,lastDecisionOutcome=null)
        if(changedWindow) updated=updated.copy(policy=updated.policy.copy(dailyDate=null,dailyScheduledAtMs=null,dailyTimezone=null))
        validateRule(updated)
        if(enabled) updated=planTopicReminder(updated,now,random)
        val executions=before.executions.map { if(it.eventId==old?.pendingEventId)
            it.copy(status=OrbisSentinelExecutionStatus.CANCELLED,updatedAtMs=now,detail="topic_settings_changed") else it }
        commit(before.copy(rules=before.rules.filterNot { it.id==id }+updated,executions=executions))
        updated
    }

    fun list(binding: OrbisSentinelBinding? = null, enabledOnly: Boolean = false): List<OrbisSentinelRule> = synchronized(lock) {
        binding?.let(::validateBinding)
        current().rules.filter { (binding == null || it.binding == binding) && (!enabledOnly || it.enabled) }
    }

    fun executions(binding: OrbisSentinelBinding? = null, ruleId: String? = null): List<OrbisSentinelExecution> = synchronized(lock) {
        binding?.let(::validateBinding)
        ruleId?.let(::validateId)
        current().executions.filter { (binding == null || it.binding == binding) && (ruleId == null || it.ruleId == ruleId) }
    }

    /** Human settings UI only; never expose this through the AI rule-tool dispatcher. */
    fun setHumanEnabled(enabled: Boolean, now: Long): OrbisSentinelState = synchronized(lock) {
        validateTime(now)
        val before = current()
        if (before.enabled == enabled) return@synchronized before
        check(before.masterGeneration < Long.MAX_VALUE) { "sentinel_master_generation_exhausted" }
        val pending = if (enabled) emptySet() else before.rules.mapNotNull { it.pendingEventId }.toSet()
        commitIfChanged(before, before.copy(enabled = enabled,
            masterGeneration = before.masterGeneration + 1,
            masterChangedAtMs = now, resumedAtMs = if (enabled) now else before.resumedAtMs,
            rules = before.rules.map { rule ->
                if (rule.pendingEventId in pending) rule.copy(pendingBlocked = true, lastError = "human_disabled") else rule
            },
            executions = before.executions.map { execution ->
                if (execution.eventId in pending) execution.copy(status = OrbisSentinelExecutionStatus.BLOCKED,
                    updatedAtMs = now, detail = "human_disabled") else execution
            },
        ))
    }

    fun create(rule: OrbisSentinelRule): OrbisSentinelRule = synchronized(lock) {
        val normalized = rule.copy(
            disabledSinceMs = if (!rule.enabled) rule.createdAtMs else null,
            unarmedSinceMs = null,
        )
        validateRule(normalized)
        require(normalized.pendingEventId == null && normalized.lastFiredAtMs == null && normalized.lastAcceptedAtMs == null &&
            normalized.armed && normalized.lastError == null && normalized.lastDiagnostic == null && normalized.lastDecisionOutcome == null) {
            "sentinel_new_rule_has_runtime_state"
        }
        require(normalized.policy == OrbisSentinelPolicyState()) { "sentinel_new_rule_has_runtime_state" }
        val before = current()
        require(before.rules.none { it.id == normalized.id }) { "sentinel_rule_already_exists" }
        commit(before.copy(rules = before.rules + normalized))
        normalized
    }

    /** Binding and runtime fields cannot be changed by a configuration edit. */
    fun update(
        id: String,
        expected: OrbisSentinelBinding,
        now: Long,
        transform: (OrbisSentinelRule) -> OrbisSentinelRule,
    ): OrbisSentinelRule = synchronized(lock) {
        validateTime(now)
        val before = current()
        val old = owned(before, id, expected)
        require(old.pendingEventId == null && old.pendingAutoDeleteEventId == null) { "sentinel_event_pending" }
        val candidate = transform(old)
        require(!old.topicReminder) { "话题提醒请在工具页或 orbis_topics(action=reminder) 修改，保留每日防重复记录。" }
        require(candidate.id == old.id && candidate.binding == old.binding && candidate.createdAtMs == old.createdAtMs) {
            "sentinel_identity_changed"
        }
        require(candidate.armed == old.armed && candidate.lastFiredAtMs == old.lastFiredAtMs &&
            candidate.lastAcceptedAtMs == old.lastAcceptedAtMs &&
            candidate.scheduleSinceMs == old.scheduleSinceMs &&
            candidate.pendingEventId == old.pendingEventId && candidate.pendingSinceMs == old.pendingSinceMs &&
            candidate.pendingMasterGeneration == old.pendingMasterGeneration &&
            candidate.pendingBlocked == old.pendingBlocked &&
            candidate.pendingText == old.pendingText &&
            candidate.pendingAutoDeleteEventId == old.pendingAutoDeleteEventId &&
            candidate.lastError == old.lastError &&
            candidate.lastDiagnostic == old.lastDiagnostic && candidate.lastDecisionOutcome == old.lastDecisionOutcome &&
            candidate.policy == old.policy) {
            "sentinel_runtime_state_changed"
        }
        if (candidate == old) return@synchronized old
        if (candidate.enabled && candidate.type == OrbisSentinelType.ONCE && old.lastFiredAtMs != null) {
            require(candidate.dueAtMs != null && candidate.dueAtMs > old.lastFiredAtMs) {
                "sentinel_once_requires_new_due_time"
            }
        }
        val updated = candidate.copy(updatedAtMs = now, scheduleSinceMs = now, armed = true, lastError = null, lastDiagnostic = null, lastDecisionOutcome = null,
            disabledSinceMs = if (candidate.enabled) null else (old.disabledSinceMs ?: now),
            unarmedSinceMs = null,
            policy = OrbisSentinelPolicyState(lastHumanMessageMs = old.policy.lastHumanMessageMs, lastForcedDeadlineDate = old.policy.lastForcedDeadlineDate))
        validateRule(updated)
        replace(before, updated)
        updated
    }

    /** Schedule a delayed disable/relax/delete under conflict protection (14581). */
    fun schedulePendingRelaxation(
        id: String,
        expected: OrbisSentinelBinding,
        relaxation: PendingSentinelRelaxation,
        now: Long,
    ): OrbisSentinelRule = synchronized(lock) {
        validateTime(now)
        val before = current()
        val old = owned(before, id, expected)
        require(relaxation.effectiveAtMs > now) { "invalid_sentinel_relaxation_time" }
        val updated = old.copy(pendingRelaxation = relaxation, updatedAtMs = now)
        validateRule(updated)
        replace(before, updated)
        updated
    }

    /** Withdraw an active pending conflict-protection relaxation before it takes effect. */
    fun cancelPendingRelaxation(id: String, expected: OrbisSentinelBinding, now: Long): OrbisSentinelRule = synchronized(lock) {
        validateTime(now)
        val before = current()
        val old = owned(before, id, expected)
        if (old.pendingRelaxation == null) return@synchronized old
        val updated = old.copy(pendingRelaxation = null, updatedAtMs = now)
        validateRule(updated)
        replace(before, updated)
        updated
    }

    /** Applies all conflict-protection relaxations whose delay window has elapsed. */
    fun applyDueRelaxations(now: Long): Int = synchronized(lock) {
        validateTime(now)
        val before = current()
        var applied = 0
        val nextRules = mutableListOf<OrbisSentinelRule>()
        val deletedPendingIds = mutableSetOf<String>()
        val pausedPendingIds = mutableSetOf<String>()
        for (rule in before.rules) {
            val pending = rule.pendingRelaxation
            if (pending == null || now < pending.effectiveAtMs) {
                nextRules += rule
                continue
            }
            applied++
            when (pending.action) {
                "delete" -> {
                    rule.pendingEventId?.let { deletedPendingIds += it }
                }
                "disable" -> {
                    if (rule.pendingEventId != null) pausedPendingIds += rule.pendingEventId
                    nextRules += rule.copy(
                        enabled = false,
                        pendingRelaxation = null,
                        updatedAtMs = now,
                        scheduleSinceMs = now,
                        disabledSinceMs = rule.disabledSinceMs ?: now,
                        pendingBlocked = rule.pendingBlocked || rule.pendingEventId != null,
                        lastError = if (rule.pendingEventId != null) "rule_paused" else rule.lastError,
                    )
                }
                "relax" -> {
                    val nextEnabled = pending.targetEnabled ?: rule.enabled
                    if (!nextEnabled && rule.pendingEventId != null) pausedPendingIds += rule.pendingEventId
                    nextRules += rule.copy(
                        enabled = nextEnabled,
                        refusalConfig = pending.targetRefusalConfig,
                        pendingRelaxation = null,
                        updatedAtMs = now,
                        scheduleSinceMs = now,
                        disabledSinceMs = if (nextEnabled) null else (rule.disabledSinceMs ?: now),
                        pendingBlocked = rule.pendingBlocked || (!nextEnabled && rule.pendingEventId != null),
                        lastError = if (!nextEnabled && rule.pendingEventId != null) "rule_paused" else rule.lastError,
                    )
                }
                else -> nextRules += rule.copy(pendingRelaxation = null, updatedAtMs = now)
            }
        }
        if (applied > 0) {
            val nextExecs = before.executions.map { ex ->
                when (ex.eventId) {
                    in deletedPendingIds -> ex.copy(status = OrbisSentinelExecutionStatus.CANCELLED, updatedAtMs = now, detail = "rule_deleted")
                    in pausedPendingIds -> ex.copy(status = OrbisSentinelExecutionStatus.BLOCKED, updatedAtMs = now, detail = "rule_paused")
                    else -> ex
                }
            }
            commit(before.copy(rules = nextRules, executions = nextExecs))
        }
        applied
    }

    /** Record today's local date after a forced daytime-window deadline fire to prevent duplicate fires. */
    fun recordForcedDeadlineDate(id: String, dateKey: String, now: Long): OrbisSentinelRule? = synchronized(lock) {
        validateTime(now)
        val before = current()
        val old = before.rules.firstOrNull { it.id == id } ?: return@synchronized null
        if (old.policy.lastForcedDeadlineDate == dateKey) return@synchronized old
        val updated = old.copy(policy = old.policy.copy(lastForcedDeadlineDate = dateKey), updatedAtMs = now)
        replace(before, updated)
        updated
    }

    fun pause(id: String, expected: OrbisSentinelBinding, now: Long): OrbisSentinelRule =
        setRuleEnabled(id, expected, now, false)

    /** Host-verified explicit move within one assistant. Never moves an outstanding occurrence. */
    fun rebind(id: String, expected: OrbisSentinelBinding, target: OrbisSentinelBinding, now: Long): OrbisSentinelRule = synchronized(lock) {
        validateTime(now)
        validateBinding(target)
        val before = current()
        val old = owned(before, id, expected)
        require(old.assistantId == target.assistantId) { "sentinel_target_mismatch" }
        require(!old.topicReminder) { "话题提醒请在工具页或 orbis_topics(action=reminder) 修改目标。" }
        require(old.plugin == null) { "sentinel_plugin_target_fixed" }
        if (old.binding == target) return@synchronized old
        require(old.pendingEventId == null) { "sentinel_event_pending" }
        val updated = old.copy(conversationId = target.conversationId, updatedAtMs = now,
            scheduleSinceMs = now, lastError = null, lastDiagnostic = null, lastDecisionOutcome = null,
            policy = old.policy.copy(lastHumanMessageMs = null, consecutiveCount = 0, pendingOrdinal = null))
        // Keep enabled/armed, accepted one-shots, cooldown and daily occurrence identities.
        // Moving a rule is not permission to replay already accepted or overdue notifications.
        validateRule(updated)
        replace(before, updated)
        updated
    }

    /** A missing destination is a binding diagnostic, not a fabricated timer execution. */
    fun recordTargetAvailability(id: String, expected: OrbisSentinelBinding, available: Boolean): OrbisSentinelRule = synchronized(lock) {
        val before = current()
        val old = owned(before, id, expected)
        val error = if (!available) "target_conversation_unavailable"
            else old.lastError.takeUnless { it == "target_conversation_unavailable" }
        if (error == old.lastError) return@synchronized old
        val updated = old.copy(lastError = error)
        replace(before, updated)
        updated
    }

    /** Resuming does not cancel/reassign pending work or clear the last accepted occurrence. */
    fun resume(id: String, expected: OrbisSentinelBinding, now: Long): OrbisSentinelRule =
        setRuleEnabled(id, expected, now, true)

    private fun isUnactivatableOnceRule(rule: OrbisSentinelRule, now: Long, resumedAtMs: Long?): Boolean {
        if (rule.type != OrbisSentinelType.ONCE) return false
        val due = rule.dueAtMs ?: return true
        if (rule.lastFiredAtMs != null && due <= rule.lastFiredAtMs) return true
        val effectiveFloor = if (rule.enabled) {
            maxOf(rule.scheduleSinceMs, resumedAtMs ?: 0L)
        } else {
            maxOf(now, resumedAtMs ?: 0L)
        }
        return due < effectiveFloor
    }

    /**
     * Atomically enables all valid profile-tagged rules in [activeGroup] for [assistantId] and disables
     * all profile-tagged rules belonging to competing groups for the same assistant.
     * Rules without a [OrbisSentinelRule.profileGroup] (and topic reminders) remain untouched.
     * Preflight guard: if [activeGroup] has zero activatable rules (non-existent group or all ONCE rules
     * are already expired), leaves the store completely unchanged so the active profile is never turned off.
     */
    fun switchProfileGroup(assistantId: String, activeGroup: String, now: Long): SentinelProfileSwitchResult = synchronized(lock) {
        validateTime(now)
        require(isCanonicalUuid(assistantId)) { "invalid_sentinel_binding" }
        val targetGroup = activeGroup.trim()
        require(isValidProfileGroup(targetGroup)) { "invalid_sentinel_profile_group" }
        val before = current()

        val ownedProfileRules = before.rules.filter {
            it.assistantId == assistantId && !it.topicReminder && !it.profileGroup.isNullOrBlank()
        }
        val targetRules = ownedProfileRules.filter { it.profileGroup == targetGroup }
        val expiredOnceIds = targetRules
            .filter { isUnactivatableOnceRule(it, now, before.resumedAtMs) }
            .map { it.id }
        val expiredOnceSet = expiredOnceIds.toSet()
        val activatableTargetIds = targetRules.filterNot { it.id in expiredOnceSet }.map { it.id }.toSet()

        if (activatableTargetIds.isEmpty()) {
            val untouchedCount = before.rules.count { it.assistantId == assistantId }
            return@synchronized SentinelProfileSwitchResult(
                activeGroup = targetGroup,
                enabledCount = 0,
                disabledCount = 0,
                untouchedCount = untouchedCount,
                skippedExpiredOnceIds = expiredOnceIds,
                switched = false,
            )
        }

        var enabledCount = 0
        var disabledCount = 0
        var untouchedCount = 0
        val pausedPendingIds = mutableSetOf<String>()
        val nextRules = before.rules.map { rule ->
            if (rule.assistantId != assistantId || rule.topicReminder || rule.profileGroup.isNullOrBlank()) {
                if (rule.assistantId == assistantId) untouchedCount++
                rule
            } else if (rule.profileGroup == targetGroup) {
                if (rule.id in expiredOnceSet) {
                    rule
                } else {
                    enabledCount++
                    if (rule.enabled) rule else rule.copy(
                        enabled = true,
                        updatedAtMs = now,
                        scheduleSinceMs = now,
                        armed = if (rule.pendingEventId == null) true else rule.armed,
                        disabledSinceMs = null,
                        unarmedSinceMs = if (rule.pendingEventId == null) null else rule.unarmedSinceMs,
                        pendingRelaxation = null,
                    )
                }
            } else {
                disabledCount++
                if (!rule.enabled) rule else {
                    rule.pendingEventId?.let { pausedPendingIds += it }
                    rule.copy(
                        enabled = false,
                        updatedAtMs = now,
                        scheduleSinceMs = now,
                        disabledSinceMs = rule.disabledSinceMs ?: now,
                        pendingBlocked = rule.pendingBlocked || rule.pendingEventId != null,
                        lastError = if (rule.pendingEventId != null) "rule_paused" else rule.lastError,
                    )
                }
            }
        }
        val nextExecs = if (pausedPendingIds.isEmpty()) before.executions else before.executions.map { ex ->
            if (ex.eventId in pausedPendingIds) ex.copy(
                status = OrbisSentinelExecutionStatus.BLOCKED,
                updatedAtMs = now,
                detail = "rule_paused",
            ) else ex
        }
        commitIfChanged(before, before.copy(rules = nextRules, executions = nextExecs))
        SentinelProfileSwitchResult(
            activeGroup = targetGroup,
            enabledCount = enabledCount,
            disabledCount = disabledCount,
            untouchedCount = untouchedCount,
            skippedExpiredOnceIds = expiredOnceIds,
            switched = true,
        )
    }

    private fun setRuleEnabled(id: String, expected: OrbisSentinelBinding, now: Long, enabled: Boolean): OrbisSentinelRule = synchronized(lock) {
        validateTime(now)
        val before = current()
        val old = owned(before, id, expected)
        require(!old.topicReminder) { "话题提醒请使用专用开关或 orbis_topics(action=reminder)，以同步取消旧提醒。" }
        if (enabled && old.type == OrbisSentinelType.ONCE && old.lastFiredAtMs != null) {
            require(checkNotNull(old.dueAtMs) > old.lastFiredAtMs) { "sentinel_once_requires_new_due_time" }
        }
        if (old.enabled == enabled) return@synchronized old
        val updated = old.copy(enabled = enabled, updatedAtMs = now, scheduleSinceMs = now,
            armed = if (enabled && old.pendingEventId == null) true else old.armed,
            disabledSinceMs = if (enabled) null else (old.disabledSinceMs ?: now),
            unarmedSinceMs = if (enabled && old.pendingEventId == null) null else old.unarmedSinceMs,
            pendingRelaxation = if (enabled) null else old.pendingRelaxation,
            pendingBlocked = old.pendingBlocked || (!enabled && old.pendingEventId != null),
            lastError = if (!enabled && old.pendingEventId != null) "rule_paused" else old.lastError)
        val executions = if (!enabled && old.pendingEventId != null) before.executions.map {
            if (it.eventId == old.pendingEventId) it.copy(status = OrbisSentinelExecutionStatus.BLOCKED,
                updatedAtMs = now, detail = "rule_paused") else it
        } else before.executions
        replace(before.copy(executions = executions), updated)
        updated
    }

    /** Human settings UI only; toggling never modifies or deletes existing rules retroactively. */
    fun setAutoCleanCompletedOnce(enabled: Boolean): OrbisSentinelState = synchronized(lock) {
        val before = current()
        commitIfChanged(before, before.copy(autoCleanCompletedOnce = enabled))
    }

    /**
     * Human-only batch removal of rules. Under the write lock, re-verifies every requested rule
     * against [isCleanableForBatchDelete] (excluding topic reminders, in-flight/queued deliveries,
     * active recurring rules, and rescheduled future ONCE rules). Execution history is preserved.
     */
    fun deleteBatch(
        ruleIds: Collection<String>,
        nowMs: Long = System.currentTimeMillis(),
        activeInboxRuleIds: Set<String> = emptySet(),
    ): List<OrbisSentinelRule> = synchronized(lock) {
        val idSet = ruleIds.map { it.also(::validateId) }.toSet()
        if (idSet.isEmpty()) return@synchronized emptyList()
        val before = current()
        val removable = before.rules.filter { rule ->
            rule.id in idSet && rule.isCleanableForBatchDelete(nowMs, before.resumedAtMs, activeInboxRuleIds)
        }
        if (removable.isEmpty()) return@synchronized emptyList()
        val removeIds = removable.map { it.id }.toSet()
        commit(before.copy(rules = before.rules.filterNot { it.id in removeIds }))
        removable
    }

    /**
     * Finalizes deferred auto-deletion for a completed ONCE rule AFTER its accepted inbox event
     * has finished notification and delivery/settlement. Preserves execution history.
     */
    fun finalizeAutoClean(ruleId: String, eventId: String): Boolean = synchronized(lock) {
        val before = current()
        val target = before.rules.firstOrNull { rule ->
            rule.id == ruleId &&
                !rule.topicReminder &&
                !rule.enabled &&
                rule.pendingEventId == null &&
                rule.pendingAutoDeleteEventId == eventId
        } ?: return@synchronized false
        commit(before.copy(rules = before.rules.filterNot { it.id == target.id }))
        true
    }

    /**
     * Startup/reconcile cleanup for any ONCE rule marked [OrbisSentinelRule.pendingAutoDeleteEventId]
     * whose inbox event is no longer active/pending.
     */
    fun pruneCompletedAutoClean(activeInboxEventIds: Set<String>): Int = synchronized(lock) {
        val before = current()
        val dropIds = before.rules.filter { rule ->
            !rule.topicReminder &&
                !rule.enabled &&
                rule.pendingEventId == null &&
                rule.pendingAutoDeleteEventId != null &&
                rule.pendingAutoDeleteEventId !in activeInboxEventIds
        }.map { it.id }.toSet()
        if (dropIds.isEmpty()) return@synchronized 0
        commit(before.copy(rules = before.rules.filterNot { it.id in dropIds }))
        dropIds.size
    }

    /** Removes this rule only. Already accepted event-inbox receipts are not deleted. */
    fun delete(id: String, expected: OrbisSentinelBinding): OrbisSentinelRule? = synchronized(lock) {
        validateId(id)
        validateBinding(expected)
        val before = current()
        val old = before.rules.firstOrNull { it.id == id } ?: return@synchronized null
        require(!old.topicReminder) { "话题提醒请关闭专用开关；每日防重复记录需要保留。" }
        require(old.binding == expected) { "sentinel_target_mismatch" }
        commit(before.copy(rules = before.rules.filterNot { it.id == id }, executions = before.executions.map {
            if (it.eventId == old.pendingEventId) it.copy(status = OrbisSentinelExecutionStatus.CANCELLED, detail = "rule_deleted") else it
        }))
        old
    }

    /**
     * Call only after evaluating the trigger. A pending reservation is returned unchanged even if
     * the caller suggests a new ID; replay=true means recover that old outbox, not a second fire.
     * [expectedUpdatedAtMs] can reject an observation made against an older rule configuration.
     * [expectedMasterGeneration] rejects observations spanning a human stop/resume, including
     * an initial generation of zero or both switches occurring within one millisecond.
     */
    fun reserveFire(
        id: String,
        eventId: String,
        now: Long,
        expectedUpdatedAtMs: Long? = null,
        expectedMasterGeneration: Long? = null,
    ): OrbisSentinelReservation? = synchronized(lock) {
        validateTime(now)
        validateEventId(eventId)
        val before = current()
        val old = before.rules.firstOrNull { it.id == id } ?: return@synchronized null
        if (!before.enabled || !old.enabled) return@synchronized null
        if (expectedMasterGeneration != null && before.masterGeneration != expectedMasterGeneration) return@synchronized null
        if (old.pendingBlocked) return@synchronized null
        if (old.pendingEventId != null) return@synchronized OrbisSentinelReservation(old, replay = true)
        if (expectedUpdatedAtMs != null && old.updatedAtMs != expectedUpdatedAtMs) return@synchronized null
        if (!old.armed) return@synchronized null
        if (old.type == OrbisSentinelType.ONCE &&
            checkNotNull(old.dueAtMs) < maxOf(old.scheduleSinceMs, before.resumedAtMs ?: 0)) return@synchronized null
        if (old.lastFiredAtMs != null && (now < old.lastFiredAtMs || now - old.lastFiredAtMs < old.cooldownMs)) {
            return@synchronized null
        }
        reserve(before, old, eventId, now)
    }

    /** Atomic policy decision + outbox claim. Rejected lotteries are durable too; do not pre-roll. */
    fun evaluateAndReserve(
        id: String,
        eventId: String,
        facts: OrbisSentinelObservation,
        expectedUpdatedAtMs: Long? = null,
        expectedMasterGeneration: Long? = null,
        randomBounded: (Long) -> Long = { java.util.concurrent.ThreadLocalRandom.current().nextLong(it) },
    ): OrbisSentinelReservation? = synchronized(lock) {
        validateTime(facts.nowMs); validateEventId(eventId)
        val now = facts.nowMs
        val before = current()
        val old = before.rules.firstOrNull { it.id == id } ?: return@synchronized null
        if (!before.enabled || !old.enabled || old.pendingBlocked ||
            (expectedMasterGeneration != null && expectedMasterGeneration != before.masterGeneration)) return@synchronized null
        val external = old.type in setOf(OrbisSentinelType.GEOFENCE, OrbisSentinelType.TOUCH)
        if (old.pendingEventId != null) {
            if (external && (facts.eventKey == null || facts.eventKey != old.policy.lastOccurrenceKey)) return@synchronized null
            return@synchronized OrbisSentinelReservation(old, true)
        }
        if (expectedUpdatedAtMs != null && expectedUpdatedAtMs != old.updatedAtMs) return@synchronized null
        if (before.executions.any { it.eventId == eventId } || before.historyReceipts.any { it.eventId == eventId }) return@synchronized null
        fun draw(bound: Long): Long = randomBounded(bound).also { require(it in 0 until bound) { "invalid_sentinel_random_draw" } }
        var working = old
        if (old.type == OrbisSentinelType.AGREEMENT && facts.lastHumanMessageMs != null &&
            facts.lastHumanMessageMs <= now && facts.lastHumanMessageMs > (old.policy.lastHumanMessageMs ?: -1L)) {
            working = working.copy(policy = working.policy.copy(lastHumanMessageMs = facts.lastHumanMessageMs, consecutiveCount = 0))
        }
        if (working.topicReminder) working = planTopicReminder(working,now,::draw)
        else if (working.type == OrbisSentinelType.RITUAL) {
            val slot = sentinelDailySlot(now, checkNotNull(working.dailyAtLocal), working.dailyWindowEndLocal, working.timezone)
            val zone = sentinelZone(working.timezone).id
            if (working.policy.dailyDate != slot.date || working.policy.dailyTimezone != zone) {
                val chosen = slot.startMs + if (working.dailyWindowEndLocal == null) 0 else draw(slot.endMs - slot.startMs)
                working = working.copy(policy = working.policy.copy(dailyDate = slot.date, dailyTimezone = zone, dailyScheduledAtMs = chosen))
            }
        }
        val condition = sentinelCondition(working, facts, before.resumedAtMs)
        if (condition == OrbisSentinelCondition.RESET && working.type != OrbisSentinelType.ONCE) working = working.copy(armed = true)
        fun saveIfChanged() { if (working != old) replace(before, working.copy(updatedAtMs = now)) }
        if (condition != OrbisSentinelCondition.DUE || !working.armed ||
            (working.lastFiredAtMs != null && (now < working.lastFiredAtMs!! || now - working.lastFiredAtMs!! < working.cooldownMs))) {
            saveIfChanged(); return@synchronized null
        }
        if (working.type in setOf(OrbisSentinelType.AGREEMENT, OrbisSentinelType.LOW_BATTERY)) {
            working = working.copy(policy = working.policy.copy(lastEvaluatedAtMs = now))
            if (draw(100) >= working.probabilityPercent) {
                if (working.type == OrbisSentinelType.LOW_BATTERY) working = working.copy(armed = false)
                saveIfChanged(); return@synchronized null
            }
        }
        working = when (working.type) {
            OrbisSentinelType.RITUAL -> working.copy(policy = working.policy.copy(lastOccurrenceKey = working.policy.dailyDate))
            OrbisSentinelType.AGREEMENT -> working.copy(policy = working.policy.copy(pendingOrdinal =
                (working.policy.consecutiveCount.toLong() + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()))
            OrbisSentinelType.SCREEN_UNLOCK -> {
                val unlockAt = detectRecentScreenUnlock(
                    timeline = facts.deviceTimeline,
                    minScreenOffMs = checkNotNull(working.thresholdMs),
                    baselineMs = maxOf(working.scheduleSinceMs, before.resumedAtMs ?: 0L),
                    lastOccurrenceKey = working.policy.lastOccurrenceKey,
                    nowMs = now,
                )
                working.copy(policy = working.policy.copy(lastOccurrenceKey = unlockAt?.let { "unlock:$it" } ?: working.policy.lastOccurrenceKey))
            }
            OrbisSentinelType.SCREEN_OBSERVATION -> working
            OrbisSentinelType.GEOFENCE, OrbisSentinelType.TOUCH -> working.copy(policy = working.policy.copy(lastOccurrenceKey = facts.eventKey))
            else -> working
        }
        reserve(before, working, eventId, now)
    }

    private fun reserve(before: OrbisSentinelState, old: OrbisSentinelRule, eventId: String, now: Long): OrbisSentinelReservation {
        require(before.executions.none { it.eventId == eventId } && before.historyReceipts.none { it.eventId == eventId }) { "sentinel_event_id_conflict" }
        val scheduled = when {
            old.isAnchoredIntervalRule() -> sentinelIntervalNext(old, before.resumedAtMs).takeIf { it <= now }
            old.type == OrbisSentinelType.ONCE -> old.dueAtMs
            old.type == OrbisSentinelType.RITUAL -> old.policy.dailyScheduledAtMs
            else -> null
        }
        val updated = old.copy(pendingEventId = eventId, pendingSinceMs = now, pendingText = null,
            pendingMasterGeneration = before.masterGeneration,
            policy = old.policy.copy(pendingScheduledAtMs = scheduled,
                lastEvaluatedAtMs = if(old.type == OrbisSentinelType.SCREEN_OBSERVATION) now else old.policy.lastEvaluatedAtMs),
            updatedAtMs = now, lastError = null, lastDiagnostic = null, lastDecisionOutcome = null)
        val execution = OrbisSentinelExecution(eventId, old.id, old.assistantId, old.conversationId,
            old.action, old.notificationLevel, now, scheduledAtMs = scheduled)
        replace(before.copy(executions = before.executions + execution), updated)
        return OrbisSentinelReservation(updated, replay = false)
    }

    /** Freeze the complete outgoing event text before invoking the durable inbox. */
    fun stageEventText(id: String, eventId: String, text: String, observedAtMs: Long? = null): OrbisSentinelRule = synchronized(lock) {
        observedAtMs?.let(::validateTime)
        require(text.isNotBlank() && withinUtf8Limit(text, MAX_TEXT_BYTES)) { "invalid_sentinel_event_text" }
        val before = current()
        val old = pending(before, id, eventId)
        require(before.enabled && old.enabled && !old.pendingBlocked) { "sentinel_event_blocked" }
        if (old.pendingText != null) {
            require(old.pendingText == text) { "sentinel_event_text_conflict" }
            return@synchronized old
        }
        val updated = old.copy(pendingText = text)
        replace(before.copy(executions = before.executions.map {
            if (it.eventId == eventId) it.copy(status = OrbisSentinelExecutionStatus.STAGED, observedAtMs = observedAtMs) else it
        }), updated)
        updated
    }

    /** Acknowledge only after an event inbox has durably accepted this exact event ID. */
    fun completeFire(
        id: String,
        eventId: String,
        now: Long,
        skippedReason: String? = null,
        decisionOutcome: OrbisSentinelDecisionOutcome? = null,
    ): OrbisSentinelRule = synchronized(lock) {
        validateTime(now)
        require(skippedReason == null || isValidErrorCode(skippedReason)) { "invalid_sentinel_error_code" }
        decisionOutcome?.validate()
        val before = current()
        val existing = before.rules.firstOrNull { it.id == id }
        if (existing != null && existing.pendingEventId == null && (before.executions.any {
                it.ruleId == id && it.eventId == eventId && it.status in setOf(
                    OrbisSentinelExecutionStatus.ACCEPTED, OrbisSentinelExecutionStatus.CANCELLED)
            } || before.historyReceipts.any { it.ruleId == id && it.eventId == eventId })) return@synchronized existing
        val old = pending(before, id, eventId)
        require(old.pendingText != null) { "sentinel_event_not_staged" }
        require(now >= checkNotNull(old.pendingSinceMs)) { "invalid_sentinel_completion_time" }
        val once = old.type == OrbisSentinelType.ONCE
        val planned = old.policy.pendingScheduledAtMs
        val missed = if(old.isAnchoredIntervalRule() && planned != null)
            ((now - planned).coerceAtLeast(0) / checkNotNull(old.intervalMs)) else 0L
        val skipped = if(missed > 0) OrbisSentinelExecution(
            eventId = sentinelSkippedEventId(eventId), ruleId = old.id, assistantId = old.assistantId,
            conversationId = old.conversationId, action = old.action, notificationLevel = old.notificationLevel,
            createdAtMs = now, updatedAtMs = now, status = OrbisSentinelExecutionStatus.SKIPPED,
            detail = "missed_intervals_not_replayed", scheduledAtMs = planned!! + old.intervalMs!!,
            scheduledUntilMs = planned + missed * old.intervalMs, skippedCount = missed) else null
        val nextEnabled = old.enabled && !once
        val nextArmed = !once && old.type != OrbisSentinelType.LOW_BATTERY &&
            ((!old.isFlexibleScreenObservation() && old.type in SENTINEL_PERIODIC_TYPES) ||
                old.rearm == OrbisSentinelRearm.AFTER_COOLDOWN)
        val retainedOutcome = if (skippedReason == null) null else decisionOutcome
        val updated = old.copy(
            enabled = nextEnabled,
            armed = nextArmed,
            disabledSinceMs = if (nextEnabled) null else (old.disabledSinceMs ?: now),
            unarmedSinceMs = if (nextArmed) null else (old.unarmedSinceMs ?: now),
            lastFiredAtMs = now,
            lastAcceptedAtMs = if (skippedReason == null) now else old.lastAcceptedAtMs,
            pendingEventId = null, pendingSinceMs = null, pendingText = null,
            pendingMasterGeneration = null,
            pendingBlocked = false, updatedAtMs = now, lastError = skippedReason,
            lastDiagnostic = null,
            lastDecisionOutcome = retainedOutcome,
            policy = old.policy.copy(consecutiveCount = if (old.type == OrbisSentinelType.AGREEMENT && skippedReason == null)
                old.policy.pendingOrdinal ?: old.policy.consecutiveCount else old.policy.consecutiveCount, pendingOrdinal = null,
                pendingScheduledAtMs = null,
                intervalConsumedThroughMs = if(old.isAnchoredIntervalRule() && planned != null)
                    planned + missed * checkNotNull(old.intervalMs) else old.policy.intervalConsumedThroughMs),
        )
        val nextExecs = before.executions.map {
            if (it.eventId == eventId) it.copy(status = if (skippedReason == null) OrbisSentinelExecutionStatus.ACCEPTED
                else OrbisSentinelExecutionStatus.CANCELLED, updatedAtMs = now,
                receivedAtMs = if (skippedReason == null) now else it.receivedAtMs, detail = skippedReason,
                decisionOutcome = if (skippedReason == null) null else (retainedOutcome ?: it.decisionOutcome)) else it
        } + listOfNotNull(skipped)
        val shouldAutoRemoveOnce = once && skippedReason == null && (before.autoCleanCompletedOnce || old.autoDeleteAfterFire)
        // Defer physical deletion until the accepted inbox event completes notification & delivery so
        // sentinelMayDeliver() keeps exact rule/target/generation/manual-delete validation intact.
        val finalRule = if (shouldAutoRemoveOnce) updated.copy(pendingAutoDeleteEventId = eventId) else updated
        replace(before.copy(executions = nextExecs), finalRule)
        finalRule
    }

    /** Explicit reconciliation of an unaccepted/cancelled outbox; never an automatic replay. */
    fun abandonPending(
        id: String,
        eventId: String,
        now: Long,
        reason: String,
        decisionOutcome: OrbisSentinelDecisionOutcome? = null,
    ): OrbisSentinelRule = synchronized(lock) {
        validateTime(now)
        require(isValidErrorCode(reason)) { "invalid_sentinel_error_code" }
        decisionOutcome?.validate()
        val before = current()
        val old = pending(before, id, eventId)
        val updated = old.copy(pendingEventId = null, pendingSinceMs = null, pendingText = null,
            pendingMasterGeneration = null,
            pendingBlocked = false, armed = old.type in SENTINEL_PERIODIC_TYPES && old.type != OrbisSentinelType.INTERVAL,
            updatedAtMs = now, lastError = reason,
            lastDecisionOutcome = decisionOutcome ?: old.lastDecisionOutcome,
            policy = old.policy.copy(pendingOrdinal = null, pendingScheduledAtMs = null,
                intervalConsumedThroughMs = if(old.isAnchoredIntervalRule()) now else old.policy.intervalConsumedThroughMs))
        replace(before.copy(executions = before.executions.map {
            if (it.eventId == eventId) it.copy(status = OrbisSentinelExecutionStatus.CANCELLED,
                updatedAtMs = now, detail = reason,
                decisionOutcome = decisionOutcome ?: it.decisionOutcome) else it
        }), updated)
        updated
    }

    /** Record a bounded reason code without losing the identity needed to reconcile a retry. */
    fun markPendingError(id: String, eventId: String, reason: String): OrbisSentinelRule = synchronized(lock) {
        require(isValidErrorCode(reason)) { "invalid_sentinel_error_code" }
        val before = current()
        val old = pending(before, id, eventId)
        val updated = old.copy(lastError = reason)
        if (updated != old) replace(before.copy(executions = before.executions.map {
            if (it.eventId == eventId) it.copy(detail = reason) else it
        }), updated)
        updated
    }

    /** Diagnostics never create/reserve/complete an occurrence or change its scheduling identity.
     * Ignore stale callers after target edits or occurrence changes. A failure before reservation
     * is still visible on the rule; legacy lastError remains unchanged when reason is null.
     */
    fun recordFailure(id: String, expected: OrbisSentinelBinding, eventId: String?,
        diagnostic: OrbisSentinelDiagnostic, reason: String? = null): OrbisSentinelRule? = synchronized(lock) {
        diagnostic.validate()
        require(reason == null || isValidErrorCode(reason)) { "invalid_sentinel_error_code" }
        val before = current()
        val old = before.rules.firstOrNull { it.id == id } ?: return@synchronized null
        if (old.binding != expected || old.pendingEventId != eventId) return@synchronized null
        val updated = old.copy(lastDiagnostic = diagnostic, lastError = reason ?: old.lastError)
        replace(before.copy(executions = before.executions.map {
            if (eventId != null && it.eventId == eventId && it.ruleId == id)
                it.copy(diagnostic = diagnostic, detail = reason ?: it.detail) else it
        }), updated)
        updated
    }

    /** Runtime calls this only after observing the monitored condition reset. */
    fun rearm(id: String, now: Long): OrbisSentinelRule? = synchronized(lock) {
        validateTime(now)
        val before = current()
        val old = before.rules.firstOrNull { it.id == id } ?: return@synchronized null
        if (old.pendingEventId != null || old.type == OrbisSentinelType.ONCE || old.armed) return@synchronized old
        val updated = old.copy(armed = true, unarmedSinceMs = null, updatedAtMs = now)
        replace(before, updated)
        updated
    }

    private fun owned(value: OrbisSentinelState, id: String, expected: OrbisSentinelBinding): OrbisSentinelRule {
        validateId(id)
        validateBinding(expected)
        return checkNotNull(value.rules.firstOrNull { it.id == id }) { "sentinel_rule_missing" }.also {
            require(it.binding == expected) { "sentinel_target_mismatch" }
        }
    }

    private fun pending(value: OrbisSentinelState, id: String, eventId: String): OrbisSentinelRule {
        validateId(id)
        validateEventId(eventId)
        return checkNotNull(value.rules.firstOrNull { it.id == id }) { "sentinel_rule_missing" }.also {
            require(it.pendingEventId == eventId) { "sentinel_pending_event_mismatch" }
        }
    }

    private fun replace(before: OrbisSentinelState, rule: OrbisSentinelRule) {
        commit(before.copy(rules = before.rules.map { if (it.id == rule.id) rule else it }))
    }

    private fun current(): OrbisSentinelState = load().also { mutable.value = it }

    /** Human-only. Enabling retention does not change any rule or replay historical events. */
    fun setHistoryRetention(automatic: Boolean, keepDays: Int): OrbisSentinelState = synchronized(lock) {
        historyCutoff(0, keepDays)
        val before = current()
        commitIfChanged(before, before.copy(historyRetention = before.historyRetention.copy(automatic = automatic, keepDays = keepDays)))
    }

    fun markHistoryAttempt(now: Long) = synchronized(lock) {
        validateTime(now)
        val before = current()
        commitIfChanged(before, before.copy(historyRetention = before.historyRetention.copy(lastAttemptAt = now)))
    }

    fun markReceiptPruneAttempt(now: Long) = synchronized(lock) {
        validateTime(now)
        val before = current()
        commitIfChanged(before, before.copy(historyRetention = before.historyRetention.copy(lastReceiptPruneAt = now)))
    }

    private fun retainRecentHistoryReceipts(
        receipts: List<OrbisSentinelHistoryReceipt>,
        now: Long,
        receiptKeepDays: Int = ORBIS_HISTORY_RECEIPT_RETENTION_DAYS,
    ): List<OrbisSentinelHistoryReceipt> {
        val cutoff = historyCutoff(now, receiptKeepDays)
        if (cutoff <= 0L) return receipts
        return receipts.filter { receipt ->
            val recorded = receipt.recordedAtMs
            recorded != null && recorded >= cutoff
        }
    }

    /** Prunes archived history receipts older than [keepDays] (including legacy untimestamped receipts). */
    fun pruneExpiredHistoryReceipts(
        now: Long,
        keepDays: Int = ORBIS_HISTORY_RECEIPT_RETENTION_DAYS,
    ): Int = synchronized(lock) {
        validateTime(now)
        val before = current()
        val kept = retainRecentHistoryReceipts(before.historyReceipts, now, keepDays)
        val removed = before.historyReceipts.size - kept.size
        if (removed > 0) {
            commit(before.copy(historyReceipts = kept))
        }
        removed
    }

    private fun historyCandidates(before: OrbisSentinelState, cutoff: Long, completedEventIds: Set<OrbisHistoryCompletion>): List<OrbisSentinelExecution> {
        val pending = before.rules.mapNotNull { it.pendingEventId }.toSet()
        return before.executions.filter { it.eventId !in pending && it.createdAtMs < cutoff && it.updatedAtMs < cutoff &&
            (it.status in setOf(OrbisSentinelExecutionStatus.CANCELLED, OrbisSentinelExecutionStatus.SKIPPED) ||
                it.status == OrbisSentinelExecutionStatus.ACCEPTED &&
                    OrbisHistoryCompletion("native_sentinel.${it.ruleId}", it.eventId, it.assistantId, it.conversationId) in completedEventIds) }
    }

    fun historyPreview(now: Long, keepDays: Int, completedEventIds: Set<OrbisHistoryCompletion>): OrbisHistoryPreview = synchronized(lock) {
        val before = current()
        val found = historyCandidates(before, historyCutoff(now, keepDays), completedEventIds)
        OrbisHistoryPreview(found.size, before.executions.size - found.size, json.encodeToString(before).toByteArray().size)
    }

    fun cleanHistory(now: Long, keepDays: Int, completedEventIds: Set<OrbisHistoryCompletion>, operationId: String): OrbisHistoryCleanupReceipt = synchronized(lock) {
        require(runCatching { UUID.fromString(operationId).toString() == operationId }.getOrDefault(false)) { "invalid_cleanup_operation" }
        val before = current()
        before.lastCleanup?.takeIf { it.operationId == operationId }?.let { return@synchronized it }
        val found = historyCandidates(before, historyCutoff(now, keepDays), completedEventIds)
        val ids = found.map { it.eventId }.toSet()
        val combinedReceipts = before.historyReceipts + found.map {
            OrbisSentinelHistoryReceipt(
                eventId = it.eventId,
                ruleId = it.ruleId,
                status = it.status,
                recordedAtMs = maxOf(it.updatedAtMs, it.createdAtMs),
            )
        }
        val retainedReceipts = retainRecentHistoryReceipts(combinedReceipts, now)
        val after = before.copy(
            executions = before.executions.filterNot { it.eventId in ids },
            historyReceipts = retainedReceipts,
            historyRetention = if (historyCutoff(now, ORBIS_HISTORY_RECEIPT_RETENTION_DAYS) > 0L) {
                before.historyRetention.copy(lastReceiptPruneAt = now)
            } else {
                before.historyRetention
            },
        )
        var result = OrbisHistoryCleanupReceipt(operationId, found.size, after.executions.size, before.executions.size - found.size,
            json.encodeToString(before).toByteArray().size, 0, now)
        repeat(3) { result = result.copy(bytesAfter = json.encodeToString(after.copy(lastCleanup = result)).toByteArray().size) }
        commit(after.copy(lastCleanup = result))
        result
    }

    private fun load(): OrbisSentinelState {
        val fp = fingerprint?.invoke()
        val cached = cachedState
        if (fp != null && fp == cachedFingerprint && cached != null) {
            return cached
        }
        val encoded = read() ?: run {
            check(!seenPersisted) { "sentinel_store_disappeared" }
            cachedFingerprint = null
            cachedRaw = null
            cachedState = null
            return OrbisSentinelState()
        }
        if (cached != null && encoded == cachedRaw) {
            cachedFingerprint = fp
            return cached
        }
        require(withinUtf8Limit(encoded, MAX_BYTES)) { "sentinel_store_too_large" }
        return json.decodeFromString<OrbisSentinelState>(encoded).also {
            validateState(it)
            seenPersisted = true
            cachedRaw = encoded
            cachedState = it
            cachedFingerprint = fp
        }
    }

    private fun commitIfChanged(before: OrbisSentinelState, after: OrbisSentinelState): OrbisSentinelState {
        if (after != before) commit(after)
        return after
    }

    private fun commit(value: OrbisSentinelState) {
        validateState(value)
        val encoded = json.encodeToString(value)
        require(withinUtf8Limit(encoded, MAX_BYTES)) { "sentinel_store_too_large" }
        // Invalidate before writing so any failure after committing forces a fresh storage read.
        cachedFingerprint = null
        cachedRaw = null
        cachedState = null
        write(encoded)
        if (read() != encoded) throw IOException("sentinel_store_verify_failed")
        seenPersisted = true
        cachedRaw = encoded
        cachedState = value
        cachedFingerprint = fingerprint?.invoke()
        mutable.value = value
    }

    private fun validateState(value: OrbisSentinelState) {
        validateSentinelAddress(value.addressSettings.name, allowEmpty = !value.addressSettings.enabled)
        require(value.version == 1) { "sentinel_store_version_unsupported" }
        require(value.masterGeneration >= 0) { "invalid_sentinel_master_generation" }
        value.masterChangedAtMs?.let(::validateTime)
        value.resumedAtMs?.let(::validateTime)
        historyCutoff(0, value.historyRetention.keepDays)
        value.historyRetention.lastAttemptAt?.let(::validateTime)
        value.historyRetention.lastReceiptPruneAt?.let(::validateTime)
        val seenEventIds = HashSet<String>(value.executions.size + value.historyReceipts.size + 1)
        value.executions.forEach {
            require(seenEventIds.add(it.eventId)) { "sentinel_duplicate_execution" }
        }
        value.historyReceipts.forEach {
            require(seenEventIds.add(it.eventId)) { "sentinel_duplicate_execution" }
            validateEventId(it.eventId); validateId(it.ruleId)
            it.recordedAtMs?.let(::validateTime)
            require(
                it.status == OrbisSentinelExecutionStatus.ACCEPTED ||
                    it.status == OrbisSentinelExecutionStatus.CANCELLED ||
                    it.status == OrbisSentinelExecutionStatus.SKIPPED,
            ) { "invalid_history_receipt" }
        }
        val seenRuleIds = HashSet<String>(value.rules.size + 1)
        val seenPendingIds = HashSet<String>()
        value.rules.forEach { rule ->
            require(seenRuleIds.add(rule.id)) { "sentinel_duplicate_rule" }
            rule.pendingEventId?.let { pendingId ->
                require(seenPendingIds.add(pendingId)) { "sentinel_duplicate_pending_event" }
            }
        }
        value.executions.forEach {
            validateEventId(it.eventId); validateId(it.ruleId); validateBinding(it.binding)
            validateTime(it.createdAtMs); validateTime(it.updatedAtMs)
            it.scheduledAtMs?.let(::validateTime); it.observedAtMs?.let(::validateTime)
            it.receivedAtMs?.let(::validateTime); it.scheduledUntilMs?.let(::validateTime)
            require(it.skippedCount >= 0 && (it.status != OrbisSentinelExecutionStatus.SKIPPED ||
                it.skippedCount > 0 && it.scheduledAtMs != null && it.scheduledUntilMs != null &&
                    it.scheduledUntilMs >= it.scheduledAtMs)) { "invalid_sentinel_skip_receipt" }
            it.diagnostic?.validate()
            it.decisionOutcome?.validate()
            require(it.detail == null || isValidErrorCode(it.detail)) { "invalid_sentinel_error_code" }
        }
        value.rules.forEach(::validateRule)
        if (seenPendingIds.isNotEmpty()) {
            val executionsByEventId = HashMap<String, OrbisSentinelExecution>(value.executions.size + 1)
            value.executions.forEach { executionsByEventId[it.eventId] = it }
            value.rules.forEach { rule ->
                val pendingId = rule.pendingEventId ?: return@forEach
                val receipt = executionsByEventId[pendingId]
                require(receipt != null && receipt.ruleId == rule.id && receipt.binding == rule.binding &&
                    receipt.action == rule.action && receipt.notificationLevel == rule.notificationLevel &&
                    (receipt.status == OrbisSentinelExecutionStatus.PENDING ||
                        receipt.status == OrbisSentinelExecutionStatus.STAGED ||
                        receipt.status == OrbisSentinelExecutionStatus.BLOCKED)) { "sentinel_pending_receipt_mismatch" }
            }
        }
    }

    private fun validateRule(rule: OrbisSentinelRule) {
        validateId(rule.id)
        validateBinding(rule.binding)
        require(rule.name.length <= 120) { "invalid_sentinel_name" }
        rule.profileGroup?.let { group ->
            require(isValidProfileGroup(group)) { "invalid_sentinel_profile_group" }
        }
        require(!rule.autoDeleteAfterFire || rule.type == OrbisSentinelType.ONCE) { "invalid_sentinel_auto_delete" }
        require(rule.pendingAutoDeleteEventId == null || rule.type == OrbisSentinelType.ONCE) { "invalid_sentinel_auto_delete" }
        require((rule.type in SENTINEL_SYSTEM_TYPES || rule.prompt.isNotBlank()) &&
            withinUtf8Limit(rule.prompt, MAX_TEXT_BYTES)) { "invalid_sentinel_prompt" }
        validateNativeConfiguration(rule)
        validateTime(rule.createdAtMs)
        validateTime(rule.updatedAtMs)
        validateTime(rule.scheduleSinceMs)
        rule.lastFiredAtMs?.let(::validateTime)
        rule.lastAcceptedAtMs?.let(::validateTime)
        require(rule.cooldownMs in 0..MAX_TIME) { "invalid_sentinel_cooldown" }
        when (rule.type) {
            OrbisSentinelType.ONCE -> require(rule.dueAtMs != null && rule.dueAtMs in 1..MAX_TIME &&
                rule.intervalMs == null && rule.thresholdMs == null && rule.appPackage == null) { "invalid_sentinel_once" }
            OrbisSentinelType.INTERVAL -> require(rule.intervalMs != null && rule.intervalMs in 1..MAX_TIME &&
                rule.dueAtMs == null && rule.thresholdMs == null && rule.appPackage == null) { "invalid_sentinel_interval" }
            OrbisSentinelType.CHAT_IDLE, OrbisSentinelType.CHAT_LEFT -> require(
                rule.thresholdMs != null && rule.thresholdMs in 1..MAX_TIME && rule.intervalMs == null &&
                    rule.dueAtMs == null && rule.appPackage == null) { "invalid_sentinel_chat_condition" }
            OrbisSentinelType.APP_USAGE -> require(rule.thresholdMs != null && rule.thresholdMs in 1..MAX_TIME &&
                rule.intervalMs == null && rule.dueAtMs == null && rule.appPackage != null &&
                isValidPackageName(rule.appPackage)) { "invalid_sentinel_app_condition" }
            OrbisSentinelType.RITUAL, OrbisSentinelType.LOW_BATTERY, OrbisSentinelType.GEOFENCE, OrbisSentinelType.TOUCH -> require(
                rule.intervalMs == null && rule.thresholdMs == null && rule.dueAtMs == null && rule.appPackage == null) { "invalid_sentinel_native_shape" }
            OrbisSentinelType.SCREEN_OBSERVATION -> if (rule.isFlexibleScreenObservation()) {
                require(rule.intervalMs == null && rule.thresholdMs == null && rule.dueAtMs == null && rule.appPackage == null &&
                    (rule.leaveOrbisThresholdMs != null || rule.chatIdleThresholdMs != null)) { "invalid_sentinel_native_shape" }
            } else {
                require(rule.intervalMs != null && rule.thresholdMs == null &&
                    rule.dueAtMs == null && rule.appPackage == null) { "invalid_sentinel_native_shape" }
            }
            OrbisSentinelType.AGREEMENT, OrbisSentinelType.SCREEN_UNLOCK, OrbisSentinelType.NIGHT_USAGE, OrbisSentinelType.SCREEN_ON -> require(
                rule.thresholdMs != null && rule.thresholdMs in 1..MAX_TIME && rule.intervalMs == null &&
                    rule.dueAtMs == null && rule.appPackage == null) { "invalid_sentinel_native_shape" }
        }
        rule.disabledSinceMs?.let(::validateTime)
        rule.unarmedSinceMs?.let(::validateTime)
        rule.pendingRelaxation?.let {
            validateTime(it.requestedAtMs); validateTime(it.effectiveAtMs)
            require(it.action in setOf("disable", "relax", "delete")) { "invalid_sentinel_relaxation" }
            validateSentinelRefusalConfig(it.targetRefusalConfig)
        }
        require((rule.pendingEventId == null) == (rule.pendingSinceMs == null)) { "invalid_sentinel_pending_state" }
        require(rule.pendingMasterGeneration == null || (rule.pendingEventId != null && rule.pendingMasterGeneration >= 0)) {
            "invalid_sentinel_pending_generation"
        }
        require(!rule.pendingBlocked || rule.pendingEventId != null) { "invalid_sentinel_pending_state" }
        rule.pendingEventId?.let(::validateEventId)
        rule.pendingSinceMs?.let(::validateTime)
        require(rule.pendingText == null || (rule.pendingEventId != null && rule.pendingText.isNotBlank() &&
            withinUtf8Limit(rule.pendingText, MAX_TEXT_BYTES))) { "invalid_sentinel_pending_text" }
        rule.lastDiagnostic?.validate()
        rule.lastDecisionOutcome?.validate()
        require(rule.lastError == null || isValidErrorCode(rule.lastError)) { "invalid_sentinel_error_code" }
        rule.policy.pendingScheduledAtMs?.let(::validateTime)
        rule.policy.intervalConsumedThroughMs?.let(::validateTime)
        require(rule.policy.pendingScheduledAtMs == null || rule.pendingEventId != null) { "invalid_sentinel_pending_schedule" }
        rule.policy.dailyScheduledAtMs?.let(::validateTime)
        rule.policy.lastEvaluatedAtMs?.let(::validateTime)
        rule.policy.lastHumanMessageMs?.let(::validateTime)
        require(rule.policy.consecutiveCount >= 0 && (rule.policy.pendingOrdinal == null ||
            (rule.policy.pendingOrdinal > 0 && rule.pendingEventId != null))) { "invalid_sentinel_policy_state" }
        require((rule.policy.dailyDate == null) == (rule.policy.dailyScheduledAtMs == null)) { "invalid_sentinel_policy_state" }
        rule.policy.dailyDate?.let { require(runCatching { java.time.LocalDate.parse(it) }.isSuccess) { "invalid_sentinel_policy_state" } }
        rule.policy.dailyTimezone?.let { require(runCatching { java.time.ZoneId.of(it) }.isSuccess) { "invalid_sentinel_policy_state" } }
        require(rule.policy.lastOccurrenceKey == null || rule.policy.lastOccurrenceKey.length <= 256) { "invalid_sentinel_policy_state" }
    }

    private fun validateBinding(binding: OrbisSentinelBinding) {
        require(isCanonicalUuid(binding.assistantId) && isCanonicalUuid(binding.conversationId)) {
            "invalid_sentinel_binding"
        }
    }

    private fun validateId(id: String) {
        require(isValidId(id)) { "invalid_sentinel_rule_id" }
    }

    private fun validateEventId(id: String) {
        require(isValidEventId(id)) { "invalid_sentinel_event_id" }
    }

    private fun validateTime(value: Long) {
        require(value in 0..MAX_TIME) { "invalid_sentinel_time" }
    }

    companion object {
        val LOCK = Any()
        const val MAX_TEXT_BYTES = 64 * 1024
        const val MAX_BYTES = 8 * 1024 * 1024
        private const val MAX_TIME = 253402300799999L

        private fun isAsciiLetter(c: Char): Boolean = c in 'A'..'Z' || c in 'a'..'z'
        private fun isAsciiAlnum(c: Char): Boolean = isAsciiLetter(c) || c in '0'..'9'
        private fun isAsciiHex(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

        private fun withinUtf8Limit(value: String, maxBytes: Int): Boolean {
            if (value.length > maxBytes) return false
            if (value.length <= maxBytes / 3) return true
            return value.toByteArray(Charsets.UTF_8).size <= maxBytes
        }

        private fun isValidId(id: String): Boolean {
            val len = id.length
            if (len !in 1..128 || !isAsciiAlnum(id[0])) return false
            for (i in 1 until len) {
                val c = id[i]
                if (!isAsciiAlnum(c) && c != '_' && c != '-') return false
            }
            return true
        }

        private fun isValidEventId(id: String): Boolean {
            val len = id.length
            if (len !in 1..180 || !isAsciiAlnum(id[0])) return false
            for (i in 1 until len) {
                val c = id[i]
                if (!isAsciiAlnum(c) && c != ':' && c != '.' && c != '_' && c != '-') return false
            }
            return true
        }

        private fun isValidErrorCode(code: String): Boolean {
            val len = code.length
            if (len !in 1..96 || !isAsciiLetter(code[0])) return false
            for (i in 1 until len) {
                val c = code[i]
                if (!isAsciiAlnum(c) && c != '_') return false
            }
            return true
        }

        private fun isValidPackageName(pkg: String): Boolean {
            val len = pkg.length
            if (len < 3) return false
            var segments = 0
            var i = 0
            while (i < len) {
                if (!isAsciiLetter(pkg[i])) return false
                i++
                while (i < len && pkg[i] != '.') {
                    val c = pkg[i]
                    if (!isAsciiAlnum(c) && c != '_') return false
                    i++
                }
                segments++
                if (i < len) {
                    if (i == len - 1) return false
                    i++
                }
            }
            return segments >= 2
        }

        private fun isCanonicalUuid(value: String): Boolean {
            if (value.length != 36) return false
            if (value[8] != '-' || value[13] != '-' || value[18] != '-' || value[23] != '-') return false
            for (i in 0 until 36) {
                if (i == 8 || i == 13 || i == 18 || i == 23) continue
                if (!isAsciiHex(value[i])) return false
            }
            return true
        }

        internal fun isValidProfileGroup(value: String): Boolean =
            value.isNotBlank() &&
                value == value.trim() &&
                value.length <= 40 &&
                value.none { it.isISOControl() || it == '\n' || it == '\r' }
    }
}

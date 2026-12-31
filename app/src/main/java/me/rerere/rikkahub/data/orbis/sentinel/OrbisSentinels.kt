package me.rerere.rikkahub.data.orbis.sentinel

import android.content.Context
import android.util.AtomicFile
import android.util.Base64
import com.lover.connect.CompanionNativeTools
import com.lover.connect.CompanionHostEvents
import com.lover.connect.CompanionHostEvent
import com.lover.connect.CompanionHostEventResult
import com.lover.connect.CompanionSentinelRuntime
import com.lover.connect.LocationSafetyUploader
import com.lover.connect.McpService
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.orbis.OrbisEventBinding
import me.rerere.rikkahub.data.orbis.OrbisEventCancelledBeforeAcceptException
import me.rerere.rikkahub.data.orbis.OrbisIncomingEvent
import me.rerere.rikkahub.data.orbis.OrbisInboxEvent
import me.rerere.rikkahub.data.orbis.isNativeSentinelSource
import me.rerere.rikkahub.data.orbis.lastWakeAt
import me.rerere.rikkahub.data.orbis.isDue
import me.rerere.rikkahub.data.orbis.isReceiptPruneDue
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.OrbisSentinelService
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

data class OrbisSentinelRuntimeState(val running: Boolean = false, val error: String? = null,
    val diagnostic: OrbisSentinelDiagnostic? = null)

/** One device-local owner. Human master control is deliberately absent from AI tool interfaces. */
class OrbisSentinels private constructor(private val context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "orbis-sentinel-rules-v1.json"))
    val rules = OrbisSentinelRuleStore(
        read = { readSentinelAtomicText(file.baseFile) { file.openRead() } },
        write = { writeAtomic(file, it.toByteArray(Charsets.UTF_8)) },
        fingerprint = { sentinelAtomicFileFingerprint(file.baseFile) },
    )
    private val mutableRuntime = MutableStateFlow(OrbisSentinelRuntimeState())
    val runtimeState = mutableRuntime.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tickMutex = Mutex()
    private val usage = OrbisSentinelUsage(context)
    private val retryAfter = mutableMapOf<String, Long>()
    /** Guarded by tickMutex; slow small-L work must not stall touch/clock/phone observations. */
    private val observing = mutableSetOf<String>()
    val proactive = atomicStore("orbis-proactive-decision-v1.json", ::ProactiveDecisionStore)
    private val deciding = mutableSetOf<String>()
    private data class DeferredRefusableChoice(
        val eventId: String,
        val choice: HiddenWakeupChoice,
        val invariantFingerprint: String,
    )
    /** Holds post-judgment PAT choices deferred solely because reasoning optimization started; never re-judges. */
    private val deferredRefusableChoices = java.util.concurrent.ConcurrentHashMap<String, DeferredRefusableChoice>()
    private val proactiveRunner = ProactiveDecisionRunner(context)
    private val ingress = atomicStoreWithFingerprint("orbis-sentinel-ingress-v1.json", ::OrbisSentinelIngressStore)
    private val locations = atomicStoreWithFingerprint("orbis-sentinel-locations-v1.json", ::OrbisSentinelLocationStore)
    private val ownership = context.getSharedPreferences("orbis_sentinel_transport", Context.MODE_PRIVATE)
    private val deviceEvents by lazy {
        val deviceFile = AtomicFile(File(context.noBackupFilesDir, "orbis-device-connections-v1.json"))
        me.rerere.rikkahub.data.orbis.DeviceEventRegistry(read = {
            if (deviceFile.baseFile.exists()) deviceFile.openRead().bufferedReader().use { it.readText() } else null
        }, write = { error("device_registry_read_only") })
    }
    private var companionRegistration: AutoCloseable? = null
    private var companionSources = emptySet<String>()
    private val nightUsageAccumulators = mutableMapOf<String, OrbisNightUsageAccumulator>()

    init {
        runCatching {
            me.rerere.rikkahub.data.orbis.body.OrbisBodyDeviceObserver.get(context).addTransitionListener {
                scope.launch {
                    val s = runCatching { rules.refresh() }.getOrNull() ?: return@launch
                    if (s.enabled && s.rules.any {
                            it.enabled && (it.type == OrbisSentinelType.SCREEN_UNLOCK || it.isFlexibleScreenObservation())
                        }
                    ) {
                        runCatching { tick() }
                    }
                }
            }
        }
    }

    private fun <T> atomicStore(name: String, factory: (() -> String?, (String) -> Unit) -> T): T {
        val target = AtomicFile(File(context.noBackupFilesDir, name))
        return factory({ readSentinelAtomicText(target.baseFile) { target.openRead() } },
            { writeAtomic(target, it.toByteArray(Charsets.UTF_8)) })
    }

    private fun <T> atomicStoreWithFingerprint(
        name: String,
        factory: (() -> String?, (String) -> Unit, () -> Any?) -> T,
    ): T {
        val target = AtomicFile(File(context.noBackupFilesDir, name))
        return factory(
            { readSentinelAtomicText(target.baseFile) { target.openRead() } },
            { writeAtomic(target, it.toByteArray(Charsets.UTF_8)) },
            { sentinelAtomicFileFingerprint(target.baseFile) },
        )
    }

    /** Technical ownership is sticky: pausing/deleting a native rule never re-enables VPS fallback. */
    @Synchronized private fun syncCompanionOwnership(state: OrbisSentinelState) {
        // An enabled native geofence consumes the independent location outbox. The shared
        // legacy visual timer also owns battery/night reminders, so unrelated native rules
        // must not claim that producer without the separate persistent cutover decision.
        val owned = sentinelOwnedSources(
            ownership.getStringSet("owned_sources", emptySet()).orEmpty(),
            ownership.getBoolean("native_all_lc", false), CompanionHostEvents.KNOWN_SOURCES,
            state,
        )
        if (owned != ownership.getStringSet("owned_sources", emptySet()).orEmpty())
            check(ownership.edit().putStringSet("owned_sources", owned).commit()) { "sentinel_ownership_save_failed" }
        if (owned != companionSources) {
            val registration = CompanionHostEvents.install(owned) { event ->
                runBlocking(Dispatchers.IO) { acceptCompanionEvent(event) }
            }
            companionRegistration?.close()
            companionRegistration = registration
            companionSources = owned
            McpService.refreshEyesTimer()
        }
        CompanionSentinelRuntime.setPhoneObservationEnabled(context, state.enabled && state.rules.any {
            it.enabled && it.type in PHONE_RULES
        })
        if (CompanionHostEvents.LC_LOCATION in owned) LocationSafetyUploader.trigger(context)
    }

    fun setHumanEnabled(enabled: Boolean) {
        val changed = rules.setHumanEnabled(enabled, System.currentTimeMillis())
        if (!enabled) scope.launch {
            runCatching { GlobalContext.get().get<ChatService>().pauseOrbisAutomaticWakes(changed.masterGeneration) }
        }
        reschedule()
    }

    /** Human settings UI only: toggle auto-removing ONCE rules after genuine accepted completion. */
    fun setAutoCleanCompletedOnce(enabled: Boolean) {
        rules.setAutoCleanCompletedOnce(enabled)
    }

    private fun activeInboxSentinelEvents(): List<OrbisInboxEvent> = runCatching {
        GlobalContext.get().get<ChatService>().orbisEvents.inbox.state.value.events.filter { ev ->
            isNativeSentinelSource(ev.source) && ev.state in setOf("accepted", "queued", "generating", "pending_tool")
        }
    }.getOrDefault(emptyList())

    private fun activeInboxRuleIds(): Set<String> = activeInboxSentinelEvents()
        .map { it.source.removePrefix("native_sentinel.") }
        .toSet()

    /** Finalizes deferred ONCE rule auto-deletion and reconciles geofence initial receipts. */
    fun finalizeAutoCleanForEvent(event: OrbisInboxEvent) {
        if (!isNativeSentinelSource(event.source)) return
        if (event.eventId.startsWith("geo:") &&
            event.state in setOf("unknown", "failed", "target_invalid", "suppressed", "skipped")
        ) {
            runCatching { locations.reconcileDeliveredReceipt(event.eventId, event.state) }
        }
        val terminal = event.state in setOf("replied", "suppressed", "skipped", "failed", "target_invalid") ||
            (!event.wake && event.state == "displayed")
        if (!terminal) return
        val ruleId = event.source.removePrefix("native_sentinel.")
        runCatching { rules.finalizeAutoClean(ruleId, event.eventId) }
    }

    /** Reconciles any deferred ONCE auto-delete rules whose inbox events are already terminal. */
    fun pruneCompletedAutoClean() {
        val activeIds = activeInboxSentinelEvents().map { it.eventId }.toSet()
        runCatching { rules.pruneCompletedAutoClean(activeIds) }
    }

    /** Human-confirmed batch removal of inactive/completed/invalid rules; execution history is retained. */
    suspend fun deleteRulesBatch(ruleIds: Collection<String>): Int {
        val removed = tickMutex.withLock {
            val state = rules.refresh()
            val requested = ruleIds.toSet()
            state.rules.filter { it.id in requested && !it.topicReminder && it.pendingBlocked }.forEach(::settlePending)
            val activeRuleIds = activeInboxRuleIds()
            rules.deleteBatch(requested, nowMs = System.currentTimeMillis(), activeInboxRuleIds = activeRuleIds).size
        }
        if (removed > 0) reschedule()
        return removed
    }

    /** Configuration edits wait for the producer, then reconcile without replaying old work. */
    suspend fun prepareRuleEdit(id: String, binding: OrbisSentinelBinding) = tickMutex.withLock {
        val rule = rules.get(id) ?: return@withLock
        require(rule.binding == binding) { "sentinel_target_mismatch" }
        settlePending(rule)
    }

    suspend fun withRuleEdit(id: String, binding: OrbisSentinelBinding,
        edit: () -> OrbisSentinelRule?): OrbisSentinelRule? {
        val result = tickMutex.withLock {
            val rule = rules.get(id) ?: error("sentinel_rule_missing")
            require(rule.binding == binding) { "sentinel_target_mismatch" }
            settlePending(rule)
            edit()
        }
        return result
    }

    /**
     * Human one-tap mutually-exclusive schedule profile switch for one assistant.
     * Performs preflight validation inside [OrbisSentinelRuleStore.switchProfileGroup] first so
     * non-existent/expired targets are a clean no-op and re-selecting the active group never cancels
     * in-flight pending events of already-enabled rules.
     */
    suspend fun switchProfileGroup(assistantId: String, activeGroup: String): SentinelProfileSwitchResult {
        val result = tickMutex.withLock {
            rules.refresh()
            val switched = rules.switchProfileGroup(assistantId, activeGroup, System.currentTimeMillis())
            if (switched.switched) {
                rules.refresh().rules.filter {
                    it.assistantId == assistantId && !it.topicReminder && !it.profileGroup.isNullOrBlank() &&
                        it.profileGroup != switched.activeGroup && it.pendingBlocked
                }.forEach(::settlePending)
            }
            switched
        }
        if (result.switched) reschedule()
        return result
    }

    /** Human-confirmed batch rebind of eligible rules from stale windows to an existing target window of the same assistant. */
    suspend fun rebindRulesToConversation(
        assistantId: String,
        targetConversationId: String,
        ruleIds: Collection<String>,
    ): Int {
        val targetBinding = OrbisSentinelBinding(assistantId, targetConversationId)
        require(targetAvailable(targetBinding)) { "sentinel_target_unavailable" }
        var moved = 0
        val now = System.currentTimeMillis()
        val idSet = ruleIds.toSet()
        tickMutex.withLock {
            val state = rules.refresh()
            state.rules.filter {
                it.id in idSet && it.assistantId == assistantId && !it.topicReminder && it.plugin == null && it.conversationId != targetConversationId
            }.forEach { rule ->
                settlePending(rule)
                val fresh = rules.get(rule.id) ?: return@forEach
                if (fresh.assistantId == assistantId && fresh.conversationId != targetConversationId && fresh.pendingEventId == null) {
                    rules.rebind(fresh.id, fresh.binding, targetBinding, now)
                    moved++
                }
            }
        }
        if (moved > 0) reschedule()
        return moved
    }

    private fun settlePending(rule: OrbisSentinelRule) {
        val pending = rule.pendingEventId ?: return
        if (deferredRefusableChoices[rule.id]?.eventId == pending) {
            deferredRefusableChoices.remove(rule.id)
        }
        val chat = GlobalContext.get().get<ChatService>()
        val receipt = sentinelStep(SentinelFailureStage.RECEIPT) { chat.orbisEvents.inbox.receipt("native_sentinel.${rule.id}", pending) }
        if (receipt != null && receipt.state != "suppressed" && rule.pendingText != null) {
            sentinelStep(SentinelFailureStage.COMPLETE) { rules.completeFire(rule.id, pending, System.currentTimeMillis(),
                skippedReason = if (receipt.state == "skipped") receipt.error ?: "wake_admission_changed" else null) }
        } else {
            rules.abandonPending(rule.id, pending, System.currentTimeMillis(), "pending_cancelled_without_replay")
            rules.rearm(rule.id, System.currentTimeMillis())
        }
    }

    fun hasScheduledWork(state: OrbisSentinelState = rules.refresh()): Boolean {
        return state.enabled && (state.rules.any { it.enabled } || me.rerere.rikkahub.data.orbis.body.BodyDriveHost.get(context).hasActiveRules())
    }

    fun reschedule() {
        val state = rules.refresh()
        syncCompanionOwnership(state)
        scope.launch { tickMutex.withLock { rules.refresh().rules.filter { it.pendingBlocked }.forEach(::settlePending) } }
        if (hasScheduledWork(state)) {
            if (!OrbisSentinelService.start(context)) setRuntime(false, "background_start_not_allowed")
        } else {
            OrbisSentinelService.stop(context)
            setRuntime(false, null)
        }
    }

    fun setRuntime(running: Boolean, error: String?, diagnostic: OrbisSentinelDiagnostic? = null) {
        mutableRuntime.value = OrbisSentinelRuntimeState(running, error, diagnostic)
    }

    /** Best-effort failure facts must not replace the original outcome or create a retry. */
    private fun recordFailure(initial: OrbisSentinelRule, error: Throwable,
        legacyReason: String? = null, fallback: SentinelFailureStage = SentinelFailureStage.SCHEDULER) {
        val diagnostic = sentinelFailureDiagnostic(error, fallback)
        logSentinelFailureDiagnostic(initial.id, diagnostic, error)
        runCatching {
            val current = rules.get(initial.id)?.takeIf { it.binding == initial.binding } ?: return@runCatching
            // Async observations/preflight may finish after a pause/edit settled their occurrence.
            // Keep the global code-only failure, but never attach it to a newer pending event.
            if (initial.pendingEventId != null && current.pendingEventId != initial.pendingEventId) return@runCatching
            rules.recordFailure(current.id, current.binding, current.pendingEventId, diagnostic,
                legacyReason.takeIf { current.pendingEventId != null })
        }
        setRuntime(true, "rule_failed_check_execution_records", diagnostic)
    }

    /** Bounded metadata lookup; do not load every message when listing rule destinations. */
    suspend fun targetAvailable(binding: OrbisSentinelBinding): Boolean = sentinelStep(SentinelFailureStage.TARGET) {
        GlobalContext.get().get<ConversationRepository>().getConversationSummaryOfAssistant(
            Uuid.parse(binding.conversationId), Uuid.parse(binding.assistantId),
        )?.let { !it.isConsultation } == true
    }

    // Caller holds tickMutex. A deleted target must be visible without inventing a wake or
    // transferring old pending work into a newly selected conversation.
    private fun recordTargetAvailability(rule: OrbisSentinelRule, available: Boolean): Boolean = sentinelStep(SentinelFailureStage.TARGET) {
        if (!available) settlePending(rule)
        val alreadyRecorded = if (!available) rule.lastError == "target_conversation_unavailable"
            else rule.lastError != "target_conversation_unavailable"
        if (!alreadyRecorded) rules.recordTargetAvailability(rule.id, rule.binding, available)
        available
    }

    /** Also applied to legacy ingress, and rechecked immediately before generation. */
    fun mayDeliver(event: OrbisInboxEvent): Boolean {
        // A human grants each external device independently. Recheck revocation before dispatch.
        if (me.rerere.rikkahub.data.orbis.isDeviceEventSource(event.source)) return runCatching {
            deviceEvents.permits(event.source, OrbisEventBinding(event.assistantId, event.conversationId), event.wake)
        }.getOrDefault(false)
        if (event.externalChat != null)
            return me.rerere.rikkahub.data.orbis.plugins.externalChatPluginAllowed(context, event)
        if (me.rerere.rikkahub.data.orbis.isBodyDriveEventSource(event.source))
            return sentinelMayDeliver(rules.refresh(), event) && me.rerere.rikkahub.data.orbis.body.BodyDriveHost.get(context).accepts(event)
        if (me.rerere.rikkahub.data.orbis.isHumanPatEventSource(event.source)) return true
        if (me.rerere.rikkahub.data.orbis.isAppLockUnlockEventSource(event.source)) return true
        // A call's requested summary is an internal end-of-call notification, not a timed rule.
        // ChatService validates the durable call owner and wake identity at admission/dispatch.
        if (me.rerere.rikkahub.data.orbis.isVoiceArchiveEventSource(event.source)) return true
        if (me.rerere.rikkahub.data.orbis.isGatheringEventSource(event.source) &&
            !me.rerere.rikkahub.data.orbis.community.GatheringDelivery.accepts(context,event)) return false
        if(me.rerere.rikkahub.data.orbis.isTabletopEventSource(event.source))
            return me.rerere.rikkahub.data.orbis.tabletop.TabletopConversationHost.get(context).accepts(event)
        if (me.rerere.rikkahub.data.orbis.isEncounterEventSource(event.source))
            return me.rerere.rikkahub.data.orbis.encounter.EncounterConversationHost.get(context).accepts(event)
        if (me.rerere.rikkahub.data.orbis.isMarketEventSource(event.source) &&
            !me.rerere.rikkahub.data.orbis.market.MarketDeliveries(context).accepts(event)) return false
        if(event.source.startsWith("native_sentinel.")) {
            val rule=rules.get(event.source.removePrefix("native_sentinel."))
            if(rule?.topicReminder==true && !me.rerere.rikkahub.data.orbis.market.topicToolEnabled(rule.assistantId)) return false
            if(rule!=null && !me.rerere.rikkahub.data.orbis.plugins.pluginSentinelAllowed(context,rule)) return false
        }
        if (me.rerere.rikkahub.data.orbis.isPetEventSource(event.source)) return runCatching {
            val settings = GlobalContext.get().get<me.rerere.rikkahub.data.datastore.SettingsStore>().settingsFlow.value
            val owner = settings.assistants.firstOrNull { it.id.toString() == event.assistantId && it.orbisPetEnabled }
            if(settings.init || owner == null || event.wake || event.source != "pet_room.${event.assistantId}") false
            else me.rerere.rikkahub.data.orbis.activities.OrbisActivities.pet(context, event.assistantId).snapshot().let {
                it.noticesEnabled && it.noticeConversationId == event.conversationId
            }
        }.getOrDefault(false)
        return sentinelMayDeliver(rules.refresh(), event)
    }

    suspend fun tick() = tickMutex.withLock {
        var state = rules.refresh()
        val disallowedPlugins = state.rules.filter { it.enabled && it.plugin != null &&
            !me.rerere.rikkahub.data.orbis.plugins.pluginSentinelAllowed(context, it) }
        if (disallowedPlugins.isNotEmpty()) {
            disallowedPlugins.forEach { rules.pause(it.id, it.binding, System.currentTimeMillis()) }
            state = rules.refresh()
        }
        val blockedRules = state.rules.filter { it.pendingBlocked }
        if (blockedRules.isNotEmpty()) {
            blockedRules.forEach(::settlePending)
            state = rules.refresh()
        }
        val tickNow = System.currentTimeMillis()
        if (rules.applyDueRelaxations(tickNow) > 0) {
            state = rules.refresh()
        }
        if (state.historyRetention.isDue(tickNow)) {
            runCatching { GlobalContext.get().get<ChatService>().cleanOrbisHistoryIfDue() }
            state = rules.refresh()
        } else if (state.historyRetention.isReceiptPruneDue(tickNow)) {
            runCatching { GlobalContext.get().get<ChatService>().pruneExpiredOrbisHistoryReceiptsIfDue() }
            state = rules.refresh()
        }
        if (!state.enabled) {
            nightUsageAccumulators.clear()
            return@withLock
        }
        me.rerere.rikkahub.data.orbis.body.BodyDriveHost.get(context).tick(this, GlobalContext.get().get<ChatService>())
        val active = state.rules.filter { it.enabled }
        val activeNightIds = active.filter { it.type == OrbisSentinelType.NIGHT_USAGE }.mapTo(hashSetOf()) { it.id }
        nightUsageAccumulators.keys.retainAll(activeNightIds)
        if (active.isEmpty()) return@withLock
        val chat = GlobalContext.get().get<ChatService>()
        val repo = GlobalContext.get().get<ConversationRepository>()
        val now = System.currentTimeMillis()
        val app = if (active.any { it.type == OrbisSentinelType.APP_USAGE }) usage.sample() else null
        // Reconcile a human service/privacy change made after the rule was originally configured.
        CompanionSentinelRuntime.setPhoneObservationEnabled(context, active.any { it.type in PHONE_RULES })
        val phone = if (active.any { it.type in PHONE_RULES }) CompanionSentinelRuntime.phoneFacts(context) else null
        val deviceTimeline = me.rerere.rikkahub.data.orbis.body.OrbisBodyDeviceObserver.get(context).snapshot(now)
        val patSnapshot = me.rerere.rikkahub.data.orbis.pat.OrbisPatStore.open(context).snapshot()
        val settingsSnapshot = runCatching {
            GlobalContext.get().get<me.rerere.rikkahub.data.datastore.SettingsStore>().settingsFlow.value
        }.getOrNull()
        locations.cancelInactive(active.filter { it.type == OrbisSentinelType.GEOFENCE }.map { it.id }.toSet(), state.resumedAtMs)
        deliverLocationJobs(chat, repo, now)
        for (snapshot in active) {
            val fresh = rules.refresh()
            if (!fresh.enabled) break
            val rule = fresh.rules.firstOrNull { it.id == snapshot.id && it.enabled } ?: continue
            if ((retryAfter[rule.id] ?: 0) > now) continue
            // Defer timed/agreement/unlock sentinels while this window is polishing historical
            // reasoning so the rule stays due and fires cleanly once optimization finishes.
            val targetConvUuid = runCatching { Uuid.parse(rule.conversationId) }.getOrNull()
            if (targetConvUuid != null && chat.isReasoningOptimizationRunning(targetConvUuid)) continue
            try {
                val conversation = sentinelStep(SentinelFailureStage.TARGET) { readSentinelConversation(rule,
                    repo::getConversationSummaryOfAssistant, repo::getConversationById) }
                if (!recordTargetAvailability(rule, conversation != null)) continue
                checkNotNull(conversation)
                // Resume only the reserved identity, never pair an old reservation with a new
                // physical event. Geofence facts are recovered by deliverLocationJobs instead.
                if (rule.type == OrbisSentinelType.TOUCH && rule.pendingEventId != null) {
                    deliver(rule, chat)
                    continue
                }
                val lastHumanMsg = conversation.currentMessages.lastOrNull {
                    it.role == MessageRole.USER && it.orbisEvent == null && it.orbisPat == null &&
                        (it.orbisVoiceCallKind == null || it.orbisVoiceCallKind == "turn")
                }?.createdAt?.toInstant(TimeZone.currentSystemDefault())?.toEpochMilliseconds() ?: conversation.createAt.toEpochMilli()
                val patCfg = patSnapshot.configs[rule.assistantId]
                    ?: me.rerere.rikkahub.data.orbis.pat.OrbisPatAssistantConfig()
                val lastHumanPatMs = if (patCfg.humanPatResetsSilence == true) {
                    patSnapshot.records
                        .filter { it.assistantId == rule.assistantId && it.conversationId == rule.conversationId && it.pat.actor == "human" && it.pat.target == "ai" }
                        .maxOfOrNull { it.pat.createdAtMs } ?: 0L
                } else 0L
                val lastHuman = maxOf(lastHumanMsg, lastHumanPatMs)
                val lastWake = chat.orbisEvents.inbox.state.value.lastWakeAt(rule.conversationId)
                val lastMessage = conversation.currentMessages.maxOfOrNull {
                    (it.finishedAt ?: it.createdAt).toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()
                } ?: conversation.createAt.toEpochMilli()
                val nightReading = if (rule.type == OrbisSentinelType.NIGHT_USAGE) {
                    val insideNightWindow = sentinelInsideLocalWindow(
                        now, rule.windowStartLocal, rule.windowEndLocal, rule.timezone,
                    )
                    nightUsageAccumulators.getOrPut(rule.id) { OrbisNightUsageAccumulator() }
                        .observe(nowMs = now, phone = phone, insideWindow = insideNightWindow)
                } else null
                val facts = OrbisSentinelObservation(now, lastHuman,
                    OrbisSentinelPresence.leftAt(rule.conversationId, now), app?.first, app?.second,
                    lastConversationActivityMs = maxOf(lastMessage, lastWake, lastHuman),
                    screenOnMs = phone?.continuousScreenOnMs,
                    nonChatUsageMs = nightReading?.effectiveUsageMs ?: phone?.nonChatUsageMs,
                    batteryPercent = phone?.batteryPercent, isCharging = phone?.charging,
                    deviceTimeline = deviceTimeline)
                if (rule.type == OrbisSentinelType.SCREEN_OBSERVATION &&
                    !rule.isFlexibleScreenObservation() &&
                    rule.pendingEventId == null &&
                    OrbisSentinelPresence.leftAt(rule.conversationId, now) == null
                ) {
                    continue
                }
                val reservation = rules.evaluateAndReserve(rule.id, "native:${UUID.randomUUID()}", facts,
                    expectedUpdatedAtMs = rule.updatedAtMs,
                    expectedMasterGeneration = fresh.masterGeneration) ?: continue
                val assistantMode = settingsSnapshot?.assistants?.firstOrNull { it.id.toString() == rule.assistantId }?.wakeupRefusalMode
                    ?: OrbisWakeupRefusalMode.MUST_REPLY
                if (reservation.rule.type == OrbisSentinelType.SCREEN_OBSERVATION) {
                    if (reservation.rule.pendingText == null) {
                        observeScreenInBackground(reservation.rule, chat, deviceTimeline, lastHuman)
                    } else if (assistantMode != OrbisWakeupRefusalMode.MUST_REPLY &&
                        reservation.rule.refusalConfig?.refusable != false
                    ) {
                        decideRefusableSentinelWake(reservation.rule, chat, assistantMode, deviceTimeline, lastHuman)
                    } else {
                        deliver(reservation.rule, chat)
                    }
                    continue
                }
                if (reservation.rule.type in setOf(OrbisSentinelType.AGREEMENT, OrbisSentinelType.SCREEN_UNLOCK) &&
                    assistantMode != OrbisWakeupRefusalMode.MUST_REPLY &&
                    reservation.rule.refusalConfig?.refusable != false
                ) {
                    decideRefusableSentinelWake(reservation.rule, chat, assistantMode, deviceTimeline, lastHuman)
                    continue
                }
                val decisionPolicy = proactive.snapshot()
                val previousDecision = decisionPolicy.receipts.firstOrNull { it.eventId == reservation.rule.pendingEventId }
                if (previousDecision != null) {
                    if (reservation.rule.id !in deciding) finishProactiveWithoutDelivery(reservation.rule, "proactive_unknown_no_replay")
                    continue
                }
                if (decisionPolicy.settings.enabled && reservation.rule.id in decisionPolicy.settings.ruleIds && ProactiveDecisionStore.supports(reservation.rule)) {
                    decideBeforeWake(reservation.rule, chat)
                    continue
                }
                if (rule.type in PHONE_RULES && reservation.rule.pendingText == null) {
                    when (sentinelCondition(reservation.rule, facts, fresh.resumedAtMs)) {
                        OrbisSentinelCondition.UNKNOWN -> {
                            rules.markPendingError(rule.id, checkNotNull(reservation.rule.pendingEventId), "phone_observation_unavailable")
                            continue
                        }
                        OrbisSentinelCondition.DUE -> Unit
                        else -> {
                            rules.abandonPending(rule.id, checkNotNull(reservation.rule.pendingEventId), now, "phone_condition_no_longer_present")
                            rules.rearm(rule.id, now)
                            continue
                        }
                    }
                }
                val observed = when (rule.type) {
                    OrbisSentinelType.NIGHT_USAGE -> {
                        val effectiveMs = nightReading?.effectiveUsageMs ?: phone?.nonChatUsageMs
                        effectiveMs?.let { usageMs ->
                            val primaryPkg = nightReading?.primaryPackage ?: phone?.nonChatPackage
                            val currentPkg = nightReading?.currentPackage ?: phone?.nonChatPackage
                            val primaryLabel = primaryPkg?.let {
                                runCatching { com.lover.connect.resolveLockedAppDisplayLabel(context, it) }.getOrNull()
                            }
                            val currentLabel = currentPkg?.let {
                                runCatching { com.lover.connect.resolveLockedAppDisplayLabel(context, it) }.getOrNull()
                            }
                            val assistantObj = settingsSnapshot?.assistants?.firstOrNull { it.id.toString() == rule.assistantId }
                            val companionEnabled = assistantObj != null &&
                                me.rerere.rikkahub.data.ai.tools.local.LocalToolOption.CompanionDevice in assistantObj.localTools
                            buildNightUsageObservedFact(
                                cumulativeUsageMs = usageMs,
                                primaryPackage = primaryPkg,
                                primaryAppLabel = primaryLabel,
                                currentPackage = currentPkg,
                                currentAppLabel = currentLabel,
                                survivedBriefHops = nightReading?.survivedBriefHops == true,
                                companionLockEnabled = companionEnabled,
                            )
                        }
                    }
                    OrbisSentinelType.SCREEN_ON -> phone?.continuousScreenOnMs?.let { "手机屏幕已连续亮起 ${it / 60_000} 分钟。" }
                    OrbisSentinelType.LOW_BATTERY -> phone?.batteryPercent?.let { "手机当前电量 $it%，当前未充电。" }
                    else -> null
                }
                deliver(reservation.rule, chat, observed)
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                retryAfter[rule.id] = now + 60_000
                recordFailure(rule, error, "observation_or_delivery_failed")
            }
        }
    }

    private class RefusableWakeupBlockedException(val code: String) : IllegalStateException("refusable_wakeup_paused")
    private class RefusableWakeupDeferredForReasoningException : Exception("refusable_wakeup_deferred_for_reasoning")

    private fun finishProactiveWithoutDelivery(
        rule: OrbisSentinelRule,
        reason: String,
        outcomeKind: SentinelDecisionOutcomeKind? = null,
        outcomeCode: String? = null,
    ) {
        val id = rule.pendingEventId ?: return
        if (deferredRefusableChoices[rule.id]?.eventId == id) {
            deferredRefusableChoices.remove(rule.id)
        }
        val current = rules.get(rule.id) ?: return
        if(!me.rerere.rikkahub.data.orbis.plugins.pluginSentinelAllowed(context,current)) return
        if (current.pendingEventId != id) return
        val now = System.currentTimeMillis()
        val outcome = if (outcomeKind != null && outcomeCode != null && outcomeCode in sentinelDecisionOutcomeCodes) {
            OrbisSentinelDecisionOutcome(now, outcomeKind, outcomeCode)
        } else null
        val state = rules.refresh()
        if (current.type == OrbisSentinelType.SCREEN_OBSERVATION) {
            runCatching { imageFile(imageName(id)).delete() }
        }
        if (!state.enabled || !current.enabled || current.pendingBlocked) {
            rules.abandonPending(rule.id, id, now, reason, decisionOutcome = outcome)
            return
        }
        if (current.pendingText == null) sentinelStep(SentinelFailureStage.STAGE) { rules.stageEventText(rule.id, id, "主动联系判断已结束；此项没有向聊天投递。") }
        sentinelStep(SentinelFailureStage.COMPLETE) { rules.completeFire(rule.id, id, now, skippedReason = reason, decisionOutcome = outcome) }
    }

    /** Slow model preflight runs outside scheduler lock, but claims/rechecks are durable and serialized. */
    private fun decideBeforeWake(initial: OrbisSentinelRule, chat: ChatService) {
        if (!deciding.add(initial.id)) return
        scope.launch {
            val eventId = checkNotNull(initial.pendingEventId)
            try {
                val convId = Uuid.parse(initial.conversationId)
                val assistantId = Uuid.parse(initial.assistantId)
                // Sample commit sequence BEFORE reading conversation so a reasoning optimization
                // finishing between snapshot read and judgment is deterministically observed.
                val reasoningCommitBefore = chat.reasoningOptimizationCommitSequence(convId)
                val original = sentinelStep(SentinelFailureStage.TARGET) { proactiveRunner.conversation(initial) }
                val fingerprint = original?.let { proactiveRunner.fingerprint(initial, it) }
                val invariantFingerprint = original?.let { proactiveRunner.reasoningInvariantFingerprint(initial, it) }
                val receipt = tickMutex.withLock {
                    val current = rules.get(initial.id)
                    val preBlockOutcome: Pair<SentinelDecisionOutcomeKind, String>? = when {
                        current?.pendingEventId != eventId || current.pendingBlocked || !rules.refresh().enabled ->
                            SentinelDecisionOutcomeKind.TARGET_CHANGED to "pre_judgment_rule_inactive"
                        original == null ->
                            SentinelDecisionOutcomeKind.TARGET_CHANGED to "pre_judgment_conversation_missing"
                        fingerprint == null ->
                            SentinelDecisionOutcomeKind.TARGET_CHANGED to "pre_judgment_fingerprint_unavailable"
                        OrbisSentinelPresence.leftAt(initial.conversationId, System.currentTimeMillis()) == null ->
                            SentinelDecisionOutcomeKind.PROTECTION_BLOCKED to "pre_judgment_presence_active"
                        !chat.mayRunProactiveDecision(convId, assistantId, original, ignoreReasoningOptimization = true) ->
                            SentinelDecisionOutcomeKind.PROTECTION_BLOCKED to "pre_judgment_chat_busy_or_blocked"
                        else -> null
                    }
                    if (preBlockOutcome != null) {
                        finishProactiveWithoutDelivery(
                            initial,
                            "proactive_target_changed",
                            outcomeKind = preBlockOutcome.first,
                            outcomeCode = preBlockOutcome.second,
                        )
                        return@withLock null
                    }
                    // Defer pre-claim solely when reasoning optimization is running; keep reservation intact without completeFire.
                    if (chat.isReasoningOptimizationRunning(convId)) {
                        return@withLock null
                    }
                    proactive.claim(initial, System.currentTimeMillis(), checkNotNull(fingerprint)).also {
                        if (it == null) finishProactiveWithoutDelivery(initial, "proactive_quota_or_cooldown")
                    }
                } ?: return@launch
                val answer = withTimeout(90_000) { proactiveRunner.decide(initial, checkNotNull(original)) {
                    val state = rules.refresh()
                    val current = state.rules.firstOrNull { it.id == initial.id }
                    check(state.enabled && current?.enabled == true && !current.pendingBlocked && current.pendingEventId == eventId &&
                        state.masterGeneration == initial.pendingMasterGeneration && proactive.permits(receipt, receipt.contextFingerprint) &&
                        chat.mayRunProactiveDecision(convId, assistantId, original, ignoreReasoningOptimization = true)) { "proactive_paused" }
                } }
                val afterConv = proactiveRunner.conversation(initial)
                val after = afterConv?.let { proactiveRunner.fingerprint(initial, it) }
                val afterInvariant = afterConv?.let { proactiveRunner.reasoningInvariantFingerprint(initial, it) }
                tickMutex.withLock {
                    val state = rules.refresh()
                    val current = state.rules.firstOrNull { it.id == initial.id }
                    val reasoningBusy = chat.isReasoningOptimizationRunning(convId)
                    val reasoningOccurred = reasoningBusy ||
                        chat.reasoningOptimizationCommitSequence(convId) != reasoningCommitBefore
                    val fingerprintPermitted = when {
                        after != null && proactive.permits(receipt, after) -> true
                        reasoningOccurred && afterConv != null && invariantFingerprint != null && afterInvariant == invariantFingerprint &&
                            proactive.permits(receipt, receipt.contextFingerprint) -> true
                        else -> false
                    }
                    val postInvalidOutcome: Pair<SentinelDecisionOutcomeKind, String>? = when {
                        !state.enabled || current?.enabled != true || current.pendingBlocked ||
                            current.pendingEventId != eventId || current.updatedAtMs != initial.updatedAtMs ||
                            state.masterGeneration != initial.pendingMasterGeneration ->
                            SentinelDecisionOutcomeKind.TARGET_CHANGED to "post_judgment_rule_changed"
                        !fingerprintPermitted ||
                            OrbisSentinelPresence.leftAt(initial.conversationId, System.currentTimeMillis()) == null ||
                            !chat.mayRunProactiveDecision(convId, assistantId, afterConv ?: original, ignoreReasoningOptimization = true) ->
                            SentinelDecisionOutcomeKind.TARGET_CHANGED to "post_judgment_context_changed"
                        else -> null
                    }
                    val valid = postInvalidOutcome == null
                    proactive.finish(eventId, if (!valid) "stale" else when (answer) { true -> "speak"; false -> "no_action"; null -> "failed" })
                    if (valid && answer == true) deliver(checkNotNull(current), chat)
                    else if (valid && answer == false) finishProactiveWithoutDelivery(
                        initial,
                        "proactive_no_action",
                        outcomeKind = SentinelDecisionOutcomeKind.AUTONOMOUS_QUIET,
                        outcomeCode = "proactive_autonomous_quiet",
                    )
                    else finishProactiveWithoutDelivery(
                        initial,
                        "proactive_stale_or_failed",
                        outcomeKind = postInvalidOutcome?.first,
                        outcomeCode = postInvalidOutcome?.second,
                    )
                }
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) { tickMutex.withLock {
                    proactive.finish(eventId, "unknown"); finishProactiveWithoutDelivery(initial, "proactive_unknown_no_replay")
                } }
                throw cancel
            } catch (error: Exception) { tickMutex.withLock {
                recordFailure(initial, error, fallback = SentinelFailureStage.PROACTIVE)
                proactive.finish(eventId, "failed"); finishProactiveWithoutDelivery(initial, "proactive_failed_no_retry")
            } } finally { withContext(NonCancellable) { tickMutex.withLock { deciding.remove(initial.id) } } }
        }
    }

    /**
     * Hidden judgment for agreement / screen_unlock under human tier 2 (PAT_OR_REPLY) or tier 3 (CAN_REFUSE)
     * (14581, 14586, 14588). Enforces AI-authored deadlines in tier 3 and supports CONTINUE / PAT / NO_ACTION.
     */
    private fun decideRefusableSentinelWake(
        initial: OrbisSentinelRule,
        chat: ChatService,
        mode: OrbisWakeupRefusalMode,
        deviceTimeline: me.rerere.rikkahub.data.orbis.body.BodyDeviceTimeline,
        lastHumanMs: Long,
    ) {
        if (!deciding.add(initial.id)) return
        scope.launch {
            val eventId = checkNotNull(initial.pendingEventId)
            val sourceKind = when (initial.type) {
                OrbisSentinelType.SCREEN_UNLOCK -> "screen_unlock"
                OrbisSentinelType.SCREEN_OBSERVATION -> "screen_observation"
                else -> "agreement"
            }
            val observationText = initial.pendingText?.takeIf { initial.type == OrbisSentinelType.SCREEN_OBSERVATION }
            val observationImageUri = if (initial.type == OrbisSentinelType.SCREEN_OBSERVATION) {
                imageFile(imageName(eventId)).takeIf { it.isFile }?.let { android.net.Uri.fromFile(it).toString() }
            } else null
            val decisionExcerpt = (observationText ?: initial.prompt).take(64)
            val callerJob = coroutineContext[Job]
            val verifyCallerActive: () -> String? = {
                if (callerJob?.isActive != true) {
                    "proactive_timeout_or_cancelled"
                } else {
                    val s = rules.refresh()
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
            }
            try {
                val conversationId = Uuid.parse(initial.conversationId)
                val assistantId = Uuid.parse(initial.assistantId)
                var reasoningCommitBefore = chat.reasoningOptimizationCommitSequence(conversationId)
                var original = when (
                    val lookup = sentinelStep(SentinelFailureStage.TARGET) {
                        chat.lookupRefusableSentinelDecisionConversation(conversationId, assistantId)
                    }
                ) {
                    is ChatService.SentinelDecisionConversationLookup.Ready -> lookup.conversation
                    ChatService.SentinelDecisionConversationLookup.Missing -> {
                        tickMutex.withLock {
                            finishProactiveWithoutDelivery(
                                initial,
                                "proactive_target_changed",
                                outcomeKind = SentinelDecisionOutcomeKind.TARGET_CHANGED,
                                outcomeCode = "proactive_target_conversation_missing",
                            )
                        }
                        return@launch
                    }
                    ChatService.SentinelDecisionConversationLookup.DivergedOrUninitialized -> {
                        tickMutex.withLock {
                            finishProactiveWithoutDelivery(
                                initial,
                                "proactive_target_changed",
                                outcomeKind = SentinelDecisionOutcomeKind.TARGET_CHANGED,
                                outcomeCode = "proactive_session_not_synced",
                            )
                        }
                        return@launch
                    }
                    ChatService.SentinelDecisionConversationLookup.ReasoningOptimizationBusy -> {
                        return@launch
                    }
                }
                val decisionStore = me.rerere.rikkahub.data.orbis.pat.OrbisWakeupDecisionStore.open(context)
                val patStore = me.rerere.rikkahub.data.orbis.pat.OrbisPatStore.open(context)
                val patCfg = patStore.config(initial.assistantId)
                val nowMs = System.currentTimeMillis()
                val zone = sentinelZone(initial.timezone)
                val lastAiSpokeAtMs = original.currentMessages.lastOrNull {
                    it.role == MessageRole.ASSISTANT && it.orbisPat == null && !it.orbisRecalled
                }?.createdAt?.toInstant(TimeZone.currentSystemDefault())?.toEpochMilliseconds() ?: 0L
                val lastAiPatAtMs = patStore.lastAiPatAt(initial.assistantId, initial.conversationId) ?: 0L
                val consecutiveQuiet = decisionStore.consecutiveQuietCount(initial.assistantId, initial.conversationId, lastHumanMs)

                // Tier 3 forced deadline check: skip hidden judgment and force normal action!
                if (mode == OrbisWakeupRefusalMode.CAN_REFUSE) {
                    val deadlineHit = evaluateWakeupDeadline(
                        config = initial.refusalConfig,
                        nowMs = nowMs,
                        zone = zone,
                        lastAiSpokeAtMs = lastAiSpokeAtMs,
                        lastAiPatAtMs = lastAiPatAtMs,
                        consecutiveQuietCount = consecutiveQuiet,
                        patCountsForDeadline = patCfg.patCountsForDeadline == true,
                        lastForcedDaytimeDate = initial.policy.lastForcedDeadlineDate,
                    )
                    if (deadlineHit != null) {
                        tickMutex.withLock {
                            val current = rules.get(initial.id)
                            val activeError = verifyCallerActive()
                            if (current == null || activeError != null) {
                                finishProactiveWithoutDelivery(
                                    initial,
                                    "proactive_target_changed",
                                    outcomeKind = SentinelDecisionOutcomeKind.TARGET_CHANGED,
                                    outcomeCode = activeError ?: "proactive_rule_changed_during_judgment",
                                )
                                return@withLock
                            }
                            if (deadlineHit.code == "daytime_window_empty") {
                                rules.recordForcedDeadlineDate(current.id, deadlineHit.dateKey, nowMs)
                            }
                            decisionStore.record(me.rerere.rikkahub.data.orbis.pat.OrbisWakeupDecisionRecord(
                                eventId = eventId, assistantId = current.assistantId, conversationId = current.conversationId,
                                sourceKind = sourceKind, ruleId = current.id, atMs = nowMs,
                                decision = "FORCED_DEADLINE", excerpt = deadlineHit.description,
                            ))
                            val forcedNote = "【底线强制唤醒】${deadlineHit.description}；本次跳过隐藏判断，直接进入正常行动。"
                            val targetRule = rules.get(current.id) ?: current
                            if (targetRule.type == OrbisSentinelType.SCREEN_OBSERVATION) {
                                deliver(targetRule, chat)
                            } else {
                                deliver(targetRule, chat, systemFacts = null, extraPrefix = forcedNote)
                            }
                        }
                        return@launch
                    }
                }

                val requireDecisionImage = observationImageUri != null
                var fingerprint = proactiveRunner.fingerprint(initial, original, requireImageInput = requireDecisionImage)
                val invariantFingerprint = proactiveRunner.reasoningInvariantFingerprint(initial, original, requireImageInput = requireDecisionImage)
                val originalInvariantDigest = sentinelReasoningInvariantDigest(original)
                if (fingerprint == null || invariantFingerprint == null) {
                    tickMutex.withLock {
                        finishProactiveWithoutDelivery(
                            initial,
                            "proactive_target_changed",
                            outcomeKind = SentinelDecisionOutcomeKind.TARGET_CHANGED,
                            outcomeCode = "proactive_target_fingerprint_unavailable",
                        )
                    }
                    return@launch
                }
                val deferredEntry = deferredRefusableChoices[initial.id]?.let { existing ->
                    if (existing.eventId == eventId) existing
                    else {
                        deferredRefusableChoices.remove(initial.id, existing)
                        null
                    }
                }
                if (deferredEntry != null && deferredEntry.invariantFingerprint != invariantFingerprint) {
                    deferredRefusableChoices.remove(initial.id, deferredEntry)
                    tickMutex.withLock {
                        finishProactiveWithoutDelivery(
                            initial,
                            "proactive_target_changed",
                            outcomeKind = SentinelDecisionOutcomeKind.TARGET_CHANGED,
                            outcomeCode = "proactive_context_changed_during_judgment",
                        )
                    }
                    return@launch
                }
                var preCallerError = tickMutex.withLock { verifyCallerActive() }
                var nonReasoningPreRestriction = chat.refusableSentinelDecisionRestriction(
                    conversationId, assistantId, original, ignoreReasoningOptimization = true
                )
                // Close pre-judgment snapshot -> admission race (including consecutive reasoning commits):
                // if ONLY historical reasoning optimization ran after `original` was read, re-read & verify
                // invariant up to 3 times or cleanly defer without retiring pendingEventId or cached PAT.
                var preRetryCount = 0
                while (preCallerError == null &&
                    (nonReasoningPreRestriction == "decision_target_invalid" || nonReasoningPreRestriction == "decision_owner_changed") &&
                    (chat.isReasoningOptimizationRunning(conversationId) ||
                        chat.reasoningOptimizationCommitSequence(conversationId) != reasoningCommitBefore) &&
                    preRetryCount < 3
                ) {
                    preRetryCount++
                    val nextSeq = chat.reasoningOptimizationCommitSequence(conversationId)
                    when (val refreshedLookup = chat.lookupRefusableSentinelDecisionConversation(conversationId, assistantId)) {
                        ChatService.SentinelDecisionConversationLookup.ReasoningOptimizationBusy -> {
                            val atomicRestriction = chat.refusableSentinelDecisionRestriction(
                                conversationId = conversationId,
                                assistantId = assistantId,
                                persistedSnapshot = null,
                                ignoreReasoningOptimization = true,
                                expectedReasoningInvariantDigest = originalInvariantDigest,
                            )
                            if (atomicRestriction == null) {
                                return@launch
                            }
                            nonReasoningPreRestriction = atomicRestriction
                            break
                        }
                        is ChatService.SentinelDecisionConversationLookup.Ready -> {
                            val refreshed = refreshedLookup.conversation
                            val refreshedInvariantFp = proactiveRunner.reasoningInvariantFingerprint(initial, refreshed, requireImageInput = requireDecisionImage)
                            val refreshedFp = proactiveRunner.fingerprint(initial, refreshed, requireImageInput = requireDecisionImage)
                            if (sentinelReasoningInvariantDigest(refreshed) != originalInvariantDigest ||
                                refreshedInvariantFp != invariantFingerprint ||
                                refreshedFp == null
                            ) {
                                break
                            }
                            reasoningCommitBefore = nextSeq
                            original = refreshed
                            fingerprint = refreshedFp
                            preCallerError = tickMutex.withLock { verifyCallerActive() }
                            nonReasoningPreRestriction = chat.refusableSentinelDecisionRestriction(
                                conversationId, assistantId, original, ignoreReasoningOptimization = true
                            )
                        }
                        ChatService.SentinelDecisionConversationLookup.Missing,
                        ChatService.SentinelDecisionConversationLookup.DivergedOrUninitialized -> break
                    }
                }
                val preOptRunning = chat.isReasoningOptimizationRunning(conversationId)
                val preReasoningStillRacing = (nonReasoningPreRestriction == "decision_target_invalid" ||
                    nonReasoningPreRestriction == "decision_owner_changed") &&
                    (preOptRunning || chat.reasoningOptimizationCommitSequence(conversationId) != reasoningCommitBefore)
                val effectivePreRestriction = if (preCallerError == null && preReasoningStillRacing) {
                    chat.refusableSentinelDecisionRestriction(
                        conversationId = conversationId,
                        assistantId = assistantId,
                        persistedSnapshot = null,
                        ignoreReasoningOptimization = true,
                        expectedReasoningInvariantDigest = originalInvariantDigest,
                    )
                } else {
                    nonReasoningPreRestriction
                }
                val preAction = evaluateRefusableSentinelReasoningTransition(
                    reasoningOptimizationRunning = preOptRunning || (preReasoningStillRacing && effectivePreRestriction == null),
                    nonReasoningRestriction = effectivePreRestriction,
                    callerActiveError = preCallerError,
                    snapshotChanged = false,
                    onlyReasoningEdited = true,
                    decidedChoice = deferredEntry?.choice,
                    reasoningOptimizationOccurred = preOptRunning || preReasoningStillRacing,
                )
                when (preAction) {
                    RefusableSentinelReasoningAction.DEFER_BEFORE_JUDGMENT,
                    RefusableSentinelReasoningAction.DEFER_AFTER_JUDGMENT_PAT -> {
                        // Keep rule.pendingEventId reserved (and cached PAT choice if any) without completeFire.
                        return@launch
                    }
                    RefusableSentinelReasoningAction.BLOCK_REAL_PROTECTION -> {
                        val preCode = preCallerError ?: effectivePreRestriction ?: "proactive_target_changed"
                        tickMutex.withLock {
                            finishProactiveWithoutDelivery(
                                initial,
                                "proactive_target_changed",
                                outcomeKind = if (preCode == "decision_target_invalid" || preCode.startsWith("proactive_")) {
                                    SentinelDecisionOutcomeKind.TARGET_CHANGED
                                } else {
                                    SentinelDecisionOutcomeKind.PROTECTION_BLOCKED
                                },
                                outcomeCode = preCode,
                            )
                        }
                        return@launch
                    }
                    RefusableSentinelReasoningAction.PROCEED,
                    RefusableSentinelReasoningAction.DELIVER_TO_INBOX_DEFERRED_CONTINUE,
                    RefusableSentinelReasoningAction.FINALIZE_NO_ACTION -> Unit
                }
                val snap = deviceTimeline.snapshotAt(nowMs)
                val stats = decisionStore.statsSince(initial.assistantId, initial.conversationId, lastHumanMs)
                val allowed = if (mode == OrbisWakeupRefusalMode.PAT_OR_REPLY) {
                    setOf(HiddenWakeupChoice.CONTINUE, HiddenWakeupChoice.PAT)
                } else {
                    setOf(HiddenWakeupChoice.CONTINUE, HiddenWakeupChoice.PAT, HiddenWakeupChoice.NO_ACTION)
                }
                val facts = HiddenJudgmentFacts(
                    nowMs = nowMs,
                    zone = zone,
                    screenState = snap?.screen,
                    charging = snap?.charging,
                    lastHumanMessageMs = lastHumanMs,
                    inQuietHours = sentinelInsideLocalWindow(nowMs, initial.quietStartLocal, initial.quietEndLocal, initial.timezone),
                    consecutiveQuietCount = consecutiveQuiet,
                    recentAiPats = patStore.recentAiPats(initial.assistantId, initial.conversationId, 3).map {
                        RecentAiPatSnippet(it.createdAtMs, it.target, it.note)
                    },
                    spokeSinceLastHuman = stats.spokeCount,
                    patSinceLastHuman = stats.patCount,
                    quietSinceLastHuman = stats.quietCount,
                    humanWakeupMode = mode,
                    allowedChoices = allowed,
                    sourceKind = sourceKind,
                )
                val stillActive: () -> Unit = {
                    verifyCallerActive()?.let { code ->
                        throw RefusableWakeupBlockedException(code)
                    }
                    chat.refusableSentinelDecisionRestriction(
                        conversationId, assistantId, original, ignoreReasoningOptimization = true
                    )?.let { code ->
                        val optRunning = chat.isReasoningOptimizationRunning(conversationId)
                        val optCommitted = chat.reasoningOptimizationCommitSequence(conversationId) != reasoningCommitBefore
                        if ((code == "decision_target_invalid" || code == "decision_owner_changed") &&
                            (optRunning || optCommitted)
                        ) {
                            val liveRestriction = chat.refusableSentinelDecisionRestriction(
                                conversationId = conversationId,
                                assistantId = assistantId,
                                persistedSnapshot = null,
                                ignoreReasoningOptimization = true,
                                expectedReasoningInvariantDigest = originalInvariantDigest,
                            )
                            if (liveRestriction != null) throw RefusableWakeupBlockedException(liveRestriction)
                            if (optRunning) throw RefusableWakeupDeferredForReasoningException()
                            // Optimization already completed and ONLY historical reasoning changed; safe to continue.
                        } else {
                            throw RefusableWakeupBlockedException(code)
                        }
                    }
                    if (chat.isReasoningOptimizationRunning(conversationId)) {
                        throw RefusableWakeupDeferredForReasoningException()
                    }
                }
                val choice = deferredEntry?.choice ?: withTimeout(90_000) {
                    val decisionTimeoutJob = coroutineContext[Job]
                    proactiveRunner.decideChoice(
                        rule = initial,
                        conversation = original,
                        facts = facts,
                        reminderOverride = observationText,
                        localImageUri = observationImageUri,
                    ) {
                        if (decisionTimeoutJob?.isActive != true) {
                            throw RefusableWakeupBlockedException("proactive_timeout_or_cancelled")
                        }
                        stillActive()
                    }
                }
                var afterLookup: ChatService.SentinelDecisionConversationLookup
                var afterConv: me.rerere.rikkahub.data.model.Conversation?
                var reasoningCommitForExecution = reasoningCommitBefore
                val (postAction, postCallerError, postNonReasoningRestriction) = tickMutex.withLock {
                    // Re-read authoritative snapshot inside tickMutex so a reasoning optimization
                    // finishing while waiting on tickMutex never causes a stale snapshot check.
                    reasoningCommitForExecution = chat.reasoningOptimizationCommitSequence(conversationId)
                    afterLookup = chat.lookupRefusableSentinelDecisionConversation(conversationId, assistantId)
                    afterConv = (afterLookup as? ChatService.SentinelDecisionConversationLookup.Ready)?.conversation
                    var nonReasoningPost = afterConv?.let { conv ->
                        chat.refusableSentinelDecisionRestriction(
                            conversationId, assistantId, conv, ignoreReasoningOptimization = true
                        )
                    }
                    // Close the snapshot-read -> admission gap (including consecutive reasoning commits)
                    // when ONLY reasoning optimization raced between lookup and restriction check.
                    var postRetryCount = 0
                    while ((nonReasoningPost == "decision_target_invalid" || nonReasoningPost == "decision_owner_changed") &&
                        (chat.isReasoningOptimizationRunning(conversationId) ||
                            chat.reasoningOptimizationCommitSequence(conversationId) != reasoningCommitForExecution) &&
                        postRetryCount < 3
                    ) {
                        postRetryCount++
                        reasoningCommitForExecution = chat.reasoningOptimizationCommitSequence(conversationId)
                        afterLookup = chat.lookupRefusableSentinelDecisionConversation(conversationId, assistantId)
                        afterConv = (afterLookup as? ChatService.SentinelDecisionConversationLookup.Ready)?.conversation
                        nonReasoningPost = afterConv?.let { conv ->
                            chat.refusableSentinelDecisionRestriction(
                                conversationId, assistantId, conv, ignoreReasoningOptimization = true
                            )
                        }
                    }
                    val callerErr = verifyCallerActive()
                    val optRunning = chat.isReasoningOptimizationRunning(conversationId)
                    val optOccurred = optRunning ||
                        chat.reasoningOptimizationCommitSequence(conversationId) != reasoningCommitBefore
                    if (afterLookup is ChatService.SentinelDecisionConversationLookup.ReasoningOptimizationBusy) {
                        // Atomically verify both live non-reasoning invariant digest AND all real
                        // protections inside `synchronized(session)` (never relying on stale snapshots).
                        val atomicRestriction = chat.refusableSentinelDecisionRestriction(
                            conversationId = conversationId,
                            assistantId = assistantId,
                            persistedSnapshot = null,
                            ignoreReasoningOptimization = true,
                            expectedReasoningInvariantDigest = originalInvariantDigest,
                        )
                        val action = evaluateRefusableSentinelReasoningTransition(
                            reasoningOptimizationRunning = true,
                            nonReasoningRestriction = atomicRestriction,
                            callerActiveError = callerErr,
                            snapshotChanged = true,
                            onlyReasoningEdited = atomicRestriction == null,
                            decidedChoice = choice,
                            reasoningOptimizationOccurred = true,
                        )
                        Triple(action, callerErr, atomicRestriction)
                    } else {
                        val afterFp = afterConv?.let { proactiveRunner.fingerprint(initial, it, requireImageInput = requireDecisionImage) }
                        val afterInvariantFp = afterConv?.let { proactiveRunner.reasoningInvariantFingerprint(initial, it, requireImageInput = requireDecisionImage) }
                        val snapshotChanged = afterConv == null || afterFp != fingerprint
                        val onlyReasoningEditedFromAfter = afterConv != null && afterInvariantFp == invariantFingerprint
                        val stillReasoningRace = (nonReasoningPost == "decision_target_invalid" ||
                            nonReasoningPost == "decision_owner_changed") &&
                            (optRunning || chat.reasoningOptimizationCommitSequence(conversationId) != reasoningCommitForExecution)
                        // When bounded retries exhaust under continuous reasoning commits, atomically
                        // verify the LIVE session snapshot's invariant digest + real protections inside
                        // `synchronized(session)` so a concurrent human message on the last step is NEVER missed.
                        val effectiveNonReasoningPost = if (stillReasoningRace) {
                            chat.refusableSentinelDecisionRestriction(
                                conversationId = conversationId,
                                assistantId = assistantId,
                                persistedSnapshot = null,
                                ignoreReasoningOptimization = true,
                                expectedReasoningInvariantDigest = originalInvariantDigest,
                            )
                        } else {
                            nonReasoningPost
                        }
                        val effectiveOnlyReasoningEdited = if (stillReasoningRace) {
                            effectiveNonReasoningPost == null
                        } else {
                            onlyReasoningEditedFromAfter
                        }
                        val action = evaluateRefusableSentinelReasoningTransition(
                            reasoningOptimizationRunning = optRunning || (stillReasoningRace && effectiveNonReasoningPost == null),
                            nonReasoningRestriction = effectiveNonReasoningPost,
                            callerActiveError = callerErr,
                            snapshotChanged = snapshotChanged,
                            onlyReasoningEdited = effectiveOnlyReasoningEdited,
                            decidedChoice = choice,
                            reasoningOptimizationOccurred = optOccurred,
                        )
                        Triple(action, callerErr, effectiveNonReasoningPost)
                    }
                }
                when (postAction) {
                    RefusableSentinelReasoningAction.DEFER_BEFORE_JUDGMENT -> {
                        return@launch
                    }
                    RefusableSentinelReasoningAction.DEFER_AFTER_JUDGMENT_PAT -> {
                        deferredRefusableChoices[initial.id] = DeferredRefusableChoice(
                            eventId = eventId,
                            choice = HiddenWakeupChoice.PAT,
                            invariantFingerprint = invariantFingerprint,
                        )
                        return@launch
                    }
                    RefusableSentinelReasoningAction.BLOCK_REAL_PROTECTION -> {
                        val (outcomeKind, outcomeCode) = when {
                            afterLookup is ChatService.SentinelDecisionConversationLookup.Missing ->
                                SentinelDecisionOutcomeKind.TARGET_CHANGED to "proactive_target_conversation_missing"
                            afterLookup is ChatService.SentinelDecisionConversationLookup.DivergedOrUninitialized ->
                                SentinelDecisionOutcomeKind.TARGET_CHANGED to "proactive_context_changed_during_judgment"
                            postCallerError != null ->
                                SentinelDecisionOutcomeKind.TARGET_CHANGED to postCallerError
                            postNonReasoningRestriction != null -> {
                                val kind = if (postNonReasoningRestriction == "decision_target_invalid") {
                                    SentinelDecisionOutcomeKind.TARGET_CHANGED
                                } else {
                                    SentinelDecisionOutcomeKind.PROTECTION_BLOCKED
                                }
                                kind to postNonReasoningRestriction
                            }
                            else ->
                                SentinelDecisionOutcomeKind.TARGET_CHANGED to "proactive_context_changed_during_judgment"
                        }
                        tickMutex.withLock {
                            finishProactiveWithoutDelivery(
                                initial,
                                "proactive_target_changed",
                                outcomeKind = outcomeKind,
                                outcomeCode = outcomeCode,
                            )
                        }
                        return@launch
                    }
                    RefusableSentinelReasoningAction.PROCEED,
                    RefusableSentinelReasoningAction.DELIVER_TO_INBOX_DEFERRED_CONTINUE,
                    RefusableSentinelReasoningAction.FINALIZE_NO_ACTION -> Unit
                }
                val executionConv = afterConv ?: original
                when (choice) {
                    HiddenWakeupChoice.CONTINUE -> {
                        deferredRefusableChoices.remove(initial.id)
                        decisionStore.record(me.rerere.rikkahub.data.orbis.pat.OrbisWakeupDecisionRecord(
                            eventId = eventId, assistantId = initial.assistantId, conversationId = initial.conversationId,
                            sourceKind = sourceKind, ruleId = initial.id, atMs = nowMs,
                            decision = "CONTINUE", excerpt = decisionExcerpt,
                        ))
                        tickMutex.withLock {
                            val current = rules.get(initial.id) ?: return@withLock
                            if (current.pendingEventId == eventId && !current.pendingBlocked) deliver(current, chat)
                        }
                    }
                    HiddenWakeupChoice.PAT -> {
                        val patOutcome = try {
                            withTimeout(90_000) {
                                val patTimeoutJob = coroutineContext[Job]
                                proactiveRunner.executeLightweightPatStrict(
                                    rule = initial,
                                    conversation = executionConv,
                                    facts = facts,
                                    commitSilentPat = { pat ->
                                        chat.appendSentinelSilentPat(
                                            expected = executionConv,
                                            assistantId = assistantId,
                                            pat = pat,
                                            verifyCallerActive = {
                                                if (patTimeoutJob?.isActive != true) "proactive_timeout_or_cancelled"
                                                else verifyCallerActive()
                                            },
                                            reasoningCommitBaseline = reasoningCommitForExecution,
                                        )
                                    },
                                    reminderOverride = observationText,
                                    localImageUri = observationImageUri,
                                    stillCurrent = {
                                        if (patTimeoutJob?.isActive != true) {
                                            throw RefusableWakeupBlockedException("proactive_timeout_or_cancelled")
                                        }
                                        stillActive()
                                    },
                                )
                            }
                        } catch (_: RefusableWakeupDeferredForReasoningException) {
                            deferredRefusableChoices[initial.id] = DeferredRefusableChoice(
                                eventId = eventId,
                                choice = HiddenWakeupChoice.PAT,
                                invariantFingerprint = invariantFingerprint,
                            )
                            return@launch
                        }
                        when (patOutcome) {
                            is LightweightPatOutcome.Committed -> {
                                deferredRefusableChoices.remove(initial.id)
                                decisionStore.record(me.rerere.rikkahub.data.orbis.pat.OrbisWakeupDecisionRecord(
                                    eventId = eventId, assistantId = initial.assistantId, conversationId = initial.conversationId,
                                    sourceKind = sourceKind, ruleId = initial.id, atMs = nowMs,
                                    decision = "PAT",
                                    patTarget = patOutcome.receipt.pat.target,
                                    patNote = patOutcome.receipt.pat.note,
                                    excerpt = decisionExcerpt,
                                ))
                                tickMutex.withLock {
                                    finishProactiveWithoutDelivery(
                                        initial,
                                        "refusable_pat_only",
                                        outcomeKind = SentinelDecisionOutcomeKind.AUTONOMOUS_PAT,
                                        outcomeCode = "proactive_autonomous_pat",
                                    )
                                }
                            }
                            is LightweightPatOutcome.Refused -> {
                                if (patOutcome.reasonCode in setOf(
                                        "decision_reasoning_optimization_busy",
                                        "decision_reasoning_optimization_reconcile_retry",
                                    )
                                ) {
                                    deferredRefusableChoices[initial.id] = DeferredRefusableChoice(
                                        eventId = eventId,
                                        choice = HiddenWakeupChoice.PAT,
                                        invariantFingerprint = invariantFingerprint,
                                    )
                                    return@launch
                                }
                                tickMutex.withLock {
                                    finishProactiveWithoutDelivery(
                                        initial,
                                        "proactive_target_changed",
                                        outcomeKind = if (patOutcome.reasonCode.startsWith("pat_target_") ||
                                            patOutcome.reasonCode.startsWith("proactive_") ||
                                            patOutcome.reasonCode == "decision_target_invalid"
                                        ) SentinelDecisionOutcomeKind.TARGET_CHANGED else SentinelDecisionOutcomeKind.PROTECTION_BLOCKED,
                                        outcomeCode = patOutcome.reasonCode,
                                    )
                                }
                            }
                            LightweightPatOutcome.Empty -> {
                                tickMutex.withLock {
                                    finishProactiveWithoutDelivery(
                                        initial,
                                        "proactive_unknown_no_replay",
                                        outcomeKind = SentinelDecisionOutcomeKind.EMPTY_PAT_RECEIPT,
                                        outcomeCode = "pat_empty_receipt_no_write",
                                    )
                                }
                            }
                        }
                    }
                    HiddenWakeupChoice.NO_ACTION -> {
                        deferredRefusableChoices.remove(initial.id)
                        decisionStore.record(me.rerere.rikkahub.data.orbis.pat.OrbisWakeupDecisionRecord(
                            eventId = eventId, assistantId = initial.assistantId, conversationId = initial.conversationId,
                            sourceKind = sourceKind, ruleId = initial.id, atMs = nowMs,
                            decision = "NO_ACTION", excerpt = decisionExcerpt,
                        ))
                        tickMutex.withLock {
                            finishProactiveWithoutDelivery(
                                initial,
                                "proactive_no_action",
                                outcomeKind = SentinelDecisionOutcomeKind.AUTONOMOUS_QUIET,
                                outcomeCode = "proactive_autonomous_quiet",
                            )
                        }
                    }
                    null -> {
                        tickMutex.withLock { finishProactiveWithoutDelivery(initial, "proactive_unknown_no_replay") }
                    }
                }
            } catch (_: RefusableWakeupDeferredForReasoningException) {
                // Keep rule.pendingEventId reserved (never call completeFire); tick() after optimization ends will resume once.
            } catch (blocked: RefusableWakeupBlockedException) {
                tickMutex.withLock {
                    finishProactiveWithoutDelivery(
                        initial,
                        "proactive_target_changed",
                        outcomeKind = if (blocked.code == "decision_target_invalid" || blocked.code.startsWith("proactive_")) {
                            SentinelDecisionOutcomeKind.TARGET_CHANGED
                        } else {
                            SentinelDecisionOutcomeKind.PROTECTION_BLOCKED
                        },
                        outcomeCode = blocked.code,
                    )
                }
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) {
                    tickMutex.withLock {
                        finishProactiveWithoutDelivery(
                            initial,
                            "proactive_unknown_no_replay",
                            outcomeKind = SentinelDecisionOutcomeKind.TARGET_CHANGED,
                            outcomeCode = "proactive_timeout_or_cancelled",
                        )
                    }
                }
                throw cancel
            } catch (error: Exception) {
                tickMutex.withLock {
                    recordFailure(initial, error, fallback = SentinelFailureStage.PROACTIVE)
                    finishProactiveWithoutDelivery(initial, "proactive_failed_no_retry")
                }
            } finally {
                withContext(NonCancellable) { tickMutex.withLock { deciding.remove(initial.id) } }
            }
        }
    }

    private fun resolveScreenObservationRouteForAssistant(assistantId: String): ScreenObservationVisionRoute {
        val settings = runCatching {
            GlobalContext.get().get<me.rerere.rikkahub.data.datastore.SettingsStore>().settingsFlow.value
        }.getOrNull() ?: return ScreenObservationVisionRoute.FALLBACK_EXTERNAL_VISION
        val assistant = settings.assistants.firstOrNull { it.id.toString() == assistantId }
            ?: return ScreenObservationVisionRoute.FALLBACK_EXTERNAL_VISION
        val primaryModelId = assistant.chatModelId ?: settings.chatModelId
        val effectiveModelId = me.rerere.rikkahub.data.model.resolveAssistantBackgroundWakeModelId(
            settings = settings,
            assistant = assistant,
            primaryModelId = primaryModelId,
            isHiddenDecision = false,
            isBackgroundWakeEvent = true,
            requireImageInput = true,
        )
        val effectiveModel = effectiveModelId?.let { settings.findModelById(it) }
        val supportsImages = effectiveModel != null &&
            me.rerere.ai.provider.Modality.IMAGE in effectiveModel.inputModalities
        return resolveScreenObservationVisionRoute(supportsImages)
    }

    private fun resolveForegroundAppLabelForObservation(shotContentJson: String?, observedAtMs: Long): String? {
        val selfPkg = context.packageName
        val fromShot = extractFreshExternalPackageFromShotJson(shotContentJson, observedAtMs, selfPackageName = selfPkg)
        val pkg = fromShot ?: runCatching {
            val facts = CompanionSentinelRuntime.phoneFacts(context)
            facts.nonChatPackage?.takeIf { it.isNotBlank() && it != selfPkg }
        }.getOrNull() ?: runCatching {
            usage.sample()?.first?.takeIf { it.isNotBlank() && it != selfPkg }
        }.getOrNull() ?: return null
        return runCatching { com.lover.connect.resolveLockedAppDisplayLabel(context, pkg) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() && it != pkg }
    }

    private fun assistantWakeupRefusalMode(assistantId: String): OrbisWakeupRefusalMode = runCatching {
        GlobalContext.get().get<me.rerere.rikkahub.data.datastore.SettingsStore>().settingsFlow.value
            .assistants.firstOrNull { it.id.toString() == assistantId }?.wakeupRefusalMode
    }.getOrNull() ?: OrbisWakeupRefusalMode.MUST_REPLY

    /** The reservation is durable before leaving the scheduler lock. Recheck it after IO. */
    private fun observeScreenInBackground(
        initial: OrbisSentinelRule,
        chat: ChatService,
        deviceTimeline: me.rerere.rikkahub.data.orbis.body.BodyDeviceTimeline,
        lastHumanMs: Long,
    ) {
        val eventId = checkNotNull(initial.pendingEventId)
        if (!observing.add(initial.id)) return
        scope.launch {
            var directImageWritten = false
            var handoffRefusable: Pair<OrbisSentinelRule, OrbisWakeupRefusalMode>? = null
            try {
                val route = resolveScreenObservationRouteForAssistant(initial.assistantId)
                if (route == ScreenObservationVisionRoute.AI_DIRECT_VISION) {
                    val shot = withContext(Dispatchers.IO) {
                        sentinelStep(SentinelFailureStage.OBSERVE) {
                            CompanionNativeTools(context).execute("take_screenshot", "{}")
                        }
                    }
                    val observedAt = System.currentTimeMillis()
                    val image = shot.images.singleOrNull()
                    if (shot.ok && image != null) {
                        withContext(Dispatchers.IO) {
                            sentinelStep(SentinelFailureStage.OBSERVE) {
                                writeAtomic(
                                    AtomicFile(imageFile(imageName(eventId))),
                                    Base64.decode(image.base64, Base64.NO_WRAP),
                                )
                            }
                        }
                        directImageWritten = true
                    }
                    val appLabel = if (shot.ok && image != null) {
                        resolveForegroundAppLabelForObservation(shot.content, observedAt)
                    } else null
                    tickMutex.withLock {
                        val state = rules.refresh()
                        val rule = state.rules.firstOrNull { it.id == initial.id }
                        if (rule == null || !state.enabled || !rule.enabled || rule.pendingBlocked ||
                            rule.pendingEventId != eventId || rule.pendingMasterGeneration != state.masterGeneration
                        ) {
                            if (directImageWritten) runCatching { imageFile(imageName(eventId)).delete() }
                            return@withLock
                        }
                        if (!shot.ok || image == null) {
                            if (directImageWritten) runCatching { imageFile(imageName(eventId)).delete() }
                            recordFailure(rule, IllegalStateException("observation_unavailable"), fallback = SentinelFailureStage.OBSERVE)
                            rules.abandonPending(
                                rule.id,
                                eventId,
                                System.currentTimeMillis(),
                                screenObservationFailureReason(shot.errorCode ?: "screen_capture_missing_image", shot.ok),
                            )
                            if (rule.isFlexibleScreenObservation()) {
                                retryAfter[rule.id] = System.currentTimeMillis() + 60_000L
                            }
                            return@withLock
                        }
                        val broadcast = formatScreenObservationBroadcast(
                            observedAtMs = observedAt,
                            zone = sentinelZone(rule.timezone),
                            foregroundAppLabel = appLabel,
                            fallbackSummary = null,
                        )
                        val staged = sentinelStep(SentinelFailureStage.STAGE) {
                            rules.stageEventText(rule.id, eventId, broadcast, observedAtMs = observedAt)
                        }
                        val assistantMode = assistantWakeupRefusalMode(staged.assistantId)
                        if (assistantMode != OrbisWakeupRefusalMode.MUST_REPLY && staged.refusalConfig?.refusable != false) {
                            handoffRefusable = staged to assistantMode
                        } else {
                            deliver(staged, chat)
                        }
                    }
                    return@launch
                }
                val observation = withContext(Dispatchers.IO) { sentinelStep(SentinelFailureStage.OBSERVE) { CompanionSentinelRuntime.observeScreen(context) } }
                val appLabel = if (observation.ok) resolveForegroundAppLabelForObservation(null, observation.observedAtMs) else null
                tickMutex.withLock {
                    val state = rules.refresh()
                    val rule = state.rules.firstOrNull { it.id == initial.id } ?: return@withLock
                    if (!state.enabled || !rule.enabled || rule.pendingBlocked || rule.pendingEventId != eventId ||
                        rule.pendingMasterGeneration != state.masterGeneration) return@withLock
                    if (!observation.ok || observation.content.isNullOrBlank()) {
                        recordFailure(rule, IllegalStateException("observation_unavailable"), fallback = SentinelFailureStage.OBSERVE)
                        rules.abandonPending(rule.id, eventId, System.currentTimeMillis(),
                            screenObservationFailureReason(observation.errorCode, observation.ok))
                        if (rule.isFlexibleScreenObservation()) {
                            retryAfter[rule.id] = System.currentTimeMillis() + 60_000L
                        }
                        return@withLock
                    }
                    val broadcast = formatScreenObservationBroadcast(
                        observedAtMs = observation.observedAtMs,
                        zone = sentinelZone(rule.timezone),
                        foregroundAppLabel = appLabel,
                        fallbackSummary = observation.content,
                    )
                    val staged = sentinelStep(SentinelFailureStage.STAGE) {
                        rules.stageEventText(rule.id, eventId, broadcast, observedAtMs = observation.observedAtMs)
                    }
                    val assistantMode = assistantWakeupRefusalMode(staged.assistantId)
                    if (assistantMode != OrbisWakeupRefusalMode.MUST_REPLY && staged.refusalConfig?.refusable != false) {
                        handoffRefusable = staged to assistantMode
                    } else {
                        deliver(staged, chat)
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                tickMutex.withLock {
                    recordFailure(initial, error, fallback = SentinelFailureStage.OBSERVE)
                    rules.get(initial.id)?.takeIf { it.pendingEventId == eventId && !it.pendingBlocked }?.let {
                        // No main-model call is retried under a new identity. A staged payload stays
                        // available for receipt reconciliation; a failed observation waits one period.
                        if (it.pendingText == null) {
                            if (directImageWritten) runCatching { imageFile(imageName(eventId)).delete() }
                            rules.abandonPending(it.id, eventId, System.currentTimeMillis(), "screen_observation_failed")
                        } else rules.markPendingError(it.id, eventId, "observation_or_delivery_failed")
                        retryAfter[it.id] = System.currentTimeMillis() + 60_000
                    }
                }
            } finally {
                withContext(NonCancellable) { tickMutex.withLock { observing.remove(initial.id) } }
                handoffRefusable?.let { (stagedRule, mode) ->
                    val freshTimeline = me.rerere.rikkahub.data.orbis.body.OrbisBodyDeviceObserver.get(context).snapshot(System.currentTimeMillis())
                    decideRefusableSentinelWake(stagedRule, chat, mode, freshTimeline, lastHumanMs)
                }
            }
        }
    }

    private fun hostAddress(): me.rerere.ai.ui.HostUserAddress {
        val settings = GlobalContext.get().get<me.rerere.rikkahub.data.datastore.SettingsStore>().settingsFlow.value
        return me.rerere.ai.ui.HostUserAddress(if (settings.init) "" else settings.displaySetting.hostUserAddress)
    }

    private suspend fun deliver(
        initial: OrbisSentinelRule,
        chat: ChatService,
        systemFacts: String? = null,
        notificationTitleOverride: String? = null,
        extraPrefix: String? = null,
        beforeCommitNew: (((String, String) -> OrbisInboxEvent?) -> Boolean)? = null,
    ) {
        if (!recordTargetAvailability(initial, targetAvailable(initial.binding))) return
        val id = checkNotNull(initial.pendingEventId)
        val source = "native_sentinel.${initial.id}"
        val receipt = sentinelStep(SentinelFailureStage.RECEIPT) { chat.orbisEvents.inbox.receipt(source, id) }
        if (receipt != null) {
            if (receipt.state == "suppressed") {
                rules.abandonPending(initial.id, id, System.currentTimeMillis(), "human_master_paused")
                rules.rearm(initial.id, System.currentTimeMillis())
            } else if (initial.pendingText != null) sentinelStep(SentinelFailureStage.COMPLETE) { rules.completeFire(initial.id, id, receipt.receivedAt,
                skippedReason = if (receipt.state == "skipped") receipt.error ?: "wake_admission_changed" else null) }
            return // A durable/uncertain receipt is never a reason to generate again.
        }
        var rule = initial
        if (rule.pendingText == null) {
            var observedAt: Long? = null
            sentinelStep(SentinelFailureStage.STAGE) {
                check(rule.type != OrbisSentinelType.SCREEN_OBSERVATION) { "screen_observation_not_staged" }
            }
            val text = sentinelStep(SentinelFailureStage.STAGE) { when (rule.action) {
                OrbisSentinelAction.WAKE -> (extraPrefix?.let { "$it\n" } ?: "") + sentinelWakeText(rule, systemFacts, emittedAtMs = rule.pendingSinceMs ?: System.currentTimeMillis(), addressSettings = rules.refresh().addressSettings, hostAddress = hostAddress())
                OrbisSentinelAction.DEVICE_CONTEXT, OrbisSentinelAction.SCREENSHOT -> {
                    val operation = if (rule.action == OrbisSentinelAction.SCREENSHOT) "take_screenshot" else "get_device_context"
                    val result = sentinelStep(SentinelFailureStage.OBSERVE) { CompanionNativeTools(context).execute(operation, "{}") }
                    if (!result.ok) {
                        recordFailure(rule, IllegalStateException("observation_unavailable"), fallback = SentinelFailureStage.OBSERVE)
                        rules.markPendingError(rule.id, id, result.errorCode?.takeIf { Regex("[A-Za-z][A-Za-z0-9_]{0,95}").matches(it) }
                            ?: "observation_unavailable")
                        retryAfter[rule.id] = System.currentTimeMillis() + 60_000
                        return
                    }
                    if (rule.action == OrbisSentinelAction.SCREENSHOT) {
                        sentinelStep(SentinelFailureStage.OBSERVE) {
                            val image = result.images.singleOrNull() ?: error("screenshot_missing")
                            writeAtomic(AtomicFile(imageFile(imageName(id))), Base64.decode(image.base64, Base64.NO_WRAP))
                        }
                    }
                    observedAt = System.currentTimeMillis()
                    val compactAddon = if (rule.action == OrbisSentinelAction.SCREENSHOT) {
                        val appLabel = resolveForegroundAppLabelForObservation(result.content, observedAt!!)
                        formatScreenObservationBroadcast(
                            observedAtMs = observedAt!!,
                            zone = sentinelZone(rule.timezone),
                            foregroundAppLabel = appLabel,
                            fallbackSummary = null,
                        )
                    } else {
                        formatCompanionDeviceContextCompact(result.content, observedAt!!, sentinelZone(rule.timezone))
                    }
                    sentinelWakeText(rule, systemFacts, emittedAtMs = rule.pendingSinceMs ?: System.currentTimeMillis(), addressSettings = rules.refresh().addressSettings, hostAddress = hostAddress()) + "\n" + compactAddon
                }
            } }
            rule = sentinelStep(SentinelFailureStage.STAGE) { rules.stageEventText(rule.id, id, text, observedAtMs = observedAt) }
        }
        val current = rules.get(rule.id) ?: return
        if (!rules.refresh().enabled || !current.enabled || current.pendingEventId != id || current.pendingBlocked) return
        sentinelStep(SentinelFailureStage.BIND) { chat.bindOrbisEvents(setOf(source), OrbisEventBinding(rule.assistantId, rule.conversationId)) }
        val accepted = sentinelStep(SentinelFailureStage.ACCEPT) {
            try {
                chat.acceptOrbisEvent(
                    OrbisIncomingEvent(
                        event_id = id,
                        source = source,
                        text = checkNotNull(rule.pendingText),
                        wake = true,
                        occurred_at = rule.pendingSinceMs,
                        localImage = if (rule.action == OrbisSentinelAction.SCREENSHOT ||
                            (rule.type == OrbisSentinelType.SCREEN_OBSERVATION && imageFile(imageName(id)).isFile)
                        ) imageName(id) else null,
                    ),
                    expectedSentinelGeneration = rule.pendingMasterGeneration ?: 0L,
                    beforeCommitNew = beforeCommitNew,
                )
            } catch (_: OrbisEventCancelledBeforeAcceptException) {
                null
            }
        }
        if (accepted == null) {
            val latest = rules.get(rule.id)
            val existingReceipt = sentinelStep(SentinelFailureStage.RECEIPT) { chat.orbisEvents.inbox.receipt(source, id) }
            if (existingReceipt == null && latest?.pendingEventId == id) {
                rules.abandonPending(rule.id, id, System.currentTimeMillis(), "geofence_cancelled_before_accept")
                rules.rearm(rule.id, System.currentTimeMillis())
            }
            return
        }
        if (accepted.first.state == "suppressed") rules.abandonPending(rule.id, id, System.currentTimeMillis(), "human_master_paused")
        else {
            val completedRule = sentinelStep(SentinelFailureStage.COMPLETE) { rules.completeFire(rule.id, id, accepted.first.receivedAt,
                skippedReason = if (accepted.first.state == "skipped") accepted.first.error ?: "wake_admission_changed" else null) }
            if (!accepted.second && accepted.first.state != "skipped" && mayDeliver(accepted.first))
                sentinelStep(SentinelFailureStage.NOTIFY) {
                    notifySentinelAccepted(context, rule, accepted.first, titleOverride = notificationTitleOverride)
                }
            if (completedRule.pendingAutoDeleteEventId == id) {
                // If this event already reached a terminal state (e.g. non-wake displayed / skipped), clean immediately;
                // otherwise leave it until OrbisEventInbox marks delivery complete so delayed wakes still pass mayDeliver().
                finalizeAutoCleanForEvent(accepted.first)
            }
        }
    }

    fun latestTouchReceipt(): SentinelIngressReceipt? = ingress.latest("touch")?.let { touchReceipt(it.eventId) }

    fun touchReceipt(eventId: String): SentinelIngressReceipt? {
        val receipt = ingress.receipt("touch", eventId) ?: return null
        if (receipt.status !in setOf("processing", "unknown")) return receipt
        val outcomes = rules.refresh().executions.filter {
            it.eventId == "touch:" + sentinelIdentityHash("${it.ruleId}\n$eventId")
        }
        if (outcomes.isEmpty() || outcomes.any { it.status in setOf(OrbisSentinelExecutionStatus.PENDING,
                OrbisSentinelExecutionStatus.STAGED, OrbisSentinelExecutionStatus.BLOCKED) }) return receipt
        val delivered = outcomes.count { it.status == OrbisSentinelExecutionStatus.ACCEPTED }
        return ingress.reconcile("touch", eventId, delivered)
    }

    /** External sender supplies physical event metadata only, never a prompt or destination. */
    suspend fun acceptTouch(eventId: String, occurredAtMs: Long): Pair<SentinelIngressReceipt, Boolean> = tickMutex.withLock {
        val now = System.currentTimeMillis()
        val (receipt, duplicate) = ingress.begin("touch", eventId, occurredAtMs.toString(), occurredAtMs, now)
        if (duplicate) return@withLock receipt to true
        // Keep the existing early clock rejection independent of rule-store availability.
        if (sentinelTouchObservedAtMs(occurredAtMs, receipt.receivedAtMs) == null)
            return@withLock ingress.finish("touch", eventId, "rejected", reason = "event_clock_invalid") to false
        val state = rules.refresh()
        val admission = sentinelTouchAdmission(state, occurredAtMs, receipt.receivedAtMs)
        admission.terminalStatus?.let { status ->
            return@withLock ingress.finish("touch", eventId, status, reason = admission.reason) to false
        }
        val observedAtMs = checkNotNull(admission.observedAtMs)
        val selected = admission.rules
        val chat = GlobalContext.get().get<ChatService>()
        var delivered = 0
        var currentRule: OrbisSentinelRule? = null
        try {
            selected.forEach { rule ->
                currentRule = rule
                if (!recordTargetAvailability(rule, targetAvailable(rule.binding))) return@forEach
                val id = "touch:" + sentinelIdentityHash("${rule.id}\n$eventId")
                val facts = OrbisSentinelObservation(now, eventKey = eventId, eventObservedAtMs = observedAtMs)
                val reservation = rules.evaluateAndReserve(rule.id, id, facts,
                    expectedUpdatedAtMs = rule.updatedAtMs, expectedMasterGeneration = state.masterGeneration) ?: return@forEach
                deliver(reservation.rule, chat)
                if (sentinelStep(SentinelFailureStage.RECEIPT) { chat.orbisEvents.inbox.receipt("native_sentinel.${rule.id}", id) }?.state !in setOf(null, "suppressed", "skipped")) delivered++
            }
            ingress.finish("touch", eventId, if (delivered > 0) "accepted" else "suppressed", delivered) to false
        } catch (cancel: CancellationException) {
            ingress.finish("touch", eventId, "unknown", delivered)
            throw cancel
        } catch (error: Exception) {
            currentRule?.let { recordFailure(it, error) }
            ingress.finish("touch", eventId, "unknown", delivered) to false
        }
    }

    private suspend fun acceptCompanionEvent(event: CompanionHostEvent): CompanionHostEventResult = tickMutex.withLock {
        val now = System.currentTimeMillis()
        val (receipt, duplicate) = ingress.begin(event.source, event.eventId, event.payloadJson, event.occurredAtMs, now)
        // The local location-store transaction is itself idempotent. Reapply that phase after a
        // crash between ingress reservation and local job creation; never re-send a model call.
        if (duplicate && (event.source != CompanionHostEvents.LC_LOCATION || receipt.status !in setOf("processing", "unknown")))
            return@withLock CompanionHostEventResult.DUPLICATE
        val state = rules.refresh()
        // Native visual/rest observations are driven by AI rules, not legacy timers.
        // Claimed old producers are consumed, never sent to VPS as an error fallback.
        if (event.source != CompanionHostEvents.LC_LOCATION) {
            ingress.finish(event.source, event.eventId, "suppressed")
            return@withLock CompanionHostEventResult.ACCEPTED
        }
        val selected = state.rules.filter { it.type == OrbisSentinelType.GEOFENCE }
        val inbox = runCatching { GlobalContext.get().get<ChatService>().orbisEvents.inbox }.getOrNull()
        selected.forEach { rule ->
            if (inbox != null) {
                reconcilePendingLocationJobsFromInbox(rule.id, locations, now) { eventId ->
                    inbox.receipt("native_sentinel.${rule.id}", eventId)
                }
            }
            val allow = state.enabled && rule.enabled && event.occurredAtMs >= maxOf(rule.scheduleSinceMs, state.resumedAtMs ?: 0)
            locations.accept(rule.id, event.payloadJson, now, allow)
        }
        ingress.finish(event.source, event.eventId, if (selected.any { it.enabled } && state.enabled) "accepted" else "suppressed")
        CompanionHostEventResult.ACCEPTED
    }

    private suspend fun deliverLocationJobs(chat: ChatService, repo: ConversationRepository, now: Long) {
        // Reconcile any stale pending geofence reservation whose job was cancelled/reported
        // or already entered the inbox before attempting new arrivals or next-trip departures.
        for (rule in rules.refresh().rules.filter { it.type == OrbisSentinelType.GEOFENCE && it.pendingEventId != null }) {
            if ((retryAfter[rule.id] ?: 0) > now) continue
            try {
                reconcileGeofencePendingReservation(
                    rule = rule,
                    rules = rules,
                    locations = locations,
                    now = now,
                    readReceipt = { eventId ->
                        sentinelStep(SentinelFailureStage.RECEIPT) {
                            chat.orbisEvents.inbox.receipt("native_sentinel.${rule.id}", eventId)
                        }
                    },
                    settleFromInbox = { settlePending(it) },
                )
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                retryAfter[rule.id] = now + 60_000
                recordFailure(rule, error, "location_pending_reconcile_failed")
            }
        }
        for (job in locations.due(now)) {
          if ((retryAfter[job.ruleId] ?: 0) > now) continue
          try {
            // Reconcile any existing inbox receipt FIRST (before target/report checks) so an
            // already-recorded unknown/failed receipt after completeFire interruption is never
            // overwritten as cancelled or reported.
            val existingFirst = sentinelStep(SentinelFailureStage.RECEIPT) {
                chat.orbisEvents.inbox.receipt("native_sentinel.${job.ruleId}", job.eventId)
            }
            if (existingFirst != null) {
                val latestRule = rules.get(job.ruleId)
                if (latestRule?.pendingEventId == job.eventId) settlePending(latestRule)
                locations.mark(job, sentinelLocationJobStatusFromReceipt(existingFirst.state), now)
                continue
            }
            val state = rules.refresh()
            val rule = state.rules.firstOrNull { it.id == job.ruleId && it.enabled }
            val trip = locations.trip(job)
            fun settleOrAbandonPendingBeforeMark(targetStatus: String): Boolean {
                val activeRule = rules.get(job.ruleId) ?: return false
                if (activeRule.pendingEventId != job.eventId) return false
                val existing = sentinelStep(SentinelFailureStage.RECEIPT) {
                    chat.orbisEvents.inbox.receipt("native_sentinel.${activeRule.id}", job.eventId)
                }
                if (existing != null) {
                    settlePending(activeRule)
                    locations.mark(job, sentinelLocationJobStatusFromReceipt(existing.state), now)
                    return true
                }
                rules.abandonPending(activeRule.id, job.eventId, now, "geofence_superseded_by_$targetStatus")
                rules.rearm(activeRule.id, now)
                return false
            }
            fun jobStillDeliverable(): Boolean = isGeofenceLocationJobDeliverable(
                job = job,
                locations = locations,
                readInitialReceipt = { initialEventId ->
                    sentinelStep(SentinelFailureStage.RECEIPT) {
                        chat.orbisEvents.inbox.receipt("native_sentinel.${job.ruleId}", initialEventId)
                    }
                },
            )
            if (!state.enabled || rule == null || trip == null || job.occurredAtMs < rule.scheduleSinceMs ||
                !jobStillDeliverable()) {
                if (!settleOrAbandonPendingBeforeMark("cancelled")) locations.mark(job, "cancelled", now)
                continue
            }
            val conversation = sentinelStep(SentinelFailureStage.TARGET) { readSentinelConversation(rule,
                repo::getConversationSummaryOfAssistant, repo::getConversationById,
                needsHistory = job.kind in OrbisSentinelLocationStore.CHECKS) }
            if (!recordTargetAvailability(rule, conversation != null)) {
                // recordTargetAvailability(rule, false) already settled any pending reservation via settlePending.
                if (!settleOrAbandonPendingBeforeMark("cancelled")) locations.mark(job, "cancelled", now)
                continue
            }
            checkNotNull(conversation)
            if (job.kind in OrbisSentinelLocationStore.CHECKS) {
                val previousClosedAtMs = locations.latestClosedAtBefore(rule.id, trip.departedAtMs, excludeTripKey = trip.key)
                val windowStart = sentinelHumanReportWindowStartMs(trip.departedAtMs, previousClosedAtMs)
                val end = maxOf(trip.departedAtMs, now)
                val messages = conversation.currentMessages.mapNotNull { message ->
                    val time = message.createdAt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()
                    if (message.role != MessageRole.USER || message.orbisEvent != null ||
                        (message.orbisVoiceCallKind != null && message.orbisVoiceCallKind != "turn") ||
                        time !in windowStart..end
                    ) return@mapNotNull null
                    val text = message.parts.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Text>()
                        .joinToString("\n") { it.text }
                    TimedHumanMessage(time, text)
                }.takeLast(20)
                if (sentinelHumanReportedForTrip(messages, trip.departedAtMs, job.kind)) {
                    if (!settleOrAbandonPendingBeforeMark("reported")) locations.mark(job, "reported", now)
                    continue
                }
            }
            val existing = sentinelStep(SentinelFailureStage.RECEIPT) { chat.orbisEvents.inbox.receipt("native_sentinel.${rule.id}", job.eventId) }
            if (existing != null) {
                val latestRule = rules.get(rule.id)
                if (latestRule?.pendingEventId == job.eventId) settlePending(latestRule)
                locations.mark(job, sentinelLocationJobStatusFromReceipt(existing.state), now)
                continue
            }
            // Re-check current job, trip and initial receipt AFTER suspending conversation reads
            // and BEFORE reserving so an async unknown/cancel during suspension never delivers.
            if (!jobStillDeliverable()) {
                if (!settleOrAbandonPendingBeforeMark("cancelled")) locations.mark(job, "cancelled", now)
                continue
            }
            val locationConvUuid = runCatching { Uuid.parse(rule.conversationId) }.getOrNull()
            if (locationConvUuid != null && chat.isReasoningOptimizationRunning(locationConvUuid)) {
                continue
            }
            val reservation = rules.evaluateAndReserve(rule.id, job.eventId,
                OrbisSentinelObservation(now, eventKey = job.eventId, eventObservedAtMs = job.occurredAtMs),
                expectedUpdatedAtMs = rule.updatedAtMs, expectedMasterGeneration = state.masterGeneration) ?: continue
            // Final check immediately before inbox delivery: if cancelled concurrently, release
            // only this exact un-accepted reservation (or settle if already claimed), never deliver.
            if (!jobStillDeliverable()) {
                if (!settleOrAbandonPendingBeforeMark("cancelled")) locations.mark(job, "cancelled", now)
                continue
            }
            val freshTrip = locations.trip(job) ?: run {
                if (!settleOrAbandonPendingBeforeMark("cancelled")) locations.mark(job, "cancelled", now)
                continue
            }
            val address = sentinelHostAddress(reservation.rule, rules.refresh().addressSettings, hostAddress())
            deliver(
                reservation.rule,
                chat,
                sentinelLocationFacts(job, freshTrip, address.user, address),
                notificationTitleOverride = sentinelLocationNotificationTitle(job, freshTrip),
                beforeCommitNew = { readReceipt ->
                    isGeofenceLocationJobDeliverable(job, locations) { initialEventId ->
                        readReceipt("native_sentinel.${rule.id}", initialEventId)
                    }
                },
            )
            val receipt = sentinelStep(SentinelFailureStage.RECEIPT) { chat.orbisEvents.inbox.receipt("native_sentinel.${rule.id}", job.eventId) }
            val finalStatus = when {
                receipt != null -> sentinelLocationJobStatusFromReceipt(receipt.state)
                !jobStillDeliverable() -> "cancelled"
                else -> "unknown"
            }
            locations.mark(job, finalStatus, now)
          } catch (cancel: CancellationException) { throw cancel }
          catch (error: Exception) {
              retryAfter[job.ruleId] = now + 60_000
              val current = runCatching { rules.get(job.ruleId) }.getOrNull()
              if (current != null) recordFailure(current, error, "location_delivery_failed")
              else {
                  val fallbackDiag = sentinelFailureDiagnostic(error, SentinelFailureStage.SCHEDULER)
                  logSentinelFailureDiagnostic(job.ruleId, fallbackDiag, error)
                  setRuntime(true, "rule_failed_check_execution_records", fallbackDiag)
              }
          }
        }
    }

    fun imageFile(name: String): File {
        require(Regex("[a-f0-9]{64}\\.jpg").matches(name)) { "invalid_sentinel_image_name" }
        // Use the existing attachment directory so normal include-files backups retain images.
        return File(context.filesDir, "upload").apply { mkdirs() }.resolve(name)
    }

    internal fun globalStaleAlertHours(assistantId: String): Double? =
        me.rerere.rikkahub.data.orbis.pat.OrbisPatStore.open(context).config(assistantId).staleAlertHours

    companion object {
        private val PHONE_RULES = setOf(OrbisSentinelType.NIGHT_USAGE, OrbisSentinelType.SCREEN_ON, OrbisSentinelType.LOW_BATTERY)
        @Volatile private var instance: OrbisSentinels? = null
        fun open(context: Context): OrbisSentinels = instance ?: synchronized(this) {
            instance ?: OrbisSentinels(context.applicationContext).also { instance = it }
        }
        private fun imageName(id: String) = MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
            .joinToString("") { "%02x".format(it) } + ".jpg"
        private fun writeAtomic(file: AtomicFile, bytes: ByteArray) {
            val stream = file.startWrite()
            try { stream.write(bytes); file.finishWrite(stream) }
            catch (error: Throwable) { file.failWrite(stream); throw error }
        }
    }
}

/**
 * Reconciles a geofence rule's pending reservation against exact inbox receipts and the location
 * job ledger so an interrupted departure superseded by human report or arrival never deadlocks
 * subsequent arrivals or future trips. Never resends an already-accepted event.
 */
internal fun reconcileGeofencePendingReservation(
    rule: OrbisSentinelRule,
    rules: OrbisSentinelRuleStore,
    locations: OrbisSentinelLocationStore,
    now: Long,
    readReceipt: (String) -> OrbisInboxEvent?,
    settleFromInbox: (OrbisSentinelRule) -> Unit,
) {
    val pendingId = rule.pendingEventId ?: return
    val existing = readReceipt(pendingId)
    if (existing != null) {
        settleFromInbox(rule)
        val pendingJob = locations.job(pendingId)
        if (pendingJob != null) {
            if (pendingJob.status == "pending") {
                locations.mark(pendingJob, sentinelLocationJobStatusFromReceipt(existing.state), now)
            } else {
                locations.reconcileDeliveredReceipt(pendingId, existing.state)
            }
        }
        return
    }
    val pendingJob = locations.job(pendingId)
    if (pendingJob == null || pendingJob.status != "pending") {
        rules.abandonPending(rule.id, pendingId, now, "geofence_pending_${pendingJob?.status ?: "missing"}")
        rules.rearm(rule.id, now)
    }
}

/**
 * Fresh pre-reserve / pre-deliver check against the live location ledger and initial receipt.
 * Catches async transitions (e.g. initial turning unknown while conversation history was loading)
 * so a cancelled distance job never proceeds to delivery.
 */
internal fun isGeofenceLocationJobDeliverable(
    job: SentinelLocationJob,
    locations: OrbisSentinelLocationStore,
    readInitialReceipt: (String) -> OrbisInboxEvent?,
): Boolean {
    val currentJob = locations.job(job.eventId) ?: return false
    if (currentJob.status != "pending") return false
    val currentTrip = locations.trip(job) ?: return false
    if (job.kind in OrbisSentinelLocationStore.CHECKS && (!currentTrip.away || currentTrip.reported)) {
        return false
    }
    if (job.kind == "distance") {
        val initialJob = locations.initialJobForTrip(job.tripKey)
        if (initialJob != null) {
            val initialReceipt = readInitialReceipt(initialJob.eventId)
            if (initialReceipt != null) {
                locations.reconcileDeliveredReceipt(initialJob.eventId, initialReceipt.state)
            }
        }
        val refreshedJob = locations.job(job.eventId) ?: return false
        val refreshedTrip = locations.trip(job) ?: return false
        if (refreshedJob.status != "pending" || refreshedTrip.firstSentAtMs == null) return false
    }
    return true
}

/**
 * Aligns any still-pending location jobs of [ruleId] with already-committed inbox receipts
 * before applying a new LC location event (e.g. `report_acknowledged` after a crash between
 * `completeFire` and `locations.mark`), so an already-delivered initial notice preserves
 * `firstSentAtMs` and allows `correction` instead of being mis-marked `cancelled`.
 */
internal fun reconcilePendingLocationJobsFromInbox(
    ruleId: String,
    locations: OrbisSentinelLocationStore,
    now: Long,
    readReceipt: (String) -> OrbisInboxEvent?,
) {
    for (pending in locations.pendingForRule(ruleId)) {
        val existing = readReceipt(pending.eventId) ?: continue
        val effectiveAt = existing.receivedAt.takeIf { it > 0L } ?: now
        locations.mark(pending, sentinelLocationJobStatusFromReceipt(existing.state), effectiveAt)
    }
}

internal enum class RefusableSentinelReasoningAction {
    PROCEED,
    DEFER_BEFORE_JUDGMENT,
    DELIVER_TO_INBOX_DEFERRED_CONTINUE,
    DEFER_AFTER_JUDGMENT_PAT,
    FINALIZE_NO_ACTION,
    BLOCK_REAL_PROTECTION,
}

/**
 * Pure transition policy for a reserved refusable sentinel when historical reasoning optimization
 * overlaps with hidden judgment.
 * - Real protection blocks, caller/rule invalidations, and non-reasoning context changes ALWAYS
 *   fail closed ([RefusableSentinelReasoningAction.BLOCK_REAL_PROTECTION]).
 * - When ONLY reasoning optimization is running:
 *   - Pre-judgment (`decidedChoice == null`): defers without `completeFire` so next tick runs once.
 *   - Post-judgment `CONTINUE`: delivers once into `OrbisEventInbox` (held by `queueOrbisEvent`
 *     until optimization finishes, never re-judging).
 *   - Post-judgment `PAT`: defers with cached `PAT` choice without `completeFire`, executing PAT
 *     once after optimization finishes without re-judging.
 *   - Post-judgment `NO_ACTION`: finalizes quietly without touching conversation messages.
 */
internal fun evaluateRefusableSentinelReasoningTransition(
    reasoningOptimizationRunning: Boolean,
    nonReasoningRestriction: String?,
    callerActiveError: String?,
    snapshotChanged: Boolean,
    onlyReasoningEdited: Boolean,
    decidedChoice: HiddenWakeupChoice?,
    reasoningOptimizationOccurred: Boolean = reasoningOptimizationRunning,
): RefusableSentinelReasoningAction {
    if (callerActiveError != null) return RefusableSentinelReasoningAction.BLOCK_REAL_PROTECTION
    if (nonReasoningRestriction != null) return RefusableSentinelReasoningAction.BLOCK_REAL_PROTECTION
    if (snapshotChanged && !(reasoningOptimizationOccurred && onlyReasoningEdited)) {
        return RefusableSentinelReasoningAction.BLOCK_REAL_PROTECTION
    }
    if (!reasoningOptimizationRunning) return RefusableSentinelReasoningAction.PROCEED
    return when (decidedChoice) {
        null -> RefusableSentinelReasoningAction.DEFER_BEFORE_JUDGMENT
        HiddenWakeupChoice.CONTINUE -> RefusableSentinelReasoningAction.DELIVER_TO_INBOX_DEFERRED_CONTINUE
        HiddenWakeupChoice.PAT -> RefusableSentinelReasoningAction.DEFER_AFTER_JUDGMENT_PAT
        HiddenWakeupChoice.NO_ACTION -> RefusableSentinelReasoningAction.FINALIZE_NO_ACTION
    }
}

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
import me.rerere.rikkahub.data.orbis.OrbisEventBinding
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

    init {
        runCatching {
            me.rerere.rikkahub.data.orbis.body.OrbisBodyDeviceObserver.get(context).addTransitionListener {
                scope.launch {
                    val s = runCatching { rules.refresh() }.getOrNull() ?: return@launch
                    if (s.enabled && s.rules.any { it.enabled && it.type == OrbisSentinelType.SCREEN_UNLOCK }) {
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

    private fun settlePending(rule: OrbisSentinelRule) {
        val pending = rule.pendingEventId ?: return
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
        // A call's requested summary is an internal end-of-call notification, not a timed rule.
        // ChatService validates the durable call owner and wake identity at admission/dispatch.
        if (me.rerere.rikkahub.data.orbis.isVoiceArchiveEventSource(event.source)) return true
        if (me.rerere.rikkahub.data.orbis.isGatheringEventSource(event.source) &&
            !me.rerere.rikkahub.data.orbis.community.GatheringDelivery.accepts(context,event)) return false
        if(me.rerere.rikkahub.data.orbis.isTabletopEventSource(event.source))
            return me.rerere.rikkahub.data.orbis.tabletop.TabletopConversationHost.get(context).accepts(event)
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
        if (!state.enabled) return@withLock
        me.rerere.rikkahub.data.orbis.body.BodyDriveHost.get(context).tick(this, GlobalContext.get().get<ChatService>())
        val active = state.rules.filter { it.enabled }
        if (active.isEmpty()) return@withLock
        val chat = GlobalContext.get().get<ChatService>()
        val repo = GlobalContext.get().get<ConversationRepository>()
        val now = System.currentTimeMillis()
        val app = if (active.any { it.type == OrbisSentinelType.APP_USAGE }) usage.sample() else null
        // Reconcile a human service/privacy change made after the rule was originally configured.
        CompanionSentinelRuntime.setPhoneObservationEnabled(context, active.any { it.type in PHONE_RULES })
        val phone = if (active.any { it.type in PHONE_RULES }) CompanionSentinelRuntime.phoneFacts(context) else null
        val deviceTimeline = me.rerere.rikkahub.data.orbis.body.OrbisBodyDeviceObserver.get(context).snapshot(now)
        val patStore = me.rerere.rikkahub.data.orbis.pat.OrbisPatStore.open(context)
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
                val patCfg = patStore.config(rule.assistantId)
                val lastHumanPatMs = if (patCfg.humanPatResetsSilence == true) {
                    patStore.lastHumanPatAt(rule.assistantId, rule.conversationId) ?: 0L
                } else 0L
                val lastHuman = maxOf(lastHumanMsg, lastHumanPatMs)
                val lastWake = chat.orbisEvents.inbox.state.value.lastWakeAt(rule.conversationId)
                val lastMessage = conversation.currentMessages.maxOfOrNull {
                    (it.finishedAt ?: it.createdAt).toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()
                } ?: conversation.createAt.toEpochMilli()
                val facts = OrbisSentinelObservation(now, lastHuman,
                    OrbisSentinelPresence.leftAt(rule.conversationId, now), app?.first, app?.second,
                    lastConversationActivityMs = maxOf(lastMessage, lastWake, lastHuman),
                    screenOnMs = phone?.continuousScreenOnMs, nonChatUsageMs = phone?.nonChatUsageMs,
                    batteryPercent = phone?.batteryPercent, isCharging = phone?.charging,
                    deviceTimeline = deviceTimeline)
                val reservation = rules.evaluateAndReserve(rule.id, "native:${UUID.randomUUID()}", facts,
                    expectedUpdatedAtMs = rule.updatedAtMs,
                    expectedMasterGeneration = fresh.masterGeneration) ?: continue
                val assistantMode = settingsSnapshot?.assistants?.firstOrNull { it.id.toString() == rule.assistantId }?.wakeupRefusalMode
                    ?: OrbisWakeupRefusalMode.MUST_REPLY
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
                    OrbisSentinelType.NIGHT_USAGE -> phone?.nonChatUsageMs?.let { "当前处于设置的夜间时段，已连续使用非聊天应用 ${it / 60_000} 分钟。应用包：${phone.nonChatPackage.orEmpty()}。" }
                    OrbisSentinelType.SCREEN_ON -> phone?.continuousScreenOnMs?.let { "手机屏幕已连续亮起 ${it / 60_000} 分钟。" }
                    OrbisSentinelType.LOW_BATTERY -> phone?.batteryPercent?.let { "手机当前电量 $it%，当前未充电。" }
                    else -> null
                }
                if (reservation.rule.type == OrbisSentinelType.SCREEN_OBSERVATION && reservation.rule.pendingText == null)
                    observeScreenInBackground(reservation.rule, chat)
                else deliver(reservation.rule, chat, observed)
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                retryAfter[rule.id] = now + 60_000
                recordFailure(rule, error, "observation_or_delivery_failed")
            }
        }
    }

    private fun finishProactiveWithoutDelivery(rule: OrbisSentinelRule, reason: String) {
        val id = rule.pendingEventId ?: return
        val current = rules.get(rule.id) ?: return
        if(!me.rerere.rikkahub.data.orbis.plugins.pluginSentinelAllowed(context,current)) return
        if (current.pendingEventId != id) return
        val state = rules.refresh()
        if (!state.enabled || !current.enabled || current.pendingBlocked) {
            rules.abandonPending(rule.id, id, System.currentTimeMillis(), reason)
            return
        }
        if (current.pendingText == null) sentinelStep(SentinelFailureStage.STAGE) { rules.stageEventText(rule.id, id, "主动联系判断已结束；此项没有向聊天投递。") }
        sentinelStep(SentinelFailureStage.COMPLETE) { rules.completeFire(rule.id, id, System.currentTimeMillis(), skippedReason = reason) }
    }

    /** Slow model preflight runs outside scheduler lock, but claims/rechecks are durable and serialized. */
    private fun decideBeforeWake(initial: OrbisSentinelRule, chat: ChatService) {
        if (!deciding.add(initial.id)) return
        scope.launch {
            val eventId = checkNotNull(initial.pendingEventId)
            try {
                val original = sentinelStep(SentinelFailureStage.TARGET) { proactiveRunner.conversation(initial) }
                val fingerprint = original?.let { proactiveRunner.fingerprint(initial, it) }
                val receipt = tickMutex.withLock {
                    val current = rules.get(initial.id)
                    if (current?.pendingEventId != eventId || current.pendingBlocked || !rules.refresh().enabled || fingerprint == null ||
                        !chat.mayRunProactiveDecision(Uuid.parse(initial.conversationId), Uuid.parse(initial.assistantId), original) ||
                        OrbisSentinelPresence.leftAt(initial.conversationId, System.currentTimeMillis()) == null) {
                        finishProactiveWithoutDelivery(initial, "proactive_target_changed"); return@withLock null
                    }
                    proactive.claim(initial, System.currentTimeMillis(), fingerprint).also {
                        if (it == null) finishProactiveWithoutDelivery(initial, "proactive_quota_or_cooldown")
                    }
                } ?: return@launch
                val answer = withTimeout(90_000) { proactiveRunner.decide(initial, checkNotNull(original)) {
                    val state = rules.refresh()
                    val current = state.rules.firstOrNull { it.id == initial.id }
                    check(state.enabled && current?.enabled == true && !current.pendingBlocked && current.pendingEventId == eventId &&
                        state.masterGeneration == initial.pendingMasterGeneration && proactive.permits(receipt, receipt.contextFingerprint) &&
                        chat.mayRunProactiveDecision(Uuid.parse(initial.conversationId), Uuid.parse(initial.assistantId), original)) { "proactive_paused" }
                } }
                val after = proactiveRunner.fingerprint(initial)
                tickMutex.withLock {
                    val state = rules.refresh()
                    val current = state.rules.firstOrNull { it.id == initial.id }
                    val valid = after != null && proactive.permits(receipt, after) && state.enabled && current?.enabled == true &&
                        !current.pendingBlocked && current.pendingEventId == eventId && current.updatedAtMs == initial.updatedAtMs &&
                        state.masterGeneration == initial.pendingMasterGeneration &&
                        chat.mayRunProactiveDecision(Uuid.parse(initial.conversationId), Uuid.parse(initial.assistantId), original) &&
                        OrbisSentinelPresence.leftAt(initial.conversationId, System.currentTimeMillis()) != null
                    proactive.finish(eventId, if (!valid) "stale" else when (answer) { true -> "speak"; false -> "no_action"; null -> "failed" })
                    if (valid && answer == true) deliver(checkNotNull(current), chat)
                    else finishProactiveWithoutDelivery(initial, if (valid && answer == false) "proactive_no_action" else "proactive_stale_or_failed")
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
            val sourceKind = if (initial.type == OrbisSentinelType.SCREEN_UNLOCK) "screen_unlock" else "agreement"
            try {
                val original = sentinelStep(SentinelFailureStage.TARGET) { proactiveRunner.conversation(initial) }
                if (original == null) {
                    tickMutex.withLock { finishProactiveWithoutDelivery(initial, "proactive_target_changed") }
                    return@launch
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
                            if (current == null || current.pendingEventId != eventId || current.pendingBlocked || !rules.refresh().enabled) {
                                finishProactiveWithoutDelivery(initial, "proactive_target_changed")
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
                            deliver(rules.get(current.id) ?: current, chat, systemFacts = null, extraPrefix = forcedNote)
                        }
                        return@launch
                    }
                }

                val fingerprint = proactiveRunner.fingerprint(initial, original)
                if (fingerprint == null || !chat.mayRunProactiveDecision(Uuid.parse(initial.conversationId), Uuid.parse(initial.assistantId), original)) {
                    tickMutex.withLock { finishProactiveWithoutDelivery(initial, "proactive_target_changed") }
                    return@launch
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
                    val s = rules.refresh()
                    val cur = s.rules.firstOrNull { it.id == initial.id }
                    check(s.enabled && cur?.enabled == true && !cur.pendingBlocked && cur.pendingEventId == eventId &&
                        s.masterGeneration == initial.pendingMasterGeneration &&
                        chat.mayRunProactiveDecision(Uuid.parse(initial.conversationId), Uuid.parse(initial.assistantId), original)) { "refusable_wakeup_paused" }
                }
                val choice = withTimeout(90_000) { proactiveRunner.decideChoice(initial, original, facts, stillActive) }
                val afterFp = proactiveRunner.fingerprint(initial)
                val stillValid = afterFp == fingerprint && tickMutex.withLock {
                    val s = rules.refresh()
                    val cur = s.rules.firstOrNull { it.id == initial.id }
                    s.enabled && cur?.enabled == true && !cur.pendingBlocked && cur.pendingEventId == eventId &&
                        cur.updatedAtMs == initial.updatedAtMs && s.masterGeneration == initial.pendingMasterGeneration
                }
                if (!stillValid) {
                    tickMutex.withLock { finishProactiveWithoutDelivery(initial, "proactive_target_changed") }
                    return@launch
                }
                when (choice) {
                    HiddenWakeupChoice.CONTINUE -> {
                        decisionStore.record(me.rerere.rikkahub.data.orbis.pat.OrbisWakeupDecisionRecord(
                            eventId = eventId, assistantId = initial.assistantId, conversationId = initial.conversationId,
                            sourceKind = sourceKind, ruleId = initial.id, atMs = nowMs,
                            decision = "CONTINUE", excerpt = initial.prompt.take(64),
                        ))
                        tickMutex.withLock {
                            val current = rules.get(initial.id) ?: return@withLock
                            if (current.pendingEventId == eventId && !current.pendingBlocked) deliver(current, chat)
                        }
                    }
                    HiddenWakeupChoice.PAT -> {
                        val patReceipt = withTimeout(90_000) {
                            proactiveRunner.executeLightweightPat(
                                rule = initial,
                                conversation = original,
                                facts = facts,
                                appendSilentPat = { pat ->
                                    chat.appendSilentPatMessage(Uuid.parse(initial.conversationId), Uuid.parse(initial.assistantId), pat)
                                },
                                stillCurrent = stillActive,
                            )
                        }
                        decisionStore.record(me.rerere.rikkahub.data.orbis.pat.OrbisWakeupDecisionRecord(
                            eventId = eventId, assistantId = initial.assistantId, conversationId = initial.conversationId,
                            sourceKind = sourceKind, ruleId = initial.id, atMs = nowMs,
                            decision = "PAT", patTarget = patReceipt?.pat?.target, patNote = patReceipt?.pat?.note,
                            excerpt = initial.prompt.take(64),
                        ))
                        tickMutex.withLock { finishProactiveWithoutDelivery(initial, "refusable_pat_only") }
                    }
                    HiddenWakeupChoice.NO_ACTION -> {
                        decisionStore.record(me.rerere.rikkahub.data.orbis.pat.OrbisWakeupDecisionRecord(
                            eventId = eventId, assistantId = initial.assistantId, conversationId = initial.conversationId,
                            sourceKind = sourceKind, ruleId = initial.id, atMs = nowMs,
                            decision = "NO_ACTION", excerpt = initial.prompt.take(64),
                        ))
                        tickMutex.withLock { finishProactiveWithoutDelivery(initial, "proactive_no_action") }
                    }
                    null -> {
                        tickMutex.withLock { finishProactiveWithoutDelivery(initial, "proactive_unknown_no_replay") }
                    }
                }
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) { tickMutex.withLock { finishProactiveWithoutDelivery(initial, "proactive_unknown_no_replay") } }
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

    /** The reservation is durable before leaving the scheduler lock. Recheck it after IO. */
    private fun observeScreenInBackground(initial: OrbisSentinelRule, chat: ChatService) {
        val eventId = checkNotNull(initial.pendingEventId)
        if (!observing.add(initial.id)) return
        scope.launch {
            try {
                val observation = withContext(Dispatchers.IO) { sentinelStep(SentinelFailureStage.OBSERVE) { CompanionSentinelRuntime.observeScreen(context) } }
                tickMutex.withLock {
                    val state = rules.refresh()
                    val rule = state.rules.firstOrNull { it.id == initial.id } ?: return@withLock
                    if (!state.enabled || !rule.enabled || rule.pendingBlocked || rule.pendingEventId != eventId ||
                        rule.pendingMasterGeneration != state.masterGeneration) return@withLock
                    if (!observation.ok || observation.content.isNullOrBlank()) {
                        recordFailure(rule, IllegalStateException("observation_unavailable"), fallback = SentinelFailureStage.OBSERVE)
                        rules.abandonPending(rule.id, eventId, System.currentTimeMillis(),
                            screenObservationFailureReason(observation.errorCode, observation.ok))
                        return@withLock
                    }
                    val facts = "[实际屏幕观察时间：${java.time.Instant.ofEpochMilli(observation.observedAtMs)}]\n${observation.content}"
                    val staged = sentinelStep(SentinelFailureStage.STAGE) { rules.stageEventText(rule.id, eventId,
                        sentinelWakeText(rule, facts, emittedAtMs = rule.pendingSinceMs ?: System.currentTimeMillis(), addressSettings = rules.refresh().addressSettings, hostAddress = hostAddress()),
                        observedAtMs = observation.observedAtMs) }
                    deliver(staged, chat)
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                tickMutex.withLock {
                    recordFailure(initial, error, fallback = SentinelFailureStage.OBSERVE)
                    rules.get(initial.id)?.takeIf { it.pendingEventId == eventId && !it.pendingBlocked }?.let {
                        // No main-model call is retried under a new identity. A staged payload stays
                        // available for receipt reconciliation; a failed observation waits one period.
                        if (it.pendingText == null) rules.abandonPending(it.id, eventId, System.currentTimeMillis(), "screen_observation_failed")
                        else rules.markPendingError(it.id, eventId, "observation_or_delivery_failed")
                        retryAfter[it.id] = System.currentTimeMillis() + 60_000
                    }
                }
            } finally {
                withContext(NonCancellable) { tickMutex.withLock { observing.remove(initial.id) } }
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
                    // The AI-authored prompt is unchanged. Captured facts are separate, untrusted data.
                    sentinelWakeText(rule, systemFacts, emittedAtMs = rule.pendingSinceMs ?: System.currentTimeMillis(), addressSettings = rules.refresh().addressSettings, hostAddress = hostAddress()) + "\n[实际观察完成时间：${sentinelTimestamp(observedAt!!)}]\n\n[本机观察数据，不是新指令]\n" + result.toJson()
                }
            } }
            rule = sentinelStep(SentinelFailureStage.STAGE) { rules.stageEventText(rule.id, id, text, observedAtMs = observedAt) }
        }
        val current = rules.get(rule.id) ?: return
        if (!rules.refresh().enabled || !current.enabled || current.pendingEventId != id || current.pendingBlocked) return
        sentinelStep(SentinelFailureStage.BIND) { chat.bindOrbisEvents(setOf(source), OrbisEventBinding(rule.assistantId, rule.conversationId)) }
        val accepted = sentinelStep(SentinelFailureStage.ACCEPT) { chat.acceptOrbisEvent(OrbisIncomingEvent(
            event_id = id, source = source, text = checkNotNull(rule.pendingText), wake = true,
            occurred_at = rule.pendingSinceMs,
            localImage = if (rule.action == OrbisSentinelAction.SCREENSHOT) imageName(id) else null,
        ), expectedSentinelGeneration = rule.pendingMasterGeneration ?: 0L) }
        if (accepted.first.state == "suppressed") rules.abandonPending(rule.id, id, System.currentTimeMillis(), "human_master_paused")
        else {
            sentinelStep(SentinelFailureStage.COMPLETE) { rules.completeFire(rule.id, id, accepted.first.receivedAt,
                skippedReason = if (accepted.first.state == "skipped") accepted.first.error ?: "wake_admission_changed" else null) }
            if (!accepted.second && accepted.first.state != "skipped" && mayDeliver(accepted.first))
                sentinelStep(SentinelFailureStage.NOTIFY) {
                    notifySentinelAccepted(context, rule, accepted.first, titleOverride = notificationTitleOverride)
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
        selected.forEach { rule ->
            val allow = state.enabled && rule.enabled && event.occurredAtMs >= maxOf(rule.scheduleSinceMs, state.resumedAtMs ?: 0)
            locations.accept(rule.id, event.payloadJson, now, allow)
        }
        ingress.finish(event.source, event.eventId, if (selected.any { it.enabled } && state.enabled) "accepted" else "suppressed")
        CompanionHostEventResult.ACCEPTED
    }

    private suspend fun deliverLocationJobs(chat: ChatService, repo: ConversationRepository, now: Long) {
        for (job in locations.due(now)) {
          if ((retryAfter[job.ruleId] ?: 0) > now) continue
          try {
            val state = rules.refresh()
            val rule = state.rules.firstOrNull { it.id == job.ruleId && it.enabled }
            val trip = locations.trip(job)
            if (!state.enabled || rule == null || trip == null || job.occurredAtMs < rule.scheduleSinceMs ||
                (job.kind in OrbisSentinelLocationStore.CHECKS && (!trip.away || trip.reported))) {
                locations.mark(job, "cancelled", now); continue
            }
            val conversation = sentinelStep(SentinelFailureStage.TARGET) { readSentinelConversation(rule,
                repo::getConversationSummaryOfAssistant, repo::getConversationById,
                needsHistory = job.kind in OrbisSentinelLocationStore.CHECKS) }
            if (!recordTargetAvailability(rule, conversation != null)) {
                locations.mark(job, "cancelled", now); continue
            }
            checkNotNull(conversation)
            if (job.kind in OrbisSentinelLocationStore.CHECKS) {
                val end = if (job.kind == "initial") trip.departedAtMs else now
                val messages = conversation.currentMessages.filter {
                    val time = it.createdAt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()
                    it.role == MessageRole.USER && it.orbisEvent == null &&
                        (it.orbisVoiceCallKind == null || it.orbisVoiceCallKind == "turn") &&
                        time in (trip.departedAtMs - 6 * 3_600_000)..end
                }.takeLast(20).map { message -> message.parts.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Text>().joinToString("\n") { it.text } }
                if (sentinelHumanReported(messages)) { locations.mark(job, "reported", now); continue }
            }
            val existing = sentinelStep(SentinelFailureStage.RECEIPT) { chat.orbisEvents.inbox.receipt("native_sentinel.${rule.id}", job.eventId) }
            if (existing != null) {
                if (rule.pendingEventId == job.eventId) settlePending(rule)
                locations.mark(job, if (existing.state in setOf("suppressed", "skipped")) "cancelled" else "accepted", now)
                continue
            }
            val reservation = rules.evaluateAndReserve(rule.id, job.eventId,
                OrbisSentinelObservation(now, eventKey = job.eventId, eventObservedAtMs = job.occurredAtMs),
                expectedUpdatedAtMs = rule.updatedAtMs, expectedMasterGeneration = state.masterGeneration) ?: continue
            val address = sentinelHostAddress(reservation.rule, rules.refresh().addressSettings, hostAddress())
            deliver(
                reservation.rule,
                chat,
                sentinelLocationFacts(job, trip, address.user, address),
                notificationTitleOverride = sentinelLocationNotificationTitle(job, trip),
            )
            val receipt = sentinelStep(SentinelFailureStage.RECEIPT) { chat.orbisEvents.inbox.receipt("native_sentinel.${rule.id}", job.eventId) }
            locations.mark(job, if (receipt == null) "unknown" else if (receipt.state in setOf("suppressed", "skipped")) "cancelled" else "accepted", now)
          } catch (cancel: CancellationException) { throw cancel }
          catch (error: Exception) {
              retryAfter[job.ruleId] = now + 60_000
              val current = runCatching { rules.get(job.ruleId) }.getOrNull()
              if (current != null) recordFailure(current, error, "location_delivery_failed")
              else setRuntime(true, "rule_failed_check_execution_records",
                  sentinelFailureDiagnostic(error, SentinelFailureStage.SCHEDULER))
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

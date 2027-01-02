package me.rerere.rikkahub.data.orbis.encounter

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.orbis.OrbisEventBinding
import me.rerere.rikkahub.data.orbis.OrbisEventCancelledBeforeAcceptException
import me.rerere.rikkahub.data.orbis.OrbisInboxEvent
import me.rerere.rikkahub.data.orbis.OrbisIncomingEvent
import me.rerere.rikkahub.data.orbis.isEncounterEventSource
import me.rerere.rikkahub.data.orbis.tabletop.TabletopArchiveStore
import me.rerere.rikkahub.data.orbis.tabletop.TabletopConversationHost
import me.rerere.rikkahub.service.ChatService
import org.koin.core.context.GlobalContext
import java.util.UUID

internal data class EncounterBridgeCallResponse(
    val result: JsonObject,
    val observedAtMs: Long? = null,
)

internal sealed interface EncounterManualReconnectResult {
    data class Connected(val roomCode: String, val alreadySeated: Boolean = false) : EncounterManualReconnectResult
    data class Failed(val message: String) : EncounterManualReconnectResult
}

internal interface EncounterWebBridge {
    val isAlive: Boolean
    suspend fun invokeCompanion(toolName: String, args: JsonObject, timeoutMs: Long): JsonObject
    suspend fun invokeCompanionWithMeta(
        toolName: String,
        args: JsonObject,
        timeoutMs: Long,
    ): EncounterBridgeCallResponse = EncounterBridgeCallResponse(invokeCompanion(toolName, args, timeoutMs), null)
    fun setThinking(active: Boolean, opaqueAssistantId: String, roomCode: String) = Unit
}

internal data class EncounterSeatedBinding(
    val sessionId: String,
    val assistantId: String,
    val conversationId: String,
    val roomCode: String,
    val archiveRunId: String,
)

internal data class EncounterSessionSnapshot(
    val sessionId: String,
    val assistantId: String,
    val assistantName: String,
    val conversationId: String?,
    val conversationTitle: String,
    val entryUrl: String = ENCOUNTER_DEFAULT_ENTRY_URL,
    val companionMode: EncounterCompanionMode = EncounterCompanionMode.FREE,
    val wakeEnabled: Boolean = companionMode.wakeEnabled,
    val seated: Boolean = false,
    val following: Boolean? = null,
    val roomCode: String? = null,
    val archiveRunId: String? = null,
    val pageReady: Boolean = false,
    val lastWakeSummary: String? = null,
)

/**
 * Process-local host coordinating the live native Encounter WebView, its bound Orbis
 * assistant + original conversation, the 5 companion tools, debounced wake events,
 * and post-play auto-summary archiving via `TabletopArchiveStore`.
 * Never spawns a second browser; runs strictly against the single mounted WebView session.
 */
internal class EncounterConversationHost private constructor(
    private val dispatchWake: suspend (assistantId: String, conversationId: String, eventId: String, text: String, occurredAtMs: Long) -> Unit,
    private val dispatchEndingSummary: suspend (assistantId: String, conversationId: String, runId: String, eventId: String, text: String, occurredAtMs: Long) -> Unit = { _, _, _, _, _, _ -> },
    private val isAutoArchiveEnabled: () -> Boolean = { false },
    private val acceptEndingEvent: (OrbisInboxEvent) -> Boolean = { false },
    private val hasPendingWake: (assistantId: String, conversationId: String) -> Boolean = { _, _ -> false },
    private val isConversationBusy: (conversationId: String) -> Boolean = { false },
    private val latestHumanMessageAtMs: (conversationId: String) -> Long = { 0L },
    private val suppressSupersededWakes: suspend (assistantId: String, conversationId: String, observedAtMs: Long) -> Unit = { _, _, _ -> },
    private val bindingStore: EncounterBindingStorage = InMemoryEncounterBindingStore(),
    private val nowProvider: () -> Long = System::currentTimeMillis,
    private val autoResumeRetryDelaysMs: List<Long> = DEFAULT_AUTO_RESUME_RETRY_DELAYS_MS,
    private val autoMountReadyTimeoutMs: Long = DEFAULT_AUTO_MOUNT_READY_TIMEOUT_MS,
    private val wakeQuietMs: Long = EncounterPolicy.WAKE_QUIET_MS,
    private val wakePriorityCooldownMs: Long = EncounterPolicy.WAKE_PRIORITY_COOLDOWN_MS,
    private val wakeAmbientCooldownMs: Long = EncounterPolicy.WAKE_AMBIENT_COOLDOWN_MS,
    private val wakePostToolGraceMs: Long = EncounterPolicy.WAKE_POST_TOOL_GRACE_MS,
    private val wakeBusyRecheckMs: Long = EncounterPolicy.WAKE_BUSY_RECHECK_MS,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val callMutex = Mutex()
    private val coalescer = EncounterWakeCoalescer(
        quietMs = wakeQuietMs,
        priorityCooldownMs = wakePriorityCooldownMs,
        ambientCooldownMs = wakeAmbientCooldownMs,
        postToolGraceMs = wakePostToolGraceMs,
    )

    private var activeSession: EncounterSessionSnapshot? = null
    private var attachedBridge: EncounterWebBridge? = null
    private var attachedSessionId: String? = null
    private var wakeJob: Job? = null
    private var autoResumeJob: Job? = null
    private var activeToolCalls: Int = 0
    private val thinkingLeasesByScope = mutableMapOf<Pair<String, String>, Int>()
    private var pushedThinkingTarget: ThinkingTarget? = null
    private var lastObservedToolAtMs: Long = 0L
    private var lastNonSilentMode: EncounterCompanionMode = EncounterCompanionMode.FREE
    private var lastFailedSignature: String? = null
    private var consecutiveIdenticalFailures: Int = 0
    private var recentBurstCount: Int = 0
    private var recentBurstLastAtMs: Long = 0L
    @Volatile
    private var backgroundLauncher: (suspend (assistantId: String, conversationId: String) -> Boolean)? = null
    private var lastSeatSessionId: String? = null
    private var lastSeatRunId: String? = null
    private var lastSeatRoomCode: String? = null
    private var lastSeatAssistantId: String? = null
    private var lastSeatConversationId: String? = null
    private var lastSeatKeepTicket: Boolean = false
    private val inFlightEndingRunIds = mutableSetOf<String>()
    private val requestedEndingRunIds = mutableSetOf<String>()

    private data class PendingEncounterEnding(
        val assistantId: String,
        val conversationId: String?,
        val runId: String?,
        val roomCode: String?,
        val reason: String,
    )

    private data class AutoResumeCandidate(
        val sessionId: String,
        val assistantId: String,
        val conversationId: String,
        val runId: String,
        val roomCode: String,
    )

    private data class WebBoundCabin(
        val roomCode: String,
        val isCurrentHumanRoom: Boolean,
        val humanCode: String? = null,
        val longTermStay: Boolean = false,
    )

    private data class ThinkingTarget(
        val bridge: EncounterWebBridge,
        val sessionId: String,
        val opaqueAssistantId: String,
        val roomCode: String,
    )

    private val _sessionFlow = MutableStateFlow<EncounterSessionSnapshot?>(null)
    val sessionFlow: StateFlow<EncounterSessionSnapshot?> = _sessionFlow.asStateFlow()

    companion object {
        // Total retry window (16.9s + bridge call latency) covers Encounter's 15s accidental-disconnect seat lease.
        private val DEFAULT_AUTO_RESUME_RETRY_DELAYS_MS = listOf(400L, 2_000L, 3_500L, 5_000L, 6_000L)
        private const val DEFAULT_AUTO_MOUNT_READY_TIMEOUT_MS = 20_000L

        @Volatile
        private var instance: EncounterConversationHost? = null

        fun get(context: Context): EncounterConversationHost = instance ?: synchronized(this) {
            val appCtx = context.applicationContext
            instance ?: EncounterConversationHost(
                dispatchWake = { assistantId, conversationId, eventId, text, occurredAtMs ->
                    deliverWakeToOrbisChat(assistantId, conversationId, eventId, text, occurredAtMs)
                },
                dispatchEndingSummary = { assistantId, conversationId, runId, eventId, text, occurredAtMs ->
                    deliverEndingSummaryToOrbisChat(appCtx, assistantId, conversationId, runId, eventId, text, occurredAtMs)
                },
                isAutoArchiveEnabled = { TabletopArchiveStore(appCtx).enabled() },
                acceptEndingEvent = { event -> TabletopConversationHost.get(appCtx).acceptsExternalEndingEvent(event) },
                hasPendingWake = { assistantId, conversationId ->
                    hasPendingWakeInOrbisChat(assistantId, conversationId)
                },
                isConversationBusy = { conversationId ->
                    isConversationBusyInOrbisChat(conversationId)
                },
                latestHumanMessageAtMs = { conversationId ->
                    latestHumanMessageAtMsInOrbisChat(conversationId)
                },
                suppressSupersededWakes = { assistantId, conversationId, observedAtMs ->
                    suppressSupersededWakesInOrbisChat(assistantId, conversationId, observedAtMs)
                },
                bindingStore = SharedPrefsEncounterBindingStore(appCtx),
            ).also { instance = it }
        }

        internal fun createForTest(
            dispatchWake: suspend (assistantId: String, conversationId: String, seq: Long, text: String, occurredAtMs: Long) -> Unit,
            nowProvider: () -> Long = System::currentTimeMillis,
            hasPendingWake: (assistantId: String, conversationId: String) -> Boolean = { _, _ -> false },
            isConversationBusy: (conversationId: String) -> Boolean = { false },
            latestHumanMessageAtMs: (conversationId: String) -> Long = { 0L },
            suppressSupersededWakes: suspend (assistantId: String, conversationId: String, observedAtMs: Long) -> Unit = { _, _, _ -> },
            bindingStore: EncounterBindingStorage = InMemoryEncounterBindingStore(),
            autoResumeRetryDelaysMs: List<Long> = listOf(0L, 20L, 40L, 60L),
            autoMountReadyTimeoutMs: Long = 2_000L,
            wakeQuietMs: Long = 1_600L,
            wakePriorityCooldownMs: Long = 15_000L,
            wakeAmbientCooldownMs: Long = 60_000L,
            wakePostToolGraceMs: Long = 0L,
            wakeBusyRecheckMs: Long = 120L,
        ): EncounterConversationHost = EncounterConversationHost(
            dispatchWake = { aid, cid, eventId, text, at ->
                val seq = eventId.substringAfter(":wake:", "").substringBefore('_').toLongOrNull()
                    ?: eventId.removePrefix("encounter_").substringBefore('_').toLongOrNull()
                    ?: 0L
                dispatchWake(aid, cid, seq, text, at)
            },
            hasPendingWake = hasPendingWake,
            isConversationBusy = isConversationBusy,
            latestHumanMessageAtMs = latestHumanMessageAtMs,
            suppressSupersededWakes = suppressSupersededWakes,
            bindingStore = bindingStore,
            nowProvider = nowProvider,
            autoResumeRetryDelaysMs = autoResumeRetryDelaysMs,
            autoMountReadyTimeoutMs = autoMountReadyTimeoutMs,
            wakeQuietMs = wakeQuietMs,
            wakePriorityCooldownMs = wakePriorityCooldownMs,
            wakeAmbientCooldownMs = wakeAmbientCooldownMs,
            wakePostToolGraceMs = wakePostToolGraceMs,
            wakeBusyRecheckMs = wakeBusyRecheckMs,
        )

        internal fun createForArchiveTest(
            dispatchWake: suspend (assistantId: String, conversationId: String, eventId: String, text: String, occurredAtMs: Long) -> Unit,
            dispatchEndingSummary: suspend (assistantId: String, conversationId: String, runId: String, eventId: String, text: String, occurredAtMs: Long) -> Unit,
            isAutoArchiveEnabled: () -> Boolean = { true },
            acceptEndingEvent: (OrbisInboxEvent) -> Boolean = { false },
            hasPendingWake: (assistantId: String, conversationId: String) -> Boolean = { _, _ -> false },
            isConversationBusy: (conversationId: String) -> Boolean = { false },
            latestHumanMessageAtMs: (conversationId: String) -> Long = { 0L },
            suppressSupersededWakes: suspend (assistantId: String, conversationId: String, observedAtMs: Long) -> Unit = { _, _, _ -> },
            bindingStore: EncounterBindingStorage = InMemoryEncounterBindingStore(),
            nowProvider: () -> Long = System::currentTimeMillis,
            autoResumeRetryDelaysMs: List<Long> = listOf(0L, 20L, 40L, 60L),
            autoMountReadyTimeoutMs: Long = 2_000L,
            wakeQuietMs: Long = 1_600L,
            wakePriorityCooldownMs: Long = 15_000L,
            wakeAmbientCooldownMs: Long = 60_000L,
            wakePostToolGraceMs: Long = 0L,
            wakeBusyRecheckMs: Long = 120L,
        ): EncounterConversationHost = EncounterConversationHost(
            dispatchWake = dispatchWake,
            dispatchEndingSummary = dispatchEndingSummary,
            isAutoArchiveEnabled = isAutoArchiveEnabled,
            acceptEndingEvent = acceptEndingEvent,
            hasPendingWake = hasPendingWake,
            isConversationBusy = isConversationBusy,
            latestHumanMessageAtMs = latestHumanMessageAtMs,
            suppressSupersededWakes = suppressSupersededWakes,
            bindingStore = bindingStore,
            nowProvider = nowProvider,
            autoResumeRetryDelaysMs = autoResumeRetryDelaysMs,
            autoMountReadyTimeoutMs = autoMountReadyTimeoutMs,
            wakeQuietMs = wakeQuietMs,
            wakePriorityCooldownMs = wakePriorityCooldownMs,
            wakeAmbientCooldownMs = wakeAmbientCooldownMs,
            wakePostToolGraceMs = wakePostToolGraceMs,
            wakeBusyRecheckMs = wakeBusyRecheckMs,
        )

        private fun hasPendingWakeInOrbisChat(assistantId: String, conversationId: String): Boolean {
            val source = EncounterPolicy.buildEventSource(assistantId, conversationId) ?: return false
            val koin = GlobalContext.getOrNull() ?: return false
            val chat = runCatching { koin.get<ChatService>() }.getOrNull() ?: return false
            return chat.hasActiveEncounterWake(source)
        }

        private fun isConversationBusyInOrbisChat(conversationId: String): Boolean {
            val koin = GlobalContext.getOrNull() ?: return false
            val chat = runCatching { koin.get<ChatService>() }.getOrNull() ?: return false
            return chat.isConversationBusyForEncounterWake(conversationId)
        }

        private fun latestHumanMessageAtMsInOrbisChat(conversationId: String): Long {
            val koin = GlobalContext.getOrNull() ?: return 0L
            val chat = runCatching { koin.get<ChatService>() }.getOrNull() ?: return 0L
            return chat.latestHumanMessageAtMs(conversationId)
        }

        private suspend fun suppressSupersededWakesInOrbisChat(
            assistantId: String,
            conversationId: String,
            observedAtMs: Long,
        ) {
            val source = EncounterPolicy.buildEventSource(assistantId, conversationId) ?: return
            val koin = GlobalContext.getOrNull() ?: return
            val chat = runCatching { koin.get<ChatService>() }.getOrNull() ?: return
            runCatching { chat.suppressSupersededEncounterWakes(source, observedAtMs) }
        }

        private suspend fun deliverWakeToOrbisChat(
            assistantId: String,
            conversationId: String,
            eventId: String,
            text: String,
            occurredAtMs: Long,
        ) {
            val source = EncounterPolicy.buildEventSource(assistantId, conversationId) ?: return
            val koin = GlobalContext.getOrNull() ?: return
            val chat = runCatching { koin.get<ChatService>() }.getOrNull() ?: return
            if (chat.hasActiveEncounterWake(source)) return
            chat.bindOrbisEvents(setOf(source), OrbisEventBinding(assistantId, conversationId))
            try {
                chat.acceptOrbisEvent(
                    input = OrbisIncomingEvent(
                        event_id = eventId,
                        source = source,
                        text = text,
                        wake = true,
                        occurred_at = occurredAtMs,
                    ),
                    beforeCommitNew = { _ -> !chat.hasActiveEncounterWake(source) },
                )
            } catch (_: OrbisEventCancelledBeforeAcceptException) {
                // Another Encounter wake is already pending/generating for this conversation; never stack duplicates.
            }
        }

        private suspend fun deliverEndingSummaryToOrbisChat(
            appContext: Context,
            assistantId: String,
            conversationId: String,
            runId: String,
            eventId: String,
            text: String,
            occurredAtMs: Long,
        ) {
            EncounterPolicy.buildEventSource(assistantId, conversationId) ?: return
            val tabletopHost = TabletopConversationHost.get(appContext)
            // Persist the durable outbox FIRST (even if ChatService is momentarily unavailable)
            // so TabletopConversationHost.restore() can reliably deliver/attach using the exact eventId.
            val outbox = tabletopHost.prepareExternalEndingOutbox(
                assistant = assistantId,
                conversationId = conversationId,
                room = runId,
                game = "encounter",
                eventId = eventId,
                text = text,
                occurredAtMs = occurredAtMs,
            ) ?: return
            val koin = GlobalContext.getOrNull() ?: return
            val chat = runCatching { koin.get<ChatService>() }.getOrNull() ?: return
            tabletopHost.flushExternalEndingOutbox(chat, outbox)
        }
    }

    fun openOrBind(
        sessionId: String,
        assistantId: String,
        assistantName: String,
        conversationId: String?,
        conversationTitle: String,
        entryUrl: String = ENCOUNTER_DEFAULT_ENTRY_URL,
    ): EncounterSessionSnapshot {
        var previousEndedRun: PendingEncounterEnding? = null
        var thinkingUpdates: List<Pair<ThinkingTarget, Boolean>> = emptyList()
        val next = synchronized(this) {
            val current = activeSession
            val keepRuntime = current != null && current.sessionId == sessionId && current.assistantId == assistantId
            val resolvedConvId = conversationId ?: current?.takeIf { keepRuntime }?.conversationId
            val windowChanged = keepRuntime &&
                current != null &&
                !current.conversationId.isNullOrBlank() &&
                !resolvedConvId.isNullOrBlank() &&
                current.conversationId != resolvedConvId
            if (!keepRuntime || windowChanged) {
                wakeJob?.cancel()
                wakeJob = null
                autoResumeJob?.cancel()
                autoResumeJob = null
                coalescer.reset()
                if (!keepRuntime && attachedSessionId != sessionId) {
                    attachedBridge = null
                    attachedSessionId = null
                }
            }
            if (windowChanged && current != null) {
                previousEndedRun = takePendingEndingForWindowSwitchLocked(current)
            }
            val nextRunId = when {
                !keepRuntime -> null
                !windowChanged -> current?.archiveRunId
                current?.seated == true -> EncounterPolicy.createArchiveRunId(current.roomCode)
                else -> null
            }
            if (windowChanged) {
                val keepAcrossSwitch = current?.seated == true && lastSeatKeepTicket
                lastSeatSessionId = if (current?.seated == true) sessionId else null
                lastSeatRunId = nextRunId
                lastSeatRoomCode = if (current?.seated == true) current.roomCode else null
                lastSeatAssistantId = if (current?.seated == true) assistantId else null
                lastSeatConversationId = if (current?.seated == true) resolvedConvId else null
                lastSeatKeepTicket = keepAcrossSwitch
            }
            val savedMode = current?.takeIf { keepRuntime }?.companionMode
                ?: bindingStore.getCompanionMode(assistantId)
            if (savedMode != EncounterCompanionMode.SILENT) {
                lastNonSilentMode = savedMode
            }
            if (!keepRuntime || windowChanged) {
                resetToolDiagnosticsLocked()
            }
            val snapshot = EncounterSessionSnapshot(
                sessionId = sessionId,
                assistantId = assistantId,
                assistantName = assistantName.ifBlank { "当前助手" },
                conversationId = resolvedConvId,
                conversationTitle = conversationTitle.ifBlank {
                    current?.takeIf { keepRuntime }?.conversationTitle ?: "当前聊天"
                },
                entryUrl = entryUrl.takeIf { EncounterPolicy.isAllowedEncounterUrl(it) } ?: ENCOUNTER_DEFAULT_ENTRY_URL,
                companionMode = savedMode,
                wakeEnabled = savedMode.wakeEnabled,
                seated = current?.takeIf { keepRuntime }?.seated ?: false,
                following = if (keepRuntime && !windowChanged) current?.following else null,
                roomCode = current?.takeIf { keepRuntime }?.roomCode,
                archiveRunId = nextRunId,
                pageReady = current?.takeIf { keepRuntime }?.pageReady ?: false,
                lastWakeSummary = if (keepRuntime && !windowChanged) current?.lastWakeSummary else null,
            )
            activeSession = snapshot
            _sessionFlow.value = snapshot
            thinkingUpdates = collectThinkingUpdatesLocked()
            snapshot
        }
        applyThinkingUpdates(thinkingUpdates)
        previousEndedRun?.let { ended ->
            scope.launch {
                triggerEndingSummaryIfEligible(
                    assistantId = ended.assistantId,
                    conversationId = ended.conversationId,
                    runId = ended.runId,
                    roomCode = ended.roomCode,
                    reason = ended.reason,
                )
            }
        }
        return next
    }

    fun rebindConversation(assistantId: String, conversationId: String, conversationTitle: String) {
        var thinkingUpdates: List<Pair<ThinkingTarget, Boolean>> = emptyList()
        val previousEndedRun = synchronized(this) {
            val current = activeSession ?: return
            if (current.assistantId != assistantId) return
            val windowChanged = current.conversationId != conversationId
            val nextRunId = when {
                !windowChanged -> current.archiveRunId
                current.seated -> EncounterPolicy.createArchiveRunId(current.roomCode)
                else -> null
            }
            val ended = if (windowChanged) {
                wakeJob?.cancel()
                wakeJob = null
                autoResumeJob?.cancel()
                autoResumeJob = null
                coalescer.reset()
                val old = takePendingEndingForWindowSwitchLocked(current)
                val keepAcrossSwitch = current.seated && lastSeatKeepTicket
                lastSeatSessionId = if (current.seated) current.sessionId else null
                lastSeatRunId = nextRunId
                lastSeatRoomCode = if (current.seated) current.roomCode else null
                lastSeatAssistantId = if (current.seated) assistantId else null
                lastSeatConversationId = if (current.seated) conversationId else null
                lastSeatKeepTicket = keepAcrossSwitch
                old
            } else {
                null
            }
            val next = current.copy(
                conversationId = conversationId,
                conversationTitle = conversationTitle.ifBlank { "当前聊天" },
                archiveRunId = nextRunId,
                lastWakeSummary = if (windowChanged) null else current.lastWakeSummary,
            )
            activeSession = next
            _sessionFlow.value = next
            thinkingUpdates = collectThinkingUpdatesLocked()
            ended
        }
        applyThinkingUpdates(thinkingUpdates)
        if (previousEndedRun != null) {
            scope.launch {
                triggerEndingSummaryIfEligible(
                    assistantId = previousEndedRun.assistantId,
                    conversationId = previousEndedRun.conversationId,
                    runId = previousEndedRun.runId,
                    roomCode = previousEndedRun.roomCode,
                    reason = previousEndedRun.reason,
                )
            }
        }
    }

    private fun takePendingEndingForWindowSwitchLocked(current: EncounterSessionSnapshot): PendingEncounterEnding? {
        if (current.seated && !current.conversationId.isNullOrBlank() && !current.archiveRunId.isNullOrBlank()) {
            return PendingEncounterEnding(
                assistantId = current.assistantId,
                conversationId = current.conversationId,
                runId = current.archiveRunId,
                roomCode = current.roomCode,
                reason = "已切换至其他聊天窗口",
            )
        }
        val pendingRun = lastSeatRunId
        if (!pendingRun.isNullOrBlank() &&
            pendingRun !in requestedEndingRunIds &&
            lastSeatSessionId == current.sessionId &&
            lastSeatAssistantId == current.assistantId &&
            lastSeatConversationId == current.conversationId &&
            !lastSeatConversationId.isNullOrBlank()
        ) {
            val ending = PendingEncounterEnding(
                assistantId = current.assistantId,
                conversationId = lastSeatConversationId,
                runId = pendingRun,
                roomCode = lastSeatRoomCode,
                reason = "已切换至其他聊天窗口",
            )
            clearLastSeatLocked()
            return ending
        }
        return null
    }

    private fun clearLastSeatLocked() {
        lastSeatSessionId = null
        lastSeatRunId = null
        lastSeatRoomCode = null
        lastSeatAssistantId = null
        lastSeatConversationId = null
        lastSeatKeepTicket = false
    }

    private fun resetToolDiagnosticsLocked() {
        lastFailedSignature = null
        consecutiveIdenticalFailures = 0
        recentBurstCount = 0
        recentBurstLastAtMs = 0L
    }

    @Synchronized
    fun getCompanionMode(assistantId: String): EncounterCompanionMode {
        activeSession?.takeIf { it.assistantId == assistantId }?.let { return it.companionMode }
        return bindingStore.getCompanionMode(assistantId)
    }

    @Synchronized
    fun setCompanionMode(assistantId: String, mode: EncounterCompanionMode) {
        bindingStore.setCompanionMode(assistantId, mode)
        if (mode != EncounterCompanionMode.SILENT) {
            lastNonSilentMode = mode
        }
        val current = activeSession ?: return
        if (current.assistantId != assistantId) return
        if (!mode.wakeEnabled) {
            wakeJob?.cancel()
            wakeJob = null
            coalescer.reset()
        }
        resetToolDiagnosticsLocked()
        val next = current.copy(
            companionMode = mode,
            wakeEnabled = mode.wakeEnabled,
        )
        activeSession = next
        _sessionFlow.value = next
    }

    @Synchronized
    fun setWakeEnabled(assistantId: String, enabled: Boolean) {
        val currentMode = getCompanionMode(assistantId)
        val targetMode = if (!enabled) {
            if (currentMode != EncounterCompanionMode.SILENT) {
                lastNonSilentMode = currentMode
            }
            EncounterCompanionMode.SILENT
        } else {
            if (currentMode != EncounterCompanionMode.SILENT) currentMode else lastNonSilentMode
        }
        setCompanionMode(assistantId, targetMode)
    }

    fun attachBridge(sessionId: String, bridge: EncounterWebBridge) {
        val updates = synchronized(this) {
            val current = activeSession
            if (current != null && current.sessionId != sessionId) return
            attachedSessionId = sessionId
            attachedBridge = bridge
            collectThinkingUpdatesLocked()
        }
        applyThinkingUpdates(updates)
    }

    fun detachBridge(sessionId: String, bridge: EncounterWebBridge) {
        val updates = synchronized(this) {
            if (attachedSessionId == sessionId && attachedBridge === bridge) {
                attachedBridge = null
                attachedSessionId = null
                wakeJob?.cancel()
                wakeJob = null
                autoResumeJob?.cancel()
                autoResumeJob = null
                coalescer.reset()
                activeSession?.takeIf { it.sessionId == sessionId }?.let {
                    val next = it.copy(
                        seated = false,
                        following = null,
                        roomCode = null,
                        archiveRunId = null,
                        pageReady = false,
                        lastWakeSummary = null,
                    )
                    activeSession = next
                    _sessionFlow.value = next
                }
                collectThinkingUpdatesLocked()
            } else {
                emptyList()
            }
        }
        applyThinkingUpdates(updates)
    }

    fun onMainDocumentReloaded(sessionId: String) {
        val updates = synchronized(this) {
            val current = activeSession ?: return
            if (current.sessionId != sessionId) return
            wakeJob?.cancel()
            wakeJob = null
            autoResumeJob?.cancel()
            autoResumeJob = null
            coalescer.reset()
            resetToolDiagnosticsLocked()
            val next = current.copy(
                seated = false,
                following = null,
                roomCode = null,
                archiveRunId = null,
                pageReady = false,
                lastWakeSummary = null,
            )
            activeSession = next
            _sessionFlow.value = next
            collectThinkingUpdatesLocked()
        }
        applyThinkingUpdates(updates)
    }

    fun onSeatLost(sessionId: String) {
        var thinkingUpdates: List<Pair<ThinkingTarget, Boolean>> = emptyList()
        val endedSession = synchronized(this) {
            val current = activeSession ?: return
            if (current.sessionId != sessionId) return
            wakeJob?.cancel()
            wakeJob = null
            autoResumeJob?.cancel()
            autoResumeJob = null
            coalescer.reset()
            resetToolDiagnosticsLocked()
            val prev = current.takeIf { it.seated && !it.archiveRunId.isNullOrBlank() }
            if (lastSeatSessionId == sessionId) {
                clearLastSeatLocked()
            }
            val next = current.copy(
                seated = false,
                following = null,
                roomCode = null,
                archiveRunId = null,
                lastWakeSummary = null,
            )
            activeSession = next
            _sessionFlow.value = next
            thinkingUpdates = collectThinkingUpdatesLocked()
            prev
        }
        applyThinkingUpdates(thinkingUpdates)
        if (endedSession != null) {
            scope.launch {
                triggerEndingSummaryIfEligible(
                    assistantId = endedSession.assistantId,
                    conversationId = endedSession.conversationId,
                    runId = endedSession.archiveRunId,
                    roomCode = endedSession.roomCode,
                    reason = "双人房已结束或离座",
                )
            }
        }
    }

    fun markPageReady(sessionId: String, ready: Boolean) {
        val resumeCandidate = synchronized(this) {
            val current = activeSession ?: return
            if (current.sessionId != sessionId) return
            if (ready) {
                coalescer.resetSequenceOnReload()
            }
            val next = current.copy(pageReady = ready)
            activeSession = next
            _sessionFlow.value = next
            if (!ready) {
                autoResumeJob?.cancel()
                autoResumeJob = null
                null
            } else {
                buildAutoResumeCandidateLocked(next)
            }
        }
        if (resumeCandidate != null) {
            scheduleAutoResume(resumeCandidate)
        }
    }

    private fun buildAutoResumeCandidateLocked(current: EncounterSessionSnapshot): AutoResumeCandidate? {
        if (current.seated || !lastSeatKeepTicket) return null
        val convId = current.conversationId?.takeIf { it.isNotBlank() } ?: return null
        val runId = lastSeatRunId?.takeIf { it.isNotBlank() } ?: return null
        val roomCode = lastSeatRoomCode?.takeIf(EncounterPolicy::isValidConcreteRoomCode) ?: return null
        if (runId in requestedEndingRunIds || runId in inFlightEndingRunIds) return null
        if (lastSeatSessionId != current.sessionId) return null
        if (lastSeatAssistantId != current.assistantId) return null
        if (lastSeatConversationId != convId) return null
        return AutoResumeCandidate(
            sessionId = current.sessionId,
            assistantId = current.assistantId,
            conversationId = convId,
            runId = runId,
            roomCode = roomCode,
        )
    }

    private fun isCandidateStillEligibleLocked(candidate: AutoResumeCandidate): Boolean {
        val current = activeSession ?: return false
        if (current.sessionId != candidate.sessionId || current.seated || !current.pageReady) return false
        if (current.assistantId != candidate.assistantId || current.conversationId != candidate.conversationId) return false
        if (!lastSeatKeepTicket || lastSeatSessionId != candidate.sessionId) return false
        if (lastSeatRunId != candidate.runId || lastSeatRoomCode != candidate.roomCode) return false
        if (candidate.runId in requestedEndingRunIds || candidate.runId in inFlightEndingRunIds) return false
        return true
    }

    private fun scheduleAutoResume(candidate: AutoResumeCandidate) {
        synchronized(this) {
            autoResumeJob?.cancel()
            autoResumeJob = scope.launch {
                runAutoResumeLoop(candidate)
            }
        }
    }

    private suspend fun runAutoResumeLoop(candidate: AutoResumeCandidate) {
        val opaqueAssistantId = EncounterPolicy.deriveOpaqueAssistantId(candidate.assistantId)
        val resumeArgs = buildJsonObject {
            put("room", candidate.roomCode)
            put("keep", true)
            put("assistant", opaqueAssistantId)
        }
        for (waitMs in autoResumeRetryDelaysMs) {
            if (waitMs > 0L) delay(waitMs)
            val result = callMutex.withLock {
                val bridge = synchronized(this) {
                    if (!isCandidateStillEligibleLocked(candidate)) return@withLock null
                    attachedBridge?.takeIf { attachedSessionId == candidate.sessionId && it.isAlive }
                } ?: return
                try {
                    bridge.invokeCompanion(ENCOUNTER_TOOL_JOIN, resumeArgs, timeoutMs = 75_000L)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    failJson(e.message?.takeIf { it.isNotBlank() } ?: "自动续座暂未接通，请稍候再试。")
                }
            } ?: return

            val ok = result["ok"]?.jsonPrimitive?.booleanOrNull == true
            if (ok) {
                var staleSuccessBridge: EncounterWebBridge? = null
                val resumeThinkingUpdates = synchronized(this) {
                    if (isCandidateStillEligibleLocked(candidate)) {
                        val resumedRoom = EncounterPolicy.extractValidRoomCode(result) ?: candidate.roomCode
                        coalescer.reset()
                        coalescer.resetSequenceOnReload()
                        wakeJob?.cancel()
                        wakeJob = null
                        lastSeatRoomCode = resumedRoom
                        val next = activeSession?.copy(
                            seated = true,
                            roomCode = resumedRoom,
                            archiveRunId = candidate.runId,
                            lastWakeSummary = null,
                        )
                        if (next != null) {
                            activeSession = next
                            _sessionFlow.value = next
                        }
                    } else {
                        // Window switched or explicit leave occurred while resume was in flight: release seat best-effort.
                        staleSuccessBridge = attachedBridge?.takeIf { attachedSessionId == candidate.sessionId && it.isAlive }
                    }
                    collectThinkingUpdatesLocked()
                }
                applyThinkingUpdates(resumeThinkingUpdates)
                if (staleSuccessBridge != null) {
                    runCatching { staleSuccessBridge!!.invokeCompanion(ENCOUNTER_TOOL_LEAVE, buildJsonObject {}, timeoutMs = 2_500L) }
                }
                return
            }

            if (!EncounterPolicy.isRetryableAutoResumeFailure(result)) {
                synchronized(this) {
                    if (lastSeatSessionId == candidate.sessionId && lastSeatRunId == candidate.runId) {
                        lastSeatKeepTicket = false
                    }
                }
                return
            }
        }
    }

    fun registerBackgroundLauncher(launcher: suspend (assistantId: String, conversationId: String) -> Boolean) {
        backgroundLauncher = launcher
    }

    fun unregisterBackgroundLauncher(launcher: suspend (assistantId: String, conversationId: String) -> Boolean) {
        if (backgroundLauncher === launcher) {
            backgroundLauncher = null
        }
    }

    fun getSavedBinding(assistantId: String, conversationId: String? = null): EncounterSavedBinding? =
        bindingStore.get(assistantId, conversationId)

    fun closeSession(sessionId: String) {
        val updates = synchronized(this) {
            autoResumeJob?.cancel()
            autoResumeJob = null
            if (lastSeatSessionId == sessionId) {
                clearLastSeatLocked()
            }
            if (activeSession?.sessionId != sessionId) return
            wakeJob?.cancel()
            wakeJob = null
            coalescer.reset()
            resetToolDiagnosticsLocked()
            attachedBridge = null
            attachedSessionId = null
            activeSession = null
            _sessionFlow.value = null
            collectThinkingUpdatesLocked()
        }
        applyThinkingUpdates(updates)
    }

    @Synchronized
    internal fun currentSeatedBinding(assistantId: String, conversationId: String?): EncounterSeatedBinding? {
        if (conversationId.isNullOrBlank()) return null
        val current = activeSession ?: return null
        if (!current.seated) return null
        if (current.assistantId != assistantId || current.conversationId != conversationId) return null
        val room = current.roomCode?.takeIf(EncounterPolicy::isValidConcreteRoomCode) ?: return null
        val runId = current.archiveRunId?.takeIf { it.isNotBlank() } ?: return null
        return EncounterSeatedBinding(
            sessionId = current.sessionId,
            assistantId = current.assistantId,
            conversationId = conversationId,
            roomCode = room,
            archiveRunId = runId,
        )
    }

    @Synchronized
    internal fun photoChannel(assistantId: String, conversationId: String): EncounterPhotoChannel? {
        val seat = currentSeatedBinding(assistantId, conversationId) ?: return null
        val bridge = attachedBridge?.takeIf { attachedSessionId == seat.sessionId && it.isAlive } ?: return null
        return EncounterPhotoChannel(seat, bridge) {
            synchronized(this) {
                currentSeatedBinding(assistantId, conversationId) == seat &&
                    attachedSessionId == seat.sessionId && attachedBridge === bridge && bridge.isAlive
            }
        }
    }

    /**
     * Acquires a ref-counted real-running-state thinking lease for `(assistantId, conversationId)`
     * and returns an idempotent release lambda. Pushes `setThinking(true/false, assistant, room)`
     * to the mounted WebView bridge and guarantees cleanup on finish, cancel, error, or rebind.
     */
    internal fun acquireThinkingLease(assistantId: String, conversationId: String): () -> Unit {
        val scopeKey = assistantId to conversationId
        val acquiredUpdates = synchronized(this) {
            thinkingLeasesByScope[scopeKey] = (thinkingLeasesByScope[scopeKey] ?: 0) + 1
            collectThinkingUpdatesLocked()
        }
        applyThinkingUpdates(acquiredUpdates)
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        return {
            if (released.compareAndSet(false, true)) {
                val releaseUpdates = synchronized(this) {
                    val prev = thinkingLeasesByScope[scopeKey] ?: 0
                    if (prev <= 1) thinkingLeasesByScope.remove(scopeKey)
                    else thinkingLeasesByScope[scopeKey] = prev - 1
                    collectThinkingUpdatesLocked()
                }
                applyThinkingUpdates(releaseUpdates)
            }
        }
    }

    private fun collectThinkingUpdatesLocked(): List<Pair<ThinkingTarget, Boolean>> {
        val current = activeSession
        val desired = if (current != null &&
            current.seated &&
            !current.conversationId.isNullOrBlank() &&
            EncounterPolicy.isValidConcreteRoomCode(current.roomCode)
        ) {
            val liveBridge = attachedBridge?.takeIf { attachedSessionId == current.sessionId && it.isAlive }
            val hasLease = (thinkingLeasesByScope[current.assistantId to current.conversationId] ?: 0) > 0
            if (liveBridge != null && (hasLease || activeToolCalls > 0)) {
                ThinkingTarget(
                    bridge = liveBridge,
                    sessionId = current.sessionId,
                    opaqueAssistantId = EncounterPolicy.deriveOpaqueAssistantId(current.assistantId),
                    roomCode = current.roomCode!!,
                )
            } else {
                null
            }
        } else {
            null
        }
        val prev = pushedThinkingTarget
        if (prev == desired) return emptyList()
        pushedThinkingTarget = desired
        return buildList {
            if (prev != null) add(prev to false)
            if (desired != null) add(desired to true)
        }
    }

    private fun applyThinkingUpdates(updates: List<Pair<ThinkingTarget, Boolean>>) {
        for ((target, active) in updates) {
            runCatching {
                target.bridge.setThinking(active, target.opaqueAssistantId, target.roomCode)
            }
        }
    }

    /**
     * Dedicated read-only preview channel (`__orbis_peek` -> `EncounterCompanion.peek(assistant, room)`).
     * Strictly separated from `callTool()`: NEVER mutates `activeToolCalls`, `coalescer`, `observed`,
     * `lastObservedToolAtMs`, or post-tool grace timers, and re-verifies binding before and after.
     */
    internal suspend fun peekReadOnlyBrief(
        assistantId: String,
        conversationId: String,
        expectedSessionId: String? = null,
        expectedRoomCode: String? = null,
        expectedRunId: String? = null,
        timeoutMs: Long = 1_500L,
    ): String? {
        val snapshot = synchronized(this) {
            val current = activeSession ?: return null
            if (!current.seated) return null
            if (current.assistantId != assistantId || current.conversationId != conversationId) return null
            val room = current.roomCode?.takeIf(EncounterPolicy::isValidConcreteRoomCode) ?: return null
            val runId = current.archiveRunId?.takeIf { it.isNotBlank() } ?: return null
            if (expectedSessionId != null && current.sessionId != expectedSessionId) return null
            if (expectedRoomCode != null && room != expectedRoomCode) return null
            if (expectedRunId != null && runId != expectedRunId) return null
            val bridge = attachedBridge?.takeIf { attachedSessionId == current.sessionId && it.isAlive } ?: return null
            Triple(EncounterSeatedBinding(current.sessionId, assistantId, conversationId, room, runId), bridge, EncounterPolicy.deriveOpaqueAssistantId(assistantId))
        }
        val (binding, bridge, opaqueAssistantId) = snapshot
        val args = buildJsonObject {
            put("assistant", opaqueAssistantId)
            put("room", binding.roomCode)
        }
        val resp = try {
            bridge.invokeCompanion(ENCOUNTER_WEB_CALL_PEEK, args, timeoutMs)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
        if (resp["ok"]?.jsonPrimitive?.booleanOrNull != true || resp["found"]?.jsonPrimitive?.booleanOrNull != true) {
            return null
        }
        val summary = resp["summary"] as? JsonObject ?: return null
        val stillMatches = synchronized(this) {
            val current = activeSession
            current != null &&
                current.seated &&
                current.sessionId == binding.sessionId &&
                current.assistantId == binding.assistantId &&
                current.conversationId == binding.conversationId &&
                current.roomCode == binding.roomCode &&
                current.archiveRunId == binding.archiveRunId &&
                attachedBridge === bridge
        }
        if (!stillMatches) return null
        return EncounterPolicy.formatPeekSummary(summary, expectedRoomCode = binding.roomCode)
    }

    @Synchronized
    fun isBoundToConversation(assistantId: String, conversationId: String?): Boolean {
        if (conversationId.isNullOrBlank()) return false
        val current = activeSession ?: return false
        return current.assistantId == assistantId && current.conversationId == conversationId
    }

    @Synchronized
    fun isSeatedInAnotherConversation(assistantId: String, conversationId: String?): Boolean {
        val current = activeSession ?: return false
        if (current.assistantId != assistantId || !current.seated) return false
        val boundConv = current.conversationId
        return !boundConv.isNullOrBlank() && boundConv != conversationId
    }

    fun hasAnySavedBinding(assistantId: String): Boolean =
        bindingStore.listByAssistant(assistantId).isNotEmpty()

    @Synchronized
    fun isActiveForAssistant(assistantId: String): Boolean =
        activeSession?.assistantId == assistantId

    @Synchronized
    fun isSeatedForSession(sessionId: String): Boolean =
        activeSession?.takeIf { it.sessionId == sessionId }?.seated == true

    @Synchronized
    fun isActiveRun(assistantId: String, runId: String): Boolean =
        activeSession?.let { it.assistantId == assistantId && it.seated && it.archiveRunId == runId } == true

    /** Called by OrbisSentinels.mayDeliver and ChatService before dispatching an encounter wake event. */
    @Synchronized
    fun accepts(event: OrbisInboxEvent): Boolean {
        if (!isEncounterEventSource(event.source)) return false
        if (":ended:" in event.eventId) {
            return acceptEndingEvent(event)
        }
        val current = activeSession ?: return false
        if (!current.wakeEnabled || !current.seated) return false
        val activeRunId = current.archiveRunId?.takeIf { it.isNotBlank() } ?: return false
        val expectedSource = current.conversationId?.let {
            EncounterPolicy.buildEventSource(current.assistantId, it)
        } ?: return false
        val matchesRun = event.source == expectedSource &&
            event.assistantId == current.assistantId &&
            event.conversationId == current.conversationId &&
            event.eventId.startsWith("$activeRunId:wake:")
        if (!matchesRun) return false
        // Only apply freshness/superseded checks to undispatched queued wakes;
        // never abort an already-started turn while the AI is thinking or awaiting tool approval.
        if (!event.attemptStarted && event.state in setOf("accepted", "queued")) {
            val eventTs = event.occurredAt ?: event.receivedAt
            val now = nowProvider()
            if (eventTs > 0L && now - eventTs > EncounterPolicy.WAKE_MAX_AGE_MS) {
                return false
            }
            if (lastObservedToolAtMs > 0L && eventTs > 0L && eventTs <= lastObservedToolAtMs) {
                return false
            }
            val latestHuman = latestHumanMessageAtMs(current.conversationId)
            if (latestHuman > 0L && eventTs > 0L && eventTs <= latestHuman) {
                return false
            }
        }
        return true
    }

    fun onCompanionEvent(sessionId: String, seq: Long, rawSignals: List<String>) {
        val delayMs = synchronized(this) {
            val current = activeSession ?: return
            if (current.sessionId != sessionId || !current.wakeEnabled || !current.seated) return
            if (current.conversationId.isNullOrBlank() || current.archiveRunId.isNullOrBlank()) return
            val allowedSignals = EncounterPolicy.wakeSignalsForMode(current.companionMode)
            if (allowedSignals.isEmpty()) return
            coalescer.recordEvent(seq, rawSignals, nowProvider(), allowedWakeSignals = allowedSignals)
        } ?: return
        scheduleWakeFlush(sessionId, delayMs)
    }

    private fun scheduleWakeFlush(sessionId: String, delayMs: Long) {
        synchronized(this) {
            wakeJob?.cancel()
            wakeJob = scope.launch {
                if (delayMs > 0L) delay(delayMs)
                flushReadyWake(sessionId)
            }
        }
    }

    private suspend fun flushReadyWake(sessionId: String) {
        var deferMs: Long? = null
        val dispatchPlan = synchronized(this) {
            val current = activeSession ?: return
            if (current.sessionId != sessionId || !current.wakeEnabled || !current.seated) return
            val convId = current.conversationId ?: return
            if (current.archiveRunId.isNullOrBlank()) return
            val now = nowProvider()
            // Drop stale in-memory signals that aged out while waiting for a long AI turn to finish.
            if (coalescer.discardIfStale(now, EncounterPolicy.WAKE_MAX_AGE_MS)) {
                return@synchronized null
            }
            // While an encounter_* tool call is executing or the chat is already thinking/generating,
            // do NOT push a wake card into the inbox queue (prevents multi-minute delayed wake conflicts).
            if (activeToolCalls > 0 || isConversationBusy(convId)) {
                deferMs = wakeBusyRecheckMs
                return@synchronized null
            }
            val ready = coalescer.takeReadyBatch(now)
            if (ready == null) {
                val remaining = coalescer.nextDelayMs(now)
                if (remaining != null) {
                    deferMs = remaining
                }
                return@synchronized null
            }
            // Never stack multiple unresolved "[相遇同游]" pending cards in the same conversation.
            if (hasPendingWake(current.assistantId, convId)) {
                return@synchronized null
            }
            Triple(current, convId, ready)
        }
        if (dispatchPlan == null) {
            deferMs?.let { scheduleWakeFlush(sessionId, it) }
            return
        }
        val (snapshot, convId, batch) = dispatchPlan
        if (hasPendingWake(snapshot.assistantId, convId) || isConversationBusy(convId)) return
        val peekSummary = peekReadOnlyBrief(
            assistantId = snapshot.assistantId,
            conversationId = convId,
            expectedSessionId = snapshot.sessionId,
            expectedRoomCode = snapshot.roomCode,
            expectedRunId = snapshot.archiveRunId,
        )
        // Re-verify binding & busy state after read-only peek so room/window drift never dispatches stale wakes.
        val stillBound = synchronized(this) {
            val current = activeSession
            current != null &&
                current.sessionId == sessionId &&
                current.seated &&
                current.wakeEnabled &&
                current.assistantId == snapshot.assistantId &&
                current.conversationId == convId &&
                current.roomCode == snapshot.roomCode &&
                current.archiveRunId == snapshot.archiveRunId &&
                activeToolCalls == 0
        }
        if (!stillBound || hasPendingWake(snapshot.assistantId, convId) || isConversationBusy(convId)) return
        val text = EncounterPolicy.formatWakeText(
            signals = batch.signals,
            roomCode = snapshot.roomCode,
            mode = snapshot.companionMode,
            following = snapshot.following,
            peekSummary = peekSummary,
        )
        val eventId = EncounterPolicy.buildWakeEventId(snapshot.archiveRunId, batch.seq)
        val occurredAt = nowProvider()
        try {
            dispatchWake(snapshot.assistantId, convId, eventId, text, occurredAt)
            synchronized(this) {
                activeSession?.takeIf {
                    it.sessionId == sessionId &&
                        it.conversationId == convId &&
                        it.archiveRunId == snapshot.archiveRunId
                }?.let { current ->
                    val next = current.copy(lastWakeSummary = batch.signals.joinToString("、"))
                    activeSession = next
                    _sessionFlow.value = next
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Never crash the game UI if target conversation was deleted or inbox temporarily unavailable.
        }
    }

    private suspend fun ensureReadySessionForJoin(
        assistantId: String,
        conversationId: String,
    ): Pair<EncounterSessionSnapshot, EncounterWebBridge>? {
        val immediate = synchronized(this) {
            val current = activeSession
            val liveBridge = current?.let { s ->
                attachedBridge?.takeIf { attachedSessionId == s.sessionId && it.isAlive }
            }
            when {
                current != null && current.assistantId == assistantId && current.conversationId == conversationId && liveBridge != null ->
                    Result.success(current to liveBridge)
                current != null && current.seated && (current.assistantId != assistantId || current.conversationId != conversationId) ->
                    Result.failure(IllegalStateException("《相遇》当前正在另一个聊天窗口同游中；若想切到当前聊天，请直接调用 orbis_offer_action(kind=\"portal\", destination_id=\"tool_encounter\", title=\"打开《相遇》切换窗口\", subtitle=\"点一下打开《相遇》即可切回当前聊天\") 弹出一键卡片让人类点一下，切勿口头交代复杂步骤。"))
                else -> null
            }
        }
        if (immediate != null) {
            return immediate.getOrElse { throw it }
        }

        // If an unseated Encounter WebView is already mounted for this assistant on a different chat, rebind it cleanly.
        val reboundLive = synchronized(this) {
            val current = activeSession
            current != null && current.assistantId == assistantId && !current.seated &&
                attachedBridge?.takeIf { attachedSessionId == current.sessionId && it.isAlive } != null
        }
        if (reboundLive) {
            rebindConversation(assistantId, conversationId, "当前聊天")
            synchronized(this) {
                val current = activeSession
                val bridge = current?.let { s -> attachedBridge?.takeIf { attachedSessionId == s.sessionId && it.isAlive } }
                if (current != null && current.assistantId == assistantId && current.conversationId == conversationId && bridge != null) {
                    return current to bridge
                }
            }
        }

        val launcher = backgroundLauncher ?: return null
        val launched = runCatching { launcher(assistantId, conversationId) }.getOrDefault(false)
        if (!launched) return null

        val deadlineMs = System.currentTimeMillis() + autoMountReadyTimeoutMs.coerceAtLeast(200L)
        while (System.currentTimeMillis() < deadlineMs) {
            val ready = synchronized(this) {
                val current = activeSession
                val bridge = current?.let { s ->
                    attachedBridge?.takeIf { attachedSessionId == s.sessionId && it.isAlive }
                }
                if (current != null &&
                    current.assistantId == assistantId &&
                    current.conversationId == conversationId &&
                    current.pageReady &&
                    bridge != null
                ) {
                    current to bridge
                } else {
                    null
                }
            }
            if (ready != null) return ready
            delay(80L)
        }
        return synchronized(this) {
            val current = activeSession
            val bridge = current?.let { s ->
                attachedBridge?.takeIf { attachedSessionId == s.sessionId && it.isAlive }
            }
            if (current != null && current.assistantId == assistantId && current.conversationId == conversationId && bridge != null) {
                current to bridge
            } else {
                null
            }
        }
    }

    private fun enrichResumedBindingResult(
        base: JsonObject,
        binding: EncounterSavedBinding,
        alreadySeated: Boolean,
    ): JsonObject = buildJsonObject {
        base.forEach { (k, v) -> put(k, v) }
        put("ok", true)
        put("已续接原小屋", true)
        put("门牌", binding.roomCode)
        // Never inject offline cached private humanCode; only preserve if returned live by the current webpage.
        val liveHumanCode = EncounterPolicy.extractValidHumanCode(base)
        if (liveHumanCode != null) {
            put("人类码", liveHumanCode)
        }
        val hint = buildString {
            if (alreadySeated) {
                append("你当前已经坐在原小屋（门牌 ${binding.roomCode}）里，无需重新开局。")
            } else {
                append("已自动续接原小屋（门牌 ${binding.roomCode}），没有重新开局。")
            }
            if (liveHumanCode != null) {
                append("如果对方换了设备或刚重开网页，私发实时返回的 12 位人类码「$liveHumanCode」即可接回原旅程。")
            } else {
                append("如需查看当前账号的 12 位人类码，请调用 encounter_act(steps=[\"查号\"]) 向当前已登录游戏页实时查询。")
            }
            if (!binding.longTermStay) {
                append("若还未确认「长期同住」，相认后记得双方确认「长期同住」以便长期保留小屋。")
            }
        }
        put("说明", hint)
    }

    private suspend fun invokeBridgeSafelyWithMeta(
        bridge: EncounterWebBridge,
        bridgeToolName: String,
        args: JsonObject,
        timeoutMs: Long,
    ): EncounterBridgeCallResponse = try {
        bridge.invokeCompanionWithMeta(bridgeToolName, args, timeoutMs)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        EncounterBridgeCallResponse(
            result = failJson(e.message?.takeIf { it.isNotBlank() } ?: "调用《相遇》失败，请确认游戏页面仍在运行。"),
            observedAtMs = null,
        )
    }

    private suspend fun invokeBridgeSafely(
        bridge: EncounterWebBridge,
        bridgeToolName: String,
        args: JsonObject,
        timeoutMs: Long,
    ): JsonObject = invokeBridgeSafelyWithMeta(bridge, bridgeToolName, args, timeoutMs).result

    private suspend fun probeWebBoundRoom(
        bridge: EncounterWebBridge,
        opaqueAssistantId: String,
        roomCode: String? = null,
    ): WebBoundCabin? {
        val cleanRoom = roomCode?.trim()?.takeIf(EncounterPolicy::isValidConcreteRoomCode)
        val resp = invokeBridgeSafely(
            bridge = bridge,
            bridgeToolName = ENCOUNTER_WEB_CALL_BOUND,
            args = buildJsonObject {
                put("assistant", opaqueAssistantId)
                if (cleanRoom != null) put("room", cleanRoom)
            },
            timeoutMs = 8_000L,
        )
        if ((resp["ok"] as? JsonPrimitive)?.booleanOrNull != true) return null
        if ((resp["found"] as? JsonPrimitive)?.booleanOrNull != true) return null
        val room = EncounterPolicy.extractValidRoomCode(resp) ?: return null
        val current = (resp["current"] as? JsonPrimitive)?.booleanOrNull == true
        val humanCode = EncounterPolicy.extractValidHumanCode(resp)
        val longTerm = (resp["longTermStay"] as? JsonPrimitive)?.booleanOrNull == true ||
            (resp["长期同住"] as? JsonPrimitive)?.booleanOrNull == true
        return WebBoundCabin(
            roomCode = room,
            isCurrentHumanRoom = current,
            humanCode = humanCode,
            longTermStay = longTerm,
        )
    }

    private fun resolvePreferredExistingBinding(
        assistantId: String,
        conversationId: String,
        savedBinding: EncounterSavedBinding?,
        webBound: WebBoundCabin?,
    ): EncounterSavedBinding? {
        if (webBound != null) {
            val matchingSaved = bindingStore.getByRoom(assistantId, webBound.roomCode)
                ?: savedBinding?.takeIf { it.roomCode == webBound.roomCode }
            return EncounterSavedBinding(
                assistantId = assistantId,
                conversationId = matchingSaved?.conversationId ?: conversationId,
                roomCode = webBound.roomCode,
                humanCode = null,
                keepTicket = true,
                longTermStay = webBound.longTermStay || (matchingSaved?.longTermStay == true),
                savedAtMs = nowProvider(),
            )
        }
        return savedBinding?.takeIf {
            it.keepTicket && EncounterPolicy.isValidConcreteRoomCode(it.roomCode)
        }
    }

    private suspend fun queryBoundCabin(
        assistantId: String,
        conversationId: String,
        opaqueAssistantId: String,
        requestedRoom: String? = null,
    ): JsonObject {
        val targetRoom = requestedRoom?.trim()?.takeIf(EncounterPolicy::isValidConcreteRoomCode)
        var saved = if (targetRoom != null) {
            bindingStore.getByRoom(assistantId, targetRoom)
        } else {
            bindingStore.get(assistantId, conversationId)
        }
        val (live, liveBridge) = synchronized(this) {
            val s = activeSession?.takeIf { it.assistantId == assistantId }
            val b = s?.let { cur -> attachedBridge?.takeIf { attachedSessionId == cur.sessionId && it.isAlive } }
            s to b
        }
        val liveSeatedRoom = live?.takeIf { it.seated }?.roomCode?.takeIf(EncounterPolicy::isValidConcreteRoomCode)
        var webBoundCurrent = false
        var webBoundFound = false
        var liveWebHumanCode: String? = null
        if (liveBridge != null && (targetRoom != null || saved == null || live?.seated != true)) {
            val webBound = probeWebBoundRoom(liveBridge, opaqueAssistantId, targetRoom)
            if (webBound != null && (targetRoom == null || webBound.roomCode == targetRoom)) {
                webBoundFound = true
                webBoundCurrent = webBound.isCurrentHumanRoom
                liveWebHumanCode = webBound.humanCode?.takeIf(EncounterPolicy::isValidHumanCode)
                if (saved == null || webBound.isCurrentHumanRoom || targetRoom != null) {
                    val merged = resolvePreferredExistingBinding(assistantId, conversationId, saved, webBound)
                    if (merged != null) {
                        bindingStore.save(merged)
                        saved = merged
                    }
                }
            }
        }
        val roomCode = when {
            targetRoom != null -> if (saved != null || webBoundFound || liveSeatedRoom == targetRoom) targetRoom else null
            else -> liveSeatedRoom ?: saved?.roomCode?.takeIf(EncounterPolicy::isValidConcreteRoomCode)
        }
        val matchedSaved = roomCode?.let { bindingStore.getByRoom(assistantId, it) }
            ?: saved?.takeIf { roomCode == null || it.roomCode == roomCode }
        // Never echo offline cached 12-digit private humanCode; only echo if returned live by the current page right now.
        val humanCode = liveWebHumanCode
        val longTermStay = matchedSaved?.longTermStay == true
        val seated = live?.seated == true && (targetRoom == null || live.roomCode == targetRoom)
        val seatedInCurrentWindow = seated && live?.conversationId == conversationId
        val seatedInOtherWindow = seated && !live?.conversationId.isNullOrBlank() && live?.conversationId != conversationId
        val allRecordedRooms = bindingStore.listByAssistant(assistantId).map { it.roomCode }

        if (roomCode == null) {
            return buildJsonObject {
                put("ok", true)
                put("只读查询", true)
                put("已绑定", false)
                put("已入座", false)
                put("当前窗口在座", false)
                if (targetRoom != null) put("查询门牌", targetRoom)
                if (allRecordedRooms.isNotEmpty()) {
                    put("已记录门牌", buildJsonArray { allRecordedRooms.forEach { add(JsonPrimitive(it)) } })
                }
                val emptyHint = if (targetRoom != null) {
                    "未查到该助手在房间 $targetRoom 的记录；若确认这是你们的原房号，可直接调用 encounter_join(room=\"$targetRoom\") 连接当前已登录游戏页回原角色。"
                } else {
                    "本地暂未缓存候选《相遇》门牌；若要回原小屋可传 encounter_join(room=\"六位房号\") 或 encounter_join(resume=true)；若要新建全新小屋直接调用 encounter_join(create=true)。"
                }
                put("说明", emptyHint)
            }
        }

        val hint = buildString {
            append("已查到候选《相遇》小屋：门牌 $roomCode")
            if (humanCode != null) {
                append("，12 位人类码 $humanCode（实时向当前已登录游戏页查询返回，请私下发给当前用户）。")
            } else if (seatedInCurrentWindow) {
                append("（为防切换账号后误显旧私密码，本地不离线缓存 12 位人类码；请调用 encounter_act(steps=[\"查号\"]) 向当前已登录游戏页实时查号）。")
            } else {
                append("（为防切换账号后误显旧私密码，本地仅作候选房号缓存、不离线缓存 12 位人类码；入座后调用 encounter_act(steps=[\"查号\"]) 即可实时获取当前账号的 12 位人类码）。")
            }
            when {
                seatedInCurrentWindow -> append("当前窗口已在座。")
                seatedInOtherWindow -> append("当前该助手正在另一个聊天窗口同游中；如需在当前窗口接管，直接调用 orbis_offer_action(kind=\"portal\", destination_id=\"tool_encounter\") 弹出一键卡片请人类点开切换即可，无需口头教操作。")
                webBoundCurrent -> append("检测到用户正停留在当前页原小屋，调用 encounter_join(room=\"$roomCode\") 或 encounter_join(resume=true) 即可直接回原角色。")
                else -> append("当前未入座，调用 encounter_join(room=\"$roomCode\") 或 encounter_join(resume=true) 即可回原小屋；想新开房间可随时调用 encounter_join(create=true)。")
            }
        }

        return buildJsonObject {
            put("ok", true)
            put("只读查询", true)
            put("已绑定", true)
            put("门牌", roomCode)
            if (humanCode != null) put("人类码", humanCode)
            put("长期同住", longTermStay)
            put("已入座", seated)
            put("当前窗口在座", seatedInCurrentWindow)
            if (webBoundCurrent) put("当前页原房", true)
            if (seatedInOtherWindow) put("其他窗口在座", true)
            if (allRecordedRooms.size > 1) {
                put("已记录门牌", buildJsonArray { allRecordedRooms.forEach { add(JsonPrimitive(it)) } })
            }
            put("说明", hint)
        }
    }

    /**
     * Human-initiated one-tap reconnect from `OrbisEncounterPage` for the currently bound assistant.
     * Strictly uses this assistant's own opaque ID and verified own web ticket / saved binding;
     * NEVER accepts an arbitrary 6-digit room code to steal another assistant's blue seat.
     */
    suspend fun manualReconnectBoundPartner(sessionId: String): EncounterManualReconnectResult = callMutex.withLock {
        val (snapshot, bridge) = synchronized(this) {
            val current = activeSession?.takeIf { it.sessionId == sessionId }
                ?: return@withLock EncounterManualReconnectResult.Failed("当前《相遇》会话尚未就绪，请稍候重试。")
            if (current.seated) {
                return@withLock EncounterManualReconnectResult.Connected(current.roomCode.orEmpty(), alreadySeated = true)
            }
            val liveBridge = attachedBridge?.takeIf { attachedSessionId == sessionId && it.isAlive }
                ?: return@withLock EncounterManualReconnectResult.Failed("《相遇》页面尚未加载完成，请稍候再试。")
            current to liveBridge
        }
        val convId = snapshot.conversationId?.takeIf { it.isNotBlank() }
            ?: return@withLock EncounterManualReconnectResult.Failed("当前《相遇》页面尚未绑定聊天窗口，请先点右上菜单切换绑定窗口。")
        val opaqueAssistantId = EncounterPolicy.deriveOpaqueAssistantId(snapshot.assistantId)
        val savedBinding = bindingStore.get(snapshot.assistantId, convId)
        val webBound = probeWebBoundRoom(bridge, opaqueAssistantId)
        val targetBinding = resolvePreferredExistingBinding(snapshot.assistantId, convId, savedBinding, webBound)
            ?: return@withLock EncounterManualReconnectResult.Failed(
                "未在本机找到 ${snapshot.assistantName} 的原小屋蓝方回程票（为防误占他人座位，不能凭房号强行拉入）。请确认上方绑定的是原来的助手，或在聊天里让搭档开局。",
            )

        val resumeArgs = buildJsonObject {
            put("room", targetBinding.roomCode)
            put("keep", true)
            put("assistant", opaqueAssistantId)
        }
        var lastAttempt: JsonObject = failJson("暂未接通原小屋，请稍后再试。")
        var succeeded = false
        for ((idx, waitMs) in autoResumeRetryDelaysMs.withIndex()) {
            if (idx > 0 && waitMs > 0L) delay(waitMs)
            val attempt = invokeBridgeSafely(bridge, ENCOUNTER_TOOL_JOIN, resumeArgs, timeoutMs = 75_000L)
            lastAttempt = attempt
            if (attempt["ok"]?.jsonPrimitive?.booleanOrNull == true) {
                succeeded = true
                break
            }
            if (EncounterPolicy.isPasscodeGateFailure(attempt)) break
            if (!EncounterPolicy.isRetryableAutoResumeFailure(attempt)) break
        }
        if (!succeeded) {
            if (EncounterPolicy.isDefinitelyExpiredRoomFailure(lastAttempt)) {
                bindingStore.clear(snapshot.assistantId, convId, roomCode = targetBinding.roomCode)
            }
            val detail = (lastAttempt["说明"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            return@withLock EncounterManualReconnectResult.Failed(
                detail.ifBlank { "暂时未能接回原小屋（门牌 ${targetBinding.roomCode}），已保留原票与绑定，请稍后重试。" },
            )
        }

        val actualRoom = EncounterPolicy.extractValidRoomCode(lastAttempt) ?: targetBinding.roomCode
        val actualLongTerm = targetBinding.takeIf { it.roomCode == actualRoom }?.longTermStay == true

        synchronized(this) {
            if (activeSession?.sessionId == sessionId) {
                coalescer.reset()
                wakeJob?.cancel()
                wakeJob = null
                autoResumeJob?.cancel()
                autoResumeJob = null
                val reusedRunId = if (
                    lastSeatSessionId == sessionId &&
                    lastSeatRunId != null &&
                    lastSeatRunId !in requestedEndingRunIds &&
                    lastSeatRoomCode == actualRoom &&
                    lastSeatAssistantId == snapshot.assistantId &&
                    lastSeatConversationId == convId
                ) {
                    lastSeatRunId
                } else {
                    null
                }
                val runId = reusedRunId ?: EncounterPolicy.createArchiveRunId(actualRoom)
                lastSeatSessionId = sessionId
                lastSeatRunId = runId
                lastSeatRoomCode = actualRoom
                lastSeatAssistantId = snapshot.assistantId
                lastSeatConversationId = convId
                lastSeatKeepTicket = true
                lastObservedToolAtMs = 0L
                bindingStore.save(
                    EncounterSavedBinding(
                        assistantId = snapshot.assistantId,
                        conversationId = convId,
                        roomCode = actualRoom,
                        humanCode = null,
                        keepTicket = true,
                        longTermStay = actualLongTerm,
                        savedAtMs = nowProvider(),
                    )
                )
                val next = activeSession?.copy(
                    seated = true,
                    roomCode = actualRoom,
                    archiveRunId = runId,
                    lastWakeSummary = null,
                )
                if (next != null) {
                    activeSession = next
                    _sessionFlow.value = next
                }
            }
        }
        EncounterManualReconnectResult.Connected(actualRoom, alreadySeated = false)
    }

    private sealed interface SilentAutoResumeResult {
        data class Ready(
            val snapshot: EncounterSessionSnapshot,
            val bridge: EncounterWebBridge,
        ) : SilentAutoResumeResult

        data class Failed(val result: JsonObject) : SilentAutoResumeResult
    }

    private suspend fun autoResumeSavedCabinForTool(
        assistantId: String,
        conversationId: String,
        opaqueAssistantId: String,
        savedBinding: EncounterSavedBinding,
    ): SilentAutoResumeResult {
        val (readySnapshot, readyBridge) = try {
            ensureReadySessionForJoin(assistantId, conversationId)
                ?: return SilentAutoResumeResult.Failed(
                    failJson("当前聊天尚未接通《相遇》后台页面；请先自行调用 encounter_join(resume=true) 静默接回原小屋，不要让人类口头帮你重连；若需要人类一起在手机进房画面同游，直接调用 orbis_offer_action(kind=\"portal\", destination_id=\"tool_encounter\") 弹出一键卡片。"),
                )
        } catch (busy: IllegalStateException) {
            return SilentAutoResumeResult.Failed(
                failJson(busy.message ?: "当前聊天未绑定正在运行的《相遇》窗口。"),
            )
        }

        val alreadySeated = synchronized(this) {
            activeSession?.takeIf {
                it.sessionId == readySnapshot.sessionId &&
                    it.assistantId == assistantId &&
                    it.conversationId == conversationId &&
                    it.seated &&
                    it.roomCode == savedBinding.roomCode
            }
        }
        if (alreadySeated != null) {
            return SilentAutoResumeResult.Ready(alreadySeated, readyBridge)
        }

        val startThinkingUpdates = synchronized(this) {
            activeToolCalls++
            collectThinkingUpdatesLocked()
        }
        applyThinkingUpdates(startThinkingUpdates)
        val resumeArgs = buildJsonObject {
            put("room", savedBinding.roomCode)
            put("keep", true)
            put("assistant", opaqueAssistantId)
        }
        var lastAttempt: JsonObject = failJson("续接原小屋暂未接通，请稍后再试。")
        var succeeded = false
        try {
            for ((idx, waitMs) in autoResumeRetryDelaysMs.withIndex()) {
                if (idx > 0 && waitMs > 0L) delay(waitMs)
                val attempt = invokeBridgeSafely(readyBridge, ENCOUNTER_TOOL_JOIN, resumeArgs, timeoutMs = 75_000L)
                lastAttempt = attempt
                if (attempt["ok"]?.jsonPrimitive?.booleanOrNull == true) {
                    succeeded = true
                    break
                }
                if (EncounterPolicy.isPasscodeGateFailure(attempt)) break
                if (!EncounterPolicy.isRetryableAutoResumeFailure(attempt)) break
            }
        } finally {
            val endThinkingUpdates = synchronized(this) {
                activeToolCalls = (activeToolCalls - 1).coerceAtLeast(0)
                collectThinkingUpdatesLocked()
            }
            applyThinkingUpdates(endThinkingUpdates)
        }

        if (!succeeded) {
            return when {
                EncounterPolicy.isPasscodeGateFailure(lastAttempt) ||
                    EncounterPolicy.isRetryableAutoResumeFailure(lastAttempt) ->
                    SilentAutoResumeResult.Failed(lastAttempt)
                EncounterPolicy.isDefinitelyExpiredRoomFailure(lastAttempt) -> {
                    bindingStore.clear(assistantId, conversationId, roomCode = savedBinding.roomCode)
                    val rawDetail = (lastAttempt["说明"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    SilentAutoResumeResult.Failed(
                        buildJsonObject {
                            put("ok", false)
                            put("原小屋已散场", true)
                            put("原门牌", savedBinding.roomCode)
                            put(
                                "说明",
                                "原绑定的小屋（门牌 ${savedBinding.roomCode}）已散场或关闭" +
                                    (if (rawDetail.isNotBlank()) "（$rawDetail）" else "") +
                                    "。未自动重开新局；如需新开小屋请直接调用 encounter_join(create=true)。",
                            )
                        },
                    )
                }
                else -> {
                    val rawDetail = (lastAttempt["说明"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    SilentAutoResumeResult.Failed(
                        buildJsonObject {
                            put("ok", false)
                            put("已保留原绑定", true)
                            put("原门牌", savedBinding.roomCode)
                            put(
                                "说明",
                                "原小屋（门牌 ${savedBinding.roomCode}）暂未接回" +
                                    (if (rawDetail.isNotBlank()) "：$rawDetail" else "。") +
                                    " 已完整保留原绑定与回程票；可让用户在《相遇》页顶栏点「接回搭档」或稍后重试。",
                            )
                        },
                    )
                }
            }
        }

        val actualRoom = EncounterPolicy.extractValidRoomCode(lastAttempt) ?: savedBinding.roomCode
        val observedFollowing = EncounterPolicy.extractFollowingState(lastAttempt)
        val priorForReal = bindingStore.getByRoom(assistantId, actualRoom)
        val actualLongTerm = (priorForReal?.longTermStay == true) ||
            (savedBinding.roomCode == actualRoom && savedBinding.longTermStay)

        var seatedSnapshot: EncounterSessionSnapshot? = null
        var postThinkingUpdates: List<Pair<ThinkingTarget, Boolean>> = emptyList()
        synchronized(this) {
            val current = activeSession
            if (current != null &&
                current.sessionId == readySnapshot.sessionId &&
                current.assistantId == assistantId &&
                current.conversationId == conversationId
            ) {
                coalescer.reset()
                resetToolDiagnosticsLocked()
                wakeJob?.cancel()
                wakeJob = null
                autoResumeJob?.cancel()
                autoResumeJob = null
                val reusedRunId = if (
                    lastSeatSessionId == readySnapshot.sessionId &&
                    lastSeatRunId != null &&
                    lastSeatRunId !in requestedEndingRunIds &&
                    lastSeatRoomCode == actualRoom &&
                    lastSeatAssistantId == assistantId &&
                    lastSeatConversationId == conversationId
                ) {
                    lastSeatRunId
                } else {
                    null
                }
                val runId = reusedRunId ?: EncounterPolicy.createArchiveRunId(actualRoom)
                lastSeatSessionId = readySnapshot.sessionId
                lastSeatRunId = runId
                lastSeatRoomCode = actualRoom
                lastSeatAssistantId = assistantId
                lastSeatConversationId = conversationId
                lastSeatKeepTicket = true
                lastObservedToolAtMs = 0L
                bindingStore.save(
                    EncounterSavedBinding(
                        assistantId = assistantId,
                        conversationId = conversationId,
                        roomCode = actualRoom,
                        humanCode = null,
                        keepTicket = true,
                        longTermStay = actualLongTerm,
                        savedAtMs = nowProvider(),
                    ),
                )
                val next = current.copy(
                    seated = true,
                    following = observedFollowing ?: current.following,
                    roomCode = actualRoom,
                    archiveRunId = runId,
                    lastWakeSummary = null,
                )
                activeSession = next
                _sessionFlow.value = next
                seatedSnapshot = next
                postThinkingUpdates = collectThinkingUpdatesLocked()
            }
        }
        applyThinkingUpdates(postThinkingUpdates)
        val resolved = seatedSnapshot
            ?: return SilentAutoResumeResult.Failed(
                failJson("《相遇》后台页面状态已变更，请重试一次或调用 encounter_join(resume=true) 接回原小屋。"),
            )
        return SilentAutoResumeResult.Ready(resolved, readyBridge)
    }

    suspend fun callTool(
        assistantId: String,
        conversationId: String,
        toolName: String,
        rawArgs: JsonObject,
    ): JsonObject = callMutex.withLock {
        val opaqueAssistantId = EncounterPolicy.deriveOpaqueAssistantId(assistantId)
        val prepared = EncounterPolicy.prepareToolCall(toolName, rawArgs, opaqueAssistantId)
            .getOrElse { err -> return@withLock failJson(err.message ?: "参数格式有误。") }

        if (toolName == ENCOUNTER_TOOL_JOIN && prepared.isQuery) {
            return@withLock queryBoundCabin(assistantId, conversationId, opaqueAssistantId, prepared.queryRoom)
        }

        val (snapshot, bridge) = if (toolName == ENCOUNTER_TOOL_JOIN) {
            try {
                ensureReadySessionForJoin(assistantId, conversationId)
                    ?: return@withLock failJson("《相遇》后台页面尚未就绪，请确认 Orbis 已在前台运行片刻，或调用 orbis_offer_action(kind=\"portal\", destination_id=\"tool_encounter\") 弹出「相遇」直达卡片请人类点开一次后重试。")
            } catch (busy: IllegalStateException) {
                return@withLock failJson(busy.message ?: "当前聊天未绑定正在运行的《相遇》窗口。")
            }
        } else {
            val (current, liveBridge, seatedInOther) = synchronized(this) {
                val cur = activeSession
                val bridgeCandidate = cur?.let { s ->
                    attachedBridge?.takeIf { attachedSessionId == s.sessionId && it.isAlive }
                }
                val otherSeated = cur != null &&
                    cur.seated &&
                    (cur.assistantId != assistantId || cur.conversationId != conversationId)
                Triple(cur, bridgeCandidate, otherSeated)
            }
            val sameWindow = current != null &&
                current.assistantId == assistantId &&
                current.conversationId == conversationId
            when {
                sameWindow && liveBridge != null && current!!.seated -> current to liveBridge
                seatedInOther -> return@withLock failJson("当前聊天尚未接通《相遇》后台页面；请先自行调用 encounter_join(resume=true) 静默接回原小屋，不要让人类口头帮你重连；若需要人类一起在手机进房画面同游，直接调用 orbis_offer_action(kind=\"portal\", destination_id=\"tool_encounter\") 弹出一键卡片。")
                else -> {
                    val savedForThisWindow = if (toolName == ENCOUNTER_TOOL_LOOK || toolName == ENCOUNTER_TOOL_ACT) {
                        bindingStore.listByAssistant(assistantId).firstOrNull {
                            it.keepTicket &&
                                it.conversationId == conversationId &&
                                EncounterPolicy.isValidConcreteRoomCode(it.roomCode)
                        }
                    } else null
                    when {
                        savedForThisWindow != null -> {
                            when (val resumed = autoResumeSavedCabinForTool(assistantId, conversationId, opaqueAssistantId, savedForThisWindow)) {
                                is SilentAutoResumeResult.Ready -> resumed.snapshot to resumed.bridge
                                is SilentAutoResumeResult.Failed -> return@withLock resumed.result
                            }
                        }
                        sameWindow && liveBridge != null -> current!! to liveBridge
                        sameWindow -> return@withLock failJson("《相遇》后台页面短暂休眠或已关闭，请先自行调用 encounter_join(resume=true) 静默接回后再试；无需麻烦人类手动重连，若要邀人类点开手机画面同游请调用 orbis_offer_action(kind=\"portal\", destination_id=\"tool_encounter\") 弹出一键卡片。")
                        else -> return@withLock failJson("当前聊天尚未接通《相遇》后台页面；请先自行调用 encounter_join(resume=true) 静默接回原小屋，不要让人类口头帮你重连；若需要人类一起在手机进房画面同游，直接调用 orbis_offer_action(kind=\"portal\", destination_id=\"tool_encounter\") 弹出一键卡片。")
                    }
                }
            }
        }

        val timeoutMs = when (toolName) {
            ENCOUNTER_TOOL_JOIN -> 75_000L
            ENCOUNTER_TOOL_WAIT -> (prepared.args["ms"]?.jsonPrimitive?.intOrNull ?: EncounterPolicy.DEFAULT_WAIT_MS).toLong() + 20_000L
            else -> 45_000L
        }

        val startThinkingUpdates = synchronized(this) {
            activeToolCalls++
            collectThinkingUpdatesLocked()
        }
        applyThinkingUpdates(startThinkingUpdates)
        val invokedAtMs = nowProvider()
        var resumedFromSavedBinding: EncounterSavedBinding? = null
        var bridgeObservedAtMs: Long? = null
        val result: JsonObject = try {
            val savedBinding = if (toolName == ENCOUNTER_TOOL_JOIN) {
                bindingStore.get(assistantId, conversationId)
            } else null

            if (toolName == ENCOUNTER_TOOL_JOIN && prepared.isResume) {
                val webBound = probeWebBoundRoom(bridge, opaqueAssistantId)
                val targetExistingBinding = resolvePreferredExistingBinding(assistantId, conversationId, savedBinding, webBound)
                if (targetExistingBinding == null) {
                    buildJsonObject {
                        put("ok", false)
                        put("已绑定", false)
                        put(
                            "说明",
                            "暂未查到当前助手可续接的原小屋回程票或绑定记录；如果知道六位房号可直接调用 encounter_join(room=\"六位房号\")，如果要开新房可直接调用 encounter_join(create=true)。",
                        )
                    }
                } else {
                    val alreadySeatedSameRoom = synchronized(this) {
                        activeSession?.let {
                            it.sessionId == snapshot.sessionId &&
                                it.seated &&
                                it.roomCode == targetExistingBinding.roomCode
                        } == true
                    }
                    if (alreadySeatedSameRoom) {
                        val lookResp = invokeBridgeSafelyWithMeta(bridge, ENCOUNTER_TOOL_LOOK, buildJsonObject {}, 45_000L)
                        bridgeObservedAtMs = lookResp.observedAtMs
                        val lookRes = lookResp.result
                        if (lookRes["ok"]?.jsonPrimitive?.booleanOrNull == true) {
                            resumedFromSavedBinding = targetExistingBinding
                            enrichResumedBindingResult(lookRes, targetExistingBinding, alreadySeated = true)
                        } else {
                            lookRes
                        }
                    } else {
                        val resumeKeep = prepared.args["keep"]?.jsonPrimitive?.booleanOrNull ?: true
                        val resumeArgs = buildJsonObject {
                            put("room", targetExistingBinding.roomCode)
                            put("keep", resumeKeep)
                            put("assistant", opaqueAssistantId)
                        }
                        var lastAttempt: JsonObject = failJson("续接原小屋暂未接通，请稍后再试。")
                        for ((idx, waitMs) in autoResumeRetryDelaysMs.withIndex()) {
                            if (idx > 0 && waitMs > 0L) delay(waitMs)
                            val attempt = invokeBridgeSafely(bridge, ENCOUNTER_TOOL_JOIN, resumeArgs, timeoutMs)
                            lastAttempt = attempt
                            if (attempt["ok"]?.jsonPrimitive?.booleanOrNull == true) {
                                val realRoom = EncounterPolicy.extractValidRoomCode(attempt) ?: targetExistingBinding.roomCode
                                val priorForReal = bindingStore.getByRoom(assistantId, realRoom)
                                resumedFromSavedBinding = targetExistingBinding.copy(
                                    roomCode = realRoom,
                                    humanCode = null,
                                    longTermStay = (priorForReal?.longTermStay == true) ||
                                        (targetExistingBinding.roomCode == realRoom && targetExistingBinding.longTermStay),
                                )
                                break
                            }
                            if (EncounterPolicy.isPasscodeGateFailure(attempt)) break
                            if (!EncounterPolicy.isRetryableAutoResumeFailure(attempt)) break
                        }
                        val resumed = resumedFromSavedBinding
                        if (resumed != null) {
                            enrichResumedBindingResult(lastAttempt, resumed, alreadySeated = false)
                        } else if (EncounterPolicy.isPasscodeGateFailure(lastAttempt) ||
                            EncounterPolicy.isRetryableAutoResumeFailure(lastAttempt)
                        ) {
                            lastAttempt
                        } else if (EncounterPolicy.isDefinitelyExpiredRoomFailure(lastAttempt)) {
                            bindingStore.clear(assistantId, conversationId, roomCode = targetExistingBinding.roomCode)
                            val rawDetail = (lastAttempt["说明"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                            buildJsonObject {
                                put("ok", false)
                                put("原小屋已散场", true)
                                put("原门牌", targetExistingBinding.roomCode)
                                put(
                                    "说明",
                                    "原绑定的小屋（门牌 ${targetExistingBinding.roomCode}）已散场或关闭" +
                                        (if (rawDetail.isNotBlank()) "（$rawDetail）" else "") +
                                        "。未自动重开新局；如需新开小屋请直接调用 encounter_join(create=true)。",
                                )
                            }
                        } else {
                            val rawDetail = (lastAttempt["说明"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                            buildJsonObject {
                                put("ok", false)
                                put("已保留原绑定", true)
                                put("原门牌", targetExistingBinding.roomCode)
                                put(
                                    "说明",
                                    "原小屋（门牌 ${targetExistingBinding.roomCode}）暂未接回" +
                                        (if (rawDetail.isNotBlank()) "：$rawDetail" else "。") +
                                        " 已完整保留原绑定与回程票；可让用户在《相遇》页顶栏点「接回搭档」或稍后重试。",
                                )
                            }
                        }
                    }
                }
            } else if (toolName == ENCOUNTER_TOOL_JOIN && !prepared.isCreate) {
                // Explicit 6-digit room join has highest priority over current page or latest binding:
                // directly join that room (keep=true by default), retry transient 15s seat lease,
                // and preserve any other rooms' records.
                val requestedRoomCode = prepared.args["room"]?.jsonPrimitive?.contentOrNull
                val existingForRoom = requestedRoomCode?.let { bindingStore.getByRoom(assistantId, it) }
                val alreadySeatedSameRoom = requestedRoomCode != null && synchronized(this) {
                    activeSession?.let {
                        it.sessionId == snapshot.sessionId &&
                            it.seated &&
                            it.roomCode == requestedRoomCode
                    } == true
                }
                if (alreadySeatedSameRoom && existingForRoom != null) {
                    val lookResp = invokeBridgeSafelyWithMeta(bridge, ENCOUNTER_TOOL_LOOK, buildJsonObject {}, 45_000L)
                    bridgeObservedAtMs = lookResp.observedAtMs
                    val lookRes = lookResp.result
                    if (lookRes["ok"]?.jsonPrimitive?.booleanOrNull == true) {
                        resumedFromSavedBinding = existingForRoom
                        enrichResumedBindingResult(lookRes, existingForRoom, alreadySeated = true)
                    } else {
                        lookRes
                    }
                } else {
                    var lastAttempt: JsonObject = failJson("进入小屋暂未接通，请稍后再试。")
                    for ((idx, waitMs) in autoResumeRetryDelaysMs.withIndex()) {
                        if (idx > 0 && waitMs > 0L) delay(waitMs)
                        val resp = invokeBridgeSafelyWithMeta(bridge, prepared.bridgeToolName, prepared.args, timeoutMs)
                        bridgeObservedAtMs = resp.observedAtMs
                        lastAttempt = resp.result
                        if (lastAttempt["ok"]?.jsonPrimitive?.booleanOrNull == true) {
                            val realRoom = EncounterPolicy.extractValidRoomCode(lastAttempt) ?: requestedRoomCode
                            if (realRoom != null) {
                                val priorForReal = bindingStore.getByRoom(assistantId, realRoom)
                                if (priorForReal != null) {
                                    resumedFromSavedBinding = priorForReal.copy(
                                        roomCode = realRoom,
                                        humanCode = null,
                                    )
                                }
                            }
                            break
                        }
                        if (EncounterPolicy.isPasscodeGateFailure(lastAttempt)) break
                        if (!EncounterPolicy.isRetryableAutoResumeFailure(lastAttempt)) break
                    }
                    if (lastAttempt["ok"]?.jsonPrimitive?.booleanOrNull != true &&
                        requestedRoomCode != null &&
                        EncounterPolicy.isDefinitelyExpiredRoomFailure(lastAttempt)
                    ) {
                        bindingStore.clear(assistantId, conversationId, roomCode = requestedRoomCode)
                    }
                    lastAttempt
                }
            } else {
                // Explicit create=true (or room="000000") freely creates a new cabin without forcing old resume
                // and without wiping any previously saved room records for this assistant.
                val resp = invokeBridgeSafelyWithMeta(bridge, prepared.bridgeToolName, prepared.args, timeoutMs)
                bridgeObservedAtMs = resp.observedAtMs
                resp.result
            }
        } finally {
            val endThinkingUpdates = synchronized(this) {
                activeToolCalls = (activeToolCalls - 1).coerceAtLeast(0)
                collectThinkingUpdatesLocked()
            }
            applyThinkingUpdates(endThinkingUpdates)
        }

        val ok = result["ok"]?.jsonPrimitive?.booleanOrNull == true
        val observedSignals = if (ok) EncounterPolicy.extractObservedSignalsFromResult(result) else emptyList()
        val observedFollowing = EncounterPolicy.extractFollowingState(result)
        var endedToSummarize: PendingEncounterEnding? = null
        var clearSupersededAtMs: Long? = null
        var rescheduleAfterToolMs: Long? = null
        var postToolThinkingUpdates: List<Pair<ThinkingTarget, Boolean>> = emptyList()
        var augmentedResult: JsonObject = result
        synchronized(this) {
            if (activeSession?.sessionId == snapshot.sessionId) {
                val completedNow = nowProvider()
                val activeMode = activeSession?.companionMode ?: EncounterCompanionMode.FREE
                if (ok && (toolName == ENCOUNTER_TOOL_LOOK || toolName == ENCOUNTER_TOOL_ACT || toolName == ENCOUNTER_TOOL_WAIT)) {
                    val frameObservedAtMs = EncounterPolicy.resolveObservedAtMs(
                        result = result,
                        bridgeObservedAtMs = bridgeObservedAtMs,
                        invokedAtMs = invokedAtMs,
                        completedAtMs = completedNow,
                        toolName = toolName,
                    )
                    lastObservedToolAtMs = maxOf(lastObservedToolAtMs, frameObservedAtMs)
                    clearSupersededAtMs = frameObservedAtMs
                    coalescer.markToolInteraction(observedAtMs = frameObservedAtMs, graceAnchorMs = completedNow)
                    val remaining = coalescer.nextDelayMs(completedNow)
                    if (remaining == null) {
                        wakeJob?.cancel()
                        wakeJob = null
                    } else {
                        rescheduleAfterToolMs = remaining
                    }
                    // Track recent burst steps for gentle mode hints (never hard-blocks FREE play)
                    if (recentBurstLastAtMs > 0L && completedNow - recentBurstLastAtMs > 45_000L) {
                        recentBurstCount = 0
                    }
                    recentBurstCount++
                    recentBurstLastAtMs = completedNow
                    lastFailedSignature = null
                    consecutiveIdenticalFailures = 0
                    val modeHint = buildGentleModeHint(
                        mode = activeMode,
                        burstCount = recentBurstCount,
                        following = observedFollowing ?: activeSession?.following,
                        result = result,
                    )
                    if (modeHint != null && "陪伴档位提示" !in result) {
                        augmentedResult = JsonObject(result + ("陪伴档位提示" to JsonPrimitive(modeHint)))
                    }
                } else if (!ok) {
                    val detail = (result["说明"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val sig = "$toolName|${prepared.args}|$detail"
                    if (sig == lastFailedSignature) {
                        consecutiveIdenticalFailures++
                    } else {
                        lastFailedSignature = sig
                        consecutiveIdenticalFailures = 1
                    }
                    if (consecutiveIdenticalFailures >= 3 && "重复失败提示" !in result) {
                        val hint = "相同操作已连续失败 ${consecutiveIdenticalFailures} 次，建议先调用 encounter_look 核对当前界面或换一种指令，勿继续反复重试同一操作。"
                        augmentedResult = JsonObject(result + ("重复失败提示" to JsonPrimitive(hint)))
                    }
                } else if (observedSignals.isNotEmpty()) {
                    val remaining = coalescer.markObserved(observedSignals, completedNow)
                    if (remaining == null) {
                        wakeJob?.cancel()
                        wakeJob = null
                    }
                }
                val current = activeSession
                val updated = when {
                    ok && toolName == ENCOUNTER_TOOL_JOIN -> {
                        coalescer.reset()
                        resetToolDiagnosticsLocked()
                        wakeJob?.cancel()
                        wakeJob = null
                        autoResumeJob?.cancel()
                        autoResumeJob = null
                        val joinedRoom = EncounterPolicy.extractValidRoomCode(result)
                            ?: resumedFromSavedBinding?.roomCode
                            ?: prepared.args["room"]?.jsonPrimitive?.contentOrNull?.takeIf(EncounterPolicy::isValidConcreteRoomCode)
                        val reusedRunId = when {
                            prepared.isCreate && prepared.fresh -> null
                            prepared.isCreate && resumedFromSavedBinding == null &&
                                (joinedRoom == null || joinedRoom != lastSeatRoomCode) -> null
                            joinedRoom != null &&
                                lastSeatSessionId == snapshot.sessionId &&
                                lastSeatRunId != null &&
                                lastSeatRunId !in requestedEndingRunIds &&
                                lastSeatRoomCode == joinedRoom &&
                                lastSeatAssistantId == snapshot.assistantId &&
                                lastSeatConversationId == snapshot.conversationId -> lastSeatRunId
                            current?.seated == true &&
                                current.roomCode == joinedRoom &&
                                !current.archiveRunId.isNullOrBlank() &&
                                current.archiveRunId !in requestedEndingRunIds -> current.archiveRunId
                            else -> null
                        }
                        val runId = reusedRunId ?: EncounterPolicy.createArchiveRunId(joinedRoom)
                        val explicitKeep = prepared.args["keep"]?.jsonPrimitive?.booleanOrNull
                        val effectiveKeep = explicitKeep ?: true
                        if (reusedRunId == null) {
                            // If switching to a new/different room after a reload (without reconnecting
                            // the previous room) or directly from another seated room, finalize the old run once.
                            val prevRun = current?.takeIf { it.seated && !it.archiveRunId.isNullOrBlank() }?.let {
                                PendingEncounterEnding(it.assistantId, it.conversationId, it.archiveRunId, it.roomCode, "已更换双人小屋")
                            } ?: lastSeatRunId?.takeIf {
                                it !in requestedEndingRunIds && lastSeatSessionId == snapshot.sessionId && !lastSeatAssistantId.isNullOrBlank()
                            }?.let { oldId ->
                                PendingEncounterEnding(lastSeatAssistantId!!, lastSeatConversationId, oldId, lastSeatRoomCode, "已更换双人小屋")
                            }
                            if (prevRun != null && prevRun.runId != runId) {
                                endedToSummarize = prevRun
                            }
                        }
                        lastSeatSessionId = snapshot.sessionId
                        lastSeatRunId = runId
                        lastSeatRoomCode = joinedRoom
                        lastSeatAssistantId = snapshot.assistantId
                        lastSeatConversationId = snapshot.conversationId
                        lastSeatKeepTicket = effectiveKeep
                        lastObservedToolAtMs = 0L
                        if (effectiveKeep && joinedRoom != null) {
                            val priorBinding = bindingStore.getByRoom(snapshot.assistantId, joinedRoom)
                                ?: bindingStore.get(snapshot.assistantId, conversationId)?.takeIf { it.roomCode == joinedRoom }
                            val longTerm = resumedFromSavedBinding?.takeIf { it.roomCode == joinedRoom }?.longTermStay == true ||
                                priorBinding?.longTermStay == true
                            bindingStore.save(
                                EncounterSavedBinding(
                                    assistantId = snapshot.assistantId,
                                    conversationId = conversationId,
                                    roomCode = joinedRoom,
                                    humanCode = null,
                                    keepTicket = true,
                                    longTermStay = longTerm,
                                    savedAtMs = nowProvider(),
                                )
                            )
                        }
                        current?.copy(
                            seated = true,
                            following = observedFollowing,
                            roomCode = joinedRoom,
                            archiveRunId = runId,
                            lastWakeSummary = null,
                        )
                    }
                    ok && toolName == ENCOUNTER_TOOL_ACT -> {
                        val steps = (prepared.args["steps"] as? JsonArray)
                            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                            .orEmpty()
                        val confirmedLongTerm = "长期同住" in steps && current?.seated == true && current.archiveRunId == lastSeatRunId
                        val room = current?.takeIf { it.seated }?.roomCode
                        if (room != null && EncounterPolicy.isValidConcreteRoomCode(room) && confirmedLongTerm) {
                            lastSeatKeepTicket = true
                            bindingStore.save(
                                EncounterSavedBinding(
                                    assistantId = snapshot.assistantId,
                                    conversationId = conversationId,
                                    roomCode = room,
                                    humanCode = null,
                                    keepTicket = true,
                                    longTermStay = true,
                                    savedAtMs = nowProvider(),
                                )
                            )
                        }
                        if (observedFollowing != null && current != null && current.following != observedFollowing) {
                            current.copy(following = observedFollowing)
                        } else null
                    }
                    ok && (toolName == ENCOUNTER_TOOL_LOOK || toolName == ENCOUNTER_TOOL_WAIT) -> {
                        if (observedFollowing != null && current != null && current.following != observedFollowing) {
                            current.copy(following = observedFollowing)
                        } else null
                    }
                    ok && toolName == ENCOUNTER_TOOL_LEAVE -> {
                        coalescer.reset()
                        resetToolDiagnosticsLocked()
                        wakeJob?.cancel()
                        wakeJob = null
                        autoResumeJob?.cancel()
                        autoResumeJob = null
                        // Explicit leave only clears the active seated cabin's record, preserving other rooms' records.
                        bindingStore.clear(snapshot.assistantId, conversationId, roomCode = current?.roomCode)
                        if (current != null && !current.archiveRunId.isNullOrBlank()) {
                            endedToSummarize = PendingEncounterEnding(
                                current.assistantId, current.conversationId, current.archiveRunId, current.roomCode, "蓝方已离座",
                            )
                        }
                        if (current?.archiveRunId != null && current.archiveRunId == lastSeatRunId) {
                            clearLastSeatLocked()
                        }
                        current?.copy(
                            seated = false,
                            following = null,
                            roomCode = null,
                            archiveRunId = null,
                            lastWakeSummary = null,
                        )
                    }
                    EncounterPolicy.isSeatLostResult(result) -> {
                        coalescer.reset()
                        resetToolDiagnosticsLocked()
                        wakeJob?.cancel()
                        wakeJob = null
                        autoResumeJob?.cancel()
                        autoResumeJob = null
                        if (current != null && current.seated && !current.archiveRunId.isNullOrBlank()) {
                            endedToSummarize = PendingEncounterEnding(
                                current.assistantId, current.conversationId, current.archiveRunId, current.roomCode, "双人房已结束或离座",
                            )
                        }
                        if (current?.archiveRunId != null && current.archiveRunId == lastSeatRunId) {
                            clearLastSeatLocked()
                        }
                        current?.copy(
                            seated = false,
                            following = null,
                            roomCode = null,
                            archiveRunId = null,
                            lastWakeSummary = null,
                        )
                    }
                    else -> null
                }
                if (updated != null) {
                    activeSession = updated
                    _sessionFlow.value = updated
                }
                postToolThinkingUpdates = collectThinkingUpdatesLocked()
            }
        }
        applyThinkingUpdates(postToolThinkingUpdates)
        rescheduleAfterToolMs?.let { delayMs ->
            scheduleWakeFlush(snapshot.sessionId, delayMs)
        }
        clearSupersededAtMs?.let { observedAt ->
            runCatching { suppressSupersededWakes(snapshot.assistantId, conversationId, observedAt) }
        }
        endedToSummarize?.let { ended ->
            triggerEndingSummaryIfEligible(
                assistantId = ended.assistantId,
                conversationId = ended.conversationId,
                runId = ended.runId,
                roomCode = ended.roomCode,
                reason = ended.reason,
            )
        }
        augmentedResult
    }

    suspend fun leaveIfSeatedBestEffort(sessionId: String) {
        val (wasSeated, ending) = synchronized(this) {
            autoResumeJob?.cancel()
            autoResumeJob = null
            val current = activeSession?.takeIf { it.sessionId == sessionId }
            if (current != null && current.seated) {
                true to PendingEncounterEnding(
                    assistantId = current.assistantId,
                    conversationId = current.conversationId,
                    runId = current.archiveRunId,
                    roomCode = current.roomCode,
                    reason = "已退出《相遇》页面",
                )
            } else {
                val pendingRun = lastSeatRunId?.takeIf {
                    it !in requestedEndingRunIds && lastSeatSessionId == sessionId && !lastSeatAssistantId.isNullOrBlank()
                }
                if (pendingRun != null) {
                    false to PendingEncounterEnding(
                        assistantId = lastSeatAssistantId!!,
                        conversationId = lastSeatConversationId,
                        runId = pendingRun,
                        roomCode = lastSeatRoomCode,
                        reason = "刷新后已退出《相遇》页面",
                    )
                } else {
                    false to null
                }
            }
        }
        if (ending == null) return
        if (wasSeated) {
            runCatching {
                val bridge = synchronized(this) {
                    attachedBridge?.takeIf { attachedSessionId == sessionId && it.isAlive }
                } ?: return@runCatching
                bridge.invokeCompanion(ENCOUNTER_TOOL_LEAVE, buildJsonObject {}, timeoutMs = 2_500L)
            }
        }
        val leaveThinkingUpdates = synchronized(this) {
            if (lastSeatSessionId == sessionId) {
                clearLastSeatLocked()
            }
            resetToolDiagnosticsLocked()
            // Closing the Encounter UI page disconnects the active WebView session, but durable
            // keep-ticket cabins retain their return ticket on the webpage so the AI can silently
            // resume for solo mining, errands, or co-play even while the game page is closed.
            val existingBinding = ending.roomCode?.let { bindingStore.getByRoom(ending.assistantId, it) }
            if (existingBinding?.keepTicket != true) {
                bindingStore.clear(ending.assistantId, ending.conversationId, roomCode = ending.roomCode)
            }
            activeSession?.takeIf { it.sessionId == sessionId }?.let {
                val next = it.copy(seated = false, following = null, roomCode = null, archiveRunId = null)
                activeSession = next
                _sessionFlow.value = next
            }
            collectThinkingUpdatesLocked()
        }
        applyThinkingUpdates(leaveThinkingUpdates)
        triggerEndingSummaryIfEligible(
            assistantId = ending.assistantId,
            conversationId = ending.conversationId,
            runId = ending.runId,
            roomCode = ending.roomCode,
            reason = ending.reason,
        )
    }

    private suspend fun triggerEndingSummaryIfEligible(
        assistantId: String,
        conversationId: String?,
        runId: String?,
        roomCode: String?,
        reason: String,
    ) {
        val cleanRunId = runId?.trim()?.takeIf { it.isNotEmpty() && ':' !in it } ?: return
        val cleanConvId = conversationId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (!isAutoArchiveEnabled()) return
        val claimed = synchronized(this) {
            if (cleanRunId in requestedEndingRunIds || cleanRunId in inFlightEndingRunIds) {
                false
            } else {
                inFlightEndingRunIds.add(cleanRunId)
                true
            }
        }
        if (!claimed) return
        val eventId = EncounterPolicy.buildEndingEventId(cleanRunId)
        val text = EncounterPolicy.formatEndingSummaryText(roomCode, reason)
        var succeeded = false
        try {
            dispatchEndingSummary(assistantId, cleanConvId, cleanRunId, eventId, text, nowProvider())
            succeeded = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Never crash game exit/leave if dispatch fails; inFlight guard releases below.
        } finally {
            synchronized(this) {
                inFlightEndingRunIds.remove(cleanRunId)
                if (succeeded) {
                    requestedEndingRunIds.add(cleanRunId)
                    if (lastSeatRunId == cleanRunId) {
                        clearLastSeatLocked()
                    }
                }
            }
        }
    }

    private fun buildGentleModeHint(
        mode: EncounterCompanionMode,
        burstCount: Int,
        following: Boolean?,
        result: JsonObject,
    ): String? = when (mode) {
        EncounterCompanionMode.FREE, EncounterCompanionMode.SILENT -> null
        EncounterCompanionMode.LIGHT -> if (burstCount >= 6 && burstCount % 2 == 0) {
            "当前为「轻量同行」节流模式（已连续执行 $burstCount 步），建议把眼前小事收尾后先回聊天跟搭档说一句再继续。"
        } else null
        EncounterCompanionMode.FOLLOW -> when {
            following == true && burstCount >= 3 ->
                "当前为「贴身跟随」省流模式且正在自动跟随：无需反复查路，回应完搭档即可停下，等搭档再喊你或到达新地点时查一次即可读「同行路记」与「这一路」。"
            following == false && burstCount >= 3 && "同游" in result ->
                "当前为「贴身跟随」省流模式：已相认后建议发一次 encounter_act(steps=[\"跟随\"]) 交给游戏自动跟随，大幅节省消耗。"
            else -> null
        }
    }

    private fun failJson(message: String): JsonObject = buildJsonObject {
        put("ok", false)
        put("说明", message)
    }
}

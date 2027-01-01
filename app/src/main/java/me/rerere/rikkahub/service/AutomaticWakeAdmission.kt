package me.rerere.rikkahub.service

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.util.OrbisGatewayThreadState
import me.rerere.rikkahub.data.orbis.FreshHumanInputRecoveryStore
import me.rerere.rikkahub.data.orbis.FreshHumanRecoveryStatus
import me.rerere.rikkahub.data.orbis.GatewayRecoveryScopeStatus
import me.rerere.rikkahub.data.orbis.GatewayRecoveryScopeStore
import me.rerere.rikkahub.data.orbis.GatewayRecoveryScopeSummary
import me.rerere.rikkahub.data.orbis.OrbisInboxEvent
import me.rerere.rikkahub.data.orbis.OrbisQueuePauseStore
import me.rerere.rikkahub.data.orbis.QueuePauseStatus

/** New-event authority is independent of historical pause/gateway evidence, not authority
 * to retry a prior event, approve an old tool, or deliver to a different conversation/AI.
 */
internal fun permitsIndependentEvent(event: OrbisInboxEvent, inputId: String,
    conversationId: String, assistantId: String, bindingMatches: Boolean, masterAllows: Boolean): Boolean =
    event.independentDelivery && event.attemptStarted && event.id == inputId &&
        event.conversationId == conversationId && event.assistantId == assistantId &&
        event.state in setOf("queued", "displayed", "generating", "pending_tool") &&
        bindingMatches && masterAllows

/** A reason, not a waiting list. Never use a human pause as an automatic master switch. */
internal data class AutomaticWakeReadiness(
    val resetting: Boolean = false,
    val localRecoveryBlocked: Boolean = false,
    val gatewayRecoveryBlocked: Boolean = false,
    val freshStatus: FreshHumanRecoveryStatus = FreshHumanRecoveryStatus.NONE,
    val pauseStorageReady: Boolean = true,
    val queueStatus: QueuePauseStatus = QueuePauseStatus.UNPAUSED,
    val recoveryGuard: QueuePauseStatus = QueuePauseStatus.UNPAUSED,
    val automaticHold: QueuePauseStatus = QueuePauseStatus.UNPAUSED,
    val automaticHoldReason: String? = null,
) {
    fun restriction(): String? = when {
        resetting -> "wake_recovery_in_progress"
        localRecoveryBlocked -> "wake_local_recovery_unconfirmed"
        !pauseStorageReady || queueStatus == QueuePauseStatus.UNAVAILABLE ||
            recoveryGuard == QueuePauseStatus.UNAVAILABLE || automaticHold == QueuePauseStatus.UNAVAILABLE ->
            "wake_storage_unavailable"
        gatewayRecoveryBlocked -> "wake_gateway_unconfirmed"
        freshStatus == FreshHumanRecoveryStatus.OWNER_CHANGED -> "wake_owner_changed"
        freshStatus == FreshHumanRecoveryStatus.UNAVAILABLE -> "wake_storage_unavailable"
        freshStatus != FreshHumanRecoveryStatus.NONE -> "wake_fresh_input_only"
        recoveryGuard != QueuePauseStatus.UNPAUSED -> "wake_recovery_commit_unconfirmed"
        automaticHold != QueuePauseStatus.UNPAUSED -> when (automaticHoldReason) {
            "unknown_tool_result", "legacy_unknown_tool_result" -> "wake_unknown_tool_result"
            "gateway_terminal_unconfirmed" -> "wake_gateway_unconfirmed"
            "event_receipt_not_saved", "partial_snapshot_not_saved" -> "wake_receipt_unconfirmed"
            else -> "wake_local_recovery_unconfirmed"
        }
        else -> null
    }
}

internal fun automaticWakeAdmissionReason(
    restriction: String?, busy: Boolean, saving: Boolean, pendingApproval: Boolean,
    readyHumanInput: Boolean,
): String? = restriction ?: when {
    saving -> "wake_save_in_progress"
    busy -> "wake_reply_in_progress"
    pendingApproval -> "wake_tool_pending"
    readyHumanInput -> "wake_human_input_first"
    else -> null
}

/** Called while holding the conversation admission lock. No enqueue/retry callback exists. */
internal fun <T> dispatchAutomaticWakeOnce(
    reason: String?, skip: (String) -> Unit, dispatch: () -> T,
): T? {
    if (reason != null) {
        skip(reason)
        return null
    }
    return dispatch()
}

internal const val GATEWAY_SCOPE_CONFLICT_GUIDANCE =
    "此窗口有多条旧连接待核对。请在哨兵设置点「恢复后续哨兵」逐条确认。若明细不可用，可用同一助手新建聊天，在新窗口请助手把内置哨兵迁到这里。"

internal fun gatewayWakeRecoveryNotice(scope: GatewayRecoveryScopeSummary): String = when (scope) {
    GatewayRecoveryScopeSummary.CONFLICT -> GATEWAY_SCOPE_CONFLICT_GUIDANCE
    GatewayRecoveryScopeSummary.UNAVAILABLE -> "暂时读不到连接保护记录，请检查本机存储后重试。"
    else -> "仍有旧连接未确认结束或连接保护记录不可读，请先核对连接；本次不会强行停止远端请求。"
}

internal enum class SingleGatewayRecoveryFailure {
    CONFLICT,
    STORAGE_UNAVAILABLE,
    ASSISTANT_OR_MODEL_MISSING,
    CUSTOM_OPTIONS_UNSAFE,
    ROUTE_UNAVAILABLE,
    SCOPE_MISMATCH,
    OWNER_CHANGED,
    UNFINISHED_CHECKPOINT,
    LOCAL_RECOVERY_BLOCKED,
    LOCAL_BUSY,
    PENDING_TOOL,
    ACTIVE_VOICE_CALL,
    RECOVERY_GUARD_HELD,
    AUTOMATIC_HOLD_OTHER,
    CAPTURED_OWNER_MISMATCH,
    PROBE_BUSY,
    PROBE_UNSUPPORTED,
    PROBE_UNCONFIRMED_OR_TIMEOUT,
    STATE_CHANGED,
}

internal fun classifySingleGatewayProbeFailure(state: OrbisGatewayThreadState?): SingleGatewayRecoveryFailure =
    when (state) {
        OrbisGatewayThreadState.BUSY, OrbisGatewayThreadState.OWNED_BUSY ->
            SingleGatewayRecoveryFailure.PROBE_BUSY
        OrbisGatewayThreadState.UNSUPPORTED ->
            SingleGatewayRecoveryFailure.PROBE_UNSUPPORTED
        OrbisGatewayThreadState.UNCONFIRMED, null ->
            SingleGatewayRecoveryFailure.PROBE_UNCONFIRMED_OR_TIMEOUT
        OrbisGatewayThreadState.IDLE ->
            SingleGatewayRecoveryFailure.STATE_CHANGED
    }

internal fun resolveSingleGatewayProbeFailure(
    state: OrbisGatewayThreadState?,
    stillOwner: Boolean,
): SingleGatewayRecoveryFailure =
    if (!stillOwner) SingleGatewayRecoveryFailure.STATE_CHANGED
    else classifySingleGatewayProbeFailure(state)

internal fun classifySingleGatewayPreProbeFailure(
    scopeStatus: GatewayRecoveryScopeStatus,
    scopeSummary: GatewayRecoveryScopeSummary,
    gatewayHoldStatus: QueuePauseStatus,
    queuePauseStatus: QueuePauseStatus,
    guardStatus: QueuePauseStatus,
    freshStatus: FreshHumanRecoveryStatus,
    automaticHoldReason: String?,
    generationRecoveryBlocked: Boolean,
    hasActiveLocalWork: Boolean,
    hasPendingTools: Boolean,
    hasActiveCall: Boolean,
    capturedOwnersMatch: Boolean,
): SingleGatewayRecoveryFailure = when {
    scopeStatus == GatewayRecoveryScopeStatus.UNAVAILABLE ||
        scopeSummary == GatewayRecoveryScopeSummary.UNAVAILABLE ||
        gatewayHoldStatus == QueuePauseStatus.UNAVAILABLE ||
        queuePauseStatus == QueuePauseStatus.UNAVAILABLE ||
        guardStatus == QueuePauseStatus.UNAVAILABLE ||
        freshStatus == FreshHumanRecoveryStatus.UNAVAILABLE ->
        SingleGatewayRecoveryFailure.STORAGE_UNAVAILABLE
    scopeSummary == GatewayRecoveryScopeSummary.CONFLICT ->
        SingleGatewayRecoveryFailure.CONFLICT
    guardStatus != QueuePauseStatus.UNPAUSED ->
        SingleGatewayRecoveryFailure.RECOVERY_GUARD_HELD
    generationRecoveryBlocked ->
        SingleGatewayRecoveryFailure.LOCAL_RECOVERY_BLOCKED
    hasActiveLocalWork ->
        SingleGatewayRecoveryFailure.LOCAL_BUSY
    hasPendingTools ->
        SingleGatewayRecoveryFailure.PENDING_TOOL
    hasActiveCall ->
        SingleGatewayRecoveryFailure.ACTIVE_VOICE_CALL
    freshStatus == FreshHumanRecoveryStatus.OWNER_CHANGED ->
        SingleGatewayRecoveryFailure.OWNER_CHANGED
    !capturedOwnersMatch ->
        SingleGatewayRecoveryFailure.CAPTURED_OWNER_MISMATCH
    scopeStatus == GatewayRecoveryScopeStatus.MISMATCH ->
        SingleGatewayRecoveryFailure.SCOPE_MISMATCH
    automaticHoldReason !in setOf(
        null,
        "gateway_terminal_unconfirmed",
        "unknown_tool_result",
        "legacy_unknown_tool_result",
    ) -> SingleGatewayRecoveryFailure.AUTOMATIC_HOLD_OTHER
    else -> SingleGatewayRecoveryFailure.STATE_CHANGED
}

/**
 * Classifies pre-probe blockers during explicit multi-gateway conflict review so UI never falls
 * back to an opaque generic notice when a local hold, busy turn, pending tool, active call,
 * unfinished recovery, or storage issue prevents probing.
 */
internal fun classifyReviewedGatewayPreProbeFailure(
    gatewayHoldStatus: QueuePauseStatus,
    queuePauseStatus: QueuePauseStatus,
    guardStatus: QueuePauseStatus,
    freshStatus: FreshHumanRecoveryStatus,
    automaticHoldReason: String?,
    acknowledgedLocalHoldReason: String?,
    sessionInitialized: Boolean,
    voiceRecoveryCompleted: Boolean,
    generationRecoveryBlocked: Boolean,
    hasActiveLocalWork: Boolean,
    hasPendingTools: Boolean,
    hasActiveCall: Boolean,
    capturedOwnersMatch: Boolean,
    routeLabel: String? = null,
): String {
    val explicitReason = automaticHoldReason?.takeIf(::isExplicitLocalAutomaticHoldReason)
    if (acknowledgedLocalHoldReason != null && automaticHoldReason != acknowledgedLocalHoldReason) {
        return "窗口的本地保护原因已变化，请关闭弹窗重新核对后再恢复。"
    }
    if (explicitReason != null && acknowledgedLocalHoldReason != explicitReason) {
        return "当前窗口存在未确认或已变化的本地保护原因，请关闭弹窗重新核对后再恢复。"
    }
    if (!sessionInitialized) {
        return "原聊天窗口尚未初始化完成，请稍后重试。"
    }
    if (!voiceRecoveryCompleted) {
        return "本机通话状态恢复尚未完成，请稍候再点「恢复后续哨兵」。"
    }
    val failure = classifySingleGatewayPreProbeFailure(
        scopeStatus = GatewayRecoveryScopeStatus.MATCH,
        scopeSummary = GatewayRecoveryScopeSummary.SINGLE,
        gatewayHoldStatus = gatewayHoldStatus,
        queuePauseStatus = queuePauseStatus,
        guardStatus = guardStatus,
        freshStatus = freshStatus,
        automaticHoldReason = if (acknowledgedLocalHoldReason != null && automaticHoldReason == acknowledgedLocalHoldReason) {
            null
        } else {
            automaticHoldReason
        },
        generationRecoveryBlocked = generationRecoveryBlocked,
        hasActiveLocalWork = hasActiveLocalWork,
        hasPendingTools = hasPendingTools,
        hasActiveCall = hasActiveCall,
        capturedOwnersMatch = capturedOwnersMatch,
    )
    return gatewaySingleLaneRecoveryNotice(failure, routeLabel, automaticHoldReason)
}

internal val EXPLICIT_LOCAL_AUTOMATIC_HOLD_REASONS = setOf(
    "event_receipt_not_saved",
    "partial_snapshot_not_saved",
    "interrupted_tool_result_retained",
    "interrupted_continuation_saved",
    "continuation_conflict_preserved",
    "generation_conflict_preserved",
    "recovery_conflict",
    "local_recovery_rechecked",
)

internal fun isExplicitLocalAutomaticHoldReason(reason: String?): Boolean =
    reason != null && reason in EXPLICIT_LOCAL_AUTOMATIC_HOLD_REASONS

internal fun automaticWakeHoldReasonLabel(reason: String?): String? = when (reason) {
    null -> null
    "gateway_terminal_unconfirmed" -> "旧 ST 网关连接尚未确认结束"
    "unknown_tool_result", "legacy_unknown_tool_result" -> "旧轮存在执行结果未确认的本地工具"
    "event_receipt_not_saved" -> "旧自动唤醒的执行回执曾未能可靠保存"
    "partial_snapshot_not_saved" -> "上次中断时的半成品回复快照未能可靠保存"
    "interrupted_tool_result_retained" -> "上次中断时保留了未收尾的工具结果记录"
    "interrupted_continuation_saved" -> "上次中断后产生了独立续聊保存记录，原中断点已归档"
    "continuation_conflict_preserved" -> "旧续聊副本与聊天历史存在差异，已单独保留备份"
    "generation_conflict_preserved" -> "旧回复恢复副本与聊天历史存在差异，已单独保留备份"
    "recovery_conflict" -> "上次回复中断恢复曾出现冲突，旧记录已保留"
    "local_recovery_rechecked" -> "上次本地中断恢复重检后保留了历史保护标记"
    else -> "自动事件存在未识别的保护标记，需保留保护"
}

internal fun automaticWakeHoldDetailNotice(reason: String?): String = when (reason) {
    in EXPLICIT_LOCAL_AUTOMATIC_HOLD_REASONS ->
        "${automaticWakeHoldReasonLabel(reason)}，需先在弹窗中明确核对后才可解除保护；本次不会补发旧提醒，也不会重做旧工具或旧回复。"
    else ->
        "自动事件仍有未确认保存的回执或其他保护原因，请先核对执行与送达记录；本次不会补发旧提醒。"
}

internal fun gatewaySingleLaneRecoveryNotice(
    failure: SingleGatewayRecoveryFailure,
    routeLabel: String? = null,
    automaticHoldReason: String? = null,
    unsafeCustomFields: List<String> = emptyList(),
): String {
    val name = routeLabel?.filterNot(Char::isISOControl)?.trim()?.take(48)
        ?.takeIf { it.isNotBlank() }?.let { "「$it」" }.orEmpty()
    val unsafeFieldsSummary = unsafeCustomFields
        .map { it.filterNot(Char::isISOControl).trim().take(72) }
        .filter { it.isNotBlank() }
        .distinct()
        .take(6)
        .let { list ->
            if (list.isEmpty()) ""
            else {
                val extra = if (unsafeCustomFields.distinct().size > list.size) " 等 ${unsafeCustomFields.distinct().size} 项" else ""
                "（触发字段：${list.joinToString("、")}$extra）"
            }
        }
    return when (failure) {
        SingleGatewayRecoveryFailure.CONFLICT -> GATEWAY_SCOPE_CONFLICT_GUIDANCE
        SingleGatewayRecoveryFailure.STORAGE_UNAVAILABLE ->
            "暂时读不到连接或队列保护记录，请检查本机存储后重试；勿清除应用数据。"
        SingleGatewayRecoveryFailure.ASSISTANT_OR_MODEL_MISSING ->
            "找不到当前窗口对应的助手、模型或服务商配置，请先在助手设置中核对模型与服务商后再重试。"
        SingleGatewayRecoveryFailure.CUSTOM_OPTIONS_UNSAFE ->
            "当前连接$name 的助手或模型包含不在安全核对白名单内的自定义请求头或请求体参数$unsafeFieldsSummary，影响连接核对；请先检查对应自定义请求设置，或用同一助手新建聊天并让助手把内置哨兵迁过去。"
        SingleGatewayRecoveryFailure.ROUTE_UNAVAILABLE ->
            "当前连接$name 无法用于 ST 网关空闲核对（可能已切换到非 ST 网关模型、服务商未启用，或地址与密钥配置不符合核对条件）。请切回原 ST 网关连接并核对服务商开关、地址与单密钥后重试；如不再使用旧网关，也可用同一助手新建聊天并让助手把内置哨兵迁过去。"
        SingleGatewayRecoveryFailure.SCOPE_MISMATCH ->
            "当前连接$name 与本窗口记录的旧 ST 网关连接不一致（可能已切换模型、服务商，或修改过地址与密钥）。请先切回原连接后重试；如旧网关已停用，也可用同一助手新建聊天，在新窗口让助手把内置哨兵迁过去。"
        SingleGatewayRecoveryFailure.OWNER_CHANGED ->
            "旧连接的助手归属与当前窗口不一致，未解除保护；请回原助手窗口核对，或用同一助手新建聊天并让助手把内置哨兵迁过去。"
        SingleGatewayRecoveryFailure.UNFINISHED_CHECKPOINT ->
            "此窗口还有未完成的本地回复断点，请先打开对应聊天窗口核对最近回复或错误提示并等待收尾，再回来点「恢复后续哨兵」；若仍无法恢复，也可用同一助手新建聊天并让助手把内置哨兵迁过去，勿清除应用数据。"
        SingleGatewayRecoveryFailure.LOCAL_RECOVERY_BLOCKED ->
            "此窗口的本地中断恢复尚未处理完成，请先打开对应聊天窗口核对最近回复或错误提示后再重试；若仍无法解除，也可用同一助手新建聊天并让助手把内置哨兵迁过去，勿清除应用数据。"
        SingleGatewayRecoveryFailure.LOCAL_BUSY ->
            "当前窗口仍有回复、保存或收尾在进行，请等待结束后再重试；本次没有中断它。"
        SingleGatewayRecoveryFailure.PENDING_TOOL ->
            "当前窗口有工具仍待审批或执行中，请先打开对应聊天窗口处理当前工具后再重试；本次没有批准或重做工具。"
        SingleGatewayRecoveryFailure.ACTIVE_VOICE_CALL ->
            "请先结束当前通话并等待通话整理完成，再点「恢复后续哨兵」；本次没有挂断或重做通话。"
        SingleGatewayRecoveryFailure.RECOVERY_GUARD_HELD ->
            "上次恢复操作尚未确认落盘，请检查本机存储后重试；勿清除应用数据。"
        SingleGatewayRecoveryFailure.AUTOMATIC_HOLD_OTHER ->
            automaticWakeHoldDetailNotice(automaticHoldReason)
        SingleGatewayRecoveryFailure.CAPTURED_OWNER_MISMATCH ->
            "本次运行中该窗口记录的旧连接会话对象或模型配置与当前状态不完全一致；请恢复原配置或重新打开窗口核对，也可用同一助手新建聊天并让助手把内置哨兵迁过去。"
        SingleGatewayRecoveryFailure.PROBE_BUSY ->
            "ST 网关$name 反馈当前仍有任务正在生成或收尾，请等待远端结束后再点「恢复后续哨兵」；本次不会强行停止远端请求。"
        SingleGatewayRecoveryFailure.PROBE_UNSUPPORTED ->
            "当前连接$name 不支持 ST 网关空闲核对（可能是普通直连、中转或旧版网关）。请先切回原 ST 网关并核对地址、密钥与版本兼容；如不再使用旧网关，也可用同一助手新建聊天并让助手把内置哨兵迁过去。"
        SingleGatewayRecoveryFailure.PROBE_UNCONFIRMED_OR_TIMEOUT ->
            "5 秒内未能从 ST 网关$name 确认空闲（网关可能离线、休眠、网络超时或鉴权异常）。请确认 ST 网关在线且网络、地址与密钥正常后重试；本次不会强行停止远端请求。如旧网关已停用，也可用同一助手新建聊天并让助手把内置哨兵迁过去。"
        SingleGatewayRecoveryFailure.STATE_CHANGED ->
            "核对期间会话、模型或连接状态发生变化，请等待当前操作稳定后再点「恢复后续哨兵」；本次不会强行停止远端请求。"
    }
}

internal fun resolveUnavailableModelOrScopeRecoveryNotice(
    scopeSummary: GatewayRecoveryScopeSummary,
    gatewayHoldStatus: QueuePauseStatus,
    transportFailureNotice: String?,
    queuePauseStatus: QueuePauseStatus = QueuePauseStatus.UNPAUSED,
    automaticHoldStatus: QueuePauseStatus = QueuePauseStatus.UNPAUSED,
    guardStatus: QueuePauseStatus = QueuePauseStatus.UNPAUSED,
    freshStatus: FreshHumanRecoveryStatus = FreshHumanRecoveryStatus.NONE,
): String = when {
    scopeSummary == GatewayRecoveryScopeSummary.UNAVAILABLE ||
        gatewayHoldStatus == QueuePauseStatus.UNAVAILABLE ||
        queuePauseStatus == QueuePauseStatus.UNAVAILABLE ||
        automaticHoldStatus == QueuePauseStatus.UNAVAILABLE ||
        guardStatus == QueuePauseStatus.UNAVAILABLE ||
        freshStatus == FreshHumanRecoveryStatus.UNAVAILABLE ->
        gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.STORAGE_UNAVAILABLE)
    scopeSummary == GatewayRecoveryScopeSummary.CONFLICT ->
        GATEWAY_SCOPE_CONFLICT_GUIDANCE
    transportFailureNotice != null -> transportFailureNotice
    else -> gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.ASSISTANT_OR_MODEL_MISSING)
}

internal fun futureAutomaticWakeSuccessNotice(
    transportRefreshed: Boolean,
    localRecovered: Boolean,
    humanQueueStillPaused: Boolean,
): String = if (humanQueueStillPaused) {
    val queueNote = "原会话的消息队列仍保持暂停保护，主动判断与可拒绝哨兵仍会受此限制，请回原会话核对队列后再继续。"
    when {
        localRecovered ->
            "旧自动唤醒保护已解除；旧积压事件已保留为不再补发，旧消息、工具和通话均未重做。" + queueNote
        transportRefreshed ->
            "旧连接已确认空闲并解除旧连接保护，未补发旧消息。" + queueNote
        else ->
            "旧连接与自动唤醒未处于此保护暂停；未补发旧消息。" + queueNote
    }
} else {
    when {
        localRecovered ->
            "已恢复今后的哨兵。旧积压事件已保留为不再补发；旧消息、工具和通话均未重做。"
        transportRefreshed ->
            "旧连接已确认空闲，已恢复今后的哨兵；未补发旧消息。"
        else ->
            "今后的哨兵没有被此保护暂停，无需恢复；未补发旧消息。"
    }
}

/**
 * Verifies that an explicit local hold captured in a UI dialog still matches the live hold reason.
 * When [acknowledgedLocalHoldReason] is non-null (human explicitly confirmed reason A), a live shift
 * to B, null, gateway_terminal_unconfirmed, or unknown_tool_result MUST fail closed and re-check.
 */
internal fun automaticHoldMatchesConfirmation(
    automaticReason: String?,
    acknowledgedLocalHoldReason: String?,
    allowGatewayUnconfirmed: Boolean,
): Boolean = if (acknowledgedLocalHoldReason != null) {
    isExplicitLocalAutomaticHoldReason(acknowledgedLocalHoldReason) &&
        automaticReason == acknowledgedLocalHoldReason
} else {
    automaticReason in if (allowGatewayUnconfirmed) {
        setOf(null, "gateway_terminal_unconfirmed", "unknown_tool_result", "legacy_unknown_tool_result")
    } else {
        setOf(null, "unknown_tool_result", "legacy_unknown_tool_result")
    }
}

/** Auto repair requires a recorded matching destination. Legacy scope or local hold acknowledgement needs a human click. */
internal fun mayRefreshAutomaticWakeTransport(
    scope: GatewayRecoveryScopeStatus, explicitHuman: Boolean, localReady: Boolean,
    freshStatus: FreshHumanRecoveryStatus, automaticReason: String?,
    acknowledgedLocalHoldReason: String? = null,
): Boolean {
    val allowedAutomaticReason = if (acknowledgedLocalHoldReason != null) {
        explicitHuman && automaticHoldMatchesConfirmation(
            automaticReason = automaticReason,
            acknowledgedLocalHoldReason = acknowledgedLocalHoldReason,
            allowGatewayUnconfirmed = true,
        )
    } else {
        automaticHoldMatchesConfirmation(
            automaticReason = automaticReason,
            acknowledgedLocalHoldReason = null,
            allowGatewayUnconfirmed = true,
        )
    }
    return localReady && (scope == GatewayRecoveryScopeStatus.MATCH ||
        explicitHuman && scope == GatewayRecoveryScopeStatus.LEGACY) &&
        freshStatus in setOf(FreshHumanRecoveryStatus.NONE, FreshHumanRecoveryStatus.ACTIVE, FreshHumanRecoveryStatus.DETACHED) &&
        allowedAutomaticReason
}

/** Strict read-only view of an [OrbisQueuePauseStore] entry; unconfirmed writes never look like ordinary pauses. */
internal sealed interface StrictPauseEvidence {
    data object Clear : StrictPauseEvidence
    data class Held(val reason: String) : StrictPauseEvidence
    data object UncertainOrUnavailable : StrictPauseEvidence
}

/** Reads [OrbisQueuePauseStore.pauseReason] strictly so uncertain failed writes and unreadable storage fail closed. */
internal fun OrbisQueuePauseStore.readStrictEvidence(conversationId: String): StrictPauseEvidence = try {
    when (val reason = pauseReason(conversationId)) {
        null -> StrictPauseEvidence.Clear
        else -> StrictPauseEvidence.Held(reason)
    }
} catch (_: Exception) {
    StrictPauseEvidence.UncertainOrUnavailable
}

/**
 * Strict read-only admission for a NEW refusable-sentinel judgment (agreement / screen_unlock).
 * Permits execution ONLY when durable storage, ownership, gateway scopes, queue pauses, automatic
 * holds, fresh-recovery state, checkpoints, pending tools, and live session writers are all proven
 * clear. Never mutates stores, never replays prior turns, never allowlists historical automatic
 * hold reasons (which can mask later receipt failures under first-write-wins storage), and never
 * treats [FreshHumanRecoveryStatus.DETACHED] alone as proof of idle.
 */
internal data class IndependentDecisionReadiness(
    val storageReady: Boolean = true,
    val queuePauseEvidence: StrictPauseEvidence = StrictPauseEvidence.Clear,
    val sessionMemoryQueuePaused: Boolean = false,
    val gatewayHoldEvidence: StrictPauseEvidence = StrictPauseEvidence.Clear,
    val gatewayScopeSummary: GatewayRecoveryScopeSummary = GatewayRecoveryScopeSummary.NONE,
    val gatewayRecoveryBlocked: Boolean = false,
    val automaticHoldEvidence: StrictPauseEvidence = StrictPauseEvidence.Clear,
    val recoveryGuardEvidence: StrictPauseEvidence = StrictPauseEvidence.Clear,
    val freshStatus: FreshHumanRecoveryStatus = FreshHumanRecoveryStatus.NONE,
    val hasUnsettledCheckpoint: Boolean = false,
    val hasUnsettledEndedGateway: Boolean = false,
    val resettingOrStoppingGateway: Boolean = false,
    val localRecoveryBlocked: Boolean = false,
    val continuationBusy: Boolean = false,
    val busy: Boolean = false,
    val saving: Boolean = false,
    val pendingOrUnexecutedTools: Boolean = false,
    val activeQueuedHumanInput: Boolean = false,
    val pendingLegacyAutomaticWake: Boolean = false,
) {
    fun allRestrictions(): List<String> = buildList {
        if (resettingOrStoppingGateway) add("decision_recovery_in_progress")
        if (!storageReady ||
            queuePauseEvidence == StrictPauseEvidence.UncertainOrUnavailable ||
            gatewayHoldEvidence == StrictPauseEvidence.UncertainOrUnavailable ||
            gatewayScopeSummary == GatewayRecoveryScopeSummary.UNAVAILABLE ||
            automaticHoldEvidence == StrictPauseEvidence.UncertainOrUnavailable ||
            recoveryGuardEvidence == StrictPauseEvidence.UncertainOrUnavailable ||
            freshStatus == FreshHumanRecoveryStatus.UNAVAILABLE
        ) add("decision_storage_uncertain_or_unavailable")
        if (freshStatus == FreshHumanRecoveryStatus.OWNER_CHANGED) add("decision_owner_changed")
        if (recoveryGuardEvidence is StrictPauseEvidence.Held) add("decision_recovery_commit_unconfirmed")
        if (hasUnsettledCheckpoint) add("decision_checkpoint_unsettled")
        if (localRecoveryBlocked) add("decision_local_recovery_blocked")
        if (gatewayScopeSummary == GatewayRecoveryScopeSummary.CONFLICT) add("decision_gateway_scope_conflict")
        if (hasUnsettledEndedGateway) add("decision_gateway_unsettled")
        if (gatewayScopeSummary == GatewayRecoveryScopeSummary.SINGLE ||
            gatewayHoldEvidence is StrictPauseEvidence.Held ||
            gatewayRecoveryBlocked
        ) add("decision_gateway_unconfirmed")
        if (automaticHoldEvidence is StrictPauseEvidence.Held) {
            add(
                when (automaticHoldEvidence.reason) {
                    "unknown_tool_result", "legacy_unknown_tool_result", "interrupted_tool_result_retained" ->
                        "decision_unknown_tool_hold"
                    "event_receipt_not_saved", "partial_snapshot_not_saved" ->
                        "decision_receipt_unconfirmed"
                    "gateway_terminal_unconfirmed" ->
                        "decision_gateway_unconfirmed"
                    else -> "decision_automatic_hold_unconfirmed"
                },
            )
        }
        if (queuePauseEvidence is StrictPauseEvidence.Held) {
            add(
                when (queuePauseEvidence.reason) {
                    "generation_or_human_pause" -> "decision_mixed_queue_pause_protected"
                    else -> "decision_queue_pause_protected"
                },
            )
        }
        if (sessionMemoryQueuePaused) add("decision_memory_queue_paused")
        if (freshStatus == FreshHumanRecoveryStatus.ACTIVE) add("decision_fresh_human_only")
        if (freshStatus == FreshHumanRecoveryStatus.DETACHED) add("decision_fresh_detached_not_idle_proof")
        if (continuationBusy) add("decision_continuation_busy")
        if (saving) add("decision_save_in_progress")
        if (busy) add("decision_reply_in_progress")
        if (pendingOrUnexecutedTools) add("decision_tool_pending")
        if (activeQueuedHumanInput) add("decision_human_input_first")
        if (pendingLegacyAutomaticWake) add("decision_legacy_wake_pending")
    }

    fun restriction(): String? = allRestrictions().firstOrNull()
}

internal data class DecisionSessionSnapshot(
    val memoryQueuePaused: Boolean = false,
    val gatewayRecoveryBlocked: Boolean = false,
    val localRecoveryBlocked: Boolean = false,
    val continuationBusy: Boolean = false,
    val busy: Boolean = false,
    val saving: Boolean = false,
    val pendingOrUnexecutedTools: Boolean = false,
    val activeQueuedHumanInput: Boolean = false,
    val pendingLegacyAutomaticWake: Boolean = false,
)

/**
 * Pure read-only admission over the real durable storage adapters for both cold (`readSessionState == null`)
 * and hot (`readSessionState != null`) paths. Re-reads mutable live state (session writers, checkpoint,
 * ended gateways, reset/stop flags, ownership) AFTER store reads so the caller's locked final check sees fresh state.
 */
internal fun evaluateIndependentDecisionRestrictions(
    conversationId: String,
    assistantId: String,
    storageReady: Boolean,
    queuePauseStore: OrbisQueuePauseStore,
    gatewayRecoveryHoldStore: OrbisQueuePauseStore,
    gatewayRecoveryScopeStore: GatewayRecoveryScopeStore,
    automaticWakeHoldStore: OrbisQueuePauseStore,
    futureAutomaticWakeRecoveryGuard: OrbisQueuePauseStore,
    freshHumanRecoveryStore: FreshHumanInputRecoveryStore,
    coldPendingOrUnexecutedTools: Boolean = false,
    coldBusy: Boolean = false,
    readSessionState: (() -> DecisionSessionSnapshot)? = null,
    readHasUnsettledCheckpoint: () -> Boolean,
    readHasUnsettledEndedGateway: () -> Boolean,
    readResettingOrStoppingGateway: () -> Boolean,
    readOwnerStillValid: () -> Boolean,
): List<String> {
    val queueEvidence = queuePauseStore.readStrictEvidence(conversationId)
    val gatewayHoldEvidence = gatewayRecoveryHoldStore.readStrictEvidence(conversationId)
    val scopeSummary = gatewayRecoveryScopeStore.summary(conversationId)
    val automaticEvidence = automaticWakeHoldStore.readStrictEvidence(conversationId)
    val guardEvidence = futureAutomaticWakeRecoveryGuard.readStrictEvidence(conversationId)
    val freshStatus = freshHumanRecoveryStore.status(conversationId, assistantId)

    val sessionState = readSessionState?.invoke()
    val resettingOrStopping = readResettingOrStoppingGateway()
    val hasCheckpoint = readHasUnsettledCheckpoint()
    val hasEndedGateway = readHasUnsettledEndedGateway()
    if (!readOwnerStillValid()) return listOf("decision_target_invalid")

    return IndependentDecisionReadiness(
        storageReady = storageReady,
        queuePauseEvidence = queueEvidence,
        sessionMemoryQueuePaused = sessionState?.memoryQueuePaused == true,
        gatewayHoldEvidence = gatewayHoldEvidence,
        gatewayScopeSummary = scopeSummary,
        gatewayRecoveryBlocked = sessionState?.gatewayRecoveryBlocked == true,
        automaticHoldEvidence = automaticEvidence,
        recoveryGuardEvidence = guardEvidence,
        freshStatus = freshStatus,
        hasUnsettledCheckpoint = hasCheckpoint,
        hasUnsettledEndedGateway = hasEndedGateway,
        resettingOrStoppingGateway = resettingOrStopping,
        localRecoveryBlocked = sessionState?.localRecoveryBlocked == true,
        continuationBusy = sessionState?.continuationBusy == true,
        busy = sessionState?.busy == true || coldBusy,
        saving = sessionState?.saving == true,
        pendingOrUnexecutedTools = sessionState?.pendingOrUnexecutedTools ?: coldPendingOrUnexecutedTools,
        activeQueuedHumanInput = sessionState?.activeQueuedHumanInput == true,
        pendingLegacyAutomaticWake = sessionState?.pendingLegacyAutomaticWake == true,
    ).allRestrictions()
}

internal fun evaluateIndependentDecisionStores(
    conversationId: String,
    assistantId: String,
    storageReady: Boolean,
    queuePauseStore: OrbisQueuePauseStore,
    gatewayRecoveryHoldStore: OrbisQueuePauseStore,
    gatewayRecoveryScopeStore: GatewayRecoveryScopeStore,
    automaticWakeHoldStore: OrbisQueuePauseStore,
    futureAutomaticWakeRecoveryGuard: OrbisQueuePauseStore,
    freshHumanRecoveryStore: FreshHumanInputRecoveryStore,
    coldPendingOrUnexecutedTools: Boolean = false,
    coldBusy: Boolean = false,
    readSessionState: (() -> DecisionSessionSnapshot)? = null,
    readHasUnsettledCheckpoint: () -> Boolean,
    readHasUnsettledEndedGateway: () -> Boolean,
    readResettingOrStoppingGateway: () -> Boolean,
    readOwnerStillValid: () -> Boolean,
): String? = evaluateIndependentDecisionRestrictions(
    conversationId = conversationId,
    assistantId = assistantId,
    storageReady = storageReady,
    queuePauseStore = queuePauseStore,
    gatewayRecoveryHoldStore = gatewayRecoveryHoldStore,
    gatewayRecoveryScopeStore = gatewayRecoveryScopeStore,
    automaticWakeHoldStore = automaticWakeHoldStore,
    futureAutomaticWakeRecoveryGuard = futureAutomaticWakeRecoveryGuard,
    freshHumanRecoveryStore = freshHumanRecoveryStore,
    coldPendingOrUnexecutedTools = coldPendingOrUnexecutedTools,
    coldBusy = coldBusy,
    readSessionState = readSessionState,
    readHasUnsettledCheckpoint = readHasUnsettledCheckpoint,
    readHasUnsettledEndedGateway = readHasUnsettledEndedGateway,
    readResettingOrStoppingGateway = readResettingOrStoppingGateway,
    readOwnerStillValid = readOwnerStillValid,
).firstOrNull()

/**
 * Cancellable edit-lock + transaction-queue + in-transaction pre-commit verification for sentinel
 * silent-PAT writes.
 *
 * 1. Waits for [editMutex] in the caller's cancellable coroutine context (NEVER under
 *    [NonCancellable]), so timeout or cancellation aborts immediately while another writer holds
 *    the lock.
 * 2. Inside the lock (and on the cold path), checks cancellation, caller/rule/event/master state
 *    ([verifyCallerActive]), and strict admission ([checkAdmission]).
 * 3. Runs [commitInTransaction] in the STILL-CANCELLABLE coroutine context so waiting on Room's
 *    SQLite transaction queue remains cancellable; passes [verifyBeforeWrite] so the repository
 *    re-verifies caller/master/rule/event/admission AFTER acquiring the SQLite transaction and
 *    BEFORE persisting any write.
 *    Lock ordering is strictly acyclic: `editMutex -> Room withTransaction -> leaf stores`.
 * 4. Only AFTER [commitInTransaction] commits (returns `null`) does [onCommitted] run under
 *    [NonCancellable] so the RAM mirror stays consistent with the committed DB row.
 */
internal suspend fun commitSentinelPatWithLock(
    editMutex: Mutex?,
    verifyCallerActive: () -> String?,
    checkAdmission: () -> String?,
    commitInTransaction: suspend (verifyBeforeWrite: () -> String?) -> String?,
    onCommitted: () -> Unit = {},
): String? {
    val verifyBeforeWrite: () -> String? = {
        verifyCallerActive() ?: checkAdmission()
    }
    suspend fun verifyAndCommit(): String? {
        currentCoroutineContext().ensureActive()
        verifyBeforeWrite()?.let { return it }
        currentCoroutineContext().ensureActive()
        val refusal = commitInTransaction(verifyBeforeWrite)
        if (refusal == null) {
            withContext(NonCancellable) {
                onCommitted()
            }
        }
        return refusal
    }
    return if (editMutex != null) {
        currentCoroutineContext().ensureActive()
        editMutex.withLock { verifyAndCommit() }
    } else {
        verifyAndCommit()
    }
}

/**
 * Shared transactional PAT commit + historical-reasoning-only reconciliation helper used by
 * [ChatService.appendSentinelSilentPat].
 *
 * Guarantees:
 * - Never relaxes real protections, owner/consultation checks, or non-reasoning edit rejections.
 * - Reconciles ONLY when no receipt has been committed yet, a historical reasoning optimization
 *   actually committed since [reasoningCommitBaseline] (or is currently running), caller +
 *   non-reasoning protections remain valid, and [sentinelReasoningInvariantDigest] matches.
 * - Keeps lock order `editMutex -> Room transaction` and final transaction verification intact.
 */
internal suspend fun reconcileAndCommitSentinelPat(
    expected: me.rerere.rikkahub.data.model.Conversation,
    assistantId: kotlin.uuid.Uuid,
    reasoningCommitBaseline: Long?,
    editMutex: Mutex?,
    verifyCallerActive: () -> String?,
    checkSessionLiveness: () -> String?,
    isReasoningOptimizationRunning: () -> Boolean,
    readReasoningCommitSequence: () -> Long,
    checkNonReasoningRestriction: (me.rerere.rikkahub.data.model.Conversation?) -> String?,
    readLiveConversation: () -> me.rerere.rikkahub.data.model.Conversation?,
    readPersistedConversation: suspend () -> me.rerere.rikkahub.data.model.Conversation?,
    commitOnce: suspend (
        targetExpected: me.rerere.rikkahub.data.model.Conversation,
        verifyBeforeWrite: () -> String?,
    ) -> me.rerere.rikkahub.data.repository.SentinelSilentPatCommitResult,
    onCommitted: (committedAgainst: me.rerere.rikkahub.data.model.Conversation) -> Unit = {},
): String? {
    var targetExpected = expected
    var shouldMirrorCommitted = false
    val expectedDigest by lazy {
        me.rerere.rikkahub.data.orbis.sentinel.sentinelReasoningInvariantDigest(expected)
    }
    fun matchesOwnerAndInvariant(candidate: me.rerere.rikkahub.data.model.Conversation?): Boolean =
        candidate != null &&
            candidate.id == expected.id &&
            candidate.assistantId == assistantId &&
            !candidate.isConsultation &&
            candidate.consultation == expected.consultation &&
            me.rerere.rikkahub.data.orbis.sentinel.sentinelReasoningInvariantDigest(candidate) == expectedDigest

    return commitSentinelPatWithLock(
        editMutex = editMutex,
        verifyCallerActive = verifyCallerActive,
        checkAdmission = {
            checkSessionLiveness()?.let { return@commitSentinelPatWithLock it }
            val nonReasoning = checkNonReasoningRestriction(targetExpected)
            when {
                nonReasoning == null ->
                    if (isReasoningOptimizationRunning()) "decision_reasoning_optimization_busy" else null
                nonReasoning == "decision_target_invalid" || nonReasoning == "decision_owner_changed" -> {
                    val optRunning = isReasoningOptimizationRunning()
                    val optCommitted = reasoningCommitBaseline != null &&
                        readReasoningCommitSequence() != reasoningCommitBaseline
                    if (!(optRunning || optCommitted)) {
                        nonReasoning
                    } else {
                        val liveRestriction = checkNonReasoningRestriction(null)
                        if (liveRestriction != null) {
                            liveRestriction
                        } else {
                            val liveConv = readLiveConversation()
                            if (!matchesOwnerAndInvariant(liveConv)) {
                                nonReasoning
                            } else if (optRunning) {
                                "decision_reasoning_optimization_busy"
                            } else {
                                val refreshed = checkNotNull(liveConv)
                                val refreshedRestriction = checkNonReasoningRestriction(refreshed)
                                if (refreshedRestriction != null) {
                                    refreshedRestriction
                                } else {
                                    targetExpected = refreshed
                                    null
                                }
                            }
                        }
                    }
                }
                else -> nonReasoning
            }
        },
        commitInTransaction = { verifyBeforeWrite ->
            when (val first = commitOnce(targetExpected, verifyBeforeWrite)) {
                is me.rerere.rikkahub.data.repository.SentinelSilentPatCommitResult.Committed -> {
                    shouldMirrorCommitted = true
                    null
                }
                is me.rerere.rikkahub.data.repository.SentinelSilentPatCommitResult.AlreadyPresent -> null
                is me.rerere.rikkahub.data.repository.SentinelSilentPatCommitResult.Refused -> {
                    if (first.code != "pat_target_concurrent_edit") {
                        first.code
                    } else if (isReasoningOptimizationRunning()) {
                        "decision_reasoning_optimization_busy"
                    } else if (reasoningCommitBaseline == null ||
                        readReasoningCommitSequence() == reasoningCommitBaseline
                    ) {
                        first.code
                    } else {
                        val callerErr = verifyCallerActive() ?: checkSessionLiveness()
                        if (callerErr != null) {
                            callerErr
                        } else {
                            val seqBeforeRefresh = readReasoningCommitSequence()
                            val fresh = readPersistedConversation()
                            when {
                                fresh == null -> "pat_target_deleted"
                                fresh.id != expected.id || fresh.assistantId != assistantId ||
                                    fresh.isConsultation || fresh.consultation != expected.consultation ->
                                    "pat_target_owner_changed"
                                me.rerere.rikkahub.data.orbis.sentinel.sentinelReasoningInvariantDigest(fresh) != expectedDigest ->
                                    "pat_target_concurrent_edit"
                                isReasoningOptimizationRunning() ->
                                    "decision_reasoning_optimization_busy"
                                else -> {
                                    val refreshedRestriction = checkNonReasoningRestriction(fresh)
                                    if (refreshedRestriction != null) {
                                        refreshedRestriction
                                    } else {
                                        targetExpected = fresh
                                        when (val retry = commitOnce(targetExpected, verifyBeforeWrite)) {
                                            is me.rerere.rikkahub.data.repository.SentinelSilentPatCommitResult.Committed -> {
                                                shouldMirrorCommitted = true
                                                null
                                            }
                                            is me.rerere.rikkahub.data.repository.SentinelSilentPatCommitResult.AlreadyPresent -> null
                                            is me.rerere.rikkahub.data.repository.SentinelSilentPatCommitResult.Refused -> {
                                                if (retry.code == "pat_target_concurrent_edit") {
                                                    when {
                                                        isReasoningOptimizationRunning() -> "decision_reasoning_optimization_busy"
                                                        readReasoningCommitSequence() != seqBeforeRefresh ->
                                                            "decision_reasoning_optimization_reconcile_retry"
                                                        else -> retry.code
                                                    }
                                                } else retry.code
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        onCommitted = {
            if (shouldMirrorCommitted) onCommitted(targetExpected)
        },
    )
}

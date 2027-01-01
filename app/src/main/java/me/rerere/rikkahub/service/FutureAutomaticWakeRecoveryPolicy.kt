package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.orbis.FreshHumanRecoveryStatus
import me.rerere.rikkahub.data.orbis.GatewayRecoveryScopeSummary
import me.rerere.rikkahub.data.orbis.QueuePauseStatus

/** One conversation's live and durable evidence. Selection for review never authorizes release. */
internal class FutureWakeGatewayProtection(
    hold: QueuePauseStatus,
    scope: GatewayRecoveryScopeSummary,
    sessionBlocked: Boolean,
    hasUnsettledEndedGateway: Boolean,
) {
    val needsReview = hold != QueuePauseStatus.UNPAUSED || scope != GatewayRecoveryScopeSummary.NONE ||
        sessionBlocked || hasUnsettledEndedGateway
    val needsIdleCheck = needsReview && hold != QueuePauseStatus.UNAVAILABLE &&
        scope != GatewayRecoveryScopeSummary.UNAVAILABLE && scope != GatewayRecoveryScopeSummary.CONFLICT
    val reasonLabel = when {
        !needsReview -> null
        hold == QueuePauseStatus.UNAVAILABLE || scope == GatewayRecoveryScopeSummary.UNAVAILABLE ->
            "连接保护记录暂时不可读"
        scope == GatewayRecoveryScopeSummary.CONFLICT -> "存在多条旧连接记录，需逐条核对"
        hasUnsettledEndedGateway -> "此窗口的网关请求尚未确认结束"
        else -> "旧 ST 网关连接尚未确认结束"
    }
}

/** Explicit human acknowledgement, not remote-idle evidence or permission to retry old work. */
internal fun mayRecoverFutureAutomaticWakes(
    freshStatus: FreshHumanRecoveryStatus,
    automaticHoldReason: String?,
    localReady: Boolean,
    transportClear: Boolean,
    activeCall: Boolean,
    acknowledgedLocalHoldReason: String? = null,
): Boolean {
    val automaticAllowed = automaticHoldMatchesConfirmation(
        automaticReason = automaticHoldReason,
        acknowledgedLocalHoldReason = acknowledgedLocalHoldReason,
        allowGatewayUnconfirmed = false,
    )
    return localReady && transportClear && !activeCall &&
        freshStatus in setOf(FreshHumanRecoveryStatus.NONE, FreshHumanRecoveryStatus.DETACHED) &&
        automaticAllowed
}

/**
 * Call under the local admission barrier and history/inbox locks. The independent durable guard
 * remains closed across every partial commit and process restart. No dispatch, model, remote
 * stop, tool execution or human queue resume belongs in this transaction.
 */
internal fun commitFutureAutomaticWakeRecovery(
    stillOwner: () -> Boolean,
    establishGuard: () -> Unit,
    preservePreviousInputs: () -> Unit,
    suppressPreviousEvents: () -> Unit,
    verifyPreviousEvents: () -> Boolean,
    clearFreshRestriction: () -> Unit,
    acknowledgeAutomaticHold: () -> Unit,
    releaseGuard: () -> Unit,
): Boolean {
    if (!stillOwner()) return false
    establishGuard()
    preservePreviousInputs()
    suppressPreviousEvents()
    check(verifyPreviousEvents()) { "future_wake_suppression_not_durable" }
    if (!stillOwner()) return false
    clearFreshRestriction()
    acknowledgeAutomaticHold()
    releaseGuard()
    return true
}

package me.rerere.rikkahub.service

import me.rerere.ai.util.OrbisGatewayThreadState
import me.rerere.rikkahub.data.orbis.*
import org.junit.Assert.*
import org.junit.Test

class AutomaticWakeAdmissionTest {
    @Test fun humanPauseIsNotAnAutomaticHold() {
        assertNull(AutomaticWakeReadiness(queueStatus = QueuePauseStatus.PAUSED).restriction())
    }

    @Test fun everyPersistentGateHasAnActionableReason() {
        val cases = mapOf(
            AutomaticWakeReadiness(resetting = true) to "wake_recovery_in_progress",
            AutomaticWakeReadiness(localRecoveryBlocked = true) to "wake_local_recovery_unconfirmed",
            AutomaticWakeReadiness(gatewayRecoveryBlocked = true) to "wake_gateway_unconfirmed",
            AutomaticWakeReadiness(freshStatus = FreshHumanRecoveryStatus.DETACHED) to "wake_fresh_input_only",
            AutomaticWakeReadiness(freshStatus = FreshHumanRecoveryStatus.ACTIVE) to "wake_fresh_input_only",
            AutomaticWakeReadiness(freshStatus = FreshHumanRecoveryStatus.OWNER_CHANGED) to "wake_owner_changed",
            AutomaticWakeReadiness(freshStatus = FreshHumanRecoveryStatus.UNAVAILABLE) to "wake_storage_unavailable",
            AutomaticWakeReadiness(pauseStorageReady = false) to "wake_storage_unavailable",
            AutomaticWakeReadiness(queueStatus = QueuePauseStatus.UNAVAILABLE) to "wake_storage_unavailable",
            AutomaticWakeReadiness(recoveryGuard = QueuePauseStatus.PAUSED) to "wake_recovery_commit_unconfirmed",
            AutomaticWakeReadiness(automaticHold = QueuePauseStatus.UNAVAILABLE) to "wake_storage_unavailable",
            AutomaticWakeReadiness(automaticHold = QueuePauseStatus.PAUSED, automaticHoldReason = "unknown_tool_result") to "wake_unknown_tool_result",
            AutomaticWakeReadiness(automaticHold = QueuePauseStatus.PAUSED, automaticHoldReason = "event_receipt_not_saved") to "wake_receipt_unconfirmed",
        )
        cases.forEach { (input, expected) -> assertEquals(expected, input.restriction()) }
    }

    @Test fun transientBusyStatesAreNotSilentWaiting() {
        assertEquals("wake_reply_in_progress", automaticWakeAdmissionReason(null, true, false, false, false))
        assertEquals("wake_save_in_progress", automaticWakeAdmissionReason(null, false, true, false, false))
        assertEquals("wake_tool_pending", automaticWakeAdmissionReason(null, false, false, true, false))
        assertEquals("wake_human_input_first", automaticWakeAdmissionReason(null, false, false, false, true))
        assertNull(automaticWakeAdmissionReason(null, false, false, false, false))
    }

    @Test fun aSkippedEventCannotBecomePredecessorOfFreshOne() {
        val skipped = mutableListOf<String>()
        var calls = 0
        assertNull(dispatchAutomaticWakeOnce("wake_reply_in_progress", skipped::add) { ++calls })
        assertEquals(listOf("wake_reply_in_progress"), skipped)
        assertEquals(0, calls)
        assertEquals(1, dispatchAutomaticWakeOnce(null, skipped::add) { ++calls })
        assertEquals(1, calls)
        assertEquals(1, skipped.size)
    }

    @Test fun noDispatchIfSavingSkippedReceiptFails() {
        var dispatched = false
        assertTrue(runCatching {
            dispatchAutomaticWakeOnce("wake_storage_unavailable", { error("synthetic disk failure") }) { dispatched = true }
        }.isFailure)
        assertFalse(dispatched)
    }

    @Test fun dispatchExceptionDoesNotRetry() {
        var attempts = 0
        assertTrue(runCatching {
            dispatchAutomaticWakeOnce(null, { error("not expected") }) { attempts++; error("synthetic provider failure") }
        }.isFailure)
        assertEquals(1, attempts)
    }

    @Test fun skipIsDurableDeduplicatedAndTerminalButNextEventRemainsIndependent() {
        var disk: String? = null
        fun open() = OrbisEventInbox({ disk }, { disk = it })
        val binding = OrbisEventBinding("11111111-1111-4111-8111-111111111111", "22222222-2222-4222-8222-222222222222")
        val input = OrbisIncomingEvent("synthetic-1", "self_reminder", "synthetic original")
        val inbox = open().apply { bind(setOf(input.source), binding) }
        val first = inbox.accept(input, binding, 100).first
        dispatchAutomaticWakeOnce("wake_reply_in_progress", { inbox.mark(first.id, "skipped", it) }) { error("no dispatch") }
        val restarted = open()
        restarted.mark(first.id, "queued") // late old callback cannot revive it
        restarted.mark(first.id, "replied") // nor falsely claim a reply
        val replay = restarted.accept(input, binding, 200)
        assertTrue(replay.second)
        assertEquals("skipped", replay.first.state)
        assertEquals("synthetic original", replay.first.text)
        assertEquals("wake_reply_in_progress", replay.first.error)
        val fresh = restarted.accept(input.copy(event_id = "synthetic-2"), binding, 300)
        assertFalse(fresh.second)
        assertEquals("accepted", fresh.first.state)
    }

    @Test fun autoTransportRepairNeverAssumesAbsentOrOtherScopeIsSameDestination() {
        GatewayRecoveryScopeStatus.entries.forEach { scope ->
            assertEquals(scope == GatewayRecoveryScopeStatus.MATCH,
                mayRefreshAutomaticWakeTransport(scope, false, true, FreshHumanRecoveryStatus.DETACHED, null))
        }
        assertTrue(mayRefreshAutomaticWakeTransport(GatewayRecoveryScopeStatus.LEGACY, true, true, FreshHumanRecoveryStatus.ACTIVE, null))
        assertFalse(mayRefreshAutomaticWakeTransport(GatewayRecoveryScopeStatus.MATCH, true, false, FreshHumanRecoveryStatus.NONE, null))
        assertFalse(mayRefreshAutomaticWakeTransport(GatewayRecoveryScopeStatus.MATCH, true, true, FreshHumanRecoveryStatus.OWNER_CHANGED, null))
        assertFalse(mayRefreshAutomaticWakeTransport(GatewayRecoveryScopeStatus.MATCH, true, true, FreshHumanRecoveryStatus.UNAVAILABLE, null))
        assertFalse(mayRefreshAutomaticWakeTransport(GatewayRecoveryScopeStatus.MATCH, true, true, FreshHumanRecoveryStatus.NONE, "partial_snapshot_not_saved"))
    }

    @Test fun singleGatewayProbeFailureClassifiesEveryNonIdleState() {
        assertEquals(SingleGatewayRecoveryFailure.PROBE_BUSY, classifySingleGatewayProbeFailure(OrbisGatewayThreadState.BUSY))
        assertEquals(SingleGatewayRecoveryFailure.PROBE_BUSY, classifySingleGatewayProbeFailure(OrbisGatewayThreadState.OWNED_BUSY))
        assertEquals(SingleGatewayRecoveryFailure.PROBE_UNSUPPORTED, classifySingleGatewayProbeFailure(OrbisGatewayThreadState.UNSUPPORTED))
        assertEquals(SingleGatewayRecoveryFailure.PROBE_UNCONFIRMED_OR_TIMEOUT, classifySingleGatewayProbeFailure(OrbisGatewayThreadState.UNCONFIRMED))
        assertEquals(SingleGatewayRecoveryFailure.PROBE_UNCONFIRMED_OR_TIMEOUT, classifySingleGatewayProbeFailure(null))
        assertEquals(SingleGatewayRecoveryFailure.STATE_CHANGED, classifySingleGatewayProbeFailure(OrbisGatewayThreadState.IDLE))
        // If session/settings/owner changed during probe, non-IDLE/exception results must report STATE_CHANGED, never stale route errors.
        listOf(
            OrbisGatewayThreadState.BUSY,
            OrbisGatewayThreadState.OWNED_BUSY,
            OrbisGatewayThreadState.UNSUPPORTED,
            OrbisGatewayThreadState.UNCONFIRMED,
            null,
        ).forEach { state ->
            assertEquals(SingleGatewayRecoveryFailure.STATE_CHANGED, resolveSingleGatewayProbeFailure(state, stillOwner = false))
            assertEquals(classifySingleGatewayProbeFailure(state), resolveSingleGatewayProbeFailure(state, stillOwner = true))
        }
    }

    @Test fun singleGatewayPreProbeFailurePinpointsActualCauseInPriorityOrder() {
        fun classify(
            scopeStatus: GatewayRecoveryScopeStatus = GatewayRecoveryScopeStatus.MATCH,
            scopeSummary: GatewayRecoveryScopeSummary = GatewayRecoveryScopeSummary.SINGLE,
            gatewayHoldStatus: QueuePauseStatus = QueuePauseStatus.PAUSED,
            queuePauseStatus: QueuePauseStatus = QueuePauseStatus.UNPAUSED,
            guardStatus: QueuePauseStatus = QueuePauseStatus.UNPAUSED,
            freshStatus: FreshHumanRecoveryStatus = FreshHumanRecoveryStatus.NONE,
            automaticHoldReason: String? = null,
            generationRecoveryBlocked: Boolean = false,
            hasActiveLocalWork: Boolean = false,
            hasPendingTools: Boolean = false,
            hasActiveCall: Boolean = false,
            capturedOwnersMatch: Boolean = true,
        ) = classifySingleGatewayPreProbeFailure(
            scopeStatus = scopeStatus,
            scopeSummary = scopeSummary,
            gatewayHoldStatus = gatewayHoldStatus,
            queuePauseStatus = queuePauseStatus,
            guardStatus = guardStatus,
            freshStatus = freshStatus,
            automaticHoldReason = automaticHoldReason,
            generationRecoveryBlocked = generationRecoveryBlocked,
            hasActiveLocalWork = hasActiveLocalWork,
            hasPendingTools = hasPendingTools,
            hasActiveCall = hasActiveCall,
            capturedOwnersMatch = capturedOwnersMatch,
        )

        assertEquals(SingleGatewayRecoveryFailure.STORAGE_UNAVAILABLE, classify(gatewayHoldStatus = QueuePauseStatus.UNAVAILABLE))
        assertEquals(SingleGatewayRecoveryFailure.STORAGE_UNAVAILABLE, classify(queuePauseStatus = QueuePauseStatus.UNAVAILABLE))
        assertEquals(SingleGatewayRecoveryFailure.STORAGE_UNAVAILABLE, classify(scopeStatus = GatewayRecoveryScopeStatus.UNAVAILABLE))
        assertEquals(SingleGatewayRecoveryFailure.STORAGE_UNAVAILABLE, classify(scopeSummary = GatewayRecoveryScopeSummary.UNAVAILABLE))
        assertEquals(SingleGatewayRecoveryFailure.STORAGE_UNAVAILABLE, classify(freshStatus = FreshHumanRecoveryStatus.UNAVAILABLE))
        assertEquals(SingleGatewayRecoveryFailure.CONFLICT, classify(scopeSummary = GatewayRecoveryScopeSummary.CONFLICT))
        assertEquals(SingleGatewayRecoveryFailure.RECOVERY_GUARD_HELD, classify(guardStatus = QueuePauseStatus.PAUSED))
        assertEquals(SingleGatewayRecoveryFailure.LOCAL_RECOVERY_BLOCKED, classify(generationRecoveryBlocked = true))
        assertEquals(SingleGatewayRecoveryFailure.LOCAL_BUSY, classify(hasActiveLocalWork = true))
        assertEquals(SingleGatewayRecoveryFailure.PENDING_TOOL, classify(hasPendingTools = true))
        assertEquals(SingleGatewayRecoveryFailure.ACTIVE_VOICE_CALL, classify(hasActiveCall = true))
        assertEquals(SingleGatewayRecoveryFailure.OWNER_CHANGED, classify(freshStatus = FreshHumanRecoveryStatus.OWNER_CHANGED))
        // Known assistant owner change takes precedence over secondary scope/captured-owner mismatch.
        assertEquals(
            SingleGatewayRecoveryFailure.OWNER_CHANGED,
            classify(
                scopeStatus = GatewayRecoveryScopeStatus.MISMATCH,
                freshStatus = FreshHumanRecoveryStatus.OWNER_CHANGED,
                capturedOwnersMatch = false,
            ),
        )
        assertEquals(SingleGatewayRecoveryFailure.CAPTURED_OWNER_MISMATCH, classify(capturedOwnersMatch = false))
        assertEquals(SingleGatewayRecoveryFailure.SCOPE_MISMATCH, classify(scopeStatus = GatewayRecoveryScopeStatus.MISMATCH))
        assertEquals(SingleGatewayRecoveryFailure.AUTOMATIC_HOLD_OTHER, classify(automaticHoldReason = "partial_snapshot_not_saved"))
        assertEquals(SingleGatewayRecoveryFailure.STATE_CHANGED, classify())
    }

    @Test fun everySingleGatewayRecoveryFailureProvidesActionableCauseWithoutForcingStopOrClearingData() {
        val label = "ST 网关 · 主模型\n\u0000"
        val probeTimeout = gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.PROBE_UNCONFIRMED_OR_TIMEOUT, label)
        assertTrue(probeTimeout.contains("5 秒"))
        assertTrue(probeTimeout.contains("「ST 网关 · 主模型」"))
        assertFalse(probeTimeout.contains("\n"))
        assertTrue(probeTimeout.contains("不会强行停止"))
        assertTrue(probeTimeout.contains("同一助手新建聊天"))

        val probeBusy = gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.PROBE_BUSY, label)
        assertTrue(probeBusy.contains("正在生成或收尾"))
        assertTrue(probeBusy.contains("不会强行停止"))

        val probeUnsupported = gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.PROBE_UNSUPPORTED, label)
        assertTrue(probeUnsupported.contains("不支持 ST 网关空闲核对"))
        assertTrue(probeUnsupported.contains("同一助手新建聊天"))

        val scopeMismatch = gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.SCOPE_MISMATCH, label)
        assertTrue(scopeMismatch.contains("不一致"))
        assertTrue(scopeMismatch.contains("切回原连接"))
        assertTrue(scopeMismatch.contains("同一助手新建聊天"))

        val routeUnavailable = gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.ROUTE_UNAVAILABLE, label)
        assertTrue(routeUnavailable.contains("无法用于 ST 网关空闲核对"))
        assertTrue(routeUnavailable.contains("同一助手新建聊天"))

        val customOptions = gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.CUSTOM_OPTIONS_UNSAFE, label)
        assertTrue(customOptions.contains("白名单"))
        assertFalse(customOptions.contains("路由或身份覆写"))
        assertTrue(customOptions.contains("同一助手新建聊天"))

        val capturedMismatch = gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.CAPTURED_OWNER_MISMATCH, label)
        assertTrue(capturedMismatch.contains("不完全一致"))
        assertFalse(capturedMismatch.contains("曾切换模型或服务商"))
        assertFalse(capturedMismatch.contains("尚未结算"))
        assertTrue(capturedMismatch.contains("同一助手新建聊天"))

        val checkpoint = gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.UNFINISHED_CHECKPOINT, label)
        assertTrue(checkpoint.contains("回复断点"))
        assertTrue(checkpoint.contains("最近回复或错误提示"))
        assertFalse(checkpoint.contains("顶部恢复提示"))
        assertTrue(checkpoint.contains("同一助手新建聊天"))
        assertTrue(checkpoint.contains("勿清除应用数据"))

        val localBlocked = gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.LOCAL_RECOVERY_BLOCKED, label)
        assertTrue(localBlocked.contains("本地中断恢复"))
        assertTrue(localBlocked.contains("最近回复或错误提示"))
        assertFalse(localBlocked.contains("顶部恢复提示"))
        assertTrue(localBlocked.contains("同一助手新建聊天"))

        val conflict = gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.CONFLICT, label)
        assertEquals(GATEWAY_SCOPE_CONFLICT_GUIDANCE, conflict)

        SingleGatewayRecoveryFailure.entries.forEach { failure ->
            val notice = gatewaySingleLaneRecoveryNotice(failure, label)
            assertTrue("$failure notice must be non-blank", notice.isNotBlank())
            assertFalse("$failure notice must strip control chars", notice.any { it.isISOControl() })
        }
    }

    @Test fun futureAutomaticWakeSuccessNoticeDistinguishesTransportRefreshAndPreservedHumanQueuePause() {
        val refreshedPaused = futureAutomaticWakeSuccessNotice(
            transportRefreshed = true,
            localRecovered = false,
            humanQueueStillPaused = true,
        )
        assertTrue(refreshedPaused.contains("旧连接已确认空闲"))
        assertFalse(refreshedPaused.contains("已恢复今后的哨兵"))
        assertTrue(refreshedPaused.contains("消息队列仍保持暂停保护"))
        assertTrue(refreshedPaused.contains("主动判断与可拒绝哨兵仍会受此限制"))

        val localPaused = futureAutomaticWakeSuccessNotice(
            transportRefreshed = false,
            localRecovered = true,
            humanQueueStillPaused = true,
        )
        assertTrue(localPaused.contains("旧自动唤醒保护已解除"))
        assertFalse(localPaused.contains("已恢复今后的哨兵"))
        assertTrue(localPaused.contains("主动判断与可拒绝哨兵仍会受此限制"))

        val noopPaused = futureAutomaticWakeSuccessNotice(
            transportRefreshed = false,
            localRecovered = false,
            humanQueueStillPaused = true,
        )
        assertFalse(noopPaused.contains("已恢复今后的哨兵"))
        assertTrue(noopPaused.contains("消息队列仍保持暂停保护"))

        val refreshedClear = futureAutomaticWakeSuccessNotice(
            transportRefreshed = true,
            localRecovered = false,
            humanQueueStillPaused = false,
        )
        assertTrue(refreshedClear.contains("旧连接已确认空闲，已恢复今后的哨兵"))
        assertFalse(refreshedClear.contains("消息队列仍保持暂停保护"))

        val noopClear = futureAutomaticWakeSuccessNotice(
            transportRefreshed = false,
            localRecovered = false,
            humanQueueStillPaused = false,
        )
        assertTrue(noopClear.contains("无需恢复"))
        assertFalse(noopClear.contains("消息队列仍保持暂停保护"))
    }

    @Test fun unavailableModelOrCorruptHoldStoreReturnsSpecificCauseInsteadOfGenericOrSaveFailure() {
        val missingModel = gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.ASSISTANT_OR_MODEL_MISSING)
        val storageUnavailable = gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.STORAGE_UNAVAILABLE)
        assertEquals(
            missingModel,
            resolveUnavailableModelOrScopeRecoveryNotice(
                scopeSummary = GatewayRecoveryScopeSummary.SINGLE,
                gatewayHoldStatus = QueuePauseStatus.PAUSED,
                transportFailureNotice = missingModel,
            ),
        )
        assertEquals(
            missingModel,
            resolveUnavailableModelOrScopeRecoveryNotice(
                scopeSummary = GatewayRecoveryScopeSummary.NONE,
                gatewayHoldStatus = QueuePauseStatus.UNPAUSED,
                transportFailureNotice = null,
            ),
        )
        assertEquals(
            storageUnavailable,
            resolveUnavailableModelOrScopeRecoveryNotice(
                scopeSummary = GatewayRecoveryScopeSummary.UNAVAILABLE,
                gatewayHoldStatus = QueuePauseStatus.PAUSED,
                transportFailureNotice = missingModel,
            ),
        )
        // Independent damaged guard/automatic/queue/fresh store beats missing-model notice.
        assertEquals(
            storageUnavailable,
            resolveUnavailableModelOrScopeRecoveryNotice(
                scopeSummary = GatewayRecoveryScopeSummary.NONE,
                gatewayHoldStatus = QueuePauseStatus.UNPAUSED,
                transportFailureNotice = null,
                guardStatus = QueuePauseStatus.UNAVAILABLE,
            ),
        )
        assertEquals(
            storageUnavailable,
            resolveUnavailableModelOrScopeRecoveryNotice(
                scopeSummary = GatewayRecoveryScopeSummary.NONE,
                gatewayHoldStatus = QueuePauseStatus.UNPAUSED,
                transportFailureNotice = null,
                automaticHoldStatus = QueuePauseStatus.UNAVAILABLE,
            ),
        )
        assertEquals(
            storageUnavailable,
            resolveUnavailableModelOrScopeRecoveryNotice(
                scopeSummary = GatewayRecoveryScopeSummary.NONE,
                gatewayHoldStatus = QueuePauseStatus.UNPAUSED,
                transportFailureNotice = null,
                freshStatus = FreshHumanRecoveryStatus.UNAVAILABLE,
            ),
        )
        assertEquals(
            GATEWAY_SCOPE_CONFLICT_GUIDANCE,
            resolveUnavailableModelOrScopeRecoveryNotice(
                scopeSummary = GatewayRecoveryScopeSummary.CONFLICT,
                gatewayHoldStatus = QueuePauseStatus.PAUSED,
                transportFailureNotice = missingModel,
            ),
        )
        val damagedStore = OrbisQueuePauseStore({ "{" }, { error("read-only check") })
        assertEquals(StrictPauseEvidence.UncertainOrUnavailable, damagedStore.readStrictEvidence("00000000-0000-4000-8000-000000000001"))
    }

    @Test fun explicitLocalHoldReviewUnblocksGatewayRefreshOnlyForExactHumanAcknowledgedReason() {
        for (reason in EXPLICIT_LOCAL_AUTOMATIC_HOLD_REASONS) {
            // Default path without explicit local-hold acknowledgement remains blocked (preserves original guard).
            assertFalse(mayRefreshAutomaticWakeTransport(
                GatewayRecoveryScopeStatus.MATCH, true, true, FreshHumanRecoveryStatus.DETACHED, reason))
            // Background auto-repair (explicitHuman=false) must NEVER accept local hold acknowledgement.
            assertFalse(mayRefreshAutomaticWakeTransport(
                GatewayRecoveryScopeStatus.MATCH, false, true, FreshHumanRecoveryStatus.DETACHED, reason,
                acknowledgedLocalHoldReason = reason))
            // Exact matching human acknowledgement breaks the transport/local-hold deadlock safely.
            assertTrue(mayRefreshAutomaticWakeTransport(
                GatewayRecoveryScopeStatus.MATCH, true, true, FreshHumanRecoveryStatus.DETACHED, reason,
                acknowledgedLocalHoldReason = reason))
            assertTrue(mayRefreshAutomaticWakeTransport(
                GatewayRecoveryScopeStatus.LEGACY, true, true, FreshHumanRecoveryStatus.ACTIVE, reason,
                acknowledgedLocalHoldReason = reason))
            // Mismatched reason (new hold occurred while dialog was open) fails closed.
            val other = EXPLICIT_LOCAL_AUTOMATIC_HOLD_REASONS.first { it != reason }
            assertFalse(mayRefreshAutomaticWakeTransport(
                GatewayRecoveryScopeStatus.MATCH, true, true, FreshHumanRecoveryStatus.DETACHED, reason,
                acknowledgedLocalHoldReason = other))
            // localReady=false or OWNER_CHANGED still blocks even when acknowledged.
            assertFalse(mayRefreshAutomaticWakeTransport(
                GatewayRecoveryScopeStatus.MATCH, true, false, FreshHumanRecoveryStatus.DETACHED, reason,
                acknowledgedLocalHoldReason = reason))
            assertFalse(mayRefreshAutomaticWakeTransport(
                GatewayRecoveryScopeStatus.MATCH, true, true, FreshHumanRecoveryStatus.OWNER_CHANGED, reason,
                acknowledgedLocalHoldReason = reason))
            // Specific human-readable label and detail notice exist for every local hold reason.
            val label = automaticWakeHoldReasonLabel(reason)
            assertNotNull(label)
            assertTrue(label!!.isNotBlank())
            val detail = gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.AUTOMATIC_HOLD_OTHER, null, reason)
            assertTrue("$reason detail must include specific label", detail.contains(label))
            assertFalse(detail.any { it.isISOControl() })
        }
        // Unknown / unrecognized hold reasons stay fail-closed even if echoed back.
        assertFalse(mayRefreshAutomaticWakeTransport(
            GatewayRecoveryScopeStatus.MATCH, true, true, FreshHumanRecoveryStatus.NONE, "unknown_future_reason",
            acknowledgedLocalHoldReason = "unknown_future_reason"))
    }
}

package me.rerere.rikkahub.ui.pages.orbis

import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelAction
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelDecisionOutcome
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelExecution
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelExecutionStatus
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelNotificationLevel
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelRule
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelType
import me.rerere.rikkahub.data.orbis.sentinel.SentinelDecisionOutcomeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbisSentinelPresentationTest {
    @Test fun unsettledGatewayShowsThePerWindowRecoveryAction() {
        val outcome = OrbisSentinelDecisionOutcome(
            1L, SentinelDecisionOutcomeKind.PROTECTION_BLOCKED, "decision_gateway_unsettled",
        )
        val summary = formatSentinelDecisionOutcomeSummary(outcome)
        assertTrue(summary.contains("判断时网关请求尚未确认结束"))
        assertTrue(summary.contains("此窗口"))
        assertTrue(summary.contains("恢复后续哨兵"))
        assertTrue(summary.contains(outcome.code))
    }

    @Test fun conflictingConnectionsExplainRuleMigrationWithinOneAssistant() {
        val message = orbisSentinelDecisionOutcomeCodeLabel("decision_gateway_scope_conflict")
        assertTrue(message.contains("同一助手"))
        assertTrue(message.contains("新窗口"))
        assertTrue(message.contains("迁到"))
        assertFalse(message.contains("多窗口"))
    }

    @Test fun skippedWakeShowsCauseWithoutClaimingSentOrReplied() {
        assertEquals("本次已跳过，不再排队", orbisSentinelReceiptStateLabel("skipped"))
        assertTrue(orbisWakeReasonLabel("wake_gateway_unconfirmed").contains("旧连接"))
        assertTrue(orbisWakeReasonLabel("wake_tool_pending").contains("审批"))
        assertTrue(orbisWakeReasonLabel("wake_reply_in_progress").contains("另一条回复"))
        assertTrue(orbisWakeReasonLabel("superseded_by_human_continuation").contains("新消息"))
        assertTrue(orbisWakeReasonLabel("input_save_interrupted_no_auto_retry").contains("保存结果未确认"))
        assertFalse(orbisWakeReasonLabel("input_save_interrupted_no_auto_retry").contains("已写入"))
        assertTrue(orbisWakeReasonLabel("interrupted_before_generation_no_auto_retry").contains("未自动重试"))
        assertTrue(orbisWakeReasonLabel("dispatch_interrupted_no_auto_retry").contains("未自动重试"))
        assertEquals("future_reason", orbisWakeReasonLabel("future_reason"))
    }

    private fun rule(type: OrbisSentinelType) = OrbisSentinelRule(
        id = "synthetic-rule", assistantId = "synthetic-ai", conversationId = "synthetic-chat",
        type = type, prompt = "  preserve [this] exactly\n", createdAtMs = 1L,
    )

    @Test fun durationHandlesMissingZeroAndSubsecondWithoutInventingAnInterval() {
        assertEquals("未设置", orbisSentinelDurationLabel(null))
        assertEquals("未设置", orbisSentinelDurationLabel(-1))
        assertEquals("0 毫秒", orbisSentinelDurationLabel(0))
        assertEquals("250 毫秒", orbisSentinelDurationLabel(250))
    }

    @Test fun durationKeepsNonRoundRemainders() {
        assertEquals("1 小时 2 分钟 3 秒 450 毫秒", orbisSentinelDurationLabel(3_723_450L))
        assertEquals("2 分钟", orbisSentinelDurationLabel(120_000))
        assertEquals("1 秒", orbisSentinelDurationLabel(1_000))
    }

    @Test fun intervalConditionShowsActualRuleInterval() {
        assertEquals("间隔触发 · 每 5 分钟", orbisSentinelConditionLabel(rule(OrbisSentinelType.INTERVAL).copy(intervalMs = 300_000L)))
    }

    @Test fun missingOnceTimeDoesNotPretendItWasScheduled() {
        assertEquals("定时一次 · 时间未设置", orbisSentinelConditionLabel(rule(OrbisSentinelType.ONCE)))
    }

    @Test fun chatIdleAndChatLeftHaveDistinctExplanations() {
        assertEquals("固定会话未收到新用户消息达到 2 分钟", orbisSentinelConditionLabel(rule(OrbisSentinelType.CHAT_IDLE).copy(thresholdMs = 120_000)))
        assertEquals("离开固定会话达到 2 分钟", orbisSentinelConditionLabel(rule(OrbisSentinelType.CHAT_LEFT).copy(thresholdMs = 120_000)))
    }

    @Test fun appUsageDisplaysActualPackageAndThreshold() {
        assertEquals("应用 test.synthetic.app 使用达到 3 分钟", orbisSentinelConditionLabel(rule(OrbisSentinelType.APP_USAGE)
            .copy(appPackage = "test.synthetic.app", thresholdMs = 180_000)))
    }

    @Test fun acceptedNeverClaimsTheAiAlreadyReplied() {
        assertEquals("收件箱已接收", orbisSentinelExecutionStatusLabel(OrbisSentinelExecutionStatus.ACCEPTED))
        OrbisSentinelExecutionStatus.entries.forEach {
            assertFalse(orbisSentinelExecutionStatusLabel(it).contains("已回复"))
        }
    }

    @Test fun allActionsAndStatesHaveExplicitPresentation() {
        assertEquals("唤醒 AI", orbisSentinelActionLabel(OrbisSentinelAction.WAKE))
        assertEquals("读取设备上下文后唤醒", orbisSentinelActionLabel(OrbisSentinelAction.DEVICE_CONTEXT))
        assertEquals("截屏观察后唤醒", orbisSentinelActionLabel(OrbisSentinelAction.SCREENSHOT))
        assertTrue(orbisSentinelExecutionStatusLabel(OrbisSentinelExecutionStatus.BLOCKED).contains("暂停"))
        assertEquals("已准备，待送达", orbisSentinelExecutionStatusLabel(OrbisSentinelExecutionStatus.STAGED))
        assertEquals("已暂停，未唤醒", orbisSentinelReceiptStateLabel("suppressed"))
    }

    @Test fun eightCategoriesAreUniqueAndCoverOnlyNewDesignTypes() {
        assertEquals(8, orbisSentinelCategories.size)
        val included = orbisSentinelCategories.flatMap { it.types }
        assertEquals(included.size, included.toSet().size)
        assertEquals(setOf(OrbisSentinelType.RITUAL, OrbisSentinelType.AGREEMENT, OrbisSentinelType.SCREEN_OBSERVATION,
            OrbisSentinelType.NIGHT_USAGE, OrbisSentinelType.LOW_BATTERY, OrbisSentinelType.SCREEN_ON,
            OrbisSentinelType.SCREEN_UNLOCK, OrbisSentinelType.GEOFENCE, OrbisSentinelType.TOUCH), included.toSet())
    }

    @Test fun newTypesShowActualConditionsRatherThanClaimingAlreadyTriggered() {
        assertEquals("每天 23:30–24:00 内随机一次", orbisSentinelConditionLabel(rule(OrbisSentinelType.RITUAL)
            .copy(dailyAtLocal = "23:30", dailyWindowEndLocal = "24:00")))
        assertEquals("会话无新活动达到 30 分钟，按 50% 概率唤醒", orbisSentinelConditionLabel(rule(OrbisSentinelType.AGREEMENT)
            .copy(thresholdMs = 1_800_000, probabilityPercent = 50)))
        assertTrue(orbisSentinelConditionLabel(rule(OrbisSentinelType.GEOFENCE)).contains("人类"))
        assertTrue(orbisSentinelConditionLabel(rule(OrbisSentinelType.TOUCH)).contains("真实触摸"))
        OrbisSentinelType.entries.forEach { assertTrue(orbisSentinelConditionLabel(rule(it)).isNotBlank()) }
    }

    private fun execution(
        status: OrbisSentinelExecutionStatus = OrbisSentinelExecutionStatus.CANCELLED,
        detail: String? = null,
        outcomeKind: SentinelDecisionOutcomeKind? = null,
        outcomeCode: String = "synthetic",
    ) = OrbisSentinelExecution(
        eventId = "ev-1",
        ruleId = "rule-1",
        assistantId = "ai-1",
        conversationId = "chat-1",
        action = OrbisSentinelAction.WAKE,
        notificationLevel = OrbisSentinelNotificationLevel.LIGHT,
        createdAtMs = 1_000L,
        updatedAtMs = 2_000L,
        status = status,
        detail = detail,
        decisionOutcome = outcomeKind?.let { OrbisSentinelDecisionOutcome(2_000L, it, outcomeCode) },
    )

    @Test fun executionRecordStatusLabelDistinguishesAutonomousPatAndQuietFromGenuineCancellation() {
        assertEquals(
            "已轻拍",
            orbisSentinelExecutionRecordStatusLabel(
                execution(
                    detail = "refusable_pat_only",
                    outcomeKind = SentinelDecisionOutcomeKind.AUTONOMOUS_PAT,
                    outcomeCode = "proactive_autonomous_pat",
                ),
            ),
        )
        assertEquals(
            "保持安静",
            orbisSentinelExecutionRecordStatusLabel(
                execution(
                    detail = "proactive_no_action",
                    outcomeKind = SentinelDecisionOutcomeKind.AUTONOMOUS_QUIET,
                    outcomeCode = "proactive_autonomous_quiet",
                ),
            ),
        )
        // Legacy records without structured decisionOutcome never overclaim a committed pat receipt.
        assertEquals("选择轻拍（旧记录）", orbisSentinelExecutionRecordStatusLabel(execution(detail = "refusable_pat_only")))
        assertEquals("保持安静", orbisSentinelExecutionRecordStatusLabel(execution(detail = "proactive_no_action")))
        assertEquals("保持安静", orbisSentinelExecutionRecordStatusLabel(execution(detail = "refusable_no_action")))
        // Genuine cancellations, blocks, target changes, empty pat receipts, and failures stay 「已取消」.
        assertEquals("已取消", orbisSentinelExecutionRecordStatusLabel(execution(detail = "rule_deleted")))
        assertEquals("已取消", orbisSentinelExecutionRecordStatusLabel(execution(detail = "proactive_failed_no_retry")))
        assertEquals("已取消", orbisSentinelExecutionRecordStatusLabel(execution(detail = null)))
        assertEquals(
            "已取消",
            orbisSentinelExecutionRecordStatusLabel(
                execution(
                    detail = "proactive_target_changed",
                    outcomeKind = SentinelDecisionOutcomeKind.PROTECTION_BLOCKED,
                    outcomeCode = "decision_reply_in_progress",
                ),
            ),
        )
        assertEquals(
            "已取消",
            orbisSentinelExecutionRecordStatusLabel(
                execution(
                    detail = "proactive_target_changed",
                    outcomeKind = SentinelDecisionOutcomeKind.TARGET_CHANGED,
                    outcomeCode = "proactive_context_changed_during_judgment",
                ),
            ),
        )
        assertEquals(
            "已取消",
            orbisSentinelExecutionRecordStatusLabel(
                execution(
                    detail = "proactive_unknown_no_replay",
                    outcomeKind = SentinelDecisionOutcomeKind.EMPTY_PAT_RECEIPT,
                    outcomeCode = "pat_empty_receipt_no_write",
                ),
            ),
        )
        // Explicit non-autonomous outcome takes precedence over legacy detail text.
        assertEquals(
            "已取消",
            orbisSentinelExecutionRecordStatusLabel(
                execution(
                    detail = "refusable_pat_only",
                    outcomeKind = SentinelDecisionOutcomeKind.PROTECTION_BLOCKED,
                    outcomeCode = "decision_queue_pause_protected",
                ),
            ),
        )
        // Non-CANCELLED statuses keep their exact status labels.
        OrbisSentinelExecutionStatus.entries.filter { it != OrbisSentinelExecutionStatus.CANCELLED }.forEach { status ->
            assertEquals(
                orbisSentinelExecutionStatusLabel(status),
                orbisSentinelExecutionRecordStatusLabel(
                    execution(
                        status = status,
                        detail = "refusable_pat_only",
                        outcomeKind = SentinelDecisionOutcomeKind.AUTONOMOUS_PAT,
                    ),
                ),
            )
        }
    }

    @Test fun recoveryWindowsOrderActiveRuleConversationsBeforeZeroRuleLegacyWindows() {
        val activeEnabled = rule(OrbisSentinelType.RITUAL).copy(
            id = "r-active",
            conversationId = "chat-active",
            enabled = true,
        )
        val disabledOnly = rule(OrbisSentinelType.RITUAL).copy(
            id = "r-disabled",
            conversationId = "chat-disabled",
            enabled = false,
        )
        val activeIds = sentinelActiveRuleConversationIds(listOf(activeEnabled, disabledOnly))
        assertEquals(setOf("chat-active"), activeIds)
        val ordered = orderSentinelRecoveryConversationIds(
            conversationIds = listOf("chat-legacy-binding", "chat-disabled", "chat-active"),
            activeRuleConversationIds = activeIds,
        )
        assertEquals(listOf("chat-active", "chat-legacy-binding", "chat-disabled"), ordered)
    }
}

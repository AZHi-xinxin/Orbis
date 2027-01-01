package me.rerere.rikkahub.ui.pages.orbis

import me.rerere.rikkahub.data.orbis.sentinel.timingSummary

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lover.connect.ui.components.StarSwitch
import me.rerere.rikkahub.data.orbis.OrbisInboxState
import me.rerere.rikkahub.data.ai.tools.orbisSentinelGuide
import me.rerere.rikkahub.data.orbis.sentinel.isCleanableForBatchDelete
import me.rerere.rikkahub.data.orbis.sentinel.sentinelNextDueAtMs
import me.rerere.rikkahub.data.orbis.sentinel.sentinelOnceExpiredBeforeSchedule
import me.rerere.rikkahub.data.orbis.sentinel.SENTINEL_SYSTEM_TYPES
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelAction
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelDecisionOutcome
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelExecution
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelExecutionStatus
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelNotificationLevel
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelRearm
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelRule
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelState
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelType
import me.rerere.rikkahub.data.orbis.sentinel.SentinelDecisionOutcomeKind
import me.rerere.rikkahub.ui.components.message.orbisEventReceivedTime
import me.rerere.rikkahub.ui.components.message.orbisEventSourceLabel

internal data class SentinelStaleWindowSummary(
    val assistantId: String,
    val targetConversationId: String,
    val staleRules: List<OrbisSentinelRule>,
)

internal fun findStaleWindowSentinelSummaries(
    rules: List<OrbisSentinelRule>,
    primaryConversationByAssistant: Map<String, String>,
): List<SentinelStaleWindowSummary> {
    if (primaryConversationByAssistant.isEmpty()) return emptyList()
    return rules
        .filter { rule ->
            rule.enabled && !rule.topicReminder && rule.plugin == null &&
                primaryConversationByAssistant[rule.assistantId]?.let { primary -> rule.conversationId != primary } == true
        }
        .groupBy { it.assistantId }
        .mapNotNull { (assistantId, staleRules) ->
            val target = primaryConversationByAssistant[assistantId] ?: return@mapNotNull null
            SentinelStaleWindowSummary(assistantId, target, staleRules)
        }
}

internal data class SentinelProfileGroupSummary(
    val assistantId: String,
    val groupName: String,
    val enabledCount: Int,
    val totalCount: Int,
) {
    val allEnabled: Boolean get() = totalCount > 0 && enabledCount == totalCount
}

internal fun buildSentinelProfileGroupSummaries(
    rules: List<OrbisSentinelRule>,
): Map<String, List<SentinelProfileGroupSummary>> {
    val tagged = rules.filter { !it.topicReminder && !it.profileGroup.isNullOrBlank() }
    if (tagged.isEmpty()) return emptyMap()
    return tagged.groupBy { it.assistantId }.mapValues { (assistantId, assistantRules) ->
        assistantRules.groupBy { checkNotNull(it.profileGroup) }
            .toSortedMap()
            .map { (groupName, groupRules) ->
                SentinelProfileGroupSummary(
                    assistantId = assistantId,
                    groupName = groupName,
                    enabledCount = groupRules.count { it.enabled },
                    totalCount = groupRules.size,
                )
            }
    }
}

internal fun findCleanableSentinelRules(
    state: OrbisSentinelState,
    nowMs: Long = System.currentTimeMillis(),
    activeInboxRuleIds: Set<String> = emptySet(),
): List<OrbisSentinelRule> = state.rules.filter { rule ->
    rule.isCleanableForBatchDelete(nowMs, state.resumedAtMs, activeInboxRuleIds)
}

internal fun cleanableSentinelReasonLabel(rule: OrbisSentinelRule, resumedAtMs: Long?): String = when {
    rule.lastError == "target_conversation_unavailable" -> "原会话已失效"
    rule.type == OrbisSentinelType.ONCE && rule.effectiveLastAcceptedAtMs() != null -> "已完成一次性"
    rule.type == OrbisSentinelType.ONCE && sentinelOnceExpiredBeforeSchedule(rule, resumedAtMs) -> "已过期一次性"
    rule.type == OrbisSentinelType.ONCE && !rule.enabled -> "已停用一次性"
    else -> "已停用"
}

/**
 * Human-facing inspection. Only the master switch changes rule configuration; explicit recovery
 * acknowledges old undelivered events without changing rules or replaying them.
 * No service/store lookup, permission request, rule editor or prompt transformation lives here.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OrbisSentinelPanel(
    state: OrbisSentinelState,
    records: List<OrbisSentinelExecution> = state.executions,
    assistantNames: Map<String, String> = emptyMap(),
    conversationNames: Map<String, String> = emptyMap(),
    inbox: OrbisInboxState = OrbisInboxState(),
    runtimeRunning: Boolean = false,
    runtimeError: String? = null,
    legacyOwned: Boolean = false,
    saving: Boolean = false,
    notice: String? = null,
    recoveryConversationIds: Set<String> = emptySet(),
    deletedRecoveryConversationIds: Set<String> = emptySet(),
    recoveryNotices: Map<String, String> = emptyMap(),
    recoveryNoticeResolved: Set<String> = emptySet(),
    recoveringConversationId: String? = null,
    onRecoverFutureAutomaticWakes: (String) -> Unit = {},
    onClearDeletedConversationRecovery: ((String) -> Unit)? = null,
    onHumanMasterChange: (Boolean) -> Unit,
    addressSaving: Boolean = false,
    addressNotice: String? = null,
    onSaveAddress: (Boolean, String) -> Unit = { _, _ -> },
    primaryConversationByAssistant: Map<String, String> = emptyMap(),
    migratingAssistantId: String? = null,
    migrationNotice: String? = null,
    onMigrateStaleRulesToPrimary: ((assistantId: String, targetConversationId: String, ruleIds: List<String>) -> Unit)? = null,
    switchingProfile: Boolean = false,
    profileNotice: String? = null,
    onSwitchProfileGroup: ((assistantId: String, groupName: String) -> Unit)? = null,
    onAutoCleanCompletedOnceChange: ((Boolean) -> Unit)? = null,
    cleaningRules: Boolean = false,
    cleanupNotice: String? = null,
    onDeleteRulesBatch: ((List<String>) -> Unit)? = null,
    recoveryReasonLabels: Map<String, List<String>> = emptyMap(),
) {
    var recordLimit by rememberSaveable { mutableIntStateOf(10) }
    var receiptLimit by rememberSaveable { mutableIntStateOf(10) }
    var pendingMigration by remember { mutableStateOf<SentinelStaleWindowSummary?>(null) }
    var pendingDeletedCleanupId by remember { mutableStateOf<String?>(null) }
    var showBatchCleanDialog by remember { mutableStateOf(false) }
    var selectedCleanIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    val sortedRecords = remember(records) { records.sortedByDescending { it.updatedAtMs } }
    val sortedReceipts = remember(inbox.events) { inbox.events.filterNot { me.rerere.rikkahub.data.orbis.isBodyDriveEventSource(it.source) }.sortedByDescending { it.receivedAt } }
    val latestByRule = remember(sortedRecords) { sortedRecords.groupBy { it.ruleId }.mapValues { it.value.first() } }
    val staleSummaries = remember(state.rules, primaryConversationByAssistant) {
        findStaleWindowSentinelSummaries(state.rules, primaryConversationByAssistant)
    }
    val profileGroupsByAssistant = remember(state.rules) {
        buildSentinelProfileGroupSummaries(state.rules)
    }
    val activeInboxRuleIds = remember(inbox.events) {
        inbox.events.asSequence()
            .filter {
                me.rerere.rikkahub.data.orbis.isNativeSentinelSource(it.source) &&
                    it.state in setOf("accepted", "queued", "generating", "pending_tool")
            }
            .map { it.source.removePrefix("native_sentinel.") }
            .toSet()
    }
    val cleanableRules = remember(state.rules, state.resumedAtMs, activeInboxRuleIds) {
        findCleanableSentinelRules(state, activeInboxRuleIds = activeInboxRuleIds)
    }
    val controlsBusy = saving || recoveringConversationId != null || migratingAssistantId != null || switchingProfile || cleaningRules
    if (showBatchCleanDialog) {
        val validSelection = selectedCleanIds.intersect(cleanableRules.map { it.id }.toSet())
        AlertDialog(
            onDismissRequest = { showBatchCleanDialog = false },
            title = { Text("批量清理旧哨兵规则") },
            text = {
                Column(
                    modifier = Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "仅移除所选规则，保留执行记录与送达历史，不删除聊天记录；运行中的长期规则不会出现在这里。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { selectedCleanIds = cleanableRules.map { it.id }.toSet() }) { Text("全选") }
                        TextButton(onClick = {
                            selectedCleanIds = cleanableRules.filter { it.type == OrbisSentinelType.ONCE }.map { it.id }.toSet()
                        }) { Text("仅一次性") }
                        TextButton(onClick = { selectedCleanIds = emptySet() }) { Text("清空") }
                    }
                    cleanableRules.forEach { rule ->
                        val checked = rule.id in validSelection
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selectedCleanIds = if (checked) validSelection - rule.id else validSelection + rule.id
                                }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { next ->
                                    selectedCleanIds = if (next) validSelection + rule.id else validSelection - rule.id
                                },
                            )
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    rule.name.ifBlank { orbisSentinelConditionLabel(rule) },
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    "${assistantNames[rule.assistantId] ?: "当前 AI"} · ${cleanableSentinelReasonLabel(rule, state.resumedAtMs)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !controlsBusy && validSelection.isNotEmpty(),
                    onClick = {
                        val toDelete = validSelection.toList()
                        showBatchCleanDialog = false
                        onDeleteRulesBatch?.invoke(toDelete)
                    },
                ) { Text("确认移除（${validSelection.size} 条）") }
            },
            dismissButton = {
                TextButton(onClick = { showBatchCleanDialog = false }) { Text("取消") }
            },
        )
    }
    pendingDeletedCleanupId?.let { targetId ->
        AlertDialog(
            onDismissRequest = { pendingDeletedCleanupId = null },
            title = { Text("清理已删除会话的残留保护记录") },
            text = {
                Text(
                    "该会话已从本机聊天列表中删除，且当前没有启用中的哨兵规则绑定在它上面。\n\n确认后将清除这条已删除会话的历史保护标记，不再在此页重复提示；不会补发任何旧提醒，也不会影响任何现有聊天。",
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                Button(
                    enabled = !controlsBusy,
                    onClick = {
                        pendingDeletedCleanupId = null
                        onClearDeletedConversationRecovery?.invoke(targetId)
                    },
                ) { Text("确认清理") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeletedCleanupId = null }) { Text("取消") }
            },
        )
    }
    pendingMigration?.let { summary ->
        val assistantLabel = assistantNames[summary.assistantId] ?: "当前 AI"
        val targetLabel = conversationNames[summary.targetConversationId] ?: "当前主窗"
        AlertDialog(
            onDismissRequest = { pendingMigration = null },
            title = { Text("一键迁回当前主窗") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "将把「$assistantLabel」绑在旧窗口的 ${summary.staleRules.size} 条启用中哨兵迁到「$targetLabel」：",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    summary.staleRules.take(8).forEach { r ->
                        val fromTitle = conversationNames[r.conversationId] ?: "已删除或旧会话"
                        Text("• ${r.name.ifBlank { r.type.name.lowercase() }}（原：$fromTitle）", style = MaterialTheme.typography.bodySmall)
                    }
                    if (summary.staleRules.size > 8) {
                        Text("…等共 ${summary.staleRules.size} 条规则", style = MaterialTheme.typography.bodySmall)
                    }
                    Text(
                        "保留规则原文、启停状态与历史记录；旧窗口未发事件不会补发。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = !controlsBusy,
                    onClick = {
                        pendingMigration = null
                        onMigrateStaleRulesToPrimary?.invoke(
                            summary.assistantId,
                            summary.targetConversationId,
                            summary.staleRules.map { it.id },
                        )
                    },
                ) { Text("确认迁移") }
            },
            dismissButton = {
                TextButton(onClick = { pendingMigration = null }) { Text("取消") }
            },
        )
    }
    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SentinelAddressHeader(state.addressSettings, addressSaving, addressNotice, onSaveAddress)
            Text("规则由 AI 按聊天约定自主安排；你可以随时开关总闸、切换作息套组或清理旧规则。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("自动唤醒总开关", style = MaterialTheme.typography.titleSmall)
                    Text(if (state.enabled) "允许自动唤醒；实际执行仍取决于规则、权限与后台状态。"
                        else "自动唤醒已暂停；规则和历史保留，重新开启不补发暂停期间的事件。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                StarSwitch(checked = state.enabled, enabled = !saving && recoveringConversationId == null,
                    onCheckedChange = onHumanMasterChange,
                    modifier = Modifier.testTag("sentinel-human-master").semantics {
                        contentDescription = "自动唤醒总开关，仅人类可修改"
                    })
            }
            if (saving) Text("正在保存总开关…", style = MaterialTheme.typography.bodySmall)
            if (notice != null) Text(notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            if (staleSummaries.isNotEmpty() || migrationNotice != null) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFFFFF4DC),
                    border = BorderStroke(1.dp, Color(0xFFD99B26)),
                    modifier = Modifier.fillMaxWidth().testTag("sentinel-stale-window-banner"),
                ) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (staleSummaries.isNotEmpty()) {
                            val totalStale = staleSummaries.sumOf { it.staleRules.size }
                            Text(
                                "⚠ 发现 $totalStale 条启用中的哨兵仍绑在旧窗口",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF6B4200),
                            )
                            staleSummaries.forEach { summary ->
                                val aiName = assistantNames[summary.assistantId] ?: "当前 AI"
                                val targetName = conversationNames[summary.targetConversationId] ?: "当前主窗"
                                val sampleNames = summary.staleRules.take(2).joinToString("、") { it.name.ifBlank { it.type.name.lowercase() } }
                                val suffix = if (summary.staleRules.size > 2) " 等 ${summary.staleRules.size} 条" else ""
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        "$aiName：$sampleNames$suffix 仍在旧会话，最近主窗为「$targetName」。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color(0xFF5C3A00),
                                    )
                                    if (onMigrateStaleRulesToPrimary != null) {
                                        OutlinedButton(
                                            enabled = !controlsBusy,
                                            onClick = { pendingMigration = summary },
                                            modifier = Modifier.testTag("sentinel-migrate-stale-${summary.assistantId}"),
                                        ) {
                                            Text(if (migratingAssistantId == summary.assistantId) "正在迁移…" else "一键迁回当前主窗")
                                        }
                                    }
                                }
                            }
                        }
                        if (migrationNotice != null) {
                            Text(
                                migrationNotice,
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF5C3A00),
                                modifier = Modifier.testTag("sentinel-migration-notice"),
                            )
                        }
                    }
                }
            }
            if ((profileGroupsByAssistant.isNotEmpty() && onSwitchProfileGroup != null) || profileNotice != null) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth().testTag("sentinel-profile-switcher"),
                ) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("作息套组一键切换", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "点选一套即启用该组规则并自动停用其他套组；未分组规则保持常驻不变。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        profileGroupsByAssistant.forEach { (assistantId, groups) ->
                            if (profileGroupsByAssistant.size > 1) {
                                Text(
                                    assistantNames[assistantId] ?: "未命名 AI",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                groups.forEach { group ->
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = if (group.allEnabled) MaterialTheme.colorScheme.primaryContainer
                                        else MaterialTheme.colorScheme.surfaceContainerHigh,
                                        border = BorderStroke(
                                            1.dp,
                                            if (group.allEnabled) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.outlineVariant,
                                        ),
                                        modifier = Modifier
                                            .testTag("sentinel-profile-${assistantId}-${group.groupName}")
                                            .clickable(enabled = !controlsBusy) {
                                                onSwitchProfileGroup?.invoke(assistantId, group.groupName)
                                            },
                                    ) {
                                        Text(
                                            text = "${if (group.allEnabled) "● " else "○ "}${group.groupName} (${group.enabledCount}/${group.totalCount})",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (group.allEnabled) MaterialTheme.colorScheme.onPrimaryContainer
                                            else MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                        )
                                    }
                                }
                            }
                        }
                        if (profileNotice != null) {
                            Text(
                                profileNotice,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.testTag("sentinel-profile-notice"),
                            )
                        }
                    }
                }
            }
            if (onAutoCleanCompletedOnceChange != null || onDeleteRulesBatch != null || cleanupNotice != null) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth().testTag("sentinel-cleanup-card"),
                ) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("旧哨兵与一次性规则清理", style = MaterialTheme.typography.titleSmall)
                        if (onAutoCleanCompletedOnceChange != null) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("一次性哨兵触发后自动清理", style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        "开启后，一次性预约触发入箱后自动移出规则列表，触发与送达历史保留供追溯。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                StarSwitch(
                                    checked = state.autoCleanCompletedOnce,
                                    enabled = !controlsBusy,
                                    onCheckedChange = onAutoCleanCompletedOnceChange,
                                    modifier = Modifier.testTag("sentinel-auto-clean-once-switch"),
                                )
                            }
                        }
                        if (onDeleteRulesBatch != null) {
                            if (cleanableRules.isNotEmpty()) {
                                OutlinedButton(
                                    enabled = !controlsBusy,
                                    onClick = {
                                        selectedCleanIds = cleanableRules.map { it.id }.toSet()
                                        showBatchCleanDialog = true
                                    },
                                    modifier = Modifier.testTag("sentinel-batch-clean-button"),
                                ) {
                                    Text(if (cleaningRules) "正在清理…" else "批量勾选/清理旧哨兵（${cleanableRules.size} 条）")
                                }
                            } else {
                                Text(
                                    "当前没有已停用或已完成的旧哨兵规则需要清理。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (cleanupNotice != null) {
                            Text(
                                cleanupNotice,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.testTag("sentinel-cleanup-notice"),
                            )
                        }
                    }
                }
            }
            val activeRuleConversationIds = remember(state.rules) {
                sentinelActiveRuleConversationIds(state.rules)
            }
            val orderedRecoveryIds = remember(recoveryConversationIds, recoveryNotices.keys, activeRuleConversationIds) {
                orderSentinelRecoveryConversationIds(
                    conversationIds = recoveryConversationIds + recoveryNotices.keys,
                    activeRuleConversationIds = activeRuleConversationIds,
                )
            }
            orderedRecoveryIds.forEach { conversationId ->
                val hasActiveRule = conversationId in activeRuleConversationIds
                val isDeletedConversation = conversationId in deletedRecoveryConversationIds && !hasActiveRule
                Column(Modifier.fillMaxWidth().testTag("sentinel-recovery-$conversationId"),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        when {
                            hasActiveRule -> "${conversationNames[conversationId] ?: "固定会话"} · 旧状态核对"
                            isDeletedConversation -> "已删除会话 · 残留旧状态核对"
                            else -> "${conversationNames[conversationId] ?: "固定会话"} · 旧状态核对（无启用中哨兵）"
                        },
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (!hasActiveRule && conversationId in recoveryConversationIds) {
                        Text(
                            if (isDeletedConversation) {
                                "原聊天窗口已删除且无启用中哨兵规则，不会影响现有主窗；确认后可直接清理此残留保护记录。"
                            } else {
                                "该旧窗口当前没有启用中的哨兵规则，不会影响现有主窗的定时或主动唤醒；如需清理历史保护记录可按需核对。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (conversationId in recoveryConversationIds) {
                        if (!isDeletedConversation) {
                            Text("这里保留旧轮的保护记录，供你核对；「必须回复」的新通知仍会独立投递，但「拍一拍回复 / 可以拒绝」需先解除旧连接冲突。旧积压提醒不补发，未知工具不重做，旧通话不重连。",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        recoveryReasonLabels[conversationId].orEmpty().takeIf { it.isNotEmpty() }?.let { reasons ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    "当前待核对原因：",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                reasons.forEach { reason ->
                                    Text(
                                        "• $reason",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (isDeletedConversation && onClearDeletedConversationRecovery != null) {
                                TextButton(
                                    onClick = { pendingDeletedCleanupId = conversationId },
                                    enabled = !saving && recoveringConversationId == null,
                                    modifier = Modifier.testTag("sentinel-clear-deleted-$conversationId"),
                                ) {
                                    Text(if (recoveringConversationId == conversationId) "正在清理…" else "清理残留保护记录")
                                }
                            } else {
                                TextButton(onClick = { onRecoverFutureAutomaticWakes(conversationId) },
                                    enabled = !saving && recoveringConversationId == null,
                                    modifier = Modifier.testTag("sentinel-recover-future-$conversationId")) {
                                    Text(if (recoveringConversationId == conversationId) "正在检查并保存…" else "恢复后续哨兵")
                                }
                            }
                        }
                    }
                    recoveryNotices[conversationId]?.let { msg ->
                        val resolved = conversationId in recoveryNoticeResolved
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = if (resolved) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            } else {
                                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
                            },
                        ) {
                            Text(
                                msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (resolved) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onErrorContainer
                                },
                                modifier = Modifier
                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                                    .testTag("sentinel-recovery-result-$conversationId"),
                            )
                        }
                    }
                }
            }
            orbisSentinelCategories.forEach { category ->
                val matching = state.rules.filter { it.type in category.types && it.pendingAutoDeleteEventId == null }
                SentinelReadOnlyDisclosure("sentinel-category-${category.id}", category.title,
                    subtitle = "${matching.count { it.enabled }} 条已启用 · ${matching.size} 条规则") {
                    category.types.forEach { type ->
                        val guide = orbisSentinelGuide.first { it.type == type.name.lowercase() }
                        SentinelReadOnlyField(guide.title, guide.instructions)
                    }
                    if (matching.isEmpty()) Text("未设置此类哨兵；由 AI 自行决定是否设置。", style = MaterialTheme.typography.bodySmall)
                    matching.forEach { rule -> SentinelRuleReadOnlyCard(rule, state.enabled, latestByRule[rule.id], assistantNames, conversationNames, state.resumedAtMs, primaryConversationByAssistant[rule.assistantId]) }
                }
            }
            SentinelReadOnlyDisclosure("sentinel-category-other", "一次性与其他自定义",
                subtitle = "${state.rules.count { rule -> orbisSentinelCategories.none { rule.type in it.types } }} 条规则") {
                Text("一次性预约收到一次即停用；间隔、用户消息静默、离开聊天和指定应用等旧规则仍可使用。由 AI 创建或修改，不需要每天重设长期规则。", style = MaterialTheme.typography.bodySmall)
                val other = state.rules.filter { rule -> orbisSentinelCategories.none { rule.type in it.types } }
                if (other.isEmpty()) Text("暂无一次性或其他自定义规则。", style = MaterialTheme.typography.bodySmall)
                other.forEach { rule -> SentinelRuleReadOnlyCard(rule, state.enabled, latestByRule[rule.id], assistantNames, conversationNames, state.resumedAtMs, primaryConversationByAssistant[rule.assistantId]) }
            }
            SentinelReadOnlyDisclosure("sentinel-diagnostics", "运行状态与说明",
                subtitle = when { !state.enabled -> "总开关暂停"; runtimeRunning -> "本机调度运行中"; else -> "本机调度当前未运行" }) {
                Text(when {
                    !state.enabled -> "本地哨兵调度：已由总开关暂停"
                    runtimeRunning -> "本地哨兵调度：运行中"
                    else -> "本地哨兵调度：当前未运行"
                }, style = MaterialTheme.typography.bodySmall)
                if (runtimeError != null) Text("本机状态提示：$runtimeError", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                Text("总开关同时控制本机哨兵和旧来源的自动唤醒；关闭会停止仍在生成的哨兵回复，已执行的工具不会被撤回。", style = MaterialTheme.typography.bodySmall)
                Text("每次事件自动附带宿主的真实日期、时间和时区。规则长期保存；后台、省电、权限、网络和模型服务仍影响执行，不保证到点出声。打开此页不创建规则、不发送测试。", style = MaterialTheme.typography.bodySmall)
                Text(if (legacyOwned) "旧链路归属已核对。"
                    else "本机哨兵直接投递到固定对话。旧外部发送端是否停用尚未核实，这不代表本机哨兵未连接；请查看下方送达记录。",
                    modifier = Modifier.testTag("sentinel-legacy-status"), style = MaterialTheme.typography.bodySmall)
            }
            SentinelReadOnlyDisclosure("sentinel-executions", "本机执行记录 · ${records.size} 条") {
                Text("“已暂存 / staged”仅固定待投递文本，尚不代表入箱。“已接收”仅表示进入固定收件箱，不等于 AI 已回复；详情可对照送达记录。", style = MaterialTheme.typography.bodySmall)
                val skipped = records.sumOf { it.skippedCount }
                if (skipped > 0) Text("现存记录包含 $skipped 个已跳过的计划点；旧版未记录的时段不反推数量。", style = MaterialTheme.typography.bodySmall)
                if (records.isEmpty()) Text("暂无本机执行记录。", style = MaterialTheme.typography.bodySmall)
                sortedRecords.take(recordLimit).forEach { record ->
                SentinelReadOnlyDisclosure("sentinel-execution-${record.eventId}",
                    "${orbisSentinelExecutionRecordStatusLabel(record)} · ${orbisEventReceivedTime(record.updatedAtMs)}",
                    subtitle = record.timingSummary()) {
                    SentinelReadOnlyField("规则", state.rules.firstOrNull { it.id == record.ruleId }?.name?.ifBlank { record.ruleId } ?: record.ruleId)
                    SentinelTarget(record.assistantId, record.conversationId, assistantNames, conversationNames)
                    SentinelReadOnlyField("时序", record.timingSummary())
                    SentinelReadOnlyField("动作", orbisSentinelActionLabel(record.action))
                    SentinelReadOnlyField("事件标识", record.eventId)
                    val outcomeDisplay = sentinelExecutionOutcomeDisplay(record)
                    outcomeDisplay.outcomeLabel?.let { label ->
                        outcomeDisplay.outcomeValue?.let { SentinelReadOnlyField(label, it) }
                    }
                    outcomeDisplay.errorLabel?.let { label ->
                        outcomeDisplay.errorValue?.let { SentinelReadOnlyField(label, it) }
                    }
                    outcomeDisplay.failureLabel?.let { label ->
                        outcomeDisplay.failureValue?.let { SentinelReadOnlyField(label, it) }
                    }
                }
                }
                if (recordLimit < records.size) TextButton(onClick = { recordLimit += 20 }) { Text("查看更多执行记录") }
            }
            SentinelReadOnlyDisclosure("sentinel-bindings", "外部来源绑定 · 只读") {
                if (inbox.bindings.isEmpty()) Text("暂无外部来源绑定。", style = MaterialTheme.typography.bodySmall)
                inbox.bindings.forEach { (source, binding) ->
                SentinelReadOnlyDisclosure("sentinel-source-$source", orbisEventSourceLabel(source)) {
                    SentinelReadOnlyField("来源标识", source)
                    SentinelTarget(binding.assistantId, binding.conversationId, assistantNames, conversationNames)
                    SentinelReadOnlyField("已保存的接收配置", if (binding.enabled) "允许接收，仍受总开关控制" else "此来源接收已关闭")
                }
                }
            }
            SentinelReadOnlyDisclosure("sentinel-receipts", "送达记录 · ${sortedReceipts.size} 条") {
                if (sortedReceipts.isEmpty()) Text("暂无送达记录。", style = MaterialTheme.typography.bodySmall)
                sortedReceipts.take(receiptLimit).forEach { receipt ->
                SentinelReadOnlyDisclosure("sentinel-receipt-${receipt.id}",
                    "${orbisEventSourceLabel(receipt.source)} · ${orbisSentinelReceiptStateLabel(receipt.state)} · ${orbisEventReceivedTime(receipt.receivedAt)}") {
                    SentinelTarget(receipt.assistantId, receipt.conversationId, assistantNames, conversationNames)
                    SentinelReadOnlyField("事件标识", receipt.eventId)
                    if (receipt.independentDelivery && receipt.state !in setOf("suppressed", "target_invalid")) {
                        Text("通知已进入固定对话；AI 回复单独处理。本条失败不阻止后续通知。", style = MaterialTheme.typography.bodySmall)
                    }
                    receipt.error?.let { SentinelReadOnlyField("结果说明", orbisWakeReasonLabel(it)) }
                    if (receipt.state == "skipped") Text("本次未发送，原文留在这里，不会补发；之后的新事件单独检查。",
                        style = MaterialTheme.typography.bodySmall)
                    if (receipt.state == "unknown") Text("无法确认是否完成；请先查看固定会话，避免重复唤醒。",
                        style = MaterialTheme.typography.bodySmall)
                    SentinelReadOnlyField("收到的原文", receipt.text)
                }
                }
                if (receiptLimit < sortedReceipts.size) TextButton(onClick = { receiptLimit += 20 }) { Text("查看更多送达记录") }
            }
        }
    }
}

internal data class OrbisSentinelCategory(val id: String, val title: String, val types: Set<OrbisSentinelType>)
internal val orbisSentinelCategories = listOf(
    OrbisSentinelCategory("ritual", "仪式唤醒", setOf(OrbisSentinelType.RITUAL)),
    OrbisSentinelCategory("agreement", "约定唤醒", setOf(OrbisSentinelType.AGREEMENT)),
    OrbisSentinelCategory("screen_unlock", "刚解锁唤醒", setOf(OrbisSentinelType.SCREEN_UNLOCK)),
    OrbisSentinelCategory("screen_observation", "屏幕观察唤醒", setOf(OrbisSentinelType.SCREEN_OBSERVATION)),
    OrbisSentinelCategory("night_usage", "夜间使用手机唤醒", setOf(OrbisSentinelType.NIGHT_USAGE)),
    OrbisSentinelCategory("phone_context", "手机情景唤醒", setOf(OrbisSentinelType.LOW_BATTERY, OrbisSentinelType.SCREEN_ON)),
    OrbisSentinelCategory("geofence", "位置围栏唤醒", setOf(OrbisSentinelType.GEOFENCE)),
    OrbisSentinelCategory("touch", "Stackchan 触屏反馈", setOf(OrbisSentinelType.TOUCH)),
)

@Composable
private fun SentinelRuleReadOnlyCard(
    rule: OrbisSentinelRule,
    masterEnabled: Boolean,
    latest: OrbisSentinelExecution?,
    assistantNames: Map<String, String>,
    conversationNames: Map<String, String>,
    resumedAtMs: Long? = null,
    primaryConversationId: String? = null,
) {
    val isStaleWindow = rule.enabled && !rule.topicReminder && rule.plugin == null &&
        primaryConversationId != null && rule.conversationId != primaryConversationId
    val groupTag = rule.profileGroup?.takeIf { it.isNotBlank() }?.let { " · 套组：$it" }.orEmpty()
    val staleTag = if (isStaleWindow) " · ⚠ 绑在旧窗口" else ""
    SentinelReadOnlyDisclosure("sentinel-rule-${rule.id}", rule.name.ifBlank { "未命名规则" },
        subtitle = when {
            rule.lastError == "target_conversation_unavailable" -> "固定会话已失效 · 无法唤醒$groupTag"
            !masterEnabled -> "总开关已暂停 · ${if (rule.enabled) "AI 已启用此规则" else "AI 已停用此规则"}$groupTag"
            rule.enabled -> "AI 已启用此规则$groupTag$staleTag"
            else -> "AI 已停用此规则$groupTag"
        }) {
        SentinelTarget(rule.assistantId, rule.conversationId, assistantNames, conversationNames)
        if (isStaleWindow) {
            Text(
                "⚠ 此规则绑在旧窗口，不是该 AI 最近常用的主窗（${conversationNames[primaryConversationId] ?: "当前主窗"}）；可在页面顶部一键迁回当前主窗。",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF9A5B00),
            )
        }
        rule.profileGroup?.takeIf { it.isNotBlank() }?.let { SentinelReadOnlyField("所属作息套组", it) }
        if (rule.lastError == "target_conversation_unavailable") Text(
            if (rule.plugin == null) "原会话已删除或不再属于该 AI。请在希望接收提醒的窗口，让 AI 将这条哨兵重新绑定到当前窗口；原文和历史会保留，旧通知不会补发。"
            else "原会话已删除或不再属于该 AI。此规则由插件创建，请从插件设置重新绑定。",
            style = MaterialTheme.typography.bodySmall,
        )
        SentinelReadOnlyField("触发条件", orbisSentinelConditionLabel(rule))
        SentinelReadOnlyField("执行动作", orbisSentinelActionLabel(rule.action))
        SentinelReadOnlyField("通知级别", if (rule.notificationLevel == OrbisSentinelNotificationLevel.STRONG) "强提醒" else "轻提醒")
        SentinelReadOnlyField("冷却时间", orbisSentinelDurationLabel(rule.cooldownMs))
        SentinelReadOnlyField("再次触发", if (rule.rearm == OrbisSentinelRearm.AFTER_RESET) "条件复位后再触发" else "冷却结束后可再次触发")
        SentinelReadOnlyField("内容来源", if (rule.type in SENTINEL_SYSTEM_TYPES) "系统真实观察，AI 不填写播报正文" else "AI 亲写原文；保存保持原样，发送时应用称呼设置")
        if (rule.type !in SENTINEL_SYSTEM_TYPES) SentinelReadOnlyField("规则原文", rule.prompt)
        SentinelReadOnlyField("称呼", rule.customAddress?.let { "AI 单条设置：$it" } ?: "跟随全局称呼")
        SentinelReadOnlyField("时间标记", "每次事件由宿主自动加入真实日期、时间和时区")
        SentinelReadOnlyField("时区", rule.timezone ?: "跟随手机")
        if (rule.type in setOf(OrbisSentinelType.AGREEMENT, OrbisSentinelType.SCREEN_UNLOCK, OrbisSentinelType.SCREEN_OBSERVATION)) {
            SentinelReadOnlyField("静默时段", rule.quietStartLocal?.let { "$it–${rule.quietEndLocal}" } ?: "不设置静默")
            rule.refusalConfig?.refusable?.let { allow ->
                SentinelReadOnlyField("回应自主权", if (allow) "跟随助手唤醒档位（可自主回复 / 拍一拍 / 安静）" else "强制直接唤醒（不进入隐藏判断）")
            }
        }
        if (rule.type == OrbisSentinelType.AGREEMENT) {
            SentinelReadOnlyField("连续唤醒次数", "${rule.policy.consecutiveCount} 次；人类新消息后重置")
            rule.escalationAfter?.let { SentinelReadOnlyField("连续提示升级", "超过 $it 次后：${rule.escalationPrompt.orEmpty()}") }
        }
        SentinelReadOnlyField("下次计划", if (rule.lastError == "target_conversation_unavailable") "固定会话已失效，请先重新绑定"
            else if (sentinelOnceExpiredBeforeSchedule(rule, resumedAtMs)) "预约早于调度起点，已过期且不会补发；请让助手更新为未来时间"
            else if (!masterEnabled || !rule.enabled) "已暂停，没有自动唤醒" else sentinelNextDueAtMs(rule, resumedAtMs)?.let { "${orbisEventReceivedTime(it)}（计划时间，非准时保证）" }
            ?: if (rule.type == OrbisSentinelType.RITUAL) "等待调度器确定下一日历时刻" else "等待条件满足或外部真实事件")
        rule.effectiveLastAcceptedAtMs()?.let { SentinelReadOnlyField("最近进入收件箱", orbisEventReceivedTime(it)) }
        rule.lastFiredAtMs?.takeIf { it != rule.effectiveLastAcceptedAtMs() }?.let {
            SentinelReadOnlyField("最近评估结算", orbisEventReceivedTime(it))
        }
        latest?.let { SentinelReadOnlyField("最近执行结果", "${orbisSentinelExecutionRecordStatusLabel(it)} · ${orbisEventReceivedTime(it.updatedAtMs)}") }
        val ruleOutcomeDisplay = sentinelRuleOutcomeDisplay(rule)
        ruleOutcomeDisplay.outcomeLabel?.let { label ->
            ruleOutcomeDisplay.outcomeValue?.let { SentinelReadOnlyField(label, it) }
        }
        ruleOutcomeDisplay.errorLabel?.let { label ->
            ruleOutcomeDisplay.errorValue?.let { SentinelReadOnlyField(label, it) }
        }
        ruleOutcomeDisplay.failureLabel?.let { label ->
            ruleOutcomeDisplay.failureValue?.let { SentinelReadOnlyField(label, it) }
        }
        if (rule.pendingBlocked) Text("此前待发事件已暂停；不会因重新开启而自动补发。", style = MaterialTheme.typography.bodySmall)
        else if (rule.pendingEventId != null) Text("有待处理事件；这不表示 AI 已回复。", style = MaterialTheme.typography.bodySmall)
        SentinelReadOnlyField("规则标识", rule.id)
    }
}

internal fun sentinelActiveRuleConversationIds(rules: List<OrbisSentinelRule>): Set<String> =
    rules.asSequence()
        .filter { it.enabled && it.pendingAutoDeleteEventId == null }
        .map { it.conversationId }
        .toSet()

internal fun orderSentinelRecoveryConversationIds(
    conversationIds: Iterable<String>,
    activeRuleConversationIds: Set<String>,
): List<String> {
    val distinct = conversationIds.distinct()
    val (active, inactive) = distinct.partition { it in activeRuleConversationIds }
    return active + inactive
}

@Composable
internal fun SentinelReadOnlyDisclosure(
    tag: String,
    title: String,
    subtitle: String? = null,
    content: @Composable () -> Unit,
) {
    var expanded by rememberSaveable(tag) { mutableStateOf(false) }
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag)
                .clickable(role = Role.Button) { expanded = !expanded }
                .semantics { stateDescription = if (expanded) "已展开" else "已折叠" }
                .padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("$title  ${if (expanded) "⌃" else "⌄"}", style = MaterialTheme.typography.bodyMedium)
                subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            if (expanded) Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
        }
    }
}

@Composable
private fun SentinelTarget(assistantId: String, conversationId: String, assistantNames: Map<String, String>, conversationNames: Map<String, String>) {
    SentinelReadOnlyField("绑定 AI", assistantNames[assistantId]?.let { "$it · $assistantId" } ?: "名称未读取 · $assistantId")
    SentinelReadOnlyField("固定会话", conversationNames[conversationId]?.let { "$it · $conversationId" } ?: "名称未读取 · $conversationId")
}

@Composable
private fun SentinelReadOnlyField(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        // Plain selectable text preserves authored prompt characters; no Markdown/HTML execution.
        SelectionContainer { Text(value, style = MaterialTheme.typography.bodySmall) }
    }
}

internal fun orbisSentinelConditionLabel(rule: OrbisSentinelRule): String = when (rule.type) {
    OrbisSentinelType.ONCE -> "定时一次 · ${rule.dueAtMs?.let(::orbisEventReceivedTime) ?: "时间未设置"}"
    OrbisSentinelType.INTERVAL -> "间隔触发 · 每 ${orbisSentinelDurationLabel(rule.intervalMs)}"
    OrbisSentinelType.CHAT_IDLE -> "固定会话未收到新用户消息达到 ${orbisSentinelDurationLabel(rule.thresholdMs)}"
    OrbisSentinelType.CHAT_LEFT -> "离开固定会话达到 ${orbisSentinelDurationLabel(rule.thresholdMs)}"
    OrbisSentinelType.APP_USAGE -> "应用 ${rule.appPackage ?: "未指定"} 使用达到 ${orbisSentinelDurationLabel(rule.thresholdMs)}"
    OrbisSentinelType.RITUAL -> "每天 ${rule.dailyAtLocal ?: "未设置"}${rule.dailyWindowEndLocal?.let { "–$it 内随机一次" } ?: " 定点一次"}"
    OrbisSentinelType.AGREEMENT -> "会话无新活动达到 ${orbisSentinelDurationLabel(rule.thresholdMs)}，按 ${rule.probabilityPercent}% 概率唤醒"
    OrbisSentinelType.SCREEN_UNLOCK -> "息屏达到 ${orbisSentinelDurationLabel(rule.thresholdMs)} 后刚解锁时触发"
    OrbisSentinelType.SCREEN_OBSERVATION -> if (rule.isFlexibleScreenObservation()) {
        val parts = buildList {
            rule.leaveOrbisThresholdMs?.let { add("离开 Orbis 达 ${orbisSentinelDurationLabel(it)}") }
            rule.chatIdleThresholdMs?.let { add("对话静默达 ${orbisSentinelDurationLabel(it)}") }
        }.joinToString("且")
        "灵活观察 · ${parts.ifBlank { "条件未设" }}后，外部亮屏时观察"
    } else {
        "固定间隔 · 每 ${orbisSentinelDurationLabel(rule.intervalMs)} 观察一次屏幕"
    }
    OrbisSentinelType.NIGHT_USAGE -> "${rule.windowStartLocal}–${rule.windowEndLocal}，非聊天应用持续使用 ${orbisSentinelDurationLabel(rule.thresholdMs)}"
    OrbisSentinelType.SCREEN_ON -> "屏幕持续亮起 ${orbisSentinelDurationLabel(rule.thresholdMs)}"
    OrbisSentinelType.LOW_BATTERY -> "低电量情景，${rule.probabilityPercent}% 概率播报一次"
    OrbisSentinelType.GEOFENCE -> "按人类设置的围栏接收位置安全事件"
    OrbisSentinelType.TOUCH -> "收到已配置 Stackchan 链路的真实触摸事件"
}

internal fun orbisSentinelDurationLabel(milliseconds: Long?): String {
    if (milliseconds == null || milliseconds < 0L) return "未设置"
    if (milliseconds < 1_000L) return "$milliseconds 毫秒"
    val seconds = milliseconds / 1_000L
    val hours = seconds / 3_600L
    val minutes = (seconds % 3_600L) / 60L
    val remainder = seconds % 60L
    return buildList {
        if (hours > 0L) add("$hours 小时")
        if (minutes > 0L) add("$minutes 分钟")
        if (remainder > 0L) add("$remainder 秒")
        if (milliseconds % 1_000L > 0L) add("${milliseconds % 1_000L} 毫秒")
    }.joinToString(" ")
}

internal fun orbisSentinelActionLabel(action: OrbisSentinelAction): String = when (action) {
    OrbisSentinelAction.WAKE -> "唤醒 AI"
    OrbisSentinelAction.DEVICE_CONTEXT -> "读取设备上下文后唤醒"
    OrbisSentinelAction.SCREENSHOT -> "截屏观察后唤醒"
}

internal fun orbisSentinelExecutionStatusLabel(status: OrbisSentinelExecutionStatus): String = when (status) {
    OrbisSentinelExecutionStatus.PENDING -> "待处理"
    OrbisSentinelExecutionStatus.STAGED -> "已准备，待送达"
    OrbisSentinelExecutionStatus.BLOCKED -> "已暂停或被阻止"
    OrbisSentinelExecutionStatus.ACCEPTED -> "收件箱已接收"
    OrbisSentinelExecutionStatus.CANCELLED -> "已取消"
    OrbisSentinelExecutionStatus.SKIPPED -> "已跳过过期计划点"
}

/**
 * Presentation-only status title for an execution record. Keeps persisted
 * [OrbisSentinelExecutionStatus.CANCELLED] unchanged for rollback compatibility while
 * distinguishing normal autonomous pat/quiet outcomes from genuine cancellations.
 */
internal fun orbisSentinelExecutionRecordStatusLabel(record: OrbisSentinelExecution): String =
    if (record.status == OrbisSentinelExecutionStatus.CANCELLED) {
        when (record.decisionOutcome?.kind) {
            SentinelDecisionOutcomeKind.AUTONOMOUS_PAT -> "已轻拍"
            SentinelDecisionOutcomeKind.AUTONOMOUS_QUIET -> "保持安静"
            null -> when (record.detail) {
                // Legacy records before structured decisionOutcome lacked a committed-pat receipt.
                "refusable_pat_only" -> "选择轻拍（旧记录）"
                "refusable_no_action", "proactive_no_action" -> "保持安静"
                else -> orbisSentinelExecutionStatusLabel(record.status)
            }
            else -> orbisSentinelExecutionStatusLabel(record.status)
        }
    } else {
        orbisSentinelExecutionStatusLabel(record.status)
    }

internal fun orbisSentinelReceiptStateLabel(state: String): String = when (state) {
    "suppressed" -> "已暂停，未唤醒"
    else -> orbisReceiptStateLabel(state)
}

internal fun orbisWakeReasonLabel(reason: String): String = when (reason) {
    "wake_reply_in_progress" -> "触发时正在处理另一条回复或保存其结果。"
    "wake_save_in_progress" -> "触发时正在保存会话。"
    "wake_tool_pending" -> "当前有工具仍待审批或执行结束，没有替你批准或重做工具。"
    "wake_human_input_first" -> "触发时有新的用户消息待发送，优先处理用户消息。"
    "wake_gateway_unconfirmed" -> "旧连接尚未确认结束；这不是本条提醒在排队。可检查并恢复后续哨兵。"
    "wake_fresh_input_only" -> "此前中断后仅恢复了新的人类输入，自动投递还未恢复。"
    "wake_unknown_tool_result" -> "旧工具结果未知，自动投递需要确认；不会重新执行旧工具。"
    "wake_storage_unavailable" -> "保护记录暂时不可读，请检查手机存储，勿清除应用数据。"
    "wake_local_recovery_unconfirmed" -> "旧回复的本地恢复尚未确认，原记录保留。"
    "wake_receipt_unconfirmed" -> "先前的回复或执行回执尚未确认保存，请检查存储。"
    "wake_recovery_in_progress" -> "触发时正在核对连接或恢复本地记录。"
    "wake_recovery_commit_unconfirmed" -> "上次恢复操作尚未确认保存，可重新检查恢复。"
    "wake_owner_changed" -> "原连接的助手归属已变化，未把提醒送给其他助手。"
    "wake_restart_no_replay" -> "这是重启前未发送的旧提醒，已结束本次，不再补发。"
    "wake_preflight_failed" -> "本次发送准备未完成，尚未调用模型或工具。"
    "wake_admission_changed" -> "发送前状态发生变化，本次未发送。"
    "superseded_by_human_continuation" -> "生成期间你发了新消息并接管会话，提醒卡片已保留在聊天记录中，未重复自动发送。"
    "input_save_interrupted_no_auto_retry" -> "提醒写入聊天时发生中断（保存结果未确认），为防重复未自动重试。"
    "interrupted_before_generation_no_auto_retry" -> "提醒已写入聊天，但在调用模型前被中断，为防重复未自动重试。"
    "dispatch_interrupted_no_auto_retry" -> "提醒生成过程中被中断或切换会话，为防重复未自动重试。"
    "interrupted_generation_no_auto_retry" -> "应用重启前该提醒仍在生成中，为防重复未自动重试。"
    "interrupted_before_dispatch_no_auto_retry" -> "提醒尚未进入生成前被中断，为防重复未自动重试。"
    else -> reason
}

internal data class SentinelPanelOutcomeDisplay(
    val outcomeLabel: String?,
    val outcomeValue: String?,
    val errorLabel: String?,
    val errorValue: String?,
    val failureLabel: String?,
    val failureValue: String?,
)

internal fun orbisSentinelDecisionOutcomeCodeLabel(code: String): String = when (code) {
    "proactive_autonomous_pat" -> "仅发送无声轻拍，未打扰聊天"
    "proactive_autonomous_quiet" -> "本次保持安静，未发消息"
    "pat_empty_receipt_no_write" -> "模型未产生轻拍动作，未写入"
    "pat_target_deleted" -> "目标会话已不存在，未写入"
    "pat_target_owner_changed" -> "目标会话归属已变化，未写入"
    "pat_target_concurrent_edit" -> "判断期间会话有新变更，未写入"
    "proactive_target_conversation_missing" -> "目标会话已不存在或归属变化"
    "proactive_session_not_synced" -> "活跃会话尚未同步或有未落盘变动"
    "proactive_target_fingerprint_unavailable" -> "当前无法确认会话快照或模型配置"
    "proactive_context_changed_during_judgment" -> "判断期间会话内容或设置已变化"
    "proactive_rule_changed_during_judgment" -> "判断期间规则或总开关已变化"
    "proactive_timeout_or_cancelled" -> "本次判断已超时或取消，未写入"
    "pre_judgment_conversation_missing" -> "判断前目标会话不存在或归属变化"
    "pre_judgment_fingerprint_unavailable" -> "判断前无法确认会话快照或模型配置"
    "pre_judgment_chat_busy_or_blocked" -> "判断前会话正忙或处于保护暂停状态"
    "pre_judgment_presence_active" -> "判断前人类仍停留在聊天窗口内"
    "pre_judgment_rule_inactive" -> "判断前规则或总开关已停用"
    "post_judgment_context_changed" -> "判断完成后会话上下文已变化，放弃投递"
    "post_judgment_rule_changed" -> "判断完成后规则或总开关已变化，放弃投递"
    "decision_gateway_scope_conflict" -> me.rerere.rikkahub.service.GATEWAY_SCOPE_CONFLICT_GUIDANCE
    "decision_gateway_unsettled" -> "判断时网关请求尚未确认结束。若此窗口仍显示「旧状态核对」，请在回复结束后点「恢复后续哨兵」"
    "decision_mixed_queue_pause_protected",
    "decision_queue_pause_protected",
    "decision_memory_queue_paused" -> "会话当前处于队列暂停保护状态"
    "decision_fresh_human_only",
    "decision_fresh_detached_not_idle_proof" -> "当前仅允许人类主动续聊，不自动触发"
    "decision_reply_in_progress",
    "decision_continuation_busy",
    "decision_save_in_progress",
    "decision_human_input_first",
    "decision_tool_pending" -> "会话正在处理回复、保存、工具或人类输入"
    else -> "本次未投递"
}

internal fun formatSentinelDecisionOutcomeSummary(outcome: OrbisSentinelDecisionOutcome): String =
    "${outcome.kind.label} · ${orbisSentinelDecisionOutcomeCodeLabel(outcome.code)}（${outcome.code}）\n${orbisEventReceivedTime(outcome.atMs)}"

internal fun formatSentinelDiagnosticDisplay(diag: me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelDiagnostic): String {
    val detailSuffix = diag.detailCode?.let { code ->
        val label = me.rerere.rikkahub.data.orbis.sentinel.sentinelDiagnosticDetailLabel(code)
        if (label != null) "（$label / $code）" else "（$code）"
    } ?: ""
    return "${diag.stage.label} · ${diag.code}$detailSuffix\n${diag.stage.location} · ${orbisEventReceivedTime(diag.atMs)}"
}

internal fun sentinelExecutionOutcomeDisplay(record: OrbisSentinelExecution): SentinelPanelOutcomeDisplay {
    val outcome = record.decisionOutcome
    val diag = record.diagnostic
    return SentinelPanelOutcomeDisplay(
        outcomeLabel = if (outcome != null) "判断结果" else null,
        outcomeValue = outcome?.let(::formatSentinelDecisionOutcomeSummary),
        errorLabel = if (record.detail != null) "执行说明" else null,
        errorValue = record.detail,
        failureLabel = if (diag != null) "失败阶段（非根因）" else null,
        failureValue = diag?.let(::formatSentinelDiagnosticDisplay),
    )
}

internal fun sentinelRuleOutcomeDisplay(rule: OrbisSentinelRule): SentinelPanelOutcomeDisplay {
    val outcome = rule.lastDecisionOutcome
    val diag = rule.lastDiagnostic
    val isNormalAutonomous = outcome?.kind == SentinelDecisionOutcomeKind.AUTONOMOUS_PAT ||
        outcome?.kind == SentinelDecisionOutcomeKind.AUTONOMOUS_QUIET ||
        rule.lastError in setOf("refusable_pat_only", "proactive_no_action", "refusable_no_action")
    return SentinelPanelOutcomeDisplay(
        outcomeLabel = if (outcome != null) "最近判断结果" else null,
        outcomeValue = outcome?.let(::formatSentinelDecisionOutcomeSummary),
        errorLabel = if (rule.lastError != null) if (isNormalAutonomous) "最近执行说明" else "最近错误" else null,
        errorValue = rule.lastError,
        failureLabel = if (diag != null) "最近失败阶段（非根因）" else null,
        failureValue = diag?.let(::formatSentinelDiagnosticDisplay),
    )
}

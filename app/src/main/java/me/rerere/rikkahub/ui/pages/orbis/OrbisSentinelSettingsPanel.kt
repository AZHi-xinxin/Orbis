package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.orbis.pat.OrbisWakeupDecisionStore
import me.rerere.rikkahub.data.orbis.pat.WakeupWeeklySummary
import me.rerere.rikkahub.data.orbis.sentinel.OrbisWakeupRefusalMode
import me.rerere.rikkahub.data.orbis.sentinel.wakeupRefusalModeLabel
import me.rerere.rikkahub.ui.context.LocalNavController
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinels
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.GatewayConflictReview
import me.rerere.rikkahub.service.GatewayReviewCheck
import me.rerere.rikkahub.service.QueueRecoveryPhase
import me.rerere.rikkahub.service.UnsupportedGatewayRoute
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private data class PendingUnsupportedGatewayReview(
    val conversationId: String,
    val routes: List<UnsupportedGatewayRoute>,
    val conflictReview: GatewayConflictReview? = null,
    val conflictChecked: Set<Int> = emptySet(),
    val acknowledgedLocalHoldReason: String? = null,
)

/** Opening this host reads state only. Only an explicit human master click can change configuration. */
@Composable
internal fun OrbisSentinelSettingsPanel() {
    val navigator = LocalNavController.current
    val context = LocalContext.current.applicationContext
    val opened = remember(context) { runCatching { OrbisSentinels.open(context) } }
    val sentinels = opened.getOrNull()
    if (sentinels == null) {
        Text("哨兵状态读取失败；未重置规则，也未更改总开关。请重新打开此页或检查本地存储。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        return
    }
    val settingsStore = koinInject<SettingsStore>()
    val repository = koinInject<ConversationRepository>()
    val chat = koinInject<ChatService>()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val state by sentinels.rules.state.collectAsStateWithLifecycle()
    val runtime by sentinels.runtimeState.collectAsStateWithLifecycle()
    val inbox by chat.orbisEvents.inbox.state.collectAsStateWithLifecycle()
    val targetIds = remember(state.rules, inbox.bindings) {
        (state.rules.map { it.conversationId } + inbox.bindings.values.map { it.conversationId }).distinct()
    }
    val ruleAssistantIds = remember(state.rules) { state.rules.map { it.assistantId }.distinct() }
    var primaryConversationByAssistant by remember { mutableStateOf(emptyMap<String, String>()) }
    var conversationNames by remember { mutableStateOf(emptyMap<String, String>()) }
    var deletedConversationIds by remember { mutableStateOf(emptySet<String>()) }
    var saving by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var migratingAssistantId by remember { mutableStateOf<String?>(null) }
    var migrationNotice by remember { mutableStateOf<String?>(null) }
    var switchingProfile by remember { mutableStateOf(false) }
    var profileNotice by remember { mutableStateOf<String?>(null) }
    var cleaningRules by remember { mutableStateOf(false) }
    var cleanupNotice by remember { mutableStateOf<String?>(null) }
    var addressSaving by remember { mutableStateOf(false) }
    var addressNotice by remember { mutableStateOf<String?>(null) }
    var recoveryConversationIds by remember { mutableStateOf(emptySet<String>()) }
    var recoveryReasonLabels by remember { mutableStateOf(emptyMap<String, List<String>>()) }
    var recoveryNotices by remember { mutableStateOf(emptyMap<String, String>()) }
    var recoveryNoticeResolved by remember { mutableStateOf(emptySet<String>()) }
    var recoveringConversationId by remember { mutableStateOf<String?>(null) }
    var pendingReview by remember { mutableStateOf<GatewayConflictReview?>(null) }
    var pendingReviewLocalHoldReason by remember { mutableStateOf<String?>(null) }
    var pendingReviewLocalHoldLabels by remember { mutableStateOf<List<String>>(emptyList()) }
    var pendingLocalHoldReview by remember {
        mutableStateOf<Pair<String, ChatService.FutureAutomaticWakeRecoveryInspection>?>(null)
    }
    var pendingUnsupportedReview by remember { mutableStateOf<PendingUnsupportedGatewayReview?>(null) }
    var resumeRefreshTick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeRefreshTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val scope = rememberCoroutineScope()
    // A blocked judgment can update the rule without creating an inbox event.
    val decisionOutcomes = remember(state.rules) { state.rules.map { it.lastDecisionOutcome } }
    LaunchedEffect(targetIds, decisionOutcomes, inbox.events, recoveringConversationId, resumeRefreshTick) {
        if (recoveringConversationId == null) {
            val inspections = withContext(Dispatchers.IO) {
                targetIds.associateWith { id ->
                    runCatching { chat.inspectFutureAutomaticWakeRecovery(Uuid.parse(id)) }
                        .getOrElse {
                            ChatService.FutureAutomaticWakeRecoveryInspection(
                                needed = true,
                                reasonLabels = listOf("保护记录暂时不可读，请检查本机存储"),
                            )
                        }
                }
            }
            val nextRecoveryIds = inspections.filterValues { it.needed }.keys
            recoveryConversationIds = nextRecoveryIds
            recoveryReasonLabels = inspections.filterValues { it.needed && it.reasonLabels.isNotEmpty() }
                .mapValues { it.value.reasonLabels }
            // Drop stale success notices for conversations that need recovery again or left targetIds.
            val staleResolvedIds = recoveryNoticeResolved.filter { it in nextRecoveryIds || it !in targetIds }.toSet()
            if (staleResolvedIds.isNotEmpty()) {
                recoveryNoticeResolved = recoveryNoticeResolved - staleResolvedIds
                recoveryNotices = recoveryNotices - staleResolvedIds
            }
            val removedTargets = recoveryNotices.keys - targetIds.toSet()
            if (removedTargets.isNotEmpty()) {
                recoveryNotices = recoveryNotices - removedTargets
            }
            pendingReview?.let { current ->
                val reviewId = current.conversationId.toString()
                val live = inspections[reviewId]
                if (live == null || !live.needed || live.explicitLocalHoldReason != pendingReviewLocalHoldReason) {
                    pendingReview = null
                    pendingReviewLocalHoldReason = null
                    pendingReviewLocalHoldLabels = emptyList()
                }
            }
            pendingLocalHoldReview?.let { (reviewId, captured) ->
                val live = inspections[reviewId]
                if (live == null || !live.needed || live.explicitLocalHoldReason != captured.explicitLocalHoldReason) {
                    pendingLocalHoldReview = null
                }
            }
            pendingUnsupportedReview?.let { captured ->
                val live = inspections[captured.conversationId]
                if (live == null || !live.needed || live.explicitLocalHoldReason != captured.acknowledgedLocalHoldReason) {
                    pendingUnsupportedReview = null
                }
            }
        }
    }
    LaunchedEffect(ruleAssistantIds) {
        primaryConversationByAssistant = withContext(Dispatchers.IO) {
            ruleAssistantIds.mapNotNull { assistantId ->
                try {
                    // Prefer the most recently updated non-consultation window (not a stale pinned conversation).
                    val primary = repository.getConversationsOfAssistant(Uuid.parse(assistantId)).first()
                        .maxByOrNull { it.updateAt }
                    primary?.let { assistantId to it.id.toString() }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            }.toMap()
        }
    }
    val allConversationIds = remember(targetIds, primaryConversationByAssistant) {
        (targetIds + primaryConversationByAssistant.values).distinct()
    }
    LaunchedEffect(allConversationIds, resumeRefreshTick) {
        val loaded = withContext(Dispatchers.IO) {
            val names = mutableMapOf<String, String>()
            val deleted = mutableSetOf<String>()
            allConversationIds.forEach { id ->
                try {
                    val conv = repository.getConversationById(Uuid.parse(id))
                    if (conv != null) {
                        names[id] = conv.title.ifBlank { "未命名会话" }
                    } else {
                        deleted += id
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
            }
            names to deleted
        }
        conversationNames = loaded.first
        deletedConversationIds = loaded.second
    }
    fun recover(
        id: String,
        review: GatewayConflictReview? = null,
        checked: Set<Int> = emptySet(),
        acknowledgedLocalHoldReason: String? = null,
        unsupportedAck: PendingUnsupportedGatewayReview? = null,
    ) {
        if (saving || recoveringConversationId != null || id !in recoveryConversationIds ||
            id !in targetIds
        ) return
        if (unsupportedAck != null) {
            if (pendingUnsupportedReview !== unsupportedAck || unsupportedAck.conversationId != id) return
        } else if (pendingReview !== review) {
            return
        }
        val effectiveReview = unsupportedAck?.conflictReview ?: review
        val effectiveChecked = unsupportedAck?.conflictChecked ?: checked
        val effectiveLocalHoldReason = unsupportedAck?.acknowledgedLocalHoldReason ?: acknowledgedLocalHoldReason
        val acknowledgedUnsupportedFingerprints = unsupportedAck?.routes
            ?.map { it.fingerprint }?.filter { it.isNotBlank() }?.toSet().orEmpty()
        if (effectiveReview != null && (effectiveReview.conversationId.toString() != id || !effectiveReview.fullyChecked(effectiveChecked))) return
        pendingReview = null
        pendingReviewLocalHoldReason = null
        pendingReviewLocalHoldLabels = emptyList()
        pendingLocalHoldReview = null
        pendingUnsupportedReview = null
        recoveringConversationId = id
        recoveryNotices = recoveryNotices - id
        recoveryNoticeResolved = recoveryNoticeResolved - id
        scope.launch {
            var submitted = false
            try {
                val conversationId = Uuid.parse(id)
                if (effectiveReview == null && unsupportedAck == null) {
                    val inspection = withContext(Dispatchers.IO) {
                        chat.inspectFutureAutomaticWakeRecovery(conversationId)
                    }
                    when (val candidate = chat.gatewayConflictReview(conversationId)) {
                        GatewayReviewCheck.NoConflict -> Unit
                        is GatewayReviewCheck.Blocked -> {
                            recoveryNotices = recoveryNotices + (id to candidate.message)
                            recoveryNoticeResolved = recoveryNoticeResolved - id
                            return@launch
                        }
                        is GatewayConflictReview -> {
                            if (candidate.conversationId != conversationId || candidate.rows.isEmpty() ||
                                candidate.rows.any { it.isBlank() }
                            ) {
                                recoveryNotices = recoveryNotices + (id to "连接明细尚未就绪，请稍后重新核对。")
                                recoveryNoticeResolved = recoveryNoticeResolved - id
                            } else {
                                pendingReview = candidate
                                pendingReviewLocalHoldReason = inspection.explicitLocalHoldReason
                                pendingReviewLocalHoldLabels = if (inspection.explicitLocalHoldReason != null) {
                                    inspection.reasonLabels.ifEmpty {
                                        listOfNotNull(me.rerere.rikkahub.service.automaticWakeHoldReasonLabel(inspection.explicitLocalHoldReason))
                                    }
                                } else emptyList()
                            }
                            return@launch
                        }
                    }
                    if (effectiveLocalHoldReason == null && inspection.explicitLocalHoldReason != null) {
                        pendingLocalHoldReview = id to inspection
                        return@launch
                    }
                }
                // Finish the explicit acknowledgement even if the settings page closes.
                submitted = true
                val result = withContext(NonCancellable) {
                    if (effectiveReview == null) {
                        chat.recoverFutureAutomaticWakes(
                            conversationId = conversationId,
                            acknowledgedLocalHoldReason = effectiveLocalHoldReason,
                            acknowledgedUnsupportedFingerprints = acknowledgedUnsupportedFingerprints,
                        )
                    } else {
                        chat.recoverReviewedGatewayConflict(
                            review = effectiveReview,
                            checked = effectiveChecked,
                            acknowledgedLocalHoldReason = effectiveLocalHoldReason,
                            acknowledgedUnsupportedFingerprints = acknowledgedUnsupportedFingerprints,
                        )
                    }
                }
                recoveryNotices = recoveryNotices + (id to result.message)
                if (result.phase == QueueRecoveryPhase.SUCCESS) {
                    recoveryNoticeResolved = recoveryNoticeResolved + id
                    recoveryConversationIds = recoveryConversationIds - id
                    recoveryReasonLabels = recoveryReasonLabels - id
                } else {
                    recoveryNoticeResolved = recoveryNoticeResolved - id
                    if (result.phase == QueueRecoveryPhase.PENDING &&
                        result.unsupportedGatewayRoutes.isNotEmpty() &&
                        acknowledgedUnsupportedFingerprints.isEmpty()
                    ) {
                        pendingUnsupportedReview = PendingUnsupportedGatewayReview(
                            conversationId = id,
                            routes = result.unsupportedGatewayRoutes,
                            conflictReview = effectiveReview,
                            conflictChecked = effectiveChecked,
                            acknowledgedLocalHoldReason = effectiveLocalHoldReason,
                        )
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                val message = if (submitted) "恢复结果尚未确认，请稍后重新检查投递状态。"
                    else "暂时无法读取旧连接，请稍后重新核对。"
                recoveryNotices = recoveryNotices + (id to message)
                recoveryNoticeResolved = recoveryNoticeResolved - id
            } finally { recoveringConversationId = null }
        }
    }
    pendingReview?.let { review ->
        val id = review.conversationId.toString()
        val capturedLocalHold = pendingReviewLocalHoldReason
        val capturedLocalLabels = pendingReviewLocalHoldLabels
        GatewayConflictDialog(
            conversationName = conversationNames[id] ?: "固定会话",
            rows = review.rows,
            ready = id in targetIds && id in recoveryConversationIds && !saving && recoveringConversationId == null,
            localHoldReasonLabels = capturedLocalLabels,
            requireLocalHoldAck = capturedLocalHold != null,
            onConfirm = { checked -> recover(id, review, checked, acknowledgedLocalHoldReason = capturedLocalHold) },
            onDismiss = {
                if (pendingReview === review) {
                    pendingReview = null
                    pendingReviewLocalHoldReason = null
                    pendingReviewLocalHoldLabels = emptyList()
                }
            },
        )
    }
    pendingLocalHoldReview?.let { (id, inspection) ->
        val holdReason = inspection.explicitLocalHoldReason
        if (holdReason != null) {
            LocalAutomaticHoldReviewDialog(
                conversationName = conversationNames[id] ?: "固定会话",
                reasonLabels = inspection.reasonLabels.ifEmpty {
                    listOfNotNull(me.rerere.rikkahub.service.automaticWakeHoldReasonLabel(holdReason))
                },
                hasTransportHold = inspection.hasTransportHold,
                ready = id in targetIds && id in recoveryConversationIds && !saving && recoveringConversationId == null,
                onConfirm = { recover(id, acknowledgedLocalHoldReason = holdReason) },
                onDismiss = { if (pendingLocalHoldReview?.first == id) pendingLocalHoldReview = null },
            )
        }
    }
    pendingUnsupportedReview?.let { captured ->
        val id = captured.conversationId
        UnsupportedGatewayRoutesDialog(
            conversationName = conversationNames[id] ?: "固定会话",
            routes = captured.routes,
            ready = id in targetIds && id in recoveryConversationIds && !saving && recoveringConversationId == null,
            onConfirm = { recover(id, unsupportedAck = captured) },
            onDismiss = { if (pendingUnsupportedReview === captured) pendingUnsupportedReview = null },
        )
    }
    ExternalWakeDisplayPanel()
    OrbisWakeupRefusalPolicyCard(
        assistants = settings.assistants,
        currentAssistantId = settings.assistantId,
        loadWeeklySummary = { assistantId ->
            withContext(Dispatchers.IO) {
                runCatching { OrbisWakeupDecisionStore.open(context).weeklySummary(assistantId) }
                    .getOrDefault(WakeupWeeklySummary(0, 0, 0))
            }
        },
        onSelectMode = { assistantId, mode ->
            scope.launch {
                runCatching {
                    withContext(NonCancellable) {
                        settingsStore.update { latest ->
                            latest.copy(assistants = latest.assistants.map { a ->
                                if (a.id == assistantId) a.copy(wakeupRefusalMode = mode) else a
                            })
                        }
                    }
                }
            }
        },
    )
    OrbisSentinelPanel(
        state = state,
        addressSaving = addressSaving,
        addressNotice = addressNotice,
        onSaveAddress = { enabled, name ->
            if (!addressSaving) {
                addressSaving = true
                addressNotice = null
                scope.launch {
                    try {
                        withContext(NonCancellable + Dispatchers.IO) { sentinels.rules.setHumanAddress(enabled, name) }
                        addressNotice = if (enabled) "已保存，后续通知使用新称呼。" else "已恢复默认；AI 的单条称呼设置仍保留。"
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { addressNotice = "保存未确认，请重新打开核对；未重置规则。" }
                    finally { addressSaving = false }
                }
            }
        },
        assistantNames = settings.assistants.associate { it.id.toString() to it.name.ifBlank { "未命名 AI" } },
        conversationNames = conversationNames,
        inbox = inbox,
        runtimeRunning = runtime.running,
        runtimeError = runtime.error,
        // No inferred ownership: receiving an old sender's event is not proof of migration.
        legacyOwned = false,
        saving = saving,
        notice = notice,
        recoveryConversationIds = recoveryConversationIds,
        deletedRecoveryConversationIds = deletedConversationIds.intersect(recoveryConversationIds),
        recoveryReasonLabels = recoveryReasonLabels,
        recoveryNotices = recoveryNotices,
        recoveryNoticeResolved = recoveryNoticeResolved,
        recoveringConversationId = recoveringConversationId,
        onRecoverFutureAutomaticWakes = { id -> recover(id) },
        onClearDeletedConversationRecovery = { id ->
            if (!saving && recoveringConversationId == null && id in recoveryConversationIds && id in deletedConversationIds) {
                recoveringConversationId = id
                recoveryNotices = recoveryNotices - id
                recoveryNoticeResolved = recoveryNoticeResolved - id
                scope.launch {
                    try {
                        val result = withContext(NonCancellable) {
                            chat.clearDeletedConversationProtectionRecords(Uuid.parse(id))
                        }
                        recoveryNotices = recoveryNotices + (id to result.message)
                        if (result.phase == QueueRecoveryPhase.SUCCESS) {
                            recoveryNoticeResolved = recoveryNoticeResolved + id
                            recoveryConversationIds = recoveryConversationIds - id
                            recoveryReasonLabels = recoveryReasonLabels - id
                        } else {
                            recoveryNoticeResolved = recoveryNoticeResolved - id
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        recoveryNotices = recoveryNotices + (id to "清理未确认完成，请稍后刷新核对。")
                        recoveryNoticeResolved = recoveryNoticeResolved - id
                    } finally {
                        recoveringConversationId = null
                    }
                }
            }
        },
        onHumanMasterChange = { enabled ->
            if (!saving && recoveringConversationId == null && pendingReview == null &&
                pendingLocalHoldReview == null && pendingUnsupportedReview == null
            ) {
                saving = true
                notice = null
                scope.launch {
                    try {
                        withContext(NonCancellable + Dispatchers.IO) { sentinels.setHumanEnabled(enabled) }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) {
                        notice = "总开关操作未确认完成，请核对实际开关与运行状态；没有创建或修改任何规则。"
                    } finally { saving = false }
                }
            }
        },
        primaryConversationByAssistant = primaryConversationByAssistant,
        migratingAssistantId = migratingAssistantId,
        migrationNotice = migrationNotice,
        onMigrateStaleRulesToPrimary = { assistantId, targetConversationId, ruleIds ->
            if (!saving && migratingAssistantId == null && recoveringConversationId == null && !switchingProfile) {
                migratingAssistantId = assistantId
                migrationNotice = null
                scope.launch {
                    try {
                        val moved = withContext(NonCancellable + Dispatchers.IO) {
                            sentinels.rebindRulesToConversation(assistantId, targetConversationId, ruleIds)
                        }
                        val targetName = conversationNames[targetConversationId] ?: "当前主窗"
                        migrationNotice = if (moved > 0) "已将 $moved 条旧窗口哨兵迁回「$targetName」（原文、启停与历史已保留，旧事件不补发）。"
                        else "没有需要迁移的规则，原配置保持不变。"
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) {
                        migrationNotice = "迁移未确认完成，请刷新核对规则目标；未删除任何规则。"
                    } finally { migratingAssistantId = null }
                }
            }
        },
        switchingProfile = switchingProfile,
        profileNotice = profileNotice,
        onSwitchProfileGroup = { assistantId, groupName ->
            if (!saving && !switchingProfile && migratingAssistantId == null && recoveringConversationId == null) {
                switchingProfile = true
                profileNotice = null
                scope.launch {
                    try {
                        val res = withContext(NonCancellable + Dispatchers.IO) {
                            sentinels.switchProfileGroup(assistantId, groupName)
                        }
                        profileNotice = if (!res.switched) {
                            val expiredHint = if (res.skippedExpiredOnceIds.isNotEmpty()) {
                                "（含 ${res.skippedExpiredOnceIds.size} 条已过期的一次性预约）"
                            } else ""
                            "未切换：套组「${res.activeGroup}」没有可启用的有效哨兵$expiredHint，原生效方案保持不变。"
                        } else {
                            val skippedNote = if (res.skippedExpiredOnceIds.isNotEmpty()) {
                                "；另有 ${res.skippedExpiredOnceIds.size} 条已过期的一次性预约保持停用"
                            } else ""
                            "已切到「${res.activeGroup}」：启用 ${res.enabledCount} 条、停用其他套组 ${res.disabledCount} 条（未分组规则保持不变$skippedNote）。"
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) {
                        profileNotice = "套组切换未确认完成，请刷新核对规则启停状态。"
                    } finally { switchingProfile = false }
                }
            }
        },
        onAutoCleanCompletedOnceChange = { enabled ->
            if (!saving && !cleaningRules && recoveringConversationId == null) {
                cleaningRules = true
                cleanupNotice = null
                scope.launch {
                    try {
                        withContext(NonCancellable + Dispatchers.IO) { sentinels.setAutoCleanCompletedOnce(enabled) }
                        cleanupNotice = if (enabled) "已开启：后续一次性哨兵触发入箱后将自动移除（保留执行历史）。"
                        else "已关闭：后续一次性哨兵触发后保持停用留在列表中。"
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) {
                        cleanupNotice = "设置保存未确认，请刷新核对。"
                    } finally { cleaningRules = false }
                }
            }
        },
        cleaningRules = cleaningRules,
        cleanupNotice = cleanupNotice,
        onDeleteRulesBatch = { ruleIds ->
            if (!saving && !cleaningRules && !switchingProfile && migratingAssistantId == null && recoveringConversationId == null) {
                cleaningRules = true
                cleanupNotice = null
                scope.launch {
                    try {
                        val removed = withContext(NonCancellable + Dispatchers.IO) {
                            sentinels.deleteRulesBatch(ruleIds)
                        }
                        cleanupNotice = if (removed > 0) "已移除 $removed 条旧哨兵规则（执行记录与送达历史已保留）。"
                        else "没有可移除的规则，原有配置保持不变。"
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) {
                        cleanupNotice = "批量清理未确认完成，请刷新核对规则列表。"
                    } finally { cleaningRules = false }
                }
            }
        },
    )
    TextButton(onClick = { navigator.navigate(Screen.SettingWeb) }) { Text("StackChan 设备接入与接收状态") }
    OrbisSentinelHistoryPanel(state, inbox, sentinels, chat)
}

/**
 * Per-assistant human 3-tier wakeup refusal selector & 3-column weekly summary (14581 §4, 14586 §7, 14588 §2).
 * Human sees ONLY aggregated weekly counts (spoke / pat / quiet), never individual private decisions.
 */
@Composable
private fun OrbisWakeupRefusalPolicyCard(
    assistants: List<me.rerere.rikkahub.data.model.Assistant>,
    currentAssistantId: Uuid,
    loadWeeklySummary: suspend (String) -> WakeupWeeklySummary,
    onSelectMode: (Uuid, OrbisWakeupRefusalMode) -> Unit,
) {
    if (assistants.isEmpty()) return
    var selectedId by remember(assistants, currentAssistantId) {
        mutableStateOf(assistants.firstOrNull { it.id == currentAssistantId }?.id ?: assistants.first().id)
    }
    val selected = assistants.firstOrNull { it.id == selectedId } ?: assistants.first()
    var weekly by remember(selected.id) { mutableStateOf(WakeupWeeklySummary(0, 0, 0)) }
    LaunchedEffect(selected.id) {
        weekly = loadWeeklySummary(selected.id.toString())
    }
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp).testTag("wakeup-refusal-policy-card"),
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("唤醒后可拒绝（按助手设置）", style = MaterialTheme.typography.titleSmall)
            Text(
                "作用于约定唤醒、刚解锁与你拍一拍 AI；身体驱动维持原有自主机制。此设置仅由人类调整，AI 可读不可改。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (assistants.size > 1) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    assistants.take(6).forEach { a ->
                        FilterChip(
                            selected = a.id == selected.id,
                            onClick = { selectedId = a.id },
                            label = { Text(a.name.ifBlank { "未命名 AI" }, maxLines = 1) },
                        )
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val options = listOf(
                    Triple(
                        OrbisWakeupRefusalMode.MUST_REPLY,
                        "必须回复（默认）",
                        "唤醒后一律正常行动，没有隐藏判断，与原行为完全一致。",
                    ),
                    Triple(
                        OrbisWakeupRefusalMode.PAT_OR_REPLY,
                        "可以只拍一拍",
                        "进入隐藏判断，可在正常说话或静默拍一拍中二选一，不能直接安静忽略。",
                    ),
                    Triple(
                        OrbisWakeupRefusalMode.CAN_REFUSE,
                        "可以拒绝",
                        "AI 可能选择不回复，每周汇总里能看到次数；AI 自设的强制底线仅在此档生效。",
                    ),
                )
                options.forEach { (mode, title, desc) ->
                    val chosen = selected.wakeupRefusalMode == mode
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = if (chosen) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                        else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(
                            1.dp,
                            if (chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                        ),
                        modifier = Modifier.fillMaxWidth()
                            .testTag("wakeup-mode-${mode.name.lowercase()}")
                            .clickable { onSelectMode(selected.id, mode) },
                    ) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = if (chosen) "● $title" else "○ $title",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal,
                            )
                            Text(
                                text = desc,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            // Weekly 3-column summary (spoke / pat / quiet)
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth().testTag("wakeup-weekly-summary"),
            ) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "${selected.name.ifBlank { "当前 AI" }} · 近 7 天唤醒汇总（当前档位：${wakeupRefusalModeLabel(selected.wakeupRefusalMode)}）",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("${weekly.spokeCount}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text("说了几次", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("${weekly.patCount}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text("拍了几次", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("${weekly.quietCount}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text("安静了几次", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

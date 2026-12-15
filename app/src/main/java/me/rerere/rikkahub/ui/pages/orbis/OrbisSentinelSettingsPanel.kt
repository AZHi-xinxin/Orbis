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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinels
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.QueueRecoveryPhase
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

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
    var conversationNames by remember { mutableStateOf(emptyMap<String, String>()) }
    var saving by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var addressSaving by remember { mutableStateOf(false) }
    var addressNotice by remember { mutableStateOf<String?>(null) }
    var recoveryConversationIds by remember { mutableStateOf(emptySet<String>()) }
    var recoveryNotices by remember { mutableStateOf(emptyMap<String, String>()) }
    var recoveringConversationId by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(targetIds, inbox.events, recoveringConversationId) {
        if (recoveringConversationId == null) {
            recoveryConversationIds = withContext(Dispatchers.IO) {
                targetIds.filter { id ->
                    runCatching { chat.futureAutomaticWakeRecoveryNeeded(Uuid.parse(id)) }.getOrDefault(true)
                }.toSet()
            }
        }
    }
    LaunchedEffect(targetIds) {
        conversationNames = withContext(Dispatchers.IO) {
            targetIds.mapNotNull { id ->
                try {
                    repository.getConversationById(Uuid.parse(id))?.let { id to it.title.ifBlank { "未命名会话" } }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            }.toMap()
        }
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
        recoveryNotices = recoveryNotices,
        recoveringConversationId = recoveringConversationId,
        onRecoverFutureAutomaticWakes = { id ->
            if (!saving && recoveringConversationId == null && id in recoveryConversationIds) {
                recoveringConversationId = id
                recoveryNotices = recoveryNotices - id
                scope.launch {
                    try {
                        // A deliberate one-tap acknowledgement must finish even if the page closes.
                        val result = withContext(NonCancellable) {
                            chat.recoverFutureAutomaticWakes(Uuid.parse(id))
                        }
                        recoveryNotices = recoveryNotices + (id to result.message)
                        if (result.phase == QueueRecoveryPhase.SUCCESS) {
                            recoveryConversationIds = recoveryConversationIds - id
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) {
                        recoveryNotices = recoveryNotices + (id to "恢复结果尚未确认，原记录仍保留；没有补发旧提醒。请稍后重新检查。")
                    } finally { recoveringConversationId = null }
                }
            }
        },
        onHumanMasterChange = { enabled ->
            if (!saving && recoveringConversationId == null) {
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

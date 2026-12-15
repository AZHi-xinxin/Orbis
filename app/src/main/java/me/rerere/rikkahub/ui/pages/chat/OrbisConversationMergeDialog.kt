package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Pin
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.orbis.ConversationMergeRollbackSummary
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid

private val mergeTimeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

internal data class MergeWindowInspection(
    val conversationId: Uuid,
    val messageNodeCount: Int,
    val enabledSentinelCount: Int,
    val hasCompactionSummary: Boolean,
)

/**
 * Step 1 picker (when triggered from a single window's long-press menu):
 * choose the second window under the same assistant to merge with [anchor].
 */
@Composable
internal fun OrbisMergeTargetPickerDialog(
    anchor: Conversation,
    candidates: List<Conversation>,
    loading: Boolean,
    onSelect: (Conversation) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = OrbisTheme.colors
    var query by remember { mutableStateOf("") }
    val filtered = remember(candidates, query) {
        val q = query.trim()
        if (q.isEmpty()) candidates
        else candidates.filter { it.title.ifBlank { "未命名窗口" }.contains(q, ignoreCase = true) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择要合并的另一个窗口") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "已选定「${anchor.title.ifBlank { "未命名窗口" }}」，再选一个同一助手下的窗口（下一步可自由切换主/被合并窗）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.mutedInk,
                )
                if (candidates.size > 4) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("按窗口名称筛选…", fontSize = 12.sp) },
                        shape = RoundedCornerShape(12.dp),
                    )
                }
                when {
                    loading -> {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp))
                        }
                    }
                    filtered.isEmpty() -> {
                        Text(
                            text = if (candidates.isEmpty()) {
                                "当前助手下没有其他可合并的普通窗口（可先从其他助手将窗口移至此助手）。"
                            } else {
                                "没有匹配“$query”的窗口。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.mutedInk,
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    }
                    else -> {
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(filtered, key = { it.id.toString() }) { candidate ->
                                Surface(
                                    onClick = { onSelect(candidate) },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(12.dp),
                                    color = colors.panel,
                                    border = BorderStroke(1.dp, colors.border),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        if (candidate.isPinned) {
                                            Icon(
                                                HugeIcons.Pin,
                                                contentDescription = null,
                                                modifier = Modifier.size(14.dp),
                                                tint = colors.accent,
                                            )
                                        }
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                text = candidate.title.ifBlank { "未命名窗口" },
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = "更新于 ${candidate.updateAt.atZone(ZoneId.systemDefault()).format(mergeTimeFormatter)}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.mutedInk,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/**
 * Step 2 confirmation dialog:
 * - Shows Primary vs Secondary window with a 1-tap swap button.
 * - Shows sentinel pause checkbox (greyed-out/disabled when Secondary has 0 enabled sentinels).
 * - Shows optional history-only backup checkbox for Primary.
 */
@Composable
internal fun OrbisConversationMergeDialog(
    initialPrimary: Conversation,
    initialSecondary: Conversation,
    inspectWindow: suspend (Conversation) -> MergeWindowInspection,
    inspectSharedPrefixCount: suspend (Conversation, Conversation) -> Int = { _, _ -> 0 },
    merging: Boolean,
    errorMessage: String?,
    onClearError: () -> Unit,
    onConfirmMerge: (
        primary: Conversation,
        secondary: Conversation,
        stopSecondarySentinels: Boolean,
        backupPrimaryHistoryOnly: Boolean,
        onlyNewBranchMessages: Boolean,
    ) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = OrbisTheme.colors
    var primary by remember(initialPrimary.id, initialSecondary.id) { mutableStateOf(initialPrimary) }
    var secondary by remember(initialPrimary.id, initialSecondary.id) { mutableStateOf(initialSecondary) }
    var primaryInfo by remember(initialPrimary.id, initialSecondary.id) { mutableStateOf<MergeWindowInspection?>(null) }
    var secondaryInfo by remember(initialPrimary.id, initialSecondary.id) { mutableStateOf<MergeWindowInspection?>(null) }
    var sharedPrefixCount by remember(initialPrimary.id, initialSecondary.id) { mutableIntStateOf(0) }
    var loadingInfo by remember(initialPrimary.id, initialSecondary.id) { mutableStateOf(true) }

    var onlyNewBranchMessages by remember(initialPrimary.id, initialSecondary.id) { mutableStateOf(false) }
    var stopSecondarySentinels by remember(initialPrimary.id, initialSecondary.id) { mutableStateOf(false) }
    var backupPrimaryHistoryOnly by remember(initialPrimary.id, initialSecondary.id) { mutableStateOf(false) }

    LaunchedEffect(primary.id, secondary.id) {
        loadingInfo = true
        val pInfo = runCatching { inspectWindow(primary) }.getOrNull()
        val sInfo = runCatching { inspectWindow(secondary) }.getOrNull()
        val shared = runCatching { inspectSharedPrefixCount(primary, secondary) }.getOrDefault(0)
        primaryInfo = pInfo
        secondaryInfo = sInfo
        sharedPrefixCount = shared
        onlyNewBranchMessages = shared > 0
        if ((sInfo?.enabledSentinelCount ?: 0) <= 0) {
            stopSecondarySentinels = false
        }
        loadingInfo = false
    }

    val secondarySentinelCount = secondaryInfo?.enabledSentinelCount ?: 0
    val hasSecondarySentinels = secondarySentinelCount > 0
    val secondaryTotalCount = secondaryInfo?.messageNodeCount ?: 0
    val secondaryEmpty = secondaryInfo != null && secondaryTotalCount == 0
    val hasSharedPrefix = sharedPrefixCount > 0
    val newBranchNodeCount = (secondaryTotalCount - sharedPrefixCount).coerceAtLeast(0)
    val noNewBranchMessagesToMerge = hasSharedPrefix && onlyNewBranchMessages && newBranchNodeCount == 0

    AlertDialog(
        onDismissRequest = { if (!merging) onDismiss() },
        title = { Text("合并聊天窗口") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Primary window card
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = colors.tintedPanel,
                    border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.55f)),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = colors.accent,
                            ) {
                                Text(
                                    text = "主窗",
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                            Text(
                                text = primary.title.ifBlank { "未命名窗口" },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Text(
                            text = buildString {
                                append("保留原哨兵、提示词、世界书、ST 线程与全部设置")
                                primaryInfo?.let { append(" · 当前 ${it.messageNodeCount} 条消息") }
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.mutedInk,
                        )
                    }
                }

                // Swap button
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    OutlinedButton(
                        onClick = {
                            if (!merging) {
                                onClearError()
                                val oldPrimary = primary
                                primary = secondary
                                secondary = oldPrimary
                            }
                        },
                        enabled = !merging,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 34.dp).testTag("merge-swap-primary"),
                    ) {
                        Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("互换主窗 / 被合并窗", fontSize = 12.sp)
                    }
                }

                // Secondary window card
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = colors.panel,
                    border = BorderStroke(1.dp, colors.border),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = colors.sand,
                            ) {
                                Text(
                                    text = "被合并窗",
                                    color = colors.onSand,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                            Text(
                                text = secondary.title.ifBlank { "未命名窗口" },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Text(
                            text = buildString {
                                append("仅聊天记录按时间线并入主窗，原窗保留作存档，不携带其哨兵与设置")
                                secondaryInfo?.let { append(" · 共 ${it.messageNodeCount} 条消息") }
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.mutedInk,
                        )
                    }
                }

                if (primaryInfo?.hasCompactionSummary == true) {
                    Text(
                        text = "提示：主窗含压缩摘要，被合并窗中早于摘要时间的历史对话会自动并入摘要之前，保持上下文时间连贯。",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.indigo,
                    )
                }

                HorizontalDivider(color = colors.border)

                // Option 0: Only merge new branch messages (auto-checked when shared fork prefix detected)
                if (hasSharedPrefix) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !merging && !loadingInfo) {
                                onlyNewBranchMessages = !onlyNewBranchMessages
                            }
                            .padding(vertical = 2.dp)
                            .testTag("merge-only-new-branch-row"),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(
                            checked = onlyNewBranchMessages,
                            onCheckedChange = { if (!merging && !loadingInfo) onlyNewBranchMessages = it },
                            enabled = !merging && !loadingInfo,
                            modifier = Modifier.size(22.dp).testTag("merge-only-new-branch-checkbox"),
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "仅合并分叉后的新增消息",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = if (newBranchNodeCount > 0) {
                                    "检测到前 $sharedPrefixCount 条为共同分支前文；勾选后跳过共同前文，仅并入副窗新增的 $newBranchNodeCount 条记录，避免重复历史。"
                                } else {
                                    "被合并窗全部 $sharedPrefixCount 条消息均与主窗共享前文，分叉后暂无新增消息（可取消勾选按整窗合并，或点击上方“互换”）。"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (newBranchNodeCount > 0) colors.indigo else MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }

                // Option 1: Stop secondary's sentinels (greyed out / disabled if 0 sentinels)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(if (hasSecondarySentinels && !merging && !loadingInfo) 1f else 0.45f)
                        .clickable(enabled = hasSecondarySentinels && !merging && !loadingInfo) {
                            stopSecondarySentinels = !stopSecondarySentinels
                        }
                        .padding(vertical = 2.dp)
                        .testTag("merge-stop-secondary-sentinels-row"),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(
                        checked = hasSecondarySentinels && stopSecondarySentinels,
                        onCheckedChange = { checked ->
                            if (hasSecondarySentinels && !merging && !loadingInfo) {
                                stopSecondarySentinels = checked
                            }
                        },
                        enabled = hasSecondarySentinels && !merging && !loadingInfo,
                        modifier = Modifier.size(22.dp).testTag("merge-stop-secondary-sentinels-checkbox"),
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "合并并停止该原窗口哨兵",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = when {
                                loadingInfo -> "正在检查被合并窗口的哨兵绑定…"
                                hasSecondarySentinels -> "被合并窗口当前有 $secondarySentinelCount 条启用中的哨兵；勾选后停用，不勾选则继续保持开启。"
                                else -> "被合并窗口未绑定启用中的哨兵（无需停用）。"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.mutedInk,
                        )
                    }
                }

                // Option 2: Optional history-only backup of primary
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !merging) {
                            backupPrimaryHistoryOnly = !backupPrimaryHistoryOnly
                        }
                        .padding(vertical = 2.dp)
                        .testTag("merge-backup-primary-row"),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(
                        checked = backupPrimaryHistoryOnly,
                        onCheckedChange = { if (!merging) backupPrimaryHistoryOnly = it },
                        enabled = !merging,
                        modifier = Modifier.size(22.dp).testTag("merge-backup-primary-checkbox"),
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "同时备份合并前的主窗（仅聊天记录）",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "另存一份纯聊天记录备份窗，不复制哨兵、提示词等特殊设置；特殊设置仍保留在主窗。",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.mutedInk,
                        )
                    }
                }

                Text(
                    text = "合并后只要主窗还未产生新对话，可随时一键撤回本次合并；一旦产生新对话将无法撤回。",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.mutedInk,
                )

                if (secondaryEmpty) {
                    Text(
                        text = "被合并窗口当前没有聊天记录，无法合并（可点击上方“互换”调整方向）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                errorMessage?.let { err ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                    ) {
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirmMerge(
                        primary,
                        secondary,
                        hasSecondarySentinels && stopSecondarySentinels,
                        backupPrimaryHistoryOnly,
                        hasSharedPrefix && onlyNewBranchMessages,
                    )
                },
                enabled = !merging && !loadingInfo && !secondaryEmpty && !noNewBranchMessagesToMerge,
                modifier = Modifier.testTag("merge-confirm-button"),
            ) {
                if (merging) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("合并中…")
                } else {
                    Text("确认合并")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !merging) {
                Text("取消")
            }
        },
    )
}

/**
 * Sleek top banner displayed inside ChatPage ONLY while a recent merge on this window
 * has received zero new dialogue and is therefore still eligible for one-shot rollback.
 */
@Composable
internal fun OrbisMergeUndoBanner(
    summary: ConversationMergeRollbackSummary?,
    busy: Boolean,
    onUndo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OrbisTheme.colors
    var confirmUndo by remember(summary?.primaryConversationId, summary?.mergedAtEpochMillis) {
        mutableStateOf(false)
    }

    AnimatedVisibility(
        visible = summary != null,
        enter = fadeIn() + slideInVertically { -it / 2 },
        exit = fadeOut() + slideOutVertically { -it / 2 },
        modifier = modifier,
    ) {
        summary?.let { item ->
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = colors.panel.copy(alpha = 0.96f),
                border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.55f)),
                tonalElevation = 2.dp,
                shadowElevation = 2.dp,
                modifier = Modifier.fillMaxWidth().testTag("merge-undo-banner"),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "已并入「${item.secondaryTitleAtMerge}」的 ${item.addedNodeCount} 条记录",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "未注入新对话前可回档撤回（产生新对话后自动锁定）",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.mutedInk,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    FilledTonalButton(
                        onClick = { confirmUndo = true },
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 34.dp).testTag("merge-undo-button"),
                    ) {
                        if (busy) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        } else {
                            Text("撤回合并", fontSize = 12.sp)
                        }
                    }
                }
            }

            if (confirmUndo) {
                val stoppedTotal = item.stoppedSentinelRuleIds.size + if (item.stoppedTopicReminder) 1 else 0
                AlertDialog(
                    onDismissRequest = { if (!busy) confirmUndo = false },
                    title = { Text("撤回本次窗口合并？") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "将把主窗恢复到合并「${item.secondaryTitleAtMerge}」之前的聊天记录状态。",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            if (stoppedTotal > 0) {
                                Text(
                                    text = "同时将恢复此前一并停用的 $stoppedTotal 条原窗口哨兵。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.indigo,
                                )
                            }
                            if (item.backupConversationId != null) {
                                Text(
                                    text = "合并前创建的纯记录备份窗会继续保留，不会自动删除。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.mutedInk,
                                )
                            }
                        }
                    },
                    confirmButton = {
                        Button(
                            onClick = {
                                confirmUndo = false
                                onUndo()
                            },
                            enabled = !busy,
                        ) {
                            Text("确认撤回")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmUndo = false }, enabled = !busy) {
                            Text("取消")
                        }
                    },
                )
            }
        }
    }
}

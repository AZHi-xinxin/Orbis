package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowTurnBackward
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningContextMode
import me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState
import me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizePlan
import me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningTargetModelFilter
import me.rerere.rikkahub.data.ai.reasoning.partitionOptimizationBatches
import me.rerere.rikkahub.ui.pages.assistant.detail.RequestHelpQuestionButton
import me.rerere.rikkahub.ui.pages.assistant.detail.RequestQaHelpDialog
import me.rerere.rikkahub.ui.pages.assistant.detail.RequestQaItem

/**
 * Entry card placed in OrbisContextBudgetSheet (the top-bar ring sheet) giving one-tap access to
 * sustained reasoning optimization ("保持思考链优化") and one-tap conversation polish ("一键优化思考链").
 */
@Composable
internal fun OrbisReasoningOptimizationCard(
    sustainedEnabled: Boolean,
    optimizationState: OrbisReasoningOptimizationUiState,
    busy: Boolean,
    onToggleSustained: (Boolean) -> Unit,
    onRequestOneTapOptimize: () -> Unit,
    onCancelOptimize: () -> Unit,
    onUndoLast: () -> Unit,
    onRetryLast: () -> Unit,
    onResumeLast: () -> Unit = {},
    onDiscardResume: () -> Unit = {},
    onRetryReadCheckpoint: () -> Unit = {},
    onRetryClearCheckpointFile: () -> Unit = {},
) {
    val colors = OrbisTheme.colors
    var showOptimizationQa by remember { mutableStateOf(false) }

    if (showOptimizationQa) {
        OrbisInterfaceTheme {
            RequestQaHelpDialog(
                title = "思考链自然优化 · 使用指南 Q&A",
                items = listOf(
                    RequestQaItem(
                        question = "这里是干嘛用的？",
                        answer = buildAnnotatedString {
                            append("专门用来救治 AI 思考链变机械、写腹稿、列大纲、用第三人称叫“用户”或越聊越出戏的问题：\n• ")
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                append("「保持思考链优化」")
                            }
                            append("：日常防护开关，自动挡掉容易带偏画风的旧思考，并在压缩上下文时启用更自然的压缩指引。\n• ")
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                append("「一键优化思考链」")
                            }
                            append("：存量急救按钮，由")
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                append("当前窗口的 AI 本人")
                            }
                            append("带着完整上下文把历史滑坡的思考链整理回自然心声（绝不交给外部模型，也不改动已发正文）。")
                        },
                    ),
                    RequestQaItem(
                        question = "都对哪些模型起效果？需要提前开什么？",
                        answer = buildAnnotatedString {
                            append("• ")
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                append("自动防滑坡过滤仅对 DeepSeek 的思考链生效，且需要先开启思考回传才会生效！")
                            }
                            append("请确认已在「设置 → 模型连接 → DeepSeek 连接」里打开「回传历史思考」（直连官端不用开“注入后续常规上下文”）。\n• 加强自然压缩指引与「一键优化 / 长按精修」在当前窗口即可直接使用——")
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                append("切到任意模型（例如 Gemini）点一键优化，都可以跨模型整理当前上下文里所有模型（含 DeepSeek）的思考链")
                            }
                            append("，且")
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                append("绝不会删改你的聊天正文")
                            }
                            append("。")
                        },
                    ),
                    RequestQaItem(
                        question = "怎么做才能达到最理想的效果？（推荐 3 步）",
                        answer = buildAnnotatedString {
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                append("1. 先开回传")
                            }
                            append("：确认 DeepSeek 模型连接里「回传历史思考」已打开。\n")
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                append("2. 打开总开关")
                            }
                            append("：把上面的「保持思考链优化」打开（会自动勾好最稳妥的 6 项防机器腔规则，不用动脑子）。\n")
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                append("3. 先洗底、后急救")
                            }
                            append("：如果窗口里已经攒了不少机械思考，先点一次「一键优化思考链」；之后若偶尔有几条又滑坡，")
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                append("长按那条消息选「优化思考链」或「多选 → 选择到这里」")
                            }
                            append("就能精准拉回来。")
                        },
                    ),
                    RequestQaItem(
                        question = "一键优化会多花钱或很慢吗？改完不满意怎么办？",
                        answer = buildAnnotatedString {
                            append("会消耗额外 Token，历史消息越多耗时越长，优化期间请耐心等待、暂不发新消息。完成后、")
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                append("在你发下一条新消息前，随时可以点「撤回本次优化」恢复原样，或点「重新优化」再试一次")
                            }
                            append("。")
                        },
                    ),
                    RequestQaItem(
                        question = "想自己增减屏蔽规则或加自定义词，去哪里调？",
                        answer = buildAnnotatedString {
                            append("可以到 ")
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                append("「当前助手详情 → 自定义请求 → 思考链自然优化（持续护航）」")
                            }
                            append(" 里展开「高级筛选规则」，随时自由多勾、少勾、填写自定义屏蔽词，还可以点「预览最近对话命中」先看效果。")
                        },
                    ),
                ),
                onDismiss = { showOptimizationQa = false },
            )
        }
    }

    Surface(
        modifier = Modifier.fillMaxWidth().testTag("orbis-reasoning-optimization-card"),
        shape = RoundedCornerShape(16.dp),
        color = colors.raisedPanel,
        border = BorderStroke(1.dp, colors.border),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Sparkles,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = colors.onSand,
                )
                Text(
                    text = "思考链自然优化",
                    modifier = Modifier.semantics { heading() },
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    color = colors.ink,
                )
                RequestHelpQuestionButton(
                    contentDescription = "查看思考链自然优化使用指南",
                    onClick = { showOptimizationQa = true },
                )
            }

            // Foolproof sustained optimization toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                    Text(
                        text = "保持思考链优化",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        color = colors.ink,
                    )
                    Text(
                        text = "自动套用 6 项防机器腔规则，并在压缩时启用自然指引（仅修 DeepSeek 思考链，需开思考回传；不删本地记录）。",
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = colors.mutedInk,
                    )
                }
                Switch(
                    checked = sustainedEnabled,
                    onCheckedChange = onToggleSustained,
                    enabled = !busy && !optimizationState.isRunning,
                    modifier = Modifier.testTag("orbis-sustained-reasoning-switch"),
                )
            }

            // One-tap polish action or live progress
            if (optimizationState.isRunning) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val progress = if (optimizationState.totalMessages > 0) {
                        (optimizationState.completedMessages.toFloat() / optimizationState.totalMessages.toFloat())
                            .coerceIn(0f, 1f)
                    } else null
                    if (progress != null && progress > 0f) {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth(),
                            color = colors.onSand,
                            trackColor = colors.border,
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = colors.onSand,
                            trackColor = colors.border,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = optimizationState.statusText ?: "正在由当前 AI 整理历史思考链…",
                            fontSize = 12.sp,
                            color = colors.ink,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = onCancelOptimize,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("取消", fontSize = 12.sp)
                        }
                    }
                }
            } else {
                Button(
                    onClick = onRequestOneTapOptimize,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("orbis-one-tap-reasoning-optimize"),
                ) {
                    Text("一键优化思考链（消耗额外 Token）")
                }
                Text(
                    text = "由当前窗口的 AI 本人亲笔整理、不改正文，支持撤回/重来；点上方问号看最佳用法与自定义规则入口。",
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = colors.mutedInk,
                )
            }

            // Inline resume / undo / retry when a recent batch or resumable checkpoint is active
            val lastBatch = optimizationState.lastBatch
            val resumeCheckpoint = optimizationState.resumeCheckpoint
            if (!optimizationState.isRunning && (lastBatch != null || optimizationState.hasResumableProgress || optimizationState.errorMessage != null || optimizationState.checkpointPersistenceWarning != null || optimizationState.checkpointReadFailed || optimizationState.checkpointDiskCleanupFailed)) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.panel,
                    border = BorderStroke(0.8.dp, colors.border),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val headline = when {
                            optimizationState.errorMessage != null -> optimizationState.errorMessage
                            optimizationState.statusText != null -> optimizationState.statusText
                            resumeCheckpoint != null ->
                                "上次思考链整理中断（已完成 ${resumeCheckpoint.completedCount}/${resumeCheckpoint.originalTotalMessages} 条，剩余 ${resumeCheckpoint.remainingCount} 条）"
                            lastBatch != null && lastBatch.undone -> "已撤回上次思考链优化"
                            lastBatch != null && (lastBatch.partial || lastBatch.skippedConflictPartCount > 0) ->
                                "部分完成优化（写入 ${lastBatch.optimizedMessageCount} 条 / ${lastBatch.optimizedPartCount} 段）"
                            lastBatch != null -> "已完成优化（${lastBatch.optimizedMessageCount} 条 / ${lastBatch.optimizedPartCount} 段）"
                            else -> ""
                        }
                        if (headline.isNotBlank()) {
                            Text(
                                text = headline,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                color = if (optimizationState.errorMessage != null) MaterialTheme.colorScheme.error else colors.ink,
                            )
                        }
                        if (resumeCheckpoint != null && resumeCheckpoint.remainingCount > 0) {
                            val persistWarn = optimizationState.checkpointPersistenceWarning
                            Text(
                                text = when {
                                    persistWarn != null ->
                                        "仅在当前内存中保留前 ${resumeCheckpoint.completedCount}/${resumeCheckpoint.originalTotalMessages} 条进度（$persistWarn），请勿关闭应用，可直接点击下方按钮继续整理。"
                                    optimizationState.coldRestoredUndoUnavailable && lastBatch == null ->
                                        "已保存前 ${resumeCheckpoint.completedCount}/${resumeCheckpoint.originalTotalMessages} 条进度（重启前已提交批次不支持一键撤回），点击下方按钮可从断点继续，不重复消耗 Token。"
                                    else ->
                                        "已保存前 ${resumeCheckpoint.completedCount}/${resumeCheckpoint.originalTotalMessages} 条进度，点击下方按钮可从断点继续，不重复消耗 Token。"
                                },
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = if (persistWarn != null) MaterialTheme.colorScheme.error else colors.mutedInk,
                            )
                        } else if (optimizationState.checkpointPersistenceWarning != null) {
                            Text(
                                text = optimizationState.checkpointPersistenceWarning,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (optimizationState.checkpointReadFailed) {
                                OutlinedButton(
                                    onClick = onRetryReadCheckpoint,
                                    enabled = !busy,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.testTag("orbis-reasoning-card-retry-read-btn"),
                                ) {
                                    Text("重试读取断点", fontSize = 12.sp)
                                }
                            }
                            if (optimizationState.checkpointDiskCleanupFailed && !optimizationState.hasResumableProgress) {
                                OutlinedButton(
                                    onClick = onRetryClearCheckpointFile,
                                    enabled = !busy,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.testTag("orbis-reasoning-card-retry-clear-btn"),
                                ) {
                                    Text("重试清理旧断点文件", fontSize = 12.sp)
                                }
                            }
                            if (resumeCheckpoint != null && resumeCheckpoint.remainingCount > 0) {
                                Button(
                                    onClick = onResumeLast,
                                    enabled = !busy,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.testTag("orbis-reasoning-card-resume-btn"),
                                ) {
                                    Text("继续整理剩余 ${resumeCheckpoint.remainingCount} 条", fontSize = 12.sp)
                                }
                                TextButton(
                                    onClick = onDiscardResume,
                                    enabled = !busy,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                    modifier = Modifier.testTag("orbis-reasoning-card-discard-resume-btn"),
                                ) {
                                    Text("放弃断点", fontSize = 12.sp)
                                }
                            }
                            if (lastBatch != null && !lastBatch.undone) {
                                OutlinedButton(
                                    onClick = onUndoLast,
                                    enabled = !busy,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    Text(if (resumeCheckpoint != null) "撤回已完成" else "撤回本次优化", fontSize = 12.sp)
                                }
                            }
                            if (lastBatch != null && resumeCheckpoint == null) {
                                TextButton(
                                    onClick = onRetryLast,
                                    enabled = !busy,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    Text("重新优化", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Confirmation dialog shown before starting one-tap, single-message, or multi-select reasoning polish.
 */
@Composable
internal fun OrbisReasoningOptimizeConfirmDialog(
    title: String,
    allowIncludeAllToggle: Boolean,
    includeAllHistory: Boolean,
    onIncludeAllHistoryChange: (Boolean) -> Unit,
    targetModelFilter: OrbisReasoningTargetModelFilter = OrbisReasoningTargetModelFilter.ALL_MODELS,
    onTargetModelFilterChange: (OrbisReasoningTargetModelFilter) -> Unit = {},
    contextMode: OrbisReasoningContextMode = OrbisReasoningContextMode.FULL_CONTEXT,
    onContextModeChange: (OrbisReasoningContextMode) -> Unit = {},
    plan: OrbisReasoningOptimizePlan?,
    loadingPlan: Boolean,
    planError: String?,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    OrbisInterfaceTheme {
        val colors = OrbisTheme.colors
        AlertDialog(
            onDismissRequest = onDismiss,
            containerColor = colors.panel,
            titleContentColor = colors.ink,
            textContentColor = colors.ink,
            title = {
                Text(
                    text = title,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = if (contextMode == OrbisReasoningContextMode.LIGHTWEIGHT_NEARBY) {
                            "由当前窗口的 AI 本人以轻量上下文整理历史思考链：仅携带目标附近对话与人设，自动省略冗长工具输出与远期记忆，适合大窗口快速省流精修，不会改动任何已发正文。"
                        } else {
                            "由当前窗口的 AI 本人带着完整上下文与记忆整理历史思考链（支持切到 Gemini 等任意模型整理全上下文思考链），绝不交给外部模型，也不会改动任何已发正文。"
                        },
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = colors.ink,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "携带上下文范围",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.mutedInk,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            listOf(
                                OrbisReasoningContextMode.FULL_CONTEXT to "完整上下文（默认）",
                                OrbisReasoningContextMode.LIGHTWEIGHT_NEARBY to "轻量上下文（省流）",
                            ).forEach { (mode, label) ->
                                val selected = contextMode == mode
                                Surface(
                                    onClick = { onContextModeChange(mode) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("orbis-reasoning-context-${mode.name.lowercase()}"),
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        colors.sand.copy(alpha = 0.45f)
                                    },
                                    border = BorderStroke(
                                        width = if (selected) 1.dp else 0.7.dp,
                                        color = if (selected) MaterialTheme.colorScheme.primary else colors.border,
                                    ),
                                ) {
                                    Text(
                                        text = label,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                        fontSize = 12.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else colors.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = colors.sand.copy(alpha = 0.72f),
                        border = BorderStroke(0.8.dp, colors.border),
                    ) {
                        Text(
                            text = "提示：优化会向当前模型发起后台整理请求并消耗额外 Token，条数较多时需要耐心等待一段时间。整理期间将自动暂缓本窗口哨兵与身体层唤醒，中途打断或取消也可从断点继续；完成后、发起新对话前可随时撤回或重新优化。",
                            modifier = Modifier.padding(10.dp),
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = colors.onSand,
                        )
                    }
                    when {
                        loadingPlan -> {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth(),
                                color = colors.onSand,
                                trackColor = colors.border,
                            )
                            Text("正在统计待优化的历史思考链…", fontSize = 12.sp, color = colors.mutedInk)
                        }
                        planError != null -> {
                            Text(planError, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                        }
                        plan != null -> {
                            if (plan.isEmpty) {
                                Text(
                                    text = buildString {
                                        append("当前上下文范围内没有待优化的思考链。")
                                        val skippedOther = plan.skippedToolOrSentinelCount + plan.skippedAlreadyEditedCount
                                        if (allowIncludeAllToggle && !includeAllHistory && skippedOther > 0) {
                                            append("（已默认跳过 ")
                                            if (plan.skippedAlreadyEditedCount > 0) append("${plan.skippedAlreadyEditedCount} 条已整理")
                                            if (plan.skippedAlreadyEditedCount > 0 && plan.skippedToolOrSentinelCount > 0) append("、")
                                            if (plan.skippedToolOrSentinelCount > 0) append("${plan.skippedToolOrSentinelCount} 条工具/哨兵轮")
                                            append("；如需重新整理可勾选下方全量重整）")
                                        } else if (allowIncludeAllToggle &&
                                            targetModelFilter == OrbisReasoningTargetModelFilter.DEEPSEEK_ONLY &&
                                            plan.skippedSignedOrForeignCount > 0
                                        ) {
                                            append("（已按「仅 DeepSeek」跳过 ${plan.skippedSignedOrForeignCount} 条其他模型思考链，可切回「全部模型」）")
                                        }
                                    },
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp,
                                    color = colors.mutedInk,
                                )
                            } else {
                                val batches = partitionOptimizationBatches(plan.targets).size
                                Text(
                                    text = "预计整理 ${plan.totalMessageCount} 条回复（共 ${plan.totalPartCount} 段思考链，分 $batches 批完成）。",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.ink,
                                )
                                if (plan.familyMessageCounts.isNotEmpty()) {
                                    val breakdown = plan.familyMessageCounts.entries.joinToString("、") { (family, count) ->
                                        "${family.displayLabel} $count 条"
                                    }
                                    Text(
                                        text = "范围明细：$breakdown",
                                        fontSize = 11.sp,
                                        lineHeight = 16.sp,
                                        color = colors.mutedInk,
                                    )
                                }
                                if (plan.signedPartCount > 0) {
                                    Text(
                                        text = "其中 ${plan.signedPartCount} 段带上游签名，改写时会自动剥离旧签名以防接口报错，撤回可完整还原。",
                                        fontSize = 11.sp,
                                        lineHeight = 16.sp,
                                        color = colors.mutedInk,
                                    )
                                }
                                if (plan.skippedArchivedCount > 0) {
                                    Text(
                                        text = "已自动排除 ${plan.skippedArchivedCount} 条已归档移出当前上下文的旧记录。",
                                        fontSize = 11.sp,
                                        lineHeight = 16.sp,
                                        color = colors.mutedInk,
                                    )
                                }
                                if (plan.skippedSignedOrForeignCount > 0 &&
                                    targetModelFilter == OrbisReasoningTargetModelFilter.DEEPSEEK_ONLY
                                ) {
                                    Text(
                                        text = "当前仅处理 DeepSeek，已跳过 ${plan.skippedSignedOrForeignCount} 条其他模型思考链。",
                                        fontSize = 11.sp,
                                        lineHeight = 16.sp,
                                        color = colors.mutedInk,
                                    )
                                }
                            }
                        }
                    }
                    if (allowIncludeAllToggle) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            listOf(
                                OrbisReasoningTargetModelFilter.ALL_MODELS to "全部模型（推荐）",
                                OrbisReasoningTargetModelFilter.DEEPSEEK_ONLY to "仅 DeepSeek",
                            ).forEach { (filter, label) ->
                                val selected = targetModelFilter == filter
                                Surface(
                                    onClick = { onTargetModelFilterChange(filter) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("orbis-reasoning-filter-${filter.name.lowercase()}"),
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        colors.sand.copy(alpha = 0.45f)
                                    },
                                    border = BorderStroke(
                                        width = if (selected) 1.dp else 0.7.dp,
                                        color = if (selected) MaterialTheme.colorScheme.primary else colors.border,
                                    ),
                                ) {
                                    Text(
                                        text = label,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                        fontSize = 12.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else colors.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onIncludeAllHistoryChange(!includeAllHistory) }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = includeAllHistory,
                                onCheckedChange = onIncludeAllHistoryChange,
                            )
                            Text(
                                text = "包含已整理、工具轮与哨兵轮（全量重整）",
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                color = colors.ink,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) { Text("取消") }
            },
            confirmButton = {
                Button(
                    onClick = onConfirm,
                    enabled = !loadingPlan && plan != null && !plan.isEmpty,
                    modifier = Modifier.testTag("orbis-reasoning-optimize-confirm-btn"),
                ) {
                    Text("确定优化")
                }
            },
        )
    }
}

/**
 * Top floating status/undo/retry banner in ChatPage for active or recently completed reasoning polish.
 */
@Composable
internal fun OrbisReasoningOptimizationBanner(
    state: OrbisReasoningOptimizationUiState,
    undoing: Boolean,
    onCancel: () -> Unit,
    onUndo: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onResume: () -> Unit = {},
    onRetryReadCheckpoint: () -> Unit = {},
    onRetryClearCheckpointFile: () -> Unit = {},
) {
    val visible = state.isRunning || (!state.bannerDismissed && (state.lastBatch != null || state.errorMessage != null || state.hasResumableProgress || state.checkpointPersistenceWarning != null || state.checkpointReadFailed || state.checkpointDiskCleanupFailed))
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically { -it } + fadeIn(),
        exit = slideOutVertically { -it } + fadeOut(),
        modifier = modifier,
    ) {
        OrbisInterfaceTheme {
            val colors = OrbisTheme.colors
            Surface(
                modifier = Modifier.fillMaxWidth().testTag("orbis-reasoning-opt-banner"),
                shape = RoundedCornerShape(16.dp),
                color = colors.panel,
                contentColor = colors.ink,
                border = BorderStroke(1.dp, colors.border.copy(alpha = 0.9f)),
                shadowElevation = 6.dp,
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    when {
                        state.isRunning -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Sparkles,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = colors.onSand,
                                )
                                Text(
                                    text = state.statusText ?: "正在由当前 AI 整理历史思考链…",
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp,
                                    color = colors.ink,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = onCancel,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                ) {
                                    Text("取消", fontSize = 12.sp)
                                }
                            }
                            val progress = if (state.totalMessages > 0 && state.completedMessages > 0) {
                                (state.completedMessages.toFloat() / state.totalMessages.toFloat()).coerceIn(0f, 1f)
                            } else null
                            if (progress != null) {
                                LinearProgressIndicator(
                                    progress = { progress },
                                    modifier = Modifier.fillMaxWidth(),
                                    color = colors.onSand,
                                    trackColor = colors.border,
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth(),
                                    color = colors.onSand,
                                    trackColor = colors.border,
                                )
                            }
                        }

                        state.errorMessage != null || state.hasResumableProgress || state.checkpointPersistenceWarning != null || state.checkpointReadFailed || state.checkpointDiskCleanupFailed -> {
                            val cp = state.resumeCheckpoint
                            val batch = state.lastBatch
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Sparkles,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = if (state.errorMessage != null) MaterialTheme.colorScheme.error else colors.onSand,
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = state.errorMessage
                                            ?: state.statusText
                                            ?: if (cp != null) {
                                                "思考链整理已暂停（已完成 ${cp.completedCount}/${cp.originalTotalMessages} 条）"
                                            } else {
                                                "思考链整理未完成"
                                            },
                                        fontSize = 12.sp,
                                        lineHeight = 17.sp,
                                        color = if (state.errorMessage != null) MaterialTheme.colorScheme.error else colors.ink,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (cp != null && cp.remainingCount > 0) {
                                        val persistWarn = state.checkpointPersistenceWarning
                                        Text(
                                            text = if (persistWarn != null) {
                                                "仅内存保留前 ${cp.completedCount}/${cp.originalTotalMessages} 条，剩余 ${cp.remainingCount} 条可继续（$persistWarn）"
                                            } else {
                                                "已保存前 ${cp.completedCount}/${cp.originalTotalMessages} 条，剩余 ${cp.remainingCount} 条可从断点继续"
                                            },
                                            fontSize = 10.sp,
                                            lineHeight = 14.sp,
                                            color = if (persistWarn != null) MaterialTheme.colorScheme.error else colors.mutedInk,
                                        )
                                    } else if (state.checkpointPersistenceWarning != null) {
                                        Text(
                                            text = state.checkpointPersistenceWarning,
                                            fontSize = 10.sp,
                                            lineHeight = 14.sp,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                }
                                IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                                    Icon(HugeIcons.Cancel01, "关闭提示", modifier = Modifier.size(15.dp))
                                }
                            }
                            if ((cp != null && cp.remainingCount > 0) || (batch != null && !batch.undone) || state.checkpointReadFailed || state.checkpointDiskCleanupFailed) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (state.checkpointReadFailed) {
                                        OutlinedButton(
                                            onClick = onRetryReadCheckpoint,
                                            enabled = !undoing,
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            modifier = Modifier.testTag("orbis-reasoning-opt-retry-read-btn"),
                                        ) {
                                            Text("重试读取断点", fontSize = 12.sp)
                                        }
                                    }
                                    if (state.checkpointDiskCleanupFailed && !state.hasResumableProgress) {
                                        OutlinedButton(
                                            onClick = onRetryClearCheckpointFile,
                                            enabled = !undoing,
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            modifier = Modifier.testTag("orbis-reasoning-opt-retry-clear-btn"),
                                        ) {
                                            Text("重试清理旧断点文件", fontSize = 12.sp)
                                        }
                                    }
                                    if (cp != null && cp.remainingCount > 0) {
                                        Button(
                                            onClick = onResume,
                                            enabled = !undoing,
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            modifier = Modifier.testTag("orbis-reasoning-opt-resume-btn"),
                                        ) {
                                            Text("继续整理剩余 ${cp.remainingCount} 条", fontSize = 12.sp)
                                        }
                                    }
                                    if (batch != null && !batch.undone) {
                                        OutlinedButton(
                                            onClick = onUndo,
                                            enabled = !undoing,
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            modifier = Modifier.testTag("orbis-reasoning-opt-undo-btn"),
                                        ) {
                                            Icon(HugeIcons.ArrowTurnBackward, null, modifier = Modifier.size(14.dp))
                                            Text(
                                                text = if (undoing) "正在撤回…" else "撤回已完成",
                                                fontSize = 12.sp,
                                                modifier = Modifier.padding(start = 4.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        state.lastBatch != null -> {
                            val batch = state.lastBatch
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Sparkles,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = colors.onSand,
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = state.statusText ?: if (batch.undone) {
                                            "已撤回上次思考链优化"
                                        } else {
                                            "已完成思考链优化（${batch.optimizedMessageCount} 条 / ${batch.optimizedPartCount} 段）"
                                        },
                                        fontSize = 12.sp,
                                        lineHeight = 16.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.ink,
                                    )
                                    Text(
                                        text = if (batch.undone) "可重新发起优化，或直接继续聊天" else "发起新聊天前可撤回或重新优化",
                                        fontSize = 10.sp,
                                        lineHeight = 14.sp,
                                        color = colors.mutedInk,
                                    )
                                }
                                IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                                    Icon(HugeIcons.Cancel01, "收起提示", modifier = Modifier.size(15.dp))
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (!batch.undone) {
                                    OutlinedButton(
                                        onClick = onUndo,
                                        enabled = !undoing,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        modifier = Modifier.testTag("orbis-reasoning-opt-undo-btn"),
                                    ) {
                                        Icon(HugeIcons.ArrowTurnBackward, null, modifier = Modifier.size(14.dp))
                                        Text(
                                            text = if (undoing) "正在撤回…" else "撤回本次",
                                            fontSize = 12.sp,
                                            modifier = Modifier.padding(start = 4.dp),
                                        )
                                    }
                                }
                                TextButton(
                                    onClick = onRetry,
                                    enabled = !undoing,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.testTag("orbis-reasoning-opt-retry-btn"),
                                ) {
                                    Icon(HugeIcons.Refresh03, null, modifier = Modifier.size(14.dp))
                                    Text("重新优化", fontSize = 12.sp, modifier = Modifier.padding(start = 4.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

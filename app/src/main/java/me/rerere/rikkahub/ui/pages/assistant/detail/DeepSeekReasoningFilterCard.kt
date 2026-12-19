package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.ai.provider.providers.openai.DeepSeekReasoningFilterConfig
import me.rerere.ai.provider.providers.openai.DeepSeekReasoningFilterMode
import me.rerere.ai.provider.providers.openai.MAX_CUSTOM_KEYWORD_RULES
import me.rerere.ai.provider.providers.openai.ManualReasoningExclusionCounts
import me.rerere.ai.provider.providers.openai.parseCustomKeywords
import me.rerere.rikkahub.ui.components.ui.RikkaConfirmDialog

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DeepSeekReasoningFilterCard(
    config: DeepSeekReasoningFilterConfig,
    manualExclusionCounts: ManualReasoningExclusionCounts,
    onUpdate: (DeepSeekReasoningFilterConfig) -> Unit,
    onClearAllManualExclusions: (suspend () -> Result<Int>)? = null,
    onPreviewRecentConversation: (suspend (DeepSeekReasoningFilterConfig) -> DeepSeekReasoningFilterPreviewUiState)? = null,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val parsedKeywords = remember(config.customKeywordsRaw) {
        parseCustomKeywords(config.customKeywordsRaw)
    }
    var showClearConfirm by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var isPreviewLoading by remember { mutableStateOf(false) }
    var previewState by remember { mutableStateOf<DeepSeekReasoningFilterPreviewUiState?>(null) }
    var showAdvancedRules by remember { mutableStateOf(false) }
    var showSustainedQa by remember { mutableStateOf(false) }

    if (showSustainedQa) {
        RequestQaHelpDialog(
            title = "思考链自然优化 · 常见问题 Q&A",
            items = listOf(
                RequestQaItem(
                    question = "打开这个开关就会生效吗？还要配什么？",
                    answer = buildAnnotatedString {
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("需要开启思考回传才会生效！")
                        }
                        append("请先去「设置 → 模型连接 → 点开你的 DeepSeek 连接 → 打开「回传历史思考」」。如果那里没开，这里怎么勾都不会起作用。")
                    },
                ),
                RequestQaItem(
                    question = "所有模型都能用吗？会不会改坏我的聊天记录？",
                    answer = buildAnnotatedString {
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("这个功能只修 DeepSeek 的思考链")
                        }
                        append("，不会影响 Gemini、Claude、GPT 等其他模型；也")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("绝不会删改你手机里保存和显示的原聊天记录")
                        }
                        append("（只在发请求给模型时自动过滤副本）。")
                    },
                ),
                RequestQaItem(
                    question = "「保持思考链优化」到底帮我做了什么？",
                    answer = buildAnnotatedString {
                        append("平时 AI 调用工具，或者后台哨兵/定时唤醒时，思考过程很容易偏成流水账；这些旧思考发回去多了，容易把正常聊天也带成“机器腔”。")
                        append("打开后，发消息时会自动把工具轮和哨兵/唤醒轮的旧思考挡在外面，只留自然聊天的思考；压缩上下文时也会自动换成更自然、有人味的压缩指引。")
                    },
                ),
                RequestQaItem(
                    question = "如果思考链已经变机械了怎么办？",
                    answer = buildAnnotatedString {
                        append("回到聊天页，点顶部的上下文圆环可以使用")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("「一键优化思考链」")
                        }
                        append("，也可以长按某条消息单独精修或多选批量精修；修完以后把这里常开，就能稳住自然状态。")
                    },
                ),
                RequestQaItem(
                    question = "点开「高级筛选规则」里的勾和自定义词需要自己折腾吗？",
                    answer = buildAnnotatedString {
                        append("完全不用动脑子！打开上面的「保持思考链优化」（或点「一键套用推荐设置」），会自动帮你把最稳妥的 ")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("6 项防机器腔规则全部勾好")
                        }
                        append("（工具轮、哨兵/唤醒轮、第三人称“用户”、拟稿口令、出戏自检、碎断句）。如果以后想自己微调，点开「高级筛选规则」就能随时多勾、少勾，或补充自己的自定义词（拿不准可点「预览最近对话命中」先看效果）。")
                    },
                ),
                RequestQaItem(
                    question = "会影响缓存省钱吗？",
                    answer = buildAnnotatedString {
                        append("固定规则有助于让更早的历史前缀保持稳定；但每轮刚结束首次被筛选置空，或者刚修改筛选规则时，那一轮前缀仍会重新算一次，属于正常现象。")
                    },
                ),
            ),
            onDismiss = { showSustainedQa = false },
        )
    }

    OutlinedCard(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "思考链自然优化（持续护航）",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                RequestHelpQuestionButton(
                    contentDescription = "查看思考链自然优化说明",
                    onClick = { showSustainedQa = true },
                )
            }

            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f),
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = "保持思考链优化",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "打开后自动勾好 6 项推荐防机器腔规则，并在压缩时启用自然压缩指引。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = config.isSustainedOptimizationEnabled,
                        onCheckedChange = { enabled ->
                            onUpdate(config.withSustainedOptimization(enabled))
                        },
                    )
                }
            }

            if (!config.isRecommendedPresetApplied) {
                FilledTonalButton(
                    onClick = {
                        onUpdate(config.withRecommendedPreset())
                        statusMessage = "已一键套用全部 6 项 DeepSeek 推荐优化设置（仍可在下方高级规则中自由增减）"
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("一键套用推荐设置（省心 6 项全开）")
                }
            } else {
                Text(
                    text = "✓ 已套用全部 6 项推荐防滑坡规则，需要个性化增减可展开下方高级规则",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showAdvancedRules = !showAdvancedRules }
                    .padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (showAdvancedRules) "收起高级筛选规则" else "展开高级筛选规则（自定义词与模式）",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            if (showAdvancedRules) {
            // Mode 3-way selector
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ModeChip(
                    label = "关闭自动筛选",
                    selected = config.mode == DeepSeekReasoningFilterMode.OFF,
                    onClick = { onUpdate(config.copy(mode = DeepSeekReasoningFilterMode.OFF)) },
                )
                ModeChip(
                    label = "选择性置空",
                    selected = config.mode == DeepSeekReasoningFilterMode.SELECTIVE,
                    onClick = { onUpdate(config.copy(mode = DeepSeekReasoningFilterMode.SELECTIVE)) },
                )
                ModeChip(
                    label = "全部旧轮置空",
                    selected = config.mode == DeepSeekReasoningFilterMode.CLEAR_ALL,
                    onClick = { onUpdate(config.copy(mode = DeepSeekReasoningFilterMode.CLEAR_ALL)) },
                )
            }
            }

            // Always-visible manual exclusion status row (even under "关闭自动筛选")
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = when {
                                manualExclusionCounts.totalMarks == 0 ->
                                    "本助手当前无单条手动排除标记"
                                manualExclusionCounts.inactiveBranchMarks == 0 ->
                                    "本助手已有 ${manualExclusionCounts.totalMarks} 条消息手动标记为“回传时置空”"
                                else ->
                                    "本助手共有 ${manualExclusionCounts.totalMarks} 条手动排除标记" +
                                        "（当前选中分支 ${manualExclusionCounts.activeBranchMarks} 条，" +
                                        "其他候选分支 ${manualExclusionCounts.inactiveBranchMarks} 条）"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        if (manualExclusionCounts.totalMarks > 0 && onClearAllManualExclusions != null) {
                            TextButton(onClick = { showClearConfirm = true }) {
                                Text("清除全部手动排除")
                            }
                        }
                    }
                    if (manualExclusionCounts.totalMarks > 0 && config.mode == DeepSeekReasoningFilterMode.OFF) {
                        Text(
                            text = "注意：“关闭自动筛选”只停用自动规则，以上单条手动排除仍会生效；如需全部恢复请点右侧清除。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            statusMessage?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            // Selective mode controls (shown when advanced rules are expanded)
            if (showAdvancedRules && config.mode == DeepSeekReasoningFilterMode.SELECTIVE) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "自动识别选项（仅作用于已完成历史轮）",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FilterCheckboxRow(
                        title = "清空已完成工具轮的旧思考",
                        subtitle = "同一历史轮只要调用过工具，该轮结束后的旧思考一律置空（本轮正在进行的工具续调用绝不触碰）",
                        checked = config.clearCompletedToolTurns,
                        onCheckedChange = { onUpdate(config.copy(clearCompletedToolTurns = it)) },
                    )
                    FilterCheckboxRow(
                        title = "清空哨兵/定时/事件唤醒轮的旧思考",
                        subtitle = "自动隐藏哨兵、位置播报、定时检查与通话总结等唤醒轮的旧思考，不改原记录",
                        checked = config.clearSentinelAndWakeTurns,
                        onCheckedChange = { onUpdate(config.copy(clearSentinelAndWakeTurns = it)) },
                    )
                    FilterCheckboxRow(
                        title = "含第三人称「用户」口吻",
                        subtitle = "匹配“用户说 / 用户问 / 用户只发 / the user”等，不误杀单独出现的“用户”",
                        checked = config.clearThirdPersonUser,
                        onCheckedChange = { onUpdate(config.copy(clearThirdPersonUser = it)) },
                    )
                    FilterCheckboxRow(
                        title = "含拟稿/发送口令",
                        subtitle = "匹配“我给：”“草稿：”“候选1/方案1”，或独立成行的“发 / 好，发 / 做，发 / 可以，开始”等",
                        checked = config.clearDraftingCommands,
                        onCheckedChange = { onUpdate(config.copy(clearDraftingCommands = it)) },
                    )
                    FilterCheckboxRow(
                        title = "含出戏/条款自检",
                        subtitle = "匹配“作为AI / 按我的人设 / 不写括号动作 / 避免过度暧昧”等（不含“按我的风格”）",
                        checked = config.clearMetaRoleChecks,
                        onCheckedChange = { onUpdate(config.copy(clearMetaRoleChecks = it)) },
                    )
                    FilterCheckboxRow(
                        title = "含高密度碎断句排版",
                        subtitle = "非空行 ≥ 6 行且长度 ≤ 8 字的短行占比 ≥ 50%",
                        checked = config.clearFragmentedLines,
                        onCheckedChange = { onUpdate(config.copy(clearFragmentedLines = it)) },
                    )
                }

                HorizontalDivider()

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "自定义置空关键词（每行一条）",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = config.customKeywordsRaw,
                        onValueChange = { onUpdate(config.copy(customKeywordsRaw = it)) },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 3,
                        maxLines = 6,
                        placeholder = {
                            Text("每行一条，最多 $MAX_CUSTOM_KEYWORD_RULES 条；行首加 = 表示整行精确匹配（如 =发）")
                        },
                    )
                    val hintParts = buildList {
                        add("已生效 ${parsedKeywords.rules.size} 条")
                        if (parsedKeywords.ignoredTooShort.isNotEmpty()) {
                            val shown = parsedKeywords.ignoredTooShort.take(5).joinToString("、")
                            add("已忽略过短单字（$shown）——如需整行单字匹配请行首加 =")
                        }
                        if (parsedKeywords.truncatedCount > 0) {
                            add("超出上限已截断 ${parsedKeywords.truncatedCount} 条")
                        }
                    }
                    Text(
                        text = hintParts.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "自定义词触发阈值：",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        ModeChip(
                            label = "命中 1 条即置空",
                            selected = config.effectiveCustomKeywordMinHits == 1,
                            onClick = { onUpdate(config.copy(customKeywordMinHits = 1)) },
                        )
                        ModeChip(
                            label = "至少命中 2 条",
                            selected = config.effectiveCustomKeywordMinHits == 2,
                            onClick = { onUpdate(config.copy(customKeywordMinHits = 2)) },
                        )
                    }
                }
            }

            // Preview button
            if (onPreviewRecentConversation != null) {
                OutlinedButton(
                    onClick = {
                        isPreviewLoading = true
                        statusMessage = null
                        scope.launch {
                            try {
                                previewState = onPreviewRecentConversation(config)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                statusMessage = error.message ?: "预览加载失败"
                            } finally {
                                isPreviewLoading = false
                            }
                        }
                    },
                    enabled = !isPreviewLoading,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (isPreviewLoading) "正在按完整上下文计算预览…" else "预览最近对话命中")
                }
            }

            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        append("仅修 DeepSeek 思考链 · 需要开启思考回传才会生效")
                    }
                    append("（不改本地聊天记录，详细原理与用法请点上方问号）。")
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    RikkaConfirmDialog(
        show = showClearConfirm,
        title = "清除全部手动排除",
        confirmText = "确认清除",
        dismissText = "取消",
        onConfirm = {
            showClearConfirm = false
            val action = onClearAllManualExclusions ?: return@RikkaConfirmDialog
            scope.launch {
                action().onSuccess { cleared ->
                    statusMessage = if (cleared > 0) "已清除 $cleared 条手动排除标记，恢复按规则回传。" else "没有可清除的手动排除标记。"
                    if (previewState != null && onPreviewRecentConversation != null) {
                        runCatching { onPreviewRecentConversation(config) }.onSuccess { previewState = it }
                    }
                }.onFailure { error ->
                    statusMessage = error.message ?: "清除失败，请稍后重试。"
                }
            }
        },
        onDismiss = { showClearConfirm = false },
        text = {
            Text("将取消该助手下全部单条“回传时置空此思考”的手动标记。本地保存的思考原文不会被修改或删除。")
        },
    )

    previewState?.let { state ->
        PreviewResultDialog(
            state = state,
            onDismiss = { previewState = null },
        )
    }
}

@Composable
private fun ModeChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            Text(
                text = label,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            )
        },
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
        border = FilterChipDefaults.filterChipBorder(
            enabled = true,
            selected = selected,
            selectedBorderColor = MaterialTheme.colorScheme.primary,
            selectedBorderWidth = 1.dp,
        ),
    )
}

@Composable
private fun FilterCheckboxRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(top = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PreviewResultDialog(
    state: DeepSeekReasoningFilterPreviewUiState,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("最近对话命中预览") },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    color = if (state.eligibility.eligible) {
                        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)
                    } else {
                        MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f)
                    },
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = state.eligibility.summary,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(8.dp),
                    )
                }

                val result = state.result
                if (!state.hasConversation || result == null) {
                    Text("该助手暂无可用于预览的历史对话。", style = MaterialTheme.typography.bodyMedium)
                } else {
                    Text(
                        text = buildString {
                            append("对话「${state.conversationTitle}」")
                            if (result.simulatedNextUserTurn) append("（按你下一条发消息时的完整上下文计算）")
                            append("\n完整上下文历史助手消息：${result.totalHistoricalAssistantCount} 条")
                            if (result.conditionalSimulationOnly || !state.eligibility.eligible) {
                                append("\n当前配置实际发包：保留原思考（不置空）")
                                append("\n条件性模拟命中：若切至有效 DeepSeek 带工具请求，预计置空 ${result.totalScrubbedCount} 条 · 保留 ${result.totalHistoricalAssistantCount - result.totalScrubbedCount} 条")
                            } else {
                                append(" · 将置空 ${result.totalScrubbedCount} 条")
                                append(" · 保留 ${result.totalHistoricalAssistantCount - result.totalScrubbedCount} 条")
                            }
                            if (result.protectedCompactionCount > 0) {
                                append(" · 受保护压缩思考对 ${result.protectedCompactionCount} 条")
                            }
                            if (result.manualExcludedCount > 0) {
                                append(" · 手动排除 ${result.manualExcludedCount} 条")
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    if (result.displayedEntries.isEmpty()) {
                        Text("最近对话中暂无包含思考内容的历史助手消息。", style = MaterialTheme.typography.bodyMedium)
                    } else {
                        Text(
                            text = "展示最近 ${result.displayedEntries.size} 条（顺序由旧到新）：",
                            style = MaterialTheme.typography.labelMedium,
                        )
                        androidx.compose.foundation.lazy.LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 320.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(result.displayedEntries.size) { index ->
                                val item = result.displayedEntries[index]
                                Surface(
                                    color = if (item.scrubbed) {
                                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                                    },
                                    shape = MaterialTheme.shapes.small,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            val isSimOnly = result.conditionalSimulationOnly || !state.eligibility.eligible
                                            Text(
                                                text = when {
                                                    isSimOnly && item.scrubbed -> "[模拟置空]"
                                                    isSimOnly -> "[模拟保留]"
                                                    item.scrubbed -> "[置空]"
                                                    else -> "[保留]"
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = if (item.scrubbed) {
                                                    MaterialTheme.colorScheme.error
                                                } else {
                                                    MaterialTheme.colorScheme.primary
                                                },
                                            )
                                            Text(
                                                text = if (item.reasons.isNotEmpty()) {
                                                    item.reasons.joinToString(" · ")
                                                } else {
                                                    "未命中任何筛选条件"
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        if (item.reasoningPreview.isNotEmpty()) {
                                            Text(
                                                text = item.reasoningPreview,
                                                style = MaterialTheme.typography.bodySmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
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
    )
}

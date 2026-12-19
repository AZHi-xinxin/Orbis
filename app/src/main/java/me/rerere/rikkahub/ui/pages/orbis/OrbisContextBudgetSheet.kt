package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.model.OrbisBudgetReason
import me.rerere.rikkahub.data.model.OrbisCompactionEvent
import me.rerere.rikkahub.data.model.OrbisContextBudget
import me.rerere.rikkahub.data.model.formatOrbisTokenCount
import me.rerere.rikkahub.data.orbis.theme.ThemeDrawing
import me.rerere.rikkahub.ui.components.message.ThemeRingDecoration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

/** One entry for threshold settings, compression metadata and the single latest rollback. */
@Composable
internal fun OrbisContextBudgetButton(
    budget: OrbisContextBudget,
    modelLabel: String,
    compactionState: OrbisCompactionUiState = OrbisCompactionUiState(),
    onSaveThreshold: ((Int) -> Unit)? = null,
    onDeleteEvent: ((Uuid) -> Unit)? = null,
    onRollbackLatest: (() -> Unit)? = null,
    onOpen: (() -> Unit)? = null,
    onManualContext: (() -> Unit)? = null,
    onOriginalArchives: (() -> Unit)? = null,
    onSetPairedCompactionEnabled: ((Boolean) -> Unit)? = null,
    segmentArchiveRecords: List<Pair<me.rerere.rikkahub.data.ai.segmentarchive.SegmentArchiveRecord, String>> = emptyList(),
    onRestoreSegmentArchive: ((String) -> Unit)? = null,
    onToggleColdSegmentArchive: ((String, Boolean) -> Unit)? = null,
    sustainedReasoningOptimizationEnabled: Boolean = false,
    reasoningOptimizationState: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState =
        me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState(),
    onToggleSustainedReasoningOptimization: ((Boolean) -> Unit)? = null,
    onRequestOneTapReasoningOptimize: (() -> Unit)? = null,
    onCancelReasoningOptimize: (() -> Unit)? = null,
    onUndoReasoningOptimize: (() -> Unit)? = null,
    onRetryReasoningOptimize: (() -> Unit)? = null,
    nativeFrame: ThemeDrawing? = null,
    nativeMeter: me.rerere.rikkahub.data.orbis.theme.ThemeContextMeter? = null,
) {
    if (!BuildConfig.ORBIS_ENABLED) return
    var open by rememberSaveable { mutableStateOf(false) }
    val colors = OrbisTheme.colors
    val frame=LocalChatTheme.current?.body?.chrome?.contextFrame ?: nativeFrame
    Box(Modifier.size(48.dp).clip(if(frame==null) CircleShape else RoundedCornerShape(6.dp))
        .clickable(role = Role.Button, onClickLabel = "打开上下文与压缩") {
            onOpen?.invoke()
            open = true
        }
        .testTag("orbis-context-budget-button")
        .semantics { contentDescription = "上下文，提醒阈值 ${budget.thresholdLabel}，参考用量 ${budget.percentLabel}" },
        contentAlignment = Alignment.Center) {
        me.rerere.rikkahub.ui.components.message.ThemeContextMeterView(
            LocalChatTheme.current?.body?.chrome?.contextMeter ?: nativeMeter,
            budget.inputRatio, colors.onSand, colors.border, Modifier.size(44.dp))
        frame?.let {ThemeRingDecoration(it,Modifier.fillMaxSize())}
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(budget.thresholdLabel, fontSize = 7.sp, lineHeight = 9.sp,
                fontWeight = FontWeight.Medium, color = colors.mutedInk)
            Text(budget.percentLabel, fontSize = 10.sp, lineHeight = 12.sp,
                fontWeight = FontWeight.ExtraBold, color = colors.ink)
        }
    }
    if (open) OrbisContextBudgetSheet(
        budget = budget, modelLabel = modelLabel, compactionState = compactionState,
        onSaveThreshold = onSaveThreshold, onDeleteEvent = onDeleteEvent,
        onRollbackLatest = onRollbackLatest, onDismiss = { open = false },
        onManualContext = onManualContext?.let { action -> { open = false; action() } },
        onOriginalArchives = onOriginalArchives?.let { action -> { open = false; action() } },
        onSetPairedCompactionEnabled = onSetPairedCompactionEnabled,
        segmentArchiveRecords = segmentArchiveRecords,
        onRestoreSegmentArchive = onRestoreSegmentArchive,
        onToggleColdSegmentArchive = onToggleColdSegmentArchive,
        sustainedReasoningOptimizationEnabled = sustainedReasoningOptimizationEnabled,
        reasoningOptimizationState = reasoningOptimizationState,
        onToggleSustainedReasoningOptimization = onToggleSustainedReasoningOptimization,
        onRequestOneTapReasoningOptimize = onRequestOneTapReasoningOptimize?.let { action -> { open = false; action() } },
        onCancelReasoningOptimize = onCancelReasoningOptimize,
        onUndoReasoningOptimize = onUndoReasoningOptimize,
        onRetryReasoningOptimize = onRetryReasoningOptimize,
    )
}

@Composable
internal fun OrbisContextBudgetSheet(
    budget: OrbisContextBudget,
    modelLabel: String,
    compactionState: OrbisCompactionUiState = OrbisCompactionUiState(),
    onSaveThreshold: ((Int) -> Unit)? = null,
    onDeleteEvent: ((Uuid) -> Unit)? = null,
    onRollbackLatest: (() -> Unit)? = null,
    onManualContext: (() -> Unit)? = null,
    onOriginalArchives: (() -> Unit)? = null,
    onSetPairedCompactionEnabled: ((Boolean) -> Unit)? = null,
    segmentArchiveRecords: List<Pair<me.rerere.rikkahub.data.ai.segmentarchive.SegmentArchiveRecord, String>> = emptyList(),
    onRestoreSegmentArchive: ((String) -> Unit)? = null,
    onToggleColdSegmentArchive: ((String, Boolean) -> Unit)? = null,
    sustainedReasoningOptimizationEnabled: Boolean = false,
    reasoningOptimizationState: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState =
        me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState(),
    onToggleSustainedReasoningOptimization: ((Boolean) -> Unit)? = null,
    onRequestOneTapReasoningOptimize: (() -> Unit)? = null,
    onCancelReasoningOptimize: (() -> Unit)? = null,
    onUndoReasoningOptimize: (() -> Unit)? = null,
    onRetryReasoningOptimize: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    var draftThreshold by remember(budget.reminderThresholdTokens) {
        mutableStateOf(budget.reminderThresholdTokens.toString())
    }
    var thresholdDirty by remember { mutableStateOf(false) }
    var thresholdError by remember { mutableStateOf<String?>(null) }
    var lastAttemptedThreshold by remember { mutableStateOf<Int?>(null) }
    val saveThreshold = {
        if (thresholdDirty) {
            val parsed = parseOrbisCompactionThreshold(draftThreshold)
            if (parsed == null) thresholdError = "请输入 0 到 1000000 之间的整数。"
            else {
                thresholdError = null
                thresholdDirty = false
                if (parsed != budget.reminderThresholdTokens) {
                    lastAttemptedThreshold = parsed
                    onSaveThreshold?.invoke(parsed)
                }
            }
        }
    }
    val dismiss = {
        saveThreshold()
        onDismiss()
    }
    OrbisInterfaceTheme {
        val colors = OrbisTheme.colors
        ModalBottomSheet(onDismissRequest = dismiss, containerColor = colors.panel,
            modifier = Modifier.testTag("orbis-context-budget-sheet"),
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))) {
            Column(Modifier.fillMaxWidth().fillMaxHeight(.88f)) {
                Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("上下文与压缩", Modifier.weight(1f).semantics { heading() },
                        fontSize = 18.sp, lineHeight = 25.sp, fontWeight = FontWeight.Bold, color = colors.ink)
                    IconButton(onClick = dismiss) { Icon(HugeIcons.Cancel01, "关闭上下文与压缩") }
                }
                OrbisScrollablePanel(modifier = Modifier.weight(1f), windowInsets = WindowInsets(0, 0, 0, 0),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 20.dp)) {
                    if (onToggleSustainedReasoningOptimization != null && onRequestOneTapReasoningOptimize != null) {
                        OrbisReasoningOptimizationCard(
                            sustainedEnabled = sustainedReasoningOptimizationEnabled,
                            optimizationState = reasoningOptimizationState,
                            busy = compactionState.busy,
                            onToggleSustained = onToggleSustainedReasoningOptimization,
                            onRequestOneTapOptimize = onRequestOneTapReasoningOptimize,
                            onCancelOptimize = { onCancelReasoningOptimize?.invoke() },
                            onUndoLast = { onUndoReasoningOptimize?.invoke() },
                            onRetryLast = { onRetryReasoningOptimize?.invoke() },
                        )
                    }
                    if (onSetPairedCompactionEnabled != null) {
                        OrbisPairedCompactionCard(compactionState, onSetPairedCompactionEnabled)
                    }
                    if (onOriginalArchives != null) BudgetCard {
                        Text("压缩前原文保留", fontWeight = FontWeight.Bold)
                        Text("AI 压缩前默认另存完整原文窗口，可关闭；只读档案独立可选。原文不会自动加入当前上下文。", fontSize = 12.sp)
                        TextButton(onClick = onOriginalArchives) { Text("分支、原文保留开关与管理") }
                    }
                    if (segmentArchiveRecords.isNotEmpty()) {
                        var inspectingSegment by remember {
                            mutableStateOf<me.rerere.rikkahub.data.ai.segmentarchive.SegmentArchiveRecord?>(null)
                        }
                        BudgetCard {
                            Text("局部归档（抽段摘要）", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            Text("聊天原文完整保留，生效中的局部归档在发给模型时用「本助手整理」的摘要代替该段对话。",
                                fontSize = 12.sp, lineHeight = 18.sp, color = colors.mutedInk)
                            segmentArchiveRecords.forEach { (record, status) ->
                                val statusLabel = when (status) {
                                    "active" -> "生效中"
                                    "cold_archived" -> "已冷归档（不占上下文）"
                                    "restored" -> "已恢复"
                                    "source_changed" -> "原文已改动（未折叠）"
                                    else -> "不在当前分支"
                                }
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(10.dp),
                                    color = colors.panel,
                                    border = BorderStroke(0.8.dp, colors.border),
                                ) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text("《${record.title}》", fontWeight = FontWeight.SemiBold, fontSize = 13.sp, modifier = Modifier.weight(1f))
                                            Text(statusLabel, fontSize = 11.sp, color = colors.mutedInk)
                                        }
                                        Text("${record.sourceMessageIds.size} 条原文 · 约 ${record.approximateCharacters} 字符 · ${record.authorLabel}",
                                            fontSize = 11.sp, color = colors.mutedInk)
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            TextButton(
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                                onClick = { inspectingSegment = record },
                                            ) { Text("查看摘要", fontSize = 12.sp) }
                                            if (!record.restored && onToggleColdSegmentArchive != null) {
                                                TextButton(
                                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                                    onClick = { onToggleColdSegmentArchive(record.id, !record.coldArchived) },
                                                ) { Text(if (record.coldArchived) "移回摘要" else "移入冷归档", fontSize = 12.sp) }
                                            }
                                            if (!record.restored && onRestoreSegmentArchive != null) {
                                                TextButton(
                                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                                    onClick = { onRestoreSegmentArchive(record.id) },
                                                ) { Text("恢复进上下文", fontSize = 12.sp) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        inspectingSegment?.let { target ->
                            me.rerere.rikkahub.ui.components.message.OrbisSegmentArchiveSummaryDialog(
                                archive = target,
                                onRestore = if (!target.restored && onRestoreSegmentArchive != null) {
                                    {
                                        onRestoreSegmentArchive(target.id)
                                        inspectingSegment = null
                                    }
                                } else null,
                                onDismiss = { inspectingSegment = null },
                            )
                        }
                    }
                    if (onManualContext != null) BudgetCard {
                        Text("人类手动整理", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text("超过模型上限、暂时无法回复时也能使用。可手写摘要，或选择分段数、填写要求来生成摘要；预览确认后保留一个完整原文存档。",
                            fontSize = 12.sp, lineHeight = 19.sp)
                        Button(onClick = onManualContext, enabled = !compactionState.busy,
                            modifier = Modifier.fillMaxWidth().testTag("orbis-manual-context-open")) {
                            Text("选择范围 · 保留原文整理")
                        }
                        Text("手写整理只在本机进行；点“开始生成”才请求模型并可能计费。分段成功后逐段保存，可断点继续；不会自动续聊。",
                            fontSize = 11.sp, lineHeight = 18.sp, color = colors.mutedInk)
                    }
                    BudgetCard {
                        Text("提醒阈值", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text("你定阈值，AI 决定是否与何时压缩。前端只提醒，不代写摘要、不强制压缩。",
                            fontSize = 12.sp, lineHeight = 19.sp)
                        val sliderTokens = parseOrbisCompactionThreshold(draftThreshold) ?: budget.reminderThresholdTokens
                        Slider(value = sliderTokens.toFloat(), valueRange = 0f..1_000_000f, steps = 99,
                            enabled = onSaveThreshold != null,
                            onValueChange = {
                                draftThreshold = (it / 10_000f).roundToInt().times(10_000).toString()
                                thresholdDirty = true
                                thresholdError = null
                            }, onValueChangeFinished = saveThreshold,
                            modifier = Modifier.testTag("orbis-context-threshold-slider")
                                .semantics { contentDescription = "压缩提醒阈值，0 关闭提醒，最大 1M tokens" })
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("0 · 提醒关闭", fontSize = 10.sp, color = colors.mutedInk)
                            Text("1M", fontSize = 10.sp, color = colors.mutedInk)
                        }
                        OutlinedTextField(value = draftThreshold,
                            onValueChange = {
                                draftThreshold = it
                                thresholdDirty = true
                                thresholdError = null
                            }, singleLine = true, enabled = onSaveThreshold != null,
                            label = { Text("精确阈值（tokens）") },
                            supportingText = { Text(thresholdError ?: "滑动松手即保存；输入数字后完成或离开输入框即保存。") },
                            isError = thresholdError != null,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { saveThreshold(); focusManager.clearFocus() }),
                            modifier = Modifier.fillMaxWidth().testTag("orbis-context-threshold-input")
                                .onFocusChanged { if (!it.isFocused) saveThreshold() })
                        Text(if (budget.reminderThresholdTokens == 0)
                            "提醒已关闭。AI 仍可自行调用压缩；没有自动压缩。阈值为 0 时不设置回滚 token 上限。"
                        else "从 ${formatOrbisTokenCount(budget.reminderStartsAtTokens!!)}（阈值 90%）开始，在 AI 被唤醒时中性提醒；超过 ${budget.thresholdLabel} 后加强风险提示，仍由 AI 自行决定。",
                            fontSize = 11.sp, lineHeight = 18.sp, color = colors.mutedInk)
                    }
                    if (compactionState.error != null) Surface(color = colors.sand, shape = RoundedCornerShape(12.dp)) {
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(compactionState.error, color = colors.onSand, fontSize = 12.sp, lineHeight = 18.sp)
                            if (onSaveThreshold != null && lastAttemptedThreshold != null &&
                                lastAttemptedThreshold != budget.reminderThresholdTokens &&
                                parseOrbisCompactionThreshold(draftThreshold) == lastAttemptedThreshold) {
                                TextButton(onClick = { thresholdDirty = true; saveThreshold() },
                                    modifier = Modifier.testTag("orbis-context-threshold-retry")) {
                                    Text("重试保存阈值")
                                }
                            }
                        }
                    }
                    BudgetCard {
                        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(budget.percentLabel, fontSize = 31.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold)
                            Text(if (budget.reminderThresholdTokens > 0) "参考用量 / 你设的 ${budget.thresholdLabel}" else "提醒关闭，不计算阈值占比",
                                fontSize = 10.sp, lineHeight = 15.sp, color = colors.mutedInk)
                        }
                        budget.inputRatio?.let {
                            LinearProgressIndicator(progress = { it.toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth(),
                                color = colors.onSand, trackColor = colors.border)
                        }
                        Text("当前参考：${budget.currentUsageTokens?.let { "${formatOrbisTokenCount(it)} tokens" } ?: "暂无可靠数值"}",
                            fontSize = 12.sp, lineHeight = 18.sp)
                        budget.currentUsageSource?.let { Text(orbisCompactionBasisLabel(it), fontSize = 11.sp, lineHeight = 17.sp, color = colors.mutedInk) }
                        budget.requestPreparedAtMillis?.let {
                            Text("请求准备时间：${formatCompactionTime(it)}", fontSize = 11.sp, color = colors.mutedInk)
                        }
                        budget.bodyUsageTokens?.let {
                            Text("保留的聊天正文估算：${formatOrbisTokenCount(it)}（$it tokens）；包含聊天中保留的游戏原文，不是圆环或提醒的分子。",
                                fontSize = 11.sp, lineHeight = 17.sp, color = colors.mutedInk)
                        }
                        budget.breakdown?.takeIf { it.totalTokens > 0L }?.let { bd ->
                            Text(
                                "正文构成估算：摘要 ${formatOrbisTokenCount(bd.summaryTokens)} · 对话 ${formatOrbisTokenCount(bd.dialogueTokens)} · 工具 ${formatOrbisTokenCount(bd.toolTokens)} · 归档卡 ${formatOrbisTokenCount(bd.archiveCardsTokens)}",
                                fontSize = 11.sp,
                                lineHeight = 17.sp,
                                color = colors.mutedInk,
                            )
                        }
                        Text(budgetReason(budget.reason), fontSize = 12.sp, lineHeight = 18.sp)
                        Text("游戏归档保留聊天原文，后续请求排除已确认的详细轮次。可到星夜桌游→对局记录查看是否已归档、未排除原因或手动恢复卡住的待归档对局；AI可用context_compaction_status查看排除数量。",
                            fontSize = 11.sp, lineHeight = 17.sp, color = colors.mutedInk)
                        Text("圆环与 AI 提醒共用整次请求估算，包含系统提示、工具定义、注入内容及供应商用量安全参考。每个请求步骤完成后更新；新回复尚未计入下一次请求。正在生成，或整理、修改历史及切换配置后，旧值不继续冒充当前用量。正文另列，两者不可直接相减当作精确开销。阈值不是模型硬上限或计费数。",
                            fontSize = 11.sp, lineHeight = 17.sp, color = colors.mutedInk)
                    }
                    OrbisLatestRollbackCard(
                        state = compactionState, thresholdTokens = budget.reminderThresholdTokens,
                        onRollbackLatest = onRollbackLatest,
                    )
                    BudgetCard {
                        Text("压缩历史", Modifier.testTag("orbis-compaction-history").semantics { heading() },
                            fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text("记录所属窗口、时间、用量与摘要指纹。删除记录同时删除其可选原文档案及关联撤销点，不删除当前聊天。",
                            fontSize = 11.sp, lineHeight = 18.sp, color = colors.mutedInk)
                        if (compactionState.loading) Text("正在读取压缩记录…", fontSize = 12.sp)
                        else if (compactionState.history.isEmpty()) Text("还没有压缩记录。", fontSize = 12.sp)
                        compactionState.history.sortedByDescending { it.createdAtEpochMillis }.forEach { event ->
                            OrbisCompactionEventRow(event, !compactionState.busy, onDeleteEvent)
                        }
                    }
                    BudgetCard {
                        Text("来源与模型参考", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        Text("当前模型：$modelLabel\n内置目录参考上限：${budget.referenceLimit?.let { "$it tokens" } ?: "未知"}。该上限不是服务器或网关确认的容量。",
                            fontSize = 11.sp, lineHeight = 18.sp, color = colors.mutedInk)
                        Text("最近选中 AI 回复完成时间：${budget.completedAt ?: "未知 / 未完成"}（设备记录时间）。\n与当前模型：${if (budget.modelMatches) "标识一致" else "不一致或未知"}。",
                            fontSize = 11.sp, lineHeight = 18.sp, color = colors.mutedInk)
                        val usage = budget.usage
                        Text(if (usage == null) "该回复没有供应商用量记录。" else
                            "该回复保存的输入：${usage.promptTokens} tokens\n输出：${usage.completionTokens} tokens\n缓存输入字段：${usage.cachedTokens} tokens（0 也可能是未返回）",
                            fontSize = 11.sp, lineHeight = 18.sp)
                        Text("缓存仍占上下文，不从输入扣除。压缩后的旧回复用量只作历史证据；当前估算不沿用归档前的用量。压缩只整理当前对话，不触碰 ST、锚点、日记或工作区。",
                            fontSize = 11.sp, lineHeight = 18.sp, color = colors.mutedInk)
                    }
                }
            }
        }
    }
}

@Composable
internal fun OrbisPairedCompactionCard(state: OrbisCompactionUiState, onChange: (Boolean) -> Unit) {
    BudgetCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            Text("分段压缩范本", Modifier.weight(1f).semantics { heading() },
                fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Switch(checked = state.pairedCompactionEnabled == true, onCheckedChange = onChange,
                enabled = state.pairedCompactionEnabled != null && !state.pairedCompactionLoading && !state.loading && !state.busy,
                modifier = Modifier.testTag("orbis-paired-compaction-switch").semantics { contentDescription = "分段压缩范本" })
        }
        Text("开启后，本会话每次 AI 压缩（含提前压缩）都分段保存思考与摘要，按组显示。", fontSize = 12.sp, lineHeight = 19.sp)
        if (state.pairedCompactionLoading) Text("正在读取设置…", fontSize = 12.sp)
        state.pairedCompactionError?.let { Text(it, Modifier.testTag("orbis-paired-compaction-error"), fontSize = 12.sp) }
        state.pairedCompactionActionError?.let { Text(it, Modifier.testTag("orbis-paired-compaction-action-error"), fontSize = 12.sp) }
    }
}

@Composable
private fun OrbisLatestRollbackCard(
    state: OrbisCompactionUiState,
    thresholdTokens: Int,
    onRollbackLatest: (() -> Unit)?,
) {
    val event = state.latestRollback ?: return
    val colors = OrbisTheme.colors
    val limitMessage = orbisRollbackLimitMessage(state.projectedRollbackTokens, thresholdTokens)
    BudgetCard {
        Text("撤销本次压缩", fontWeight = FontWeight.Bold, fontSize = 14.sp)
        Text("仅当前窗口的最近一次压缩。撤销会恢复压缩前上下文，并保留之后的新消息；较大的上下文可能再次卡顿。",
            fontSize = 11.sp, lineHeight = 18.sp, color = colors.mutedInk)
        Text("本次：${formatCompactionTime(event.createdAtEpochMillis)}\n恢复后预计：${state.projectedRollbackTokens?.let { "${formatOrbisTokenCount(it)} tokens" } ?: "提交时核验"}",
            fontSize = 12.sp, lineHeight = 19.sp)
        if (limitMessage != null) Text(limitMessage, fontSize = 12.sp, lineHeight = 19.sp, color = colors.onSand)
        if (state.busy) Text("请等本轮回复或正在进行的操作结束。", fontSize = 11.sp, color = colors.mutedInk)
        Button(onClick = { onRollbackLatest?.invoke() },
            enabled = onRollbackLatest != null && !state.busy && event.rollbackAvailable && limitMessage == null,
            modifier = Modifier.fillMaxWidth().testTag("orbis-compaction-rollback-latest")) {
            Text("撤销本次压缩")
        }
    }
}

/** No row click handler: past events can never become arbitrary rollback entry points. */
@Composable
private fun OrbisCompactionEventRow(event: OrbisCompactionEvent, canEdit: Boolean, onDeleteEvent: ((Uuid) -> Unit)?) {
    val colors = OrbisTheme.colors
    var confirmDelete by remember(event.id) { mutableStateOf(false) }
    if (confirmDelete) androidx.compose.material3.AlertDialog(onDismissRequest = { confirmDelete = false },
        title = { Text("删除压缩记录？") },
        text = { Text("同时删除这次压缩的可选原文档案和关联撤销点，不删除当前聊天。不可撤销。") },
        confirmButton = { TextButton(enabled = canEdit, onClick = { confirmDelete = false; onDeleteEvent?.invoke(event.id) }, modifier = Modifier.testTag("orbis-compaction-delete-confirm")) { Text("确认删除") } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } })
    Surface(Modifier.fillMaxWidth().testTag("orbis-compaction-event-${event.id}"),
        shape = RoundedCornerShape(12.dp), color = colors.panel, contentColor = colors.ink) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(event.windowTitle.ifBlank { "未命名窗口" }, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text("${formatCompactionTime(event.createdAtEpochMillis)} · ${if (event.status == "rolled_back") "已撤销" else "已压缩"}",
                fontSize = 11.sp, color = colors.mutedInk)
            Text("${formatOrbisTokenCount(event.beforeTokens)} → ${formatOrbisTokenCount(event.afterTokens)} tokens · 保留 ${event.keptRecent} 条原文",
                fontSize = 12.sp, lineHeight = 19.sp)
            Text("前：${orbisCompactionBasisLabel(event.beforeBasis)}\n后：${orbisCompactionBasisLabel(event.afterBasis)}",
                fontSize = 10.sp, lineHeight = 16.sp, color = colors.mutedInk)
            SelectionContainer {
                Text("SHA-256\n${event.summaryHash}", fontSize = 10.sp, lineHeight = 15.sp,
                    fontFamily = FontFamily.Monospace, color = colors.mutedInk)
            }
            if (onDeleteEvent != null) TextButton(onClick = { confirmDelete = true }, enabled = canEdit,
                modifier = Modifier.align(Alignment.End).testTag("orbis-compaction-delete-${event.id}")) {
                Text("删除记录", fontSize = 11.sp)
            }
        }
    }
}

private fun formatCompactionTime(epochMillis: Long): String = runCatching {
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(epochMillis))
}.getOrDefault("时间未知")

@Composable
private fun BudgetCard(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    val colors = OrbisTheme.colors
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = colors.raisedPanel,
        contentColor = colors.ink, border = BorderStroke(1.dp, colors.border.copy(alpha = .6f))) {
        Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(9.dp), content = content)
    }
}

private fun budgetReason(reason: OrbisBudgetReason): String = when (reason) {
    OrbisBudgetReason.READY_REFERENCE -> "比例来自最近供应商输入用量，仅供参考；不是下一次请求的精确占用。"
    OrbisBudgetReason.CURRENT_ESTIMATE -> "最近请求与 AI 提醒使用同一估算值，不是供应商实测或下一次请求的精确值。"
    OrbisBudgetReason.REQUEST_ESTIMATE_UNAVAILABLE -> "暂无与当前分支和配置匹配的请求记录；下一次正常请求完成后更新。不会把正文或旧供应商用量冒充请求占比。"
    OrbisBudgetReason.ESTIMATE_PENDING -> "正在计算当前参考用量，不先套用压缩前或旧窗口的数据。"
    OrbisBudgetReason.REMINDERS_DISABLED -> "已关闭阈值提醒；这不影响 AI 自主提交压缩。"
    OrbisBudgetReason.GENERATING -> "正在生成或等待工具，本轮用量尚未稳定，暂不显示比例。"
    OrbisBudgetReason.NO_ASSISTANT -> "当前分支还没有 AI 回复；暂没有可用输入用量。"
    OrbisBudgetReason.MODEL_UNKNOWN -> "当前模型或该消息的模型标识未知，不将旧用量冒充当前值。"
    OrbisBudgetReason.MODEL_CHANGED -> "当前模型与该消息模型不同，不将旧模型用量算作当前占比。"
    OrbisBudgetReason.INCOMPLETE -> "这条回复尚未完成，或已中断；没有可靠完成用量。"
    OrbisBudgetReason.TOOL_CONTINUATION -> "这条回复包含工具调用；旧用量有续轮合并歧义，不能据此计算占比。"
    OrbisBudgetReason.USAGE_MISSING -> "最后一条 AI 回复没有可用输入用量，不冒用更早回复的数据。"
    OrbisBudgetReason.USAGE_INVALID -> "保存的用量字段无效，不能计算占比。"
    OrbisBudgetReason.HISTORY_EDITED -> "历史记录已整理；该回复用量仍保留作历史记录，不再用于估算当前上下文。"
    OrbisBudgetReason.LIMIT_UNKNOWN -> "模型参考上限未知；可自行设置提醒阈值，它不会扩大真实模型容量。"
}

package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.ai.segmentarchive.SegmentArchiveRecord
import me.rerere.rikkahub.data.ai.segmentarchive.estimateTokenSavings
import me.rerere.rikkahub.data.model.OrbisBudgetReason
import me.rerere.rikkahub.data.model.OrbisCompactionEvent
import me.rerere.rikkahub.data.model.OrbisContextBudget
import me.rerere.rikkahub.data.model.formatOrbisTokenCount
import me.rerere.rikkahub.data.orbis.theme.ThemeDrawing
import me.rerere.rikkahub.ui.components.message.ThemeRingDecoration
import me.rerere.rikkahub.ui.hooks.rememberSharedPreferenceBoolean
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
    onDeleteEventsBatch: ((List<Uuid>) -> Unit)? = null,
    onRollbackLatest: (() -> Unit)? = null,
    onOpen: (() -> Unit)? = null,
    onManualContext: (() -> Unit)? = null,
    onOriginalArchives: (() -> Unit)? = null,
    onSetPairedCompactionEnabled: ((Boolean) -> Unit)? = null,
    segmentArchiveRecords: List<Pair<SegmentArchiveRecord, String>> = emptyList(),
    onDeleteRestoredSegmentArchive: ((SegmentArchiveRecord) -> Unit)? = null,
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
    onResumeReasoningOptimize: (() -> Unit)? = null,
    onDiscardReasoningResume: (() -> Unit)? = null,
    onRetryReadReasoningCheckpoint: (() -> Unit)? = null,
    onRetryClearReasoningCheckpointFile: (() -> Unit)? = null,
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
        onDeleteEventsBatch = onDeleteEventsBatch,
        onRollbackLatest = onRollbackLatest, onDismiss = { open = false },
        onManualContext = onManualContext?.let { action -> { open = false; action() } },
        onOriginalArchives = onOriginalArchives?.let { action -> { open = false; action() } },
        onSetPairedCompactionEnabled = onSetPairedCompactionEnabled,
        segmentArchiveRecords = segmentArchiveRecords,
        onDeleteRestoredSegmentArchive = onDeleteRestoredSegmentArchive,
        onRestoreSegmentArchive = onRestoreSegmentArchive,
        onToggleColdSegmentArchive = onToggleColdSegmentArchive,
        sustainedReasoningOptimizationEnabled = sustainedReasoningOptimizationEnabled,
        reasoningOptimizationState = reasoningOptimizationState,
        onToggleSustainedReasoningOptimization = onToggleSustainedReasoningOptimization,
        onRequestOneTapReasoningOptimize = onRequestOneTapReasoningOptimize?.let { action -> { open = false; action() } },
        onCancelReasoningOptimize = onCancelReasoningOptimize,
        onUndoReasoningOptimize = onUndoReasoningOptimize,
        onRetryReasoningOptimize = onRetryReasoningOptimize,
        onResumeReasoningOptimize = onResumeReasoningOptimize?.let { action -> { open = false; action() } },
        onDiscardReasoningResume = onDiscardReasoningResume,
        onRetryReadReasoningCheckpoint = onRetryReadReasoningCheckpoint,
        onRetryClearReasoningCheckpointFile = onRetryClearReasoningCheckpointFile,
    )
}

@Composable
internal fun OrbisContextBudgetSheet(
    budget: OrbisContextBudget,
    modelLabel: String,
    compactionState: OrbisCompactionUiState = OrbisCompactionUiState(),
    onSaveThreshold: ((Int) -> Unit)? = null,
    onDeleteEvent: ((Uuid) -> Unit)? = null,
    onDeleteEventsBatch: ((List<Uuid>) -> Unit)? = null,
    onRollbackLatest: (() -> Unit)? = null,
    onManualContext: (() -> Unit)? = null,
    onOriginalArchives: (() -> Unit)? = null,
    onSetPairedCompactionEnabled: ((Boolean) -> Unit)? = null,
    segmentArchiveRecords: List<Pair<SegmentArchiveRecord, String>> = emptyList(),
    onDeleteRestoredSegmentArchive: ((SegmentArchiveRecord) -> Unit)? = null,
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
    onResumeReasoningOptimize: (() -> Unit)? = null,
    onDiscardReasoningResume: (() -> Unit)? = null,
    onRetryReadReasoningCheckpoint: (() -> Unit)? = null,
    onRetryClearReasoningCheckpointFile: (() -> Unit)? = null,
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
            Column(Modifier.fillMaxWidth().fillMaxHeight(.90f).navigationBarsPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("上下文与压缩", Modifier.weight(1f).semantics { heading() },
                        fontSize = 18.sp, lineHeight = 25.sp, fontWeight = FontWeight.Bold, color = colors.ink)
                    IconButton(onClick = dismiss) { Icon(HugeIcons.Cancel01, "关闭上下文与压缩") }
                }
                OrbisScrollablePanel(modifier = Modifier.weight(1f), windowInsets = WindowInsets(0, 0, 0, 0),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 36.dp)) {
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
                            onResumeLast = { onResumeReasoningOptimize?.invoke() },
                            onDiscardResume = { onDiscardReasoningResume?.invoke() },
                            onRetryReadCheckpoint = { onRetryReadReasoningCheckpoint?.invoke() },
                            onRetryClearCheckpointFile = { onRetryClearReasoningCheckpointFile?.invoke() },
                        )
                    }
                    if (onSetPairedCompactionEnabled != null) {
                        OrbisPairedCompactionCard(compactionState, onSetPairedCompactionEnabled)
                    }
                    if (onOriginalArchives != null) BudgetCard {
                        Text("压缩前原文保留", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text("AI 压缩前默认另存完整原文窗口，不占当前上下文；只读档案也可单独开关。",
                            fontSize = 12.sp, lineHeight = 18.sp, color = colors.mutedInk)
                        TextButton(onClick = onOriginalArchives, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                            Text("分支、原文保留开关与管理")
                        }
                    }
                    if (segmentArchiveRecords.isNotEmpty()) {
                        val owner = segmentArchiveRecords.first().first
                        val scope = "${owner.assistantId}_${owner.conversationId}"
                        var showRestored by rememberSharedPreferenceBoolean(
                            "orbis_show_restored_segments_$scope",
                            true,
                        )
                        var inspectingSegment by remember(scope) { mutableStateOf<SegmentArchiveRecord?>(null) }
                        val segmentEstimates = remember(segmentArchiveRecords) {
                            segmentArchiveRecords.associate { (rec, _) -> rec.id to rec.estimateTokenSavings() }
                        }
                        val headerSummary = remember(segmentArchiveRecords, segmentEstimates) {
                            summarizeSegmentArchiveHeader(segmentArchiveRecords, segmentEstimates)
                        }
                        var listExpanded by rememberSharedPreferenceBoolean(
                            "orbis_segment_archive_list_expanded_$scope",
                            headerSummary.defaultExpanded,
                        )
                        BudgetCard {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    "局部归档（抽段摘要）",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    modifier = Modifier.testTag("orbis-segment-list-collapse-toggle"),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    onClick = { listExpanded = !listExpanded },
                                ) {
                                    Text(
                                        text = if (listExpanded) "收起列表" else "展开全部（${headerSummary.totalCount} 条）",
                                        fontSize = 12.sp,
                                    )
                                }
                            }
                            Text(
                                text = formatSegmentArchiveHeaderSummaryLine(headerSummary),
                                modifier = Modifier.testTag("orbis-segment-list-summary"),
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = colors.onSand,
                                fontWeight = FontWeight.Medium,
                            )
                            if (listExpanded) {
                                Text("聊天原文完整保留，生效中的局部归档在发给模型时用「本助手整理」的摘要代替该段对话。",
                                    fontSize = 12.sp, lineHeight = 18.sp, color = colors.mutedInk)
                                if (headerSummary.restoredCount > 0) {
                                    TextButton(
                                        modifier = Modifier.testTag("orbis-segment-toggle-restored"),
                                        onClick = { showRestored = !showRestored },
                                    ) { Text(if (showRestored) "隐藏已恢复记录（${headerSummary.restoredCount}）" else "显示已恢复记录（${headerSummary.restoredCount}）") }
                                }
                                segmentArchiveRecords.forEach { (record, status) ->
                                    if (record.restored && !showRestored) return@forEach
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
                                            val est = segmentEstimates[record.id]
                                            val savedSuffix = if (!record.restored && est != null && est.savedTokens > 0L) {
                                                " · 预计省 ~${formatOrbisTokenCount(est.savedTokens)} Token"
                                            } else ""
                                            Text("${record.sourceMessageIds.size} 条原文 · 约 ${record.approximateCharacters} 字符$savedSuffix · ${record.authorLabel}",
                                                fontSize = 11.sp, color = colors.mutedInk)
                                            if (record.restored) record.restoredAtMs?.let {
                                                Text("恢复于 ${formatCompactionTime(it)}", fontSize = 11.sp, color = colors.mutedInk)
                                            }
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                TextButton(
                                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                                    onClick = { inspectingSegment = record },
                                                ) { Text("查看摘要", fontSize = 12.sp) }
                                                if (record.restored && !record.coldArchived && onDeleteRestoredSegmentArchive != null) {
                                                    RestoredSegmentDeleteButton(record, onDeleteRestoredSegmentArchive)
                                                }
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
                        }
                        inspectingSegment?.takeIf { selected -> segmentArchiveRecords.any { it.first == selected } }?.let { target ->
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
                        Text("超过模型上限无法回复时也能用。支持手写摘要或分段生成，确认后会另存完整原文存档。",
                            fontSize = 12.sp, lineHeight = 18.sp, color = colors.mutedInk)
                        Button(onClick = onManualContext, enabled = !compactionState.busy,
                            modifier = Modifier.fillMaxWidth().testTag("orbis-manual-context-open")) {
                            Text("选择范围 · 保留原文整理")
                        }
                        OrbisCollapsibleHint(
                            summary = "手写仅在本机进行；点“开始生成”才请求模型。",
                            detail = "手写整理完全在本机完成；点击「开始生成」才会调用所选模型并可能计费。分段生成每完成一段都会保存草稿，支持断点继续；应用摘要后不会自动续聊。",
                        )
                    }
                    BudgetCard {
                        Text("提醒阈值", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text("你定提醒线，由 AI 自己决定是否以及何时压缩。",
                            fontSize = 12.sp, lineHeight = 18.sp, color = colors.mutedInk)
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
                            supportingText = { Text(thresholdError ?: "拖动松手或完成输入后自动保存。") },
                            isError = thresholdError != null,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { saveThreshold(); focusManager.clearFocus() }),
                            modifier = Modifier.fillMaxWidth().testTag("orbis-context-threshold-input")
                                .onFocusChanged { if (!it.isFocused) saveThreshold() })
                        Text(if (budget.reminderThresholdTokens == 0)
                            "提醒已关闭，AI 仍可自行压缩；此时不设回滚上限。"
                        else "从 ${formatOrbisTokenCount(budget.reminderStartsAtTokens!!)}（阈值 90%）开始轻声提醒 AI，超过 ${budget.thresholdLabel} 后加强提示。",
                            fontSize = 11.sp, lineHeight = 17.sp, color = colors.mutedInk)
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
                        OrbisCollapsibleHint(
                            summary = "按整次请求估算，含系统提示与工具；新回复在下轮计入。",
                            detail = "圆环与 AI 提醒共用整次请求估算（含系统提示、工具定义、注入内容及供应商回执参考），每步完成后更新；正在生成、整理历史或切换配置后不冒用旧值，阈值也不是模型硬上限或计费数。\n\n已确认归档的游戏对局会保留聊天原文、后续请求自动排除详细轮次；可在「星夜桌游 → 对局记录」查看状态。",
                        )
                    }
                    OrbisLatestRollbackCard(
                        state = compactionState, thresholdTokens = budget.reminderThresholdTokens,
                        onRollbackLatest = onRollbackLatest,
                    )
                    BudgetCard {
                        val sortedHistory = remember(compactionState.history) {
                            compactionState.history.sortedByDescending { it.createdAtEpochMillis }
                        }
                        val cleanableEvents = remember(sortedHistory, compactionState.latestRollback?.id) {
                            selectCleanableCompactionEvents(sortedHistory, compactionState.latestRollback?.id)
                        }
                        val rolledBackCleanable = remember(cleanableEvents) {
                            cleanableEvents.filter { it.status == "rolled_back" }
                        }
                        val historySummary = remember(sortedHistory, compactionState.latestRollback?.id) {
                            summarizeCompactionHistoryHeader(sortedHistory, compactionState.latestRollback?.id)
                        }
                        val historyScope = sortedHistory.firstOrNull()?.assistantId?.toString() ?: "default"
                        var historyExpanded by rememberSharedPreferenceBoolean(
                            "orbis_compaction_history_expanded_$historyScope",
                            historySummary.defaultExpanded,
                        )
                        var visibleHistoryCount by remember(historyScope) {
                            mutableIntStateOf(ORBIS_COMPACTION_HISTORY_PAGE_SIZE)
                        }
                        var showBatchCleanDialog by remember { mutableStateOf(false) }
                        var batchCleanRolledBackOnly by remember { mutableStateOf(false) }
                        if (showBatchCleanDialog && onDeleteEventsBatch != null) {
                            val targets = if (batchCleanRolledBackOnly && rolledBackCleanable.isNotEmpty()) {
                                rolledBackCleanable
                            } else {
                                cleanableEvents
                            }
                            val targetWindowCount = targets.map { it.conversationId }.distinct().size
                            val scopePhrase = if (targetWindowCount > 1) {
                                "本助手跨 $targetWindowCount 个窗口的 ${targets.size} 条旧压缩记录（包含未展开的历史条目）"
                            } else {
                                "本助手共 ${targets.size} 条旧压缩记录（包含未展开的历史条目）"
                            }
                            val skippedArchiveNote = if (historySummary.skippedOriginalArchiveCount > 0) {
                                "；已自动排除 ${historySummary.skippedOriginalArchiveCount} 条含只读原文档案的记录"
                            } else ""
                            androidx.compose.material3.AlertDialog(
                                onDismissRequest = { showBatchCleanDialog = false },
                                title = { Text("清理 ${targets.size} 条旧压缩记录？") },
                                text = {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(
                                            "将永久删除$scopePhrase。",
                                            fontSize = 13.sp,
                                            lineHeight = 19.sp,
                                        )
                                        Text(
                                            "安全保留：当前聊天正文、各窗口最近一次可撤销点，以及附带只读原文档案的记录均不会被批量删除$skippedArchiveNote。如需删除含原文档案的记录，请单条确认删除或到「压缩前原文保留」管理。不可撤销。",
                                            fontSize = 12.sp,
                                            lineHeight = 18.sp,
                                            color = colors.mutedInk,
                                        )
                                        if (rolledBackCleanable.isNotEmpty() && rolledBackCleanable.size < cleanableEvents.size) {
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                TextButton(onClick = { batchCleanRolledBackOnly = false }) {
                                                    Text(
                                                        if (!batchCleanRolledBackOnly) "● 全部旧记录（${cleanableEvents.size}）"
                                                        else "○ 全部旧记录（${cleanableEvents.size}）",
                                                        fontSize = 12.sp,
                                                    )
                                                }
                                                TextButton(onClick = { batchCleanRolledBackOnly = true }) {
                                                    Text(
                                                        if (batchCleanRolledBackOnly) "● 仅已撤销（${rolledBackCleanable.size}）"
                                                        else "○ 仅已撤销（${rolledBackCleanable.size}）",
                                                        fontSize = 12.sp,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                },
                                confirmButton = {
                                    TextButton(
                                        enabled = !compactionState.busy && targets.isNotEmpty(),
                                        modifier = Modifier.testTag("orbis-compaction-batch-clean-confirm"),
                                        onClick = {
                                            val ids = targets.map { it.id }
                                            showBatchCleanDialog = false
                                            onDeleteEventsBatch(ids)
                                        },
                                    ) { Text("确认清理") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { showBatchCleanDialog = false }) { Text("取消") }
                                },
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("压缩历史", Modifier.weight(1f).testTag("orbis-compaction-history").semantics { heading() },
                                fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            if (sortedHistory.isNotEmpty()) {
                                TextButton(
                                    modifier = Modifier.testTag("orbis-compaction-history-collapse-toggle"),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    onClick = { historyExpanded = !historyExpanded },
                                ) {
                                    Text(
                                        text = if (historyExpanded) "收起列表" else "展开全部（${sortedHistory.size} 条）",
                                        fontSize = 12.sp,
                                    )
                                }
                            }
                        }
                        if (sortedHistory.isNotEmpty()) {
                            Text(
                                text = formatCompactionHistoryHeaderSummaryLine(historySummary),
                                modifier = Modifier.testTag("orbis-compaction-history-summary"),
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = colors.onSand,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                "本助手全部窗口历史；单条删除会一并删其只读原文档案，批量清理默认保留含原文记录。",
                                modifier = Modifier.weight(1f),
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = colors.mutedInk,
                            )
                            if (onDeleteEventsBatch != null && cleanableEvents.isNotEmpty()) {
                                TextButton(
                                    modifier = Modifier.testTag("orbis-compaction-batch-clean"),
                                    enabled = !compactionState.busy,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    onClick = {
                                        batchCleanRolledBackOnly = false
                                        showBatchCleanDialog = true
                                    },
                                ) {
                                    Text("清理旧记录（${cleanableEvents.size}）", fontSize = 11.sp)
                                }
                            }
                        }
                        if (compactionState.loading) Text("正在读取压缩记录…", fontSize = 12.sp)
                        else if (sortedHistory.isEmpty()) Text("还没有压缩记录。", fontSize = 12.sp, color = colors.mutedInk)
                        else if (historyExpanded) {
                            val shown = sortedHistory.take(visibleHistoryCount)
                            shown.forEach { event ->
                                OrbisCompactionEventRow(event, !compactionState.busy, onDeleteEvent)
                            }
                            if (sortedHistory.size > visibleHistoryCount) {
                                TextButton(
                                    modifier = Modifier.fillMaxWidth().testTag("orbis-compaction-history-load-more"),
                                    onClick = { visibleHistoryCount += ORBIS_COMPACTION_HISTORY_PAGE_SIZE },
                                ) {
                                    Text("加载更多记录（还有 ${sortedHistory.size - visibleHistoryCount} 条）", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                    BudgetCard {
                        var modelRefExpanded by rememberSaveable { mutableStateOf(false) }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("来源与模型参考", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                Text(
                                    "$modelLabel · 参考上限 ${budget.referenceLimit?.let { formatOrbisTokenCount(it.toLong()) } ?: "未知"}",
                                    fontSize = 11.sp,
                                    color = colors.mutedInk,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TextButton(
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                onClick = { modelRefExpanded = !modelRefExpanded },
                            ) {
                                Text(if (modelRefExpanded) "收起" else "展开详情", fontSize = 11.sp)
                            }
                        }
                        AnimatedVisibility(visible = modelRefExpanded) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("当前模型：$modelLabel\n内置目录参考上限：${budget.referenceLimit?.let { "$it tokens" } ?: "未知"}（非服务端保证容量）。",
                                    fontSize = 11.sp, lineHeight = 17.sp, color = colors.mutedInk)
                                Text("最近回复完成：${budget.completedAt ?: "未知 / 未完成"} · 与当前模型${if (budget.modelMatches) "一致" else "不一致或未知"}。",
                                    fontSize = 11.sp, lineHeight = 17.sp, color = colors.mutedInk)
                                val usage = budget.usage
                                Text(if (usage == null) "该回复没有供应商用量记录。" else
                                    "输入 ${usage.promptTokens} · 输出 ${usage.completionTokens} · 缓存 ${usage.cachedTokens} tokens",
                                    fontSize = 11.sp, lineHeight = 17.sp)
                                Text("缓存仍占上下文不从输入扣除。压缩只整理当前对话，不触碰 ST、锚点、日记或工作区。",
                                    fontSize = 11.sp, lineHeight = 17.sp, color = colors.mutedInk)
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }
}

@Composable
private fun RestoredSegmentDeleteButton(record: SegmentArchiveRecord, onDelete: (SegmentArchiveRecord) -> Unit) {
    var confirming by remember(record) { mutableStateOf(false) }
    TextButton(
        onClick = { confirming = true },
        modifier = Modifier.testTag("orbis-segment-delete-${record.id}"),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
    ) { Text("删除记录", fontSize = 12.sp) }
    if (confirming) androidx.compose.material3.AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text("删除这条已恢复记录？") },
        text = { Text("将永久删除《${record.title}》的摘要和归档原文副本。聊天原文、分支和其他归档都会保留。") },
        confirmButton = {
            TextButton(
                modifier = Modifier.testTag("orbis-segment-delete-confirm"),
                onClick = {
                    if (confirming) {
                        confirming = false
                        onDelete(record)
                    }
                },
            ) { Text("确认删除") }
        },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text("取消") } },
    )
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
        Text("本会话开启此项，或助手开启「保持思考链优化」时，AI 压缩会按组显示思考与摘要。两项都关闭后，新摘要显示为「完整正文」。", fontSize = 12.sp, lineHeight = 19.sp)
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
    var showDetail by remember(event.id) { mutableStateOf(false) }
    if (confirmDelete) androidx.compose.material3.AlertDialog(onDismissRequest = { confirmDelete = false },
        title = { Text("删除压缩记录？") },
        text = { Text("同时删除这次压缩的可选原文档案和关联撤销点，不删除当前聊天。不可撤销。") },
        confirmButton = { TextButton(enabled = canEdit, onClick = { confirmDelete = false; onDeleteEvent?.invoke(event.id) }, modifier = Modifier.testTag("orbis-compaction-delete-confirm")) { Text("确认删除") } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } })
    Surface(Modifier.fillMaxWidth().testTag("orbis-compaction-event-${event.id}"),
        shape = RoundedCornerShape(12.dp), color = colors.panel, contentColor = colors.ink,
        border = BorderStroke(0.8.dp, colors.border.copy(alpha = 0.55f))) {
        Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = event.windowTitle.ifBlank { "未命名窗口" },
                    modifier = Modifier.weight(1f),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val badgeText = when {
                    event.status == "rolled_back" -> "已撤销"
                    event.rollbackAvailable -> "可撤销"
                    else -> "已压缩"
                }
                val badgeBg = when {
                    event.rollbackAvailable && event.status != "rolled_back" -> colors.sand
                    else -> colors.tintedPanel
                }
                val badgeInk = when {
                    event.rollbackAvailable && event.status != "rolled_back" -> colors.onSand
                    else -> colors.mutedInk
                }
                if (event.hasOriginalArchive) {
                    Surface(shape = RoundedCornerShape(999.dp), color = colors.tintedPanel, contentColor = colors.indigo) {
                        Text("含原文", fontSize = 10.sp, fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                    }
                }
                Surface(shape = RoundedCornerShape(999.dp), color = badgeBg, contentColor = badgeInk) {
                    Text(badgeText, fontSize = 10.sp, fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp))
                }
            }
            Text(
                "${formatCompactionTime(event.createdAtEpochMillis)} · ${formatOrbisTokenCount(event.beforeTokens)} → ${formatOrbisTokenCount(event.afterTokens)} · 留 ${event.keptRecent} 条",
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = colors.mutedInk,
            )
            AnimatedVisibility(visible = showDetail) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(top = 2.dp)) {
                    Text("前：${orbisCompactionBasisLabel(event.beforeBasis)}\n后：${orbisCompactionBasisLabel(event.afterBasis)}",
                        fontSize = 10.sp, lineHeight = 15.sp, color = colors.mutedInk)
                    SelectionContainer {
                        Text("SHA-256\n${event.summaryHash}", fontSize = 10.sp, lineHeight = 14.sp,
                            fontFamily = FontFamily.Monospace, color = colors.mutedInk)
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = { showDetail = !showDetail },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.testTag("orbis-compaction-detail-${event.id}"),
                ) {
                    Text(if (showDetail) "收起详情" else "指纹与详情", fontSize = 11.sp)
                }
                if (onDeleteEvent != null) TextButton(
                    onClick = { confirmDelete = true },
                    enabled = canEdit,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.testTag("orbis-compaction-delete-${event.id}"),
                ) {
                    Text("删除记录", fontSize = 11.sp)
                }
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
    OrbisBudgetReason.CARRIED_ESTIMATE -> "参考占比 = 最近一次成功请求回执 + 后续新增内容估算（如刚发消息、遇到 429/报错或拍一拍）；下一轮正常完成后更新。"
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

internal const val ORBIS_SEGMENT_ARCHIVE_AUTO_COLLAPSE_THRESHOLD = 2

internal data class OrbisSegmentArchiveSummaryHeader(
    val totalCount: Int,
    val activeCount: Int,
    val coldCount: Int,
    val restoredCount: Int,
    val sourceChangedCount: Int,
    val otherBranchCount: Int,
    val activeSavedTokens: Long,
    val defaultExpanded: Boolean,
)

internal fun summarizeSegmentArchiveHeader(
    records: List<Pair<SegmentArchiveRecord, String>>,
    estimates: Map<String, me.rerere.rikkahub.data.ai.segmentarchive.SegmentArchiveTokenEstimate> =
        records.associate { (rec, _) -> rec.id to rec.estimateTokenSavings() },
): OrbisSegmentArchiveSummaryHeader {
    var activeCount = 0
    var coldCount = 0
    var restoredCount = 0
    var sourceChangedCount = 0
    var otherBranchCount = 0
    var activeSavedTotal = 0L
    for ((record, status) in records) {
        when {
            record.restored || status == "restored" -> restoredCount++
            status == "active" -> {
                activeCount++
                activeSavedTotal += estimates[record.id]?.savedTokens ?: 0L
            }
            status == "cold_archived" -> {
                coldCount++
                activeSavedTotal += estimates[record.id]?.savedTokens ?: 0L
            }
            status == "source_changed" -> sourceChangedCount++
            else -> otherBranchCount++
        }
    }
    return OrbisSegmentArchiveSummaryHeader(
        totalCount = records.size,
        activeCount = activeCount,
        coldCount = coldCount,
        restoredCount = restoredCount,
        sourceChangedCount = sourceChangedCount,
        otherBranchCount = otherBranchCount,
        activeSavedTokens = activeSavedTotal,
        defaultExpanded = records.size <= ORBIS_SEGMENT_ARCHIVE_AUTO_COLLAPSE_THRESHOLD,
    )
}

internal fun formatSegmentArchiveHeaderSummaryLine(summary: OrbisSegmentArchiveSummaryHeader): String =
    buildList {
        add("共 ${summary.totalCount} 条")
        add("生效 ${summary.activeCount} 条")
        if (summary.coldCount > 0) add("冷归档 ${summary.coldCount} 条")
        if (summary.sourceChangedCount > 0) add("原文已改动 ${summary.sourceChangedCount} 条")
        if (summary.otherBranchCount > 0) add("其他分支 ${summary.otherBranchCount} 条")
        if (summary.restoredCount > 0) add("已恢复 ${summary.restoredCount} 条")
        if (summary.activeSavedTokens > 0L) {
            add("累计预计省 ~${formatOrbisTokenCount(summary.activeSavedTokens)} Token")
        }
    }.joinToString(" · ")

internal const val ORBIS_COMPACTION_HISTORY_AUTO_COLLAPSE_THRESHOLD = 2
internal const val ORBIS_COMPACTION_HISTORY_PAGE_SIZE = 10

internal data class OrbisCompactionHistoryHeaderSummary(
    val totalCount: Int,
    val committedCount: Int,
    val rolledBackCount: Int,
    val cleanableCount: Int,
    val skippedOriginalArchiveCount: Int,
    val cleanableWindowCount: Int,
    val defaultExpanded: Boolean,
)

/**
 * Selects old/rolled-back compaction records eligible for one-tap batch cleanup.
 * Always protects:
 *  1) Any record with an active rollback slot (cannot destroy latest undo capability);
 *  2) Any record carrying a retained read-only original archive (cannot silently trigger
 *     ON DELETE CASCADE removal of archived transcripts).
 */
internal fun selectCleanableCompactionEvents(
    history: List<OrbisCompactionEvent>,
    latestRollbackId: Uuid? = null,
): List<OrbisCompactionEvent> = history.filter { event ->
    !event.hasOriginalArchive &&
        (event.status == "rolled_back" || (!event.rollbackAvailable && event.id != latestRollbackId))
}

internal fun summarizeCompactionHistoryHeader(
    history: List<OrbisCompactionEvent>,
    latestRollbackId: Uuid? = null,
): OrbisCompactionHistoryHeaderSummary {
    val rolledBack = history.count { it.status == "rolled_back" }
    val committed = history.size - rolledBack
    val cleanable = selectCleanableCompactionEvents(history, latestRollbackId)
    val skippedArchives = history.count { event ->
        event.hasOriginalArchive &&
            (event.status == "rolled_back" || (!event.rollbackAvailable && event.id != latestRollbackId))
    }
    val cleanableWindows = cleanable.map { it.conversationId }.distinct().size
    return OrbisCompactionHistoryHeaderSummary(
        totalCount = history.size,
        committedCount = committed,
        rolledBackCount = rolledBack,
        cleanableCount = cleanable.size,
        skippedOriginalArchiveCount = skippedArchives,
        cleanableWindowCount = cleanableWindows,
        defaultExpanded = history.size <= ORBIS_COMPACTION_HISTORY_AUTO_COLLAPSE_THRESHOLD,
    )
}

internal fun formatCompactionHistoryHeaderSummaryLine(summary: OrbisCompactionHistoryHeaderSummary): String =
    buildList {
        add("共 ${summary.totalCount} 条")
        if (summary.committedCount > 0) add("已压缩 ${summary.committedCount} 条")
        if (summary.rolledBackCount > 0) add("已撤销 ${summary.rolledBackCount} 条")
        if (summary.cleanableCount > 0) add("可清理旧记录 ${summary.cleanableCount} 条")
        if (summary.skippedOriginalArchiveCount > 0) add("含原文已保护 ${summary.skippedOriginalArchiveCount} 条")
    }.joinToString(" · ")

package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.Forward02
import me.rerere.hugeicons.stroke.Pin
import me.rerere.hugeicons.stroke.PinOff
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import kotlin.uuid.Uuid

internal enum class ConversationBatchPinAction {
    PIN,
    UNPIN,
}

internal data class ConversationBatchSelectionState(
    val active: Boolean = false,
    val selected: Map<Uuid, Conversation> = emptyMap(),
) {
    val count: Int get() = selected.size
    val isEmpty: Boolean get() = selected.isEmpty()
    val selectedIds: Set<Uuid> get() = selected.keys
    val selectedList: List<Conversation> get() = selected.values.toList()

    fun isSelected(id: Uuid): Boolean = id in selected

    fun enter(initial: Conversation? = null): ConversationBatchSelectionState {
        val next = LinkedHashMap<Uuid, Conversation>(selected)
        if (initial != null) next[initial.id] = initial
        return copy(active = true, selected = next)
    }

    fun exit(): ConversationBatchSelectionState = ConversationBatchSelectionState()

    fun toggle(conversation: Conversation): ConversationBatchSelectionState {
        val next = LinkedHashMap<Uuid, Conversation>(selected)
        if (conversation.id in next) next.remove(conversation.id) else next[conversation.id] = conversation
        return copy(active = true, selected = next)
    }

    fun isAllVisibleSelected(visible: List<Conversation>): Boolean =
        visible.isNotEmpty() && visible.all { it.id in selected }

    fun toggleSelectAll(visible: List<Conversation>): ConversationBatchSelectionState {
        if (visible.isEmpty()) return this
        val next = LinkedHashMap<Uuid, Conversation>(selected)
        if (isAllVisibleSelected(visible)) {
            visible.forEach { next.remove(it.id) }
        } else {
            visible.forEach { next[it.id] = it }
        }
        return copy(active = true, selected = next)
    }

    fun syncWithVisible(visible: List<Conversation>): ConversationBatchSelectionState {
        if (!active || selected.isEmpty() || visible.isEmpty()) return this
        var changed = false
        val next = LinkedHashMap<Uuid, Conversation>(selected)
        visible.forEach { item ->
            val existing = next[item.id]
            if (existing != null && existing != item) {
                next[item.id] = item
                changed = true
            }
        }
        return if (changed) copy(selected = next) else this
    }

    fun retainOnly(ids: Set<Uuid>): ConversationBatchSelectionState {
        val next = LinkedHashMap<Uuid, Conversation>()
        selected.forEach { (id, conv) ->
            if (id in ids) next[id] = conv
        }
        return if (next.isEmpty()) exit() else copy(active = true, selected = next)
    }
}

/**
 * Deterministic pin action for batch selection:
 * if any selected conversation is pinned (all-pinned or mixed), batch action is UNPIN so unpinned
 * items are never accidentally toggled into pinned. Only when none are pinned does it offer PIN.
 */
internal fun resolveBatchPinAction(selected: Collection<Conversation>): ConversationBatchPinAction =
    if (selected.any { it.isPinned }) ConversationBatchPinAction.UNPIN else ConversationBatchPinAction.PIN

internal data class ConversationBatchDeletePlan(
    val deletable: List<Conversation>,
    val skippedGenerating: List<Conversation>,
)

internal fun planBatchDelete(
    selected: Collection<Conversation>,
    generatingIds: Set<Uuid>,
): ConversationBatchDeletePlan {
    val deduped = selected.distinctBy { it.id }
    val (skipped, deletable) = deduped.partition { it.id in generatingIds }
    return ConversationBatchDeletePlan(deletable = deletable, skippedGenerating = skipped)
}

internal data class ConversationBatchDeleteResult(
    val deletedIds: List<Uuid>,
    val skippedGeneratingIds: List<Uuid>,
    val failedIds: List<Uuid>,
    val deletedCurrentConversation: Boolean,
)

internal data class ConversationBatchMoveAssistantResult(
    val movedIds: List<Uuid>,
    val failedIds: List<Uuid>,
    val lastError: String?,
    val movedCurrentConversation: Boolean,
)

internal data class ConversationBatchMoveFolderResult(
    val movedIds: List<Uuid>,
    val failedIds: List<Uuid>,
    val lastError: String?,
)

internal data class ConversationBatchRegenerateResult(
    val attempted: Int,
    val skippedMissing: Int,
    val missingFastModel: Boolean = false,
)

@Composable
internal fun ConversationBatchHeaderBar(
    selectedCount: Int,
    allVisibleSelected: Boolean,
    hasVisibleItems: Boolean,
    busy: Boolean,
    onToggleSelectAll: () -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OrbisTheme.colors
    Surface(
        modifier = modifier.fillMaxWidth().testTag("conversation-batch-header"),
        shape = RoundedCornerShape(13.dp),
        color = colors.sand.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.8f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "已选 $selectedCount 项",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.ink,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(
                onClick = onToggleSelectAll,
                enabled = !busy && hasVisibleItems,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                modifier = Modifier.heightIn(min = 36.dp).testTag("conversation-batch-select-all"),
            ) {
                Text(
                    text = if (allVisibleSelected) "取消全选" else "全选",
                    fontSize = 12.sp,
                    color = colors.indigo,
                )
            }
            TextButton(
                onClick = onExit,
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                modifier = Modifier.heightIn(min = 36.dp).testTag("conversation-batch-exit"),
            ) {
                Text("完成", fontSize = 12.sp, color = colors.ink)
            }
        }
    }
}

@Composable
internal fun ConversationBatchActionBar(
    selected: Collection<Conversation>,
    busy: Boolean,
    onMoveToFolder: () -> Unit,
    onMoveToAssistant: () -> Unit,
    onPinAction: (ConversationBatchPinAction) -> Unit,
    onRegenerateTitles: () -> Unit,
    onDelete: () -> Unit,
    onMergeSelected: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = OrbisTheme.colors
    val count = selected.size
    val enabled = count > 0 && !busy
    val canMergeSelected = onMergeSelected != null && count == 2 && !busy &&
        selected.none { it.isConsultation } &&
        selected.map { it.assistantId }.distinct().size == 1
    val pinAction = resolveBatchPinAction(selected)
    val pinLabel = if (pinAction == ConversationBatchPinAction.UNPIN) "取消置顶" else "置顶"
    val pinIcon = if (pinAction == ConversationBatchPinAction.UNPIN) HugeIcons.PinOff else HugeIcons.Pin

    Surface(
        modifier = modifier.fillMaxWidth().testTag("conversation-batch-actions"),
        shape = RoundedCornerShape(16.dp),
        color = colors.panel,
        border = BorderStroke(1.dp, colors.border),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (busy) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = colors.accent,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                BatchActionChip(
                    icon = HugeIcons.Folder01,
                    label = "文件夹",
                    contentDesc = "批量移动到文件夹",
                    enabled = enabled,
                    tint = colors.indigo,
                    containerColor = colors.tintedPanel,
                    onClick = onMoveToFolder,
                    modifier = Modifier.weight(1f).testTag("batch-action-folder"),
                )
                BatchActionChip(
                    icon = HugeIcons.Forward02,
                    label = "移至助手",
                    contentDesc = "批量移至助手",
                    enabled = enabled,
                    tint = colors.indigo,
                    containerColor = colors.tintedPanel,
                    onClick = onMoveToAssistant,
                    modifier = Modifier.weight(1f).testTag("batch-action-assistant"),
                )
                BatchActionChip(
                    icon = pinIcon,
                    label = pinLabel,
                    contentDesc = "批量$pinLabel",
                    enabled = enabled,
                    tint = colors.onSand,
                    containerColor = colors.sand.copy(alpha = 0.5f),
                    onClick = { onPinAction(pinAction) },
                    modifier = Modifier.weight(1f).testTag("batch-action-pin"),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                BatchActionChip(
                    icon = HugeIcons.Refresh01,
                    label = "重生成标题",
                    contentDesc = "批量重新生成标题",
                    enabled = enabled,
                    tint = colors.ink,
                    containerColor = colors.raisedPanel,
                    onClick = onRegenerateTitles,
                    modifier = Modifier.weight(1f).testTag("batch-action-regen-title"),
                )
                if (onMergeSelected != null) {
                    BatchActionChip(
                        icon = HugeIcons.Forward02,
                        label = if (count == 2) "合并窗口" else "合并(选2)",
                        contentDesc = "合并选中的两个窗口",
                        enabled = canMergeSelected,
                        tint = colors.accent,
                        containerColor = colors.tintedPanel,
                        onClick = onMergeSelected,
                        modifier = Modifier.weight(1f).testTag("batch-action-merge"),
                    )
                }
                BatchActionChip(
                    icon = HugeIcons.Delete01,
                    label = if (count > 0) "删除 ($count)" else "删除",
                    contentDesc = "批量删除会话",
                    enabled = enabled,
                    tint = MaterialTheme.colorScheme.error,
                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
                    onClick = onDelete,
                    modifier = Modifier.weight(1f).testTag("batch-action-delete"),
                )
            }
        }
    }
}

@Composable
private fun BatchActionChip(
    icon: ImageVector,
    label: String,
    contentDesc: String,
    enabled: Boolean,
    tint: Color,
    containerColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OrbisTheme.colors
    TextButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.textButtonColors(
            containerColor = containerColor,
            contentColor = tint,
            disabledContainerColor = colors.raisedPanel.copy(alpha = 0.4f),
            disabledContentColor = colors.mutedInk.copy(alpha = 0.5f),
        ),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
        modifier = modifier
            .heightIn(min = 40.dp)
            .semantics { contentDescription = contentDesc },
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(4.dp))
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.FavouriteCircle
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Share04
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkahub.ui.pages.orbis.OrbisInterfaceTheme
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme

@Composable
internal fun OrbisMultiSelectTopBar(
    selectedCount: Int,
    totalCount: Int,
    embeddedInFloatingWindow: Boolean,
    onCancel: () -> Unit,
    onToggleSelectAll: () -> Unit,
) {
    OrbisInterfaceTheme {
        val colors = OrbisTheme.colors
        val allSelected = totalCount > 0 && selectedCount >= totalCount
        Surface(
            color = colors.panel,
            contentColor = colors.ink,
            shadowElevation = 3.dp,
            modifier = Modifier.fillMaxWidth().testTag("orbis-multiselect-topbar"),
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (embeddedInFloatingWindow) {
                                Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            } else {
                                Modifier
                                    .statusBarsPadding()
                                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            }
                        )
                        .heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(
                        onClick = onCancel,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("orbis-multiselect-cancel"),
                    ) {
                        Text("取消", fontSize = 15.sp, color = colors.ink)
                    }
                    Text(
                        text = if (selectedCount > 0) "已选择 $selectedCount 条消息" else "选择消息",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(
                        onClick = onToggleSelectAll,
                        enabled = totalCount > 0,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("orbis-multiselect-toggle-all"),
                    ) {
                        Text(
                            text = if (allSelected) "清空" else "全选",
                            fontSize = 15.sp,
                            color = if (totalCount > 0) colors.onSand else colors.mutedInk.copy(alpha = 0.4f),
                        )
                    }
                }
                HorizontalDivider(color = colors.border.copy(alpha = 0.7f))
            }
        }
    }
}

@Composable
internal fun OrbisSelectHerePill(
    candidate: SelectHereCandidate?,
    onClick: (SelectHereCandidate) -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = candidate != null,
        enter = fadeIn() + scaleIn(initialScale = 0.92f),
        exit = fadeOut() + scaleOut(targetScale = 0.92f),
        modifier = modifier,
    ) {
        val active = candidate ?: return@AnimatedVisibility
        OrbisInterfaceTheme {
            val colors = OrbisTheme.colors
            val isDown = active.direction == SelectHereDirection.DOWN
            Surface(
                onClick = { onClick(active) },
                shape = RoundedCornerShape(999.dp),
                color = colors.panel,
                contentColor = colors.ink,
                border = BorderStroke(1.dp, colors.border.copy(alpha = 0.9f)),
                shadowElevation = 6.dp,
                modifier = Modifier.testTag("orbis-select-here-pill"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        imageVector = if (isDown) HugeIcons.ArrowDown01 else HugeIcons.ArrowUp01,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = colors.onSand,
                    )
                    Text(
                        text = "选择到这里",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.ink,
                    )
                    if (active.additionalCount > 1) {
                        Text(
                            text = "+${active.additionalCount}",
                            fontSize = 11.sp,
                            color = colors.mutedInk,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun OrbisSelectableMessageRow(
    selected: Boolean,
    selecting: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (!selecting) {
        Box(modifier = modifier.fillMaxWidth()) {
            content()
        }
        return
    }
    val colors = OrbisTheme.colors
    val accent = MaterialTheme.colorScheme.primary
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) accent.copy(alpha = 0.08f) else Color.Transparent)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = LocalIndication.current,
                role = Role.Checkbox,
                onClick = onToggle,
            )
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .padding(start = 2.dp, top = 10.dp)
                .size(28.dp)
                .semantics {
                    contentDescription = if (selected) "已选中消息" else "未选中消息"
                },
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(accent),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = HugeIcons.Tick01,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onPrimary,
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(colors.panel.copy(alpha = 0.72f))
                        .border(1.5.dp, colors.mutedInk.copy(alpha = 0.65f), CircleShape),
                )
            }
        }
        Box(modifier = Modifier.weight(1f)) {
            content()
            // Intercept inner bubble taps cleanly while in multi-select mode so tapping anywhere
            // on the message toggles selection without accidentally playing media or opening menus.
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onToggle,
                    ),
            )
        }
    }
}

@Composable
internal fun OrbisMultiSelectBottomBar(
    summary: ChatMessageSelectionSummary,
    busy: Boolean,
    embeddedInFloatingWindow: Boolean,
    onOptimizeReasoning: () -> Unit,
    onToggleScrubReasoning: () -> Unit,
    onCopy: () -> Unit,
    onShareExport: () -> Unit,
    onToggleFavorite: () -> Unit,
    onDelete: () -> Unit,
) {
    OrbisInterfaceTheme {
        val colors = OrbisTheme.colors
        Surface(
            color = colors.panel,
            contentColor = colors.ink,
            shadowElevation = 8.dp,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("orbis-multiselect-bottom-bar"),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (!embeddedInFloatingWindow) Modifier.navigationBarsPadding() else Modifier),
            ) {
                HorizontalDivider(color = colors.border.copy(alpha = 0.75f))
                if (summary.selectedCount > 0) {
                    Text(
                        text = buildString {
                            append("已选 ${summary.selectedCount} 条")
                            if (summary.optimizableMessageIds.isNotEmpty()) {
                                append(" · 可优化思考 ${summary.optimizableMessageIds.size} 条")
                            }
                            if (summary.scrubToggleableMessageIds.isNotEmpty()) {
                                append(" · 可置空/恢复 ${summary.scrubToggleableMessageIds.size} 条")
                            }
                        },
                        fontSize = 11.sp,
                        color = colors.mutedInk,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 5.dp),
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    MultiSelectActionButton(
                        label = "优化思考",
                        icon = HugeIcons.Sparkles,
                        enabled = !busy && summary.optimizableMessageIds.isNotEmpty(),
                        accented = true,
                        modifier = Modifier.weight(1f).testTag("orbis-batch-optimize-reasoning"),
                        onClick = onOptimizeReasoning,
                    )
                    MultiSelectActionButton(
                        label = if (summary.allScrubExcluded) "恢复回传" else "置空思考",
                        icon = HugeIcons.Idea01,
                        enabled = !busy && summary.scrubToggleableMessageIds.isNotEmpty(),
                        modifier = Modifier.weight(1f).testTag("orbis-batch-scrub-reasoning"),
                        onClick = onToggleScrubReasoning,
                    )
                    MultiSelectActionButton(
                        label = "复制",
                        icon = HugeIcons.Copy01,
                        enabled = summary.hasCopyableText,
                        modifier = Modifier.weight(1f).testTag("orbis-batch-copy"),
                        onClick = onCopy,
                    )
                    MultiSelectActionButton(
                        label = "转发",
                        icon = HugeIcons.Share04,
                        enabled = summary.selectedCount > 0,
                        modifier = Modifier.weight(1f).testTag("orbis-batch-share"),
                        onClick = onShareExport,
                    )
                    MultiSelectActionButton(
                        label = if (summary.allFavorited) "取消收藏" else "收藏",
                        icon = HugeIcons.FavouriteCircle,
                        enabled = !busy && summary.selectedCount > 0,
                        modifier = Modifier.weight(1f).testTag("orbis-batch-favorite"),
                        onClick = onToggleFavorite,
                    )
                    MultiSelectActionButton(
                        label = "删除",
                        icon = HugeIcons.Delete01,
                        enabled = !busy && summary.selectedCount > 0,
                        destructive = true,
                        modifier = Modifier.weight(1f).testTag("orbis-batch-delete"),
                        onClick = onDelete,
                    )
                }
            }
        }
    }
}

@Composable
private fun MultiSelectActionButton(
    label: String,
    icon: ImageVector,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    accented: Boolean = false,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = OrbisTheme.colors
    val tint = when {
        !enabled -> colors.mutedInk.copy(alpha = 0.35f)
        destructive -> MaterialTheme.colorScheme.error
        accented -> colors.onSand
        else -> colors.ink
    }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = LocalIndication.current,
                onClick = onClick,
            )
            .padding(vertical = 7.dp, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            modifier = Modifier.size(19.dp),
            tint = tint,
        )
        Text(
            text = label,
            fontSize = 10.sp,
            lineHeight = 13.sp,
            fontWeight = if (accented && enabled) FontWeight.SemiBold else FontWeight.Normal,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

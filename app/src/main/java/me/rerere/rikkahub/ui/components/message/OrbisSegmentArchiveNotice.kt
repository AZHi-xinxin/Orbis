package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import me.rerere.rikkahub.data.ai.segmentarchive.SegmentArchiveRecord
import me.rerere.rikkahub.data.ai.segmentarchive.estimateTokenSavings
import me.rerere.rikkahub.data.model.formatOrbisTokenCount
import me.rerere.rikkahub.data.model.MessageNode

/**
 * Voice-call-style collapsible timeline card replacing an active segment archive's message range
 * in chat display. Original messages remain untouched on disk and inspectable in a read-only dialog.
 */
@Composable
internal fun OrbisSegmentArchiveTimelineCard(
    archive: SegmentArchiveRecord,
    sourceNodes: List<MessageNode>,
    sourceDetails: @Composable () -> Unit,
    onRestore: ((String) -> Unit)? = null,
    onToggleColdArchive: ((String, Boolean) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var expanded by rememberSaveable(archive.id) { mutableStateOf(false) }
    var showSourceDetails by rememberSaveable(archive.id) { mutableStateOf(false) }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("orbis-segment-archive-card"),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.68f),
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        role = Role.Button,
                        onClickLabel = if (expanded) "收起局部归档摘要" else "展开局部归档摘要",
                    ) { expanded = !expanded }
                    .testTag("orbis-segment-archive-toggle"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = if (archive.coldArchived) "◌  冷归档 · 《${archive.title}》" else "◌  局部归档 · 《${archive.title}》",
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val tokenEstimate = remember(archive.id, archive.coldArchived, archive.summary, archive.sourceMessagesJson) {
                        archive.estimateTokenSavings()
                    }
                    val savedText = if (tokenEstimate.savedTokens > 0L) {
                        " · 预计省 ~${formatOrbisTokenCount(tokenEstimate.savedTokens)} Token"
                    } else ""
                    Text(
                        text = if (archive.coldArchived) {
                            "${archive.authorLabel} · 不占上下文 · 已收纳 ${archive.sourceMessageIds.size} 条原文（约 ${archive.approximateCharacters} 字符）$savedText"
                        } else {
                            "${archive.authorLabel} · 已收纳 ${archive.sourceMessageIds.size} 条原文（约 ${archive.approximateCharacters} 字符）$savedText · 原文保留"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = if (expanded) "⌃" else "⌄",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (expanded) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                SelectionContainer {
                    Text(
                        text = archive.summary,
                        style = MaterialTheme.typography.bodyMedium,
                        lineHeight = 22.sp,
                    )
                }
                Text(
                    text = "摘要保留供后续聊天使用；原始消息与工具记录完整保留，可随时查看或恢复进上下文。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                TextButton(
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    onClick = { expanded = !expanded },
                ) {
                    Text(if (expanded) "收起摘要" else "展开摘要", fontSize = 12.sp)
                }
                TextButton(
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    onClick = { showSourceDetails = true },
                    modifier = Modifier.testTag("orbis-segment-archive-source-details"),
                ) {
                    Text("查看原文（${sourceNodes.size} 条）", fontSize = 12.sp)
                }
                if (!archive.restored && onToggleColdArchive != null) {
                    TextButton(
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        onClick = { onToggleColdArchive(archive.id, !archive.coldArchived) },
                    ) {
                        Text(if (archive.coldArchived) "移回摘要上下文" else "移入冷归档", fontSize = 12.sp)
                    }
                }
                if (!archive.restored && onRestore != null) {
                    TextButton(
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        onClick = { onRestore(archive.id) },
                    ) {
                        Text("恢复进上下文", fontSize = 12.sp)
                    }
                }
            }
        }
    }

    if (showSourceDetails) {
        Dialog(
            onDismissRequest = { showSourceDetails = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(Modifier.fillMaxSize(0.95f), shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "《${archive.title}》· 原始消息（${sourceNodes.size} 条）",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        TextButton(onClick = { showSourceDetails = false }) { Text("关闭") }
                    }
                    Text(
                        "以下为本段归档前的完整原始消息与工具记录（只读浏览，不会重新执行工具）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Box(Modifier.weight(1f)) { sourceDetails() }
                }
            }
        }
    }
}

/**
 * Transparent human-facing notice attached to the end message of an active segment archive.
 * Original messages remain untouched in chat; human can inspect the AI-authored summary or restore in one tap.
 */
@Composable
internal fun OrbisSegmentArchiveNotice(
    archive: SegmentArchiveRecord?,
    onRestore: ((String) -> Unit)?,
) {
    if (archive == null || archive.restored) return
    var showSummary by remember(archive.id) { mutableStateOf(false) }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.85f),
        border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "已局部归档 · 《${archive.title}》",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val noticeEstimate = remember(archive.id, archive.coldArchived, archive.summary, archive.sourceMessagesJson) {
                archive.estimateTokenSavings()
            }
            val noticeSaved = if (noticeEstimate.savedTokens > 0L) {
                "，预计省 ~${formatOrbisTokenCount(noticeEstimate.savedTokens)} Token"
            } else ""
            Text(
                text = "以上 ${archive.sourceMessageIds.size} 条原文（约 ${archive.approximateCharacters} 字符$noticeSaved）已由${archive.authorLabel}摘要代传；聊天原文完整保留。",
                fontSize = 11.sp,
                lineHeight = 15.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    onClick = { showSummary = true },
                ) {
                    Text("查看摘要", fontSize = 12.sp)
                }
                if (onRestore != null) {
                    TextButton(
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        onClick = { onRestore(archive.id) },
                    ) {
                        Text("恢复进上下文", fontSize = 12.sp)
                    }
                }
            }
        }
    }

    if (showSummary) {
        OrbisSegmentArchiveSummaryDialog(
            archive = archive,
            onRestore = onRestore?.let { restore ->
                {
                    restore(archive.id)
                    showSummary = false
                }
            },
            onDismiss = { showSummary = false },
        )
    }
}

@Composable
internal fun OrbisSegmentArchiveSummaryDialog(
    archive: SegmentArchiveRecord,
    onRestore: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 4.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "《${archive.title}》",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "${archive.authorLabel} · 归档 ${archive.sourceMessageIds.size} 条原文（约 ${archive.approximateCharacters} 字符）· ${archive.id}",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 80.dp, max = 340.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    SelectionContainer {
                        Text(
                            text = archive.summary,
                            style = MaterialTheme.typography.bodyMedium,
                            lineHeight = 22.sp,
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("关闭")
                    }
                    Spacer(Modifier.weight(1f))
                    if (!archive.restored && onRestore != null) {
                        Button(onClick = onRestore) {
                            Text("恢复进上下文")
                        }
                    } else if (archive.restored) {
                        OutlinedButton(onClick = onDismiss, enabled = false) {
                            Text("已恢复")
                        }
                    }
                }
            }
        }
    }
}

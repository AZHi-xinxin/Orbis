package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.datetime.toJavaLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.providers.openai.canToggleManualReasoningScrub
import me.rerere.ai.provider.providers.openai.hasManualReasoningScrubExclusion
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.ChartColumn
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Edit01
import me.rerere.hugeicons.stroke.FavouriteCircle
import me.rerere.hugeicons.stroke.GitFork
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Message02
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.hugeicons.stroke.Share04
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.hugeicons.stroke.TextSelection
import me.rerere.hugeicons.stroke.Translate
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.hugeicons.stroke.WebDesign01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.reasoning.canOptimizeHistoricalReasoning
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.isOrbisStickerCaption
import me.rerere.rikkahub.data.orbis.privateroom.hasPrivateRoomToolContent
import me.rerere.rikkahub.data.orbis.privateroom.privateRoomSafePresentation
import me.rerere.rikkahub.data.sync.importer.deepSeekTimeUnknown
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalTTSState
import me.rerere.rikkahub.ui.pages.orbis.OrbisInterfaceTheme
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import me.rerere.rikkahub.utils.copyMessageToClipboard
import me.rerere.rikkahub.utils.extractQuotedContentAsText
import me.rerere.rikkahub.utils.removeBracketedContent
import me.rerere.rikkahub.utils.toMessageTimeString

private data class LongPressGridAction(
    val id: String,
    val label: String,
    val icon: ImageVector,
    val destructive: Boolean = false,
    val onClick: () -> Unit,
)

/**
 * Orbis-native floating horizontal action menu opened by long-pressing a chat bubble
 * when `DisplaySetting.longPressBubbleActions` is enabled.
 */
@Composable
internal fun OrbisLongPressMessageMenu(
    message: UIMessage,
    node: MessageNode,
    model: Model?,
    hasUsage: Boolean,
    isFavorite: Boolean,
    onUpdateNode: (MessageNode) -> Unit,
    onRegenerate: () -> Unit,
    onRequestUserRegenerate: () -> Unit,
    onRequestTranslate: (() -> Unit)?,
    onRequestUsage: () -> Unit,
    onEdit: () -> Unit,
    onQuote: (() -> Unit)?,
    onFork: () -> Unit,
    onSelectAndCopy: () -> Unit,
    onToggleFavorite: (() -> Unit)?,
    onWebViewPreview: () -> Unit,
    onShare: () -> Unit,
    onOptimizeReasoning: (() -> Unit)? = null,
    onEnterMultiSelect: (() -> Unit)? = null,
    onToggleReasoningScrubExclusion: (() -> Unit)?,
    onRecall: (() -> Unit)?,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val privateOperation = message.hasPrivateRoomToolContent()
    val safeMessage = remember(message) { message.privateRoomSafePresentation() }
    val context = LocalContext.current
    val settings = LocalSettings.current
    val tts = LocalTTSState.current
    val isSpeaking by tts.isSpeaking.collectAsState()
    val isTtsAvailable by tts.isAvailable.collectAsState()
    var expanded by remember(message.id) { mutableStateOf(false) }

    val isUser = safeMessage.role == MessageRole.USER
    val previewSnippet = remember(safeMessage) {
        val raw = safeMessage.parts
            .filterIsInstance<UIMessagePart.Text>()
            .filterNot { it.isOrbisStickerCaption() }
            .joinToString(" ") { it.text.trim() }
            .replace(Regex("\\s+"), " ")
            .trim()
        when {
            raw.isNotBlank() -> raw.take(42) + if (raw.length > 42) "…" else ""
            safeMessage.parts.any { it is UIMessagePart.Image } -> "图片消息"
            safeMessage.parts.any { it is UIMessagePart.Audio } -> "语音消息"
            safeMessage.parts.any { it is UIMessagePart.Video } -> "视频消息"
            safeMessage.parts.any { it is UIMessagePart.Document } -> "文件消息"
            safeMessage.parts.any { it is UIMessagePart.Tool || it is UIMessagePart.ServerTool } -> "工具调用消息"
            safeMessage.parts.any { it is UIMessagePart.Reasoning } -> "思考过程消息"
            else -> "消息操作"
        }
    }
    val timeLabel = remember(safeMessage) {
        if (safeMessage.deepSeekTimeUnknown()) "原时间未知"
        else safeMessage.createdAt.toJavaLocalDateTime().toMessageTimeString()
    }
    val hasTextContent = remember(safeMessage) {
        safeMessage.parts.filterIsInstance<UIMessagePart.Text>().any { !it.isOrbisStickerCaption() && it.text.isNotBlank() }
    }

    val moreActions = buildList {
        if (onOptimizeReasoning != null && !privateOperation && safeMessage.canOptimizeHistoricalReasoning()) {
            add(LongPressGridAction("optimize_reasoning", "优化思考链", HugeIcons.Sparkles) {
                onDismiss(); onOptimizeReasoning()
            })
        }
        if (onEnterMultiSelect != null) {
            add(LongPressGridAction("multi_select", "多选", HugeIcons.CheckmarkCircle02) {
                onDismiss(); onEnterMultiSelect()
            })
        }
        if (!isUser && !privateOperation) {
            add(LongPressGridAction("edit", stringResource(R.string.edit), HugeIcons.Edit01) {
                onDismiss(); onEdit()
            })
        }
        if (!isUser && onQuote != null) {
            add(LongPressGridAction("quote", "引用回复", HugeIcons.Message02) {
                onDismiss(); onQuote()
            })
        }
        if (hasTextContent) {
            add(LongPressGridAction("select_copy", stringResource(R.string.select_and_copy), HugeIcons.TextSelection) {
                onDismiss(); onSelectAndCopy()
            })
        }
        add(LongPressGridAction("fork", stringResource(R.string.create_fork), HugeIcons.GitFork) {
            onDismiss(); onFork()
        })
        if (hasUsage && settings.displaySetting.showTokenUsage) {
            add(LongPressGridAction("usage", "用量记录", HugeIcons.ChartColumn) {
                onDismiss(); onRequestUsage()
            })
        }
        if (onToggleFavorite != null) {
            add(
                LongPressGridAction(
                    id = "favorite",
                    label = stringResource(
                        if (isFavorite) R.string.chat_message_remove_favorite
                        else R.string.chat_message_add_favorite
                    ),
                    icon = HugeIcons.FavouriteCircle,
                ) {
                    onDismiss(); onToggleFavorite()
                }
            )
        }
        if (hasTextContent) {
            add(LongPressGridAction("webview", stringResource(R.string.render_with_webview), HugeIcons.WebDesign01) {
                onDismiss(); onWebViewPreview()
            })
        }
        add(LongPressGridAction("share", stringResource(R.string.share), HugeIcons.Share04) {
            onDismiss(); onShare()
        })
        if (onToggleReasoningScrubExclusion != null && !privateOperation && safeMessage.canToggleManualReasoningScrub()) {
            val excluded = safeMessage.hasManualReasoningScrubExclusion()
            add(
                LongPressGridAction(
                    id = "reasoning_scrub",
                    label = if (excluded) "恢复回传思考" else "置空此思考",
                    icon = HugeIcons.Idea01,
                ) {
                    onDismiss(); onToggleReasoningScrubExclusion()
                }
            )
        }
        if (onRecall != null && isUser && !safeMessage.orbisRecalled) {
            add(LongPressGridAction("recall", "撤回消息", HugeIcons.Refresh01) {
                onDismiss(); onRecall()
            })
        }
        add(LongPressGridAction("delete", stringResource(R.string.delete), HugeIcons.Delete01, destructive = true) {
            onDismiss(); onDelete()
        })
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        OrbisInterfaceTheme {
            val colors = OrbisTheme.colors
            // Keep the Dialog window permanently full-screen so expanding/collapsing "更多"
            // animates strictly inside Compose GPU layers instead of resizing the OS window every frame.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    modifier = Modifier
                        .padding(horizontal = 20.dp)
                        .widthIn(max = 368.dp)
                        .fillMaxWidth()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        )
                        .testTag("orbis-long-press-menu"),
                    shape = RoundedCornerShape(22.dp),
                    color = colors.panel,
                    contentColor = colors.ink,
                    border = BorderStroke(1.dp, colors.border.copy(alpha = 0.85f)),
                    shadowElevation = 10.dp,
                ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // Header: subtle message preview + metadata + optional branch switcher
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(
                                text = previewSnippet,
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                color = colors.ink.copy(alpha = 0.88f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = buildString {
                                    append(timeLabel)
                                    if (!isUser && model != null) {
                                        append(" · ")
                                        append(model.displayName)
                                    }
                                },
                                fontSize = 10.sp,
                                lineHeight = 14.sp,
                                color = colors.mutedInk,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (node.messages.size > 1) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = colors.raisedPanel,
                                border = BorderStroke(0.75.dp, colors.border.copy(alpha = 0.7f)),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .clickable(enabled = node.selectIndex > 0) {
                                                if (node.selectIndex > 0) {
                                                    onUpdateNode(node.copy(selectIndex = node.selectIndex - 1))
                                                }
                                            }
                                            .padding(6.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = HugeIcons.ArrowLeft01,
                                            contentDescription = "上一分支",
                                            modifier = Modifier.size(13.dp),
                                            tint = if (node.selectIndex > 0) colors.ink else colors.mutedInk.copy(alpha = 0.35f),
                                        )
                                    }
                                    Text(
                                        text = "${node.selectIndex + 1}/${node.messages.size}",
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.ink,
                                        modifier = Modifier.padding(horizontal = 2.dp),
                                    )
                                    Box(
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .clickable(enabled = node.selectIndex < node.messages.lastIndex) {
                                                if (node.selectIndex < node.messages.lastIndex) {
                                                    onUpdateNode(node.copy(selectIndex = node.selectIndex + 1))
                                                }
                                            }
                                            .padding(6.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = HugeIcons.ArrowRight01,
                                            contentDescription = "下一分支",
                                            modifier = Modifier.size(13.dp),
                                            tint = if (node.selectIndex < node.messages.lastIndex) colors.ink else colors.mutedInk.copy(alpha = 0.35f),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = colors.border.copy(alpha = 0.5f))

                    // Primary horizontal action bar
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (hasTextContent) {
                            PrimaryMenuButton(
                                label = stringResource(R.string.copy),
                                icon = HugeIcons.Copy01,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    context.copyMessageToClipboard(safeMessage)
                                    onDismiss()
                                },
                            )
                        }
                        if (isUser && !privateOperation) {
                            PrimaryMenuButton(
                                label = stringResource(R.string.edit),
                                icon = HugeIcons.Edit01,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    onDismiss()
                                    onEdit()
                                },
                            )
                        }
                        if (isUser && onQuote != null) {
                            PrimaryMenuButton(
                                label = "引用",
                                icon = HugeIcons.Message02,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    onDismiss()
                                    onQuote()
                                },
                            )
                        }
                        PrimaryMenuButton(
                            label = if (isUser) "重发" else "重试",
                            icon = HugeIcons.Refresh03,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                onDismiss()
                                if (isUser) onRequestUserRegenerate() else onRegenerate()
                            },
                        )
                        if (!isUser) {
                            if (hasTextContent || isSpeaking) {
                                PrimaryMenuButton(
                                    label = if (isSpeaking) "停止" else "朗读",
                                    icon = if (isSpeaking) HugeIcons.StopCircle else HugeIcons.VolumeHigh,
                                    enabled = isTtsAvailable,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        if (!isSpeaking) {
                                            var textToSpeak = safeMessage.toText()
                                            if (settings.displaySetting.ttsOnlyReadQuoted) {
                                                textToSpeak = textToSpeak.extractQuotedContentAsText() ?: textToSpeak
                                            }
                                            if (settings.displaySetting.ttsOnlyReadOutsideBrackets) {
                                                textToSpeak = textToSpeak.removeBracketedContent() ?: textToSpeak
                                            }
                                            tts.speak(textToSpeak)
                                        } else {
                                            tts.stop()
                                        }
                                        onDismiss()
                                    },
                                )
                            }
                            if (hasTextContent && onRequestTranslate != null && !privateOperation) {
                                PrimaryMenuButton(
                                    label = "翻译",
                                    icon = HugeIcons.Translate,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        onDismiss()
                                        onRequestTranslate()
                                    },
                                )
                            }
                        }
                        PrimaryMenuButton(
                            label = if (expanded) "收起" else "更多",
                            icon = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.MoreVertical,
                            highlighted = expanded,
                            modifier = Modifier.weight(1f),
                            onClick = { expanded = !expanded },
                        )
                    }

                    // Expandable 2-column detailed action grid
                    AnimatedVisibility(
                        visible = expanded,
                        enter = expandVertically(
                            animationSpec = tween(durationMillis = 140, easing = FastOutSlowInEasing),
                            expandFrom = Alignment.Top,
                        ) + fadeIn(animationSpec = tween(durationMillis = 120)),
                        exit = shrinkVertically(
                            animationSpec = tween(durationMillis = 120, easing = FastOutSlowInEasing),
                            shrinkTowards = Alignment.Top,
                        ) + fadeOut(animationSpec = tween(durationMillis = 100)),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 300.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            HorizontalDivider(
                                color = colors.border.copy(alpha = 0.5f),
                                modifier = Modifier.padding(bottom = 2.dp),
                            )
                            moreActions.chunked(2).forEach { pair ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    pair.forEach { action ->
                                        SecondaryMenuTile(
                                            action = action,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                    if (pair.size == 1) {
                                        Box(modifier = Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            }
        }
    }
}

@Composable
private fun PrimaryMenuButton(
    label: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    highlighted: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = OrbisTheme.colors
    val tint = when {
        !enabled -> colors.mutedInk.copy(alpha = 0.35f)
        highlighted -> colors.onSand
        else -> colors.ink
    }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (highlighted) colors.tintedPanel else Color.Transparent)
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = LocalIndication.current,
                onClick = onClick,
            )
            .padding(vertical = 8.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            modifier = Modifier.size(18.dp),
            tint = tint,
        )
        Text(
            text = label,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SecondaryMenuTile(
    action: LongPressGridAction,
    modifier: Modifier = Modifier,
) {
    val colors = OrbisTheme.colors
    val container = if (action.destructive) {
        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
    } else {
        colors.raisedPanel
    }
    val contentTint = if (action.destructive) {
        MaterialTheme.colorScheme.error
    } else {
        colors.ink
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(13.dp),
        color = container,
        border = BorderStroke(
            0.75.dp,
            if (action.destructive) MaterialTheme.colorScheme.error.copy(alpha = 0.25f)
            else colors.border.copy(alpha = 0.55f),
        ),
        onClick = action.onClick,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 11.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = action.icon,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = contentTint,
            )
            Text(
                text = action.label,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                color = contentTint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

package me.rerere.rikkahub.ui.floating

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import coil3.compose.AsyncImage
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Fullscreen
import me.rerere.hugeicons.stroke.Remove01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Stop
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Wrench01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.MessageQueueState
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

internal const val ORBIS_ASK_USER_TOOL_NAME = "ask_user"

sealed interface OrbisFloatingGenerationPhase {
    data object Waiting : OrbisFloatingGenerationPhase
    data object Thinking : OrbisFloatingGenerationPhase
    data object Writing : OrbisFloatingGenerationPhase
    data class RunningTool(val toolName: String) : OrbisFloatingGenerationPhase
}

/** 悬浮窗展示的会话状态，包含当前弹出窗口对应 AI 助手的名称与头像。 */
data class OrbisFloatingChatUiState(
    val conversationId: Uuid,
    val title: String,
    val assistantName: String,
    val assistantAvatar: Avatar,
    val bubbleAvatar: Avatar = assistantAvatar,
    val generating: Boolean,
    val processingStatus: String?,
    val phase: OrbisFloatingGenerationPhase,
    val hasReply: Boolean,
    val preview: String,
    val previewIsReasoning: Boolean,
    val pendingTools: List<UIMessagePart.Tool>,
    val queuedCount: Int,
    val queuePaused: Boolean,
    val error: ChatError?,
) {
    val failed: Boolean get() = !generating && error != null
}

/** Orbis 工具名称友好映射（绝不暴露上游旧工具名或冗长命名空间前缀）。 */
internal fun orbisFloatingToolDisplayName(rawToolName: String): String {
    val normalized = rawToolName.substringAfterLast("__").trim()
    return when (normalized) {
        ORBIS_ASK_USER_TOOL_NAME -> "向你提问"
        "body" -> "Orbis 身体状态"
        "orbis_theme" -> "Orbis 主题外观"
        "orbis_memory" -> "Orbis 记忆星图"
        "orbis_help" -> "Orbis 使用指南"
        "orbis_notify" -> "Orbis 陪伴通知"
        "orbis_voice_call" -> "Orbis 语音通话"
        "orbis_screen_share" -> "Orbis 屏幕共享"
        "orbis_garden" -> "Orbis 后花园"
        "search_web" -> "网络搜索"
        "scrape_web" -> "网页读取"
        "clipboard_tool" -> "剪贴板"
        "get_time_info" -> "设备时间"
        "get_screen_time" -> "屏幕使用时间"
        else -> normalized.ifBlank { "Orbis 工具" }
    }
}

internal fun UIMessage.orbisGenerationPhase(): OrbisFloatingGenerationPhase {
    val runningTool = parts.filterIsInstance<UIMessagePart.Tool>()
        .lastOrNull { !it.isExecuted && !it.isPending }
    if (runningTool != null) return OrbisFloatingGenerationPhase.RunningTool(runningTool.toolName)
    val lastMeaningful = parts.lastOrNull { part ->
        when (part) {
            is UIMessagePart.Text -> part.text.isNotBlank()
            is UIMessagePart.Reasoning -> part.reasoning.isNotBlank()
            is UIMessagePart.Tool -> true
            else -> false
        }
    }
    return when (lastMeaningful) {
        is UIMessagePart.Text -> OrbisFloatingGenerationPhase.Writing
        is UIMessagePart.Reasoning -> OrbisFloatingGenerationPhase.Thinking
        is UIMessagePart.Tool -> if (!lastMeaningful.isExecuted) {
            OrbisFloatingGenerationPhase.RunningTool(lastMeaningful.toolName)
        } else {
            OrbisFloatingGenerationPhase.Waiting
        }
        else -> OrbisFloatingGenerationPhase.Waiting
    }
}

internal fun resolveFloatingBubbleAvatar(
    assistantAvatar: Avatar,
    customBubbleAvatarUri: String?,
): Avatar {
    val trimmed = customBubbleAvatarUri?.trim().orEmpty()
    return if (trimmed.isNotEmpty()) Avatar.Image(trimmed) else assistantAvatar
}

internal fun buildOrbisFloatingChatUiState(
    conversation: Conversation,
    assistant: Assistant?,
    generating: Boolean,
    processingStatus: String?,
    queue: MessageQueueState,
    error: ChatError?,
    customBubbleAvatarUri: String? = null,
): OrbisFloatingChatUiState {
    val messages = conversation.currentMessages
    val lastUserIndex = messages.indexOfLast { it.role == MessageRole.USER }
    val reply = messages.drop(lastUserIndex + 1).lastOrNull { it.role == MessageRole.ASSISTANT }
        ?: if (!generating) messages.lastOrNull { it.role == MessageRole.ASSISTANT } else null

    val text = reply?.parts?.filterIsInstance<UIMessagePart.Text>()
        ?.joinToString("\n\n") { it.text.trim() }
        ?.trim()
        .orEmpty()
    val reasoning = reply?.parts?.filterIsInstance<UIMessagePart.Reasoning>()
        ?.joinToString("\n") { it.reasoning.trim() }
        ?.trim()
        .orEmpty()
    val pendingTools = messages.flatMap { it.getTools() }.filter { it.isPending }
    val queuedCount = queue.messages.count { it.recoveryHeldReason == null }

    val resolvedAssistantAvatar = assistant?.avatar ?: Avatar.Dummy
    return OrbisFloatingChatUiState(
        conversationId = conversation.id,
        title = conversation.title,
        assistantName = assistant?.name?.trim().orEmpty(),
        assistantAvatar = resolvedAssistantAvatar,
        bubbleAvatar = resolveFloatingBubbleAvatar(resolvedAssistantAvatar, customBubbleAvatarUri),
        generating = generating,
        processingStatus = processingStatus,
        phase = reply?.orbisGenerationPhase() ?: OrbisFloatingGenerationPhase.Waiting,
        hasReply = reply != null && (text.isNotEmpty() || reasoning.isNotEmpty() || pendingTools.isNotEmpty()),
        preview = text.ifEmpty { reasoning },
        previewIsReasoning = text.isEmpty() && reasoning.isNotEmpty(),
        pendingTools = pendingTools,
        queuedCount = queuedCount,
        queuePaused = queue.paused,
        error = error,
    )
}

/**
 * 侧面收起态悬浮球：
 * 默认展示当前弹出窗口的 AI 头像（未设置头像时回退为 Orbis 官方图标，绝不使用上游图标）；
 * 生成中花瓣轮廓柔滑旋转，结束后收归圆形并在右上角标出结果状态。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun OrbisFloatingBubble(state: OrbisFloatingChatUiState) {
    val colors = MaterialTheme.colorScheme
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val spinning = state.generating && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)

    val bubbleShape = if (spinning) {
        val infiniteTransition = rememberInfiniteTransition(label = "orbisFloatingBubbleSpin")
        val rotateAngle by infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 3200, easing = LinearEasing),
            ),
            label = "orbisFloatingBubbleAngle",
        )
        MaterialShapes.Cookie6Sided.toShape(rotateAngle.roundToInt())
    } else {
        CircleShape
    }

    Box(modifier = Modifier.padding(6.dp)) {
        Box(
            modifier = Modifier
                .size(54.dp)
                .clip(bubbleShape)
                .background(colors.surfaceContainerHighest)
                .border(
                    width = 2.dp,
                    color = if (spinning) colors.primary else colors.surface,
                    shape = bubbleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            OrbisAssistantOrBrandAvatar(
                avatar = state.bubbleAvatar,
                assistantName = state.assistantName,
                emojiFontSizeSp = 24,
            )
        }
        when {
            state.generating -> Unit
            state.error != null -> StatusBadge(HugeIcons.Alert01, colors.error, colors.onError)
            state.pendingTools.isNotEmpty() -> StatusBadge(HugeIcons.Wrench01, colors.tertiary, colors.onTertiary)
            state.hasReply -> StatusBadge(HugeIcons.Tick01, colors.primary, colors.onPrimary)
        }
    }
}

@Composable
private fun OrbisAssistantOrBrandAvatar(
    avatar: Avatar,
    assistantName: String,
    emojiFontSizeSp: Int,
) {
    when (avatar) {
        is Avatar.Image -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                OrbisBrandIconFallback()
                AsyncImage(
                    model = avatar.url,
                    contentDescription = assistantName.ifBlank { "Orbis AI 头像" },
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        is Avatar.Emoji -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = avatar.content,
                    fontSize = emojiFontSizeSp.sp,
                )
            }
        }

        Avatar.Dummy -> OrbisBrandIconFallback()
    }
}

/** 未配置 AI 头像时的默认回退：使用 Orbis 图标分层 PNG，兼容所有 Android 版本的自适应图标资源。 */
@Composable
private fun OrbisBrandIconFallback() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Image(
            painter = painterResource(id = R.mipmap.ic_launcher_background),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        Image(
            painter = painterResource(id = R.mipmap.ic_launcher_foreground),
            contentDescription = "Orbis",
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun BoxScope.StatusBadge(icon: ImageVector, containerColor: Color, contentColor: Color) {
    Box(
        modifier = Modifier
            .align(Alignment.TopEnd)
            .size(20.dp)
            .border(2.dp, MaterialTheme.colorScheme.surface, CircleShape)
            .padding(2.dp)
            .clip(CircleShape)
            .background(containerColor),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = contentColor, modifier = Modifier.size(10.dp))
    }
}

/** 展开后的 Orbis 顶部悬浮回复卡片：查看回复/思考、审批工具、停止生成、快速回复、跳转原对话。 */
@Composable
fun OrbisFloatingPanel(
    state: OrbisFloatingChatUiState,
    maxHeight: Dp,
    onCollapse: () -> Unit,
    onDismiss: () -> Unit,
    onOpenConversation: () -> Unit,
    onToolApproval: (toolCallId: String, approved: Boolean) -> Unit,
    onStop: () -> Unit,
    onSend: (String) -> Unit,
    onResumeQueue: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = maxHeight),
        contentAlignment = Alignment.TopCenter,
    ) {
        Surface(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            shape = RoundedCornerShape(26.dp),
            color = colors.surfaceContainerHigh,
            border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.65f)),
            shadowElevation = 10.dp,
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PanelHeader(
                    state = state,
                    onOpenConversation = onOpenConversation,
                    onCollapse = onCollapse,
                    onDismiss = onDismiss,
                )
                if (state.preview.isNotEmpty() || state.pendingTools.isNotEmpty() || state.queuedCount > 0) {
                    Column(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (state.preview.isNotEmpty()) {
                            MessagePreview(
                                text = state.preview,
                                isReasoning = state.previewIsReasoning,
                                generating = state.generating,
                            )
                        }
                        state.pendingTools.forEach { tool ->
                            PendingToolCard(
                                tool = tool,
                                onApproval = { approved -> onToolApproval(tool.toolCallId, approved) },
                                onOpenConversation = onOpenConversation,
                            )
                        }
                        if (state.queuedCount > 0) {
                            QueueRow(
                                count = state.queuedCount,
                                paused = state.queuePaused,
                                onResume = onResumeQueue,
                            )
                        }
                    }
                }
                ReplyBar(
                    conversationId = state.conversationId,
                    generating = state.generating,
                    onSend = onSend,
                    onStop = onStop,
                )
            }
        }
    }
}

@Composable
private fun PanelHeader(
    state: OrbisFloatingChatUiState,
    onOpenConversation: () -> Unit,
    onCollapse: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(modifier = Modifier.size(42.dp), contentAlignment = Alignment.Center) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(colors.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                OrbisAssistantOrBrandAvatar(
                    avatar = state.assistantAvatar,
                    assistantName = state.assistantName,
                    emojiFontSizeSp = 18,
                )
            }
            if (state.generating) {
                CircularProgressIndicator(
                    modifier = Modifier.size(42.dp),
                    strokeWidth = 2.dp,
                    color = colors.primary,
                )
            } else {
                val badgeBg = when {
                    state.failed -> colors.error
                    state.pendingTools.isNotEmpty() -> colors.tertiary
                    else -> colors.primary
                }
                val badgeFg = when {
                    state.failed -> colors.onError
                    state.pendingTools.isNotEmpty() -> colors.onTertiary
                    else -> colors.onPrimary
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .size(16.dp)
                        .border(1.5.dp, colors.surfaceContainerHigh, CircleShape)
                        .clip(CircleShape)
                        .background(badgeBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = state.statusIcon(),
                        contentDescription = null,
                        tint = badgeFg,
                        modifier = Modifier.size(9.dp),
                    )
                }
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = state.title.ifBlank { state.assistantName.ifBlank { "Orbis 对话" } },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = state.statusText(),
                style = MaterialTheme.typography.labelMedium,
                color = if (state.failed) colors.error else colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onOpenConversation) {
            Icon(HugeIcons.Fullscreen, contentDescription = "打开 Orbis 对话")
        }
        IconButton(onClick = onCollapse) {
            Icon(HugeIcons.Remove01, contentDescription = "收起到侧边头像球")
        }
        IconButton(onClick = onDismiss) {
            Icon(HugeIcons.Cancel01, contentDescription = "关闭浮窗")
        }
    }
}

@Composable
private fun MessagePreview(text: String, isReasoning: Boolean, generating: Boolean) {
    val scrollState = rememberScrollState()
    LaunchedEffect(generating) {
        if (generating) {
            snapshotFlow { scrollState.maxValue }.collect { scrollState.scrollTo(it) }
        }
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        contentColor = if (isReasoning) {
            MaterialTheme.colorScheme.onSurfaceVariant
        } else {
            MaterialTheme.colorScheme.onSurface
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 200.dp)
                .verticalScroll(scrollState)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (isReasoning) {
                Text(
                    text = "思考中…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                lineHeight = 21.sp,
            )
        }
    }
}

@Composable
private fun PendingToolCard(
    tool: UIMessagePart.Tool,
    onApproval: (approved: Boolean) -> Unit,
    onOpenConversation: () -> Unit,
) {
    val isAskUser = tool.toolName == ORBIS_ASK_USER_TOOL_NAME
    val friendlyName = orbisFloatingToolDisplayName(tool.toolName)
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (isAskUser) "AI 有问题需要你回答" else "请求调用工具：$friendlyName",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            if (!isAskUser && tool.input.isNotBlank()) {
                Text(
                    text = tool.input.take(300),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                if (isAskUser) {
                    Button(onClick = onOpenConversation) { Text("去回答") }
                } else {
                    OutlinedButton(onClick = { onApproval(false) }) { Text("拒绝") }
                    Button(onClick = { onApproval(true) }) { Text("允许") }
                }
            }
        }
    }
}

@Composable
private fun QueueRow(count: Int, paused: Boolean, onResume: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (paused) "消息队列已暂停（$count 条待发送）" else "队列中有 $count 条待发送消息",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (paused) {
            TextButton(onClick = onResume) { Text("继续发送") }
        }
    }
}

@Composable
private fun ReplyBar(
    conversationId: Uuid,
    generating: Boolean,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    var text by rememberSaveable(conversationId.toString()) { mutableStateOf("") }

    fun send() {
        val content = text.trim()
        if (content.isEmpty()) return
        onSend(content)
        text = ""
        focusManager.clearFocus()
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextField(
            value = text,
            onValueChange = { text = it },
            modifier = Modifier.weight(1f),
            placeholder = {
                Text(if (generating) "回复将在本轮结束后发送" else "快速回复…")
            },
            maxLines = 4,
            shape = RoundedCornerShape(24.dp),
            colors = TextFieldDefaults.colors(
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
                disabledIndicatorColor = Color.Transparent,
            ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { send() }),
        )
        if (generating) {
            FilledTonalIconButton(onClick = onStop) {
                Icon(HugeIcons.Stop, contentDescription = "停止生成")
            }
        }
        FilledIconButton(onClick = ::send, enabled = text.isNotBlank()) {
            Icon(HugeIcons.ArrowUp02, contentDescription = "发送")
        }
    }
}

private fun OrbisFloatingChatUiState.statusIcon(): ImageVector = when {
    error != null -> HugeIcons.Alert01
    pendingTools.isNotEmpty() -> HugeIcons.Wrench01
    hasReply -> HugeIcons.Tick01
    else -> HugeIcons.Sparkles
}

internal fun OrbisFloatingChatUiState.statusText(): String {
    if (!generating) {
        return when {
            error != null -> error.title ?: error.error.message ?: "生成失败"
            pendingTools.any { it.toolName == ORBIS_ASK_USER_TOOL_NAME } -> "等待你回答问题"
            pendingTools.isNotEmpty() -> "等待确认工具调用"
            hasReply -> "回复完成"
            else -> "空闲"
        }
    }
    processingStatus?.takeIf { it.isNotBlank() }?.let { return it }
    return when (val currentPhase = phase) {
        is OrbisFloatingGenerationPhase.RunningTool -> "正在调用 ${orbisFloatingToolDisplayName(currentPhase.toolName)}…"
        OrbisFloatingGenerationPhase.Thinking -> "正在思考…"
        OrbisFloatingGenerationPhase.Writing -> "正在回复…"
        OrbisFloatingGenerationPhase.Waiting -> "等待回复…"
    }
}

package me.rerere.rikkahub.ui.floating

import android.os.SystemClock
import me.rerere.rikkahub.data.orbis.theme.MaterialThemePreset
import me.rerere.rikkahub.data.orbis.theme.crystals
import me.rerere.rikkahub.data.orbis.theme.optics
import me.rerere.rikkahub.ui.components.message.liquidFlowModifier
import me.rerere.rikkahub.ui.components.message.themeTextureModifier
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Fullscreen
import me.rerere.hugeicons.stroke.MoreHorizontal
import me.rerere.hugeicons.stroke.Refresh01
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
import me.rerere.rikkahub.ui.context.LocalSettings
import java.io.File
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

internal const val ORBIS_ASK_USER_TOOL_NAME = "ask_user"

sealed interface OrbisFloatingGenerationPhase {
    data object Waiting : OrbisFloatingGenerationPhase
    data object Thinking : OrbisFloatingGenerationPhase
    data object Writing : OrbisFloatingGenerationPhase
    data class RunningTool(val toolName: String) : OrbisFloatingGenerationPhase
}

/** 悬浮窗展示的会话状态，包含当前弹出窗口对应 AI 助手的名称、头像、思考摘要与正文。 */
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
    val reasoningText: String = "",
    val pendingTools: List<UIMessagePart.Tool>,
    val queuedCount: Int,
    val queuePaused: Boolean,
    val error: ChatError?,
    val assistantId: Uuid? = null,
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
        reasoningText = reasoning,
        pendingTools = pendingTools,
        queuedCount = queuedCount,
        queuePaused = queue.paused,
        error = error,
        assistantId = conversation.assistantId,
    )
}

/**
 * 侧面收起态悬浮球：
 * - 纯粹 54dp 圆形头像，绝不沿用助手头像框；
 * - 回复/生成中恢复原版动态花瓣转圈圈动效，结束后收归圆形并在右上角标出状态。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun OrbisFloatingBubble(
    state: OrbisFloatingChatUiState,
) {
    val colors = MaterialTheme.colorScheme
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val active = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val spinning = state.generating && active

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
                .shadow(6.dp, bubbleShape, clip = false)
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

@Composable
internal fun rememberPopupFrameBitmap(frameFile: File?): ImageBitmap? {
    val loaded by produceState<ImageBitmap?>(initialValue = null, frameFile?.absolutePath) {
        value = if (frameFile == null) {
            null
        } else {
            withContext(Dispatchers.IO) {
                PopupSkinStore.decodeFrameBitmap(frameFile)?.asImageBitmap()
            }
        }
    }
    return loaded
}

/**
 * Draws a `@3x` nine-patch PNG frame onto the popup container:
 * - Four corners are fixed at `capDp` × `capDp` (`dstCap = capDp * density`, `srcCap = capDp * 3`);
 * - Top/bottom edges stretch horizontally only; left/right edges stretch vertically only; center stretches cleanly.
 */
internal fun DrawScope.drawPopupNinePatchFrame(
    bitmap: ImageBitmap,
    capDp: Int,
) {
    val srcW = bitmap.width
    val srcH = bitmap.height
    val dstW = size.width.roundToInt()
    val dstH = size.height.roundToInt()
    if (srcW <= 2 || srcH <= 2 || dstW <= 2 || dstH <= 2) return

    val srcCap = (capDp * 3).coerceIn(1, minOf((srcW - 1) / 2, (srcH - 1) / 2))
    val dstCap = (capDp * density).roundToInt().coerceIn(1, minOf((dstW - 1) / 2, (dstH - 1) / 2))

    val sx = intArrayOf(0, srcCap, srcW - srcCap, srcW)
    val sy = intArrayOf(0, srcCap, srcH - srcCap, srcH)
    val dx = intArrayOf(0, dstCap, dstW - dstCap, dstW)
    val dy = intArrayOf(0, dstCap, dstH - dstCap, dstH)

    for (row in 0 until 3) {
        val sh = sy[row + 1] - sy[row]
        val dh = dy[row + 1] - dy[row]
        if (sh <= 0 || dh <= 0) continue
        for (col in 0 until 3) {
            val sw = sx[col + 1] - sx[col]
            val dw = dx[col + 1] - dx[col]
            if (sw <= 0 || dw <= 0) continue
            drawImage(
                image = bitmap,
                srcOffset = IntOffset(sx[col], sy[row]),
                srcSize = IntSize(sw, sh),
                dstOffset = IntOffset(dx[col], dy[row]),
                dstSize = IntSize(dw, dh),
            )
        }
    }
}

private fun popupFrameBottomPadDp(controlStyle: PopupControlStyle): Dp = when (controlStyle) {
    PopupControlStyle.SKETCH -> 40.dp
    PopupControlStyle.WASH, PopupControlStyle.TAPE, PopupControlStyle.ENAMEL -> 34.dp
    PopupControlStyle.PIXEL -> 33.dp
    PopupControlStyle.RETRO -> 29.dp
    else -> 20.dp
}

// Optical decoration lives in a sibling below all text, touches and avatars.
// The system window blurs the backdrop. Only the local rim goes through the liquid shader.
@Composable
private fun BoxScope.GlassFinish(style: ResolvedFloatingCardStyle) {
    val finish = style.finish ?: return
    val optics = remember(finish) { finish.optics() }
    val crystals = remember(finish) { finish.crystals() }
    Box(
        Modifier.matchParentSize()
            .then(liquidFlowModifier(optics, style.cornerRadiusDp))
            .then(themeTextureModifier(crystals, null, "#EEF7FF", .83f))
            .drawBehind {
                if (finish == MaterialThemePreset.LIQUID_STILL) {
                    drawRoundRect(
                        Brush.linearGradient(style.rimColors.map { it.copy(alpha = .30f) }),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(style.cornerRadiusDp.dp.toPx()),
                        style = Stroke(width = 10.dp.toPx()),
                    )
                }
            },
    )
}

// Apply contrast only to the measured reading area, including when blur is disabled.
private fun Modifier.readingGlass(style: ResolvedFloatingCardStyle, header: Boolean = false): Modifier {
    if (style.finish == null) return this
    val shape = RoundedCornerShape(if (header) 22.dp else 18.dp)
    return background(style.readingVeilColor.copy(alpha = style.readingVeilAlpha), shape)
        .border(.7.dp, Color.White.copy(alpha = .55f), shape)
        .padding(horizontal = if (header) 4.dp else 12.dp, vertical = if (header) 1.dp else 7.dp)
}

private fun popupPanelShape(style: ResolvedFloatingCardStyle): Shape = when {
    style.frameFile != null -> RoundedCornerShape(style.cornerRadiusDp.dp)
    style.controlStyle == PopupControlStyle.PIXEL -> RectangleShape
    style.controlStyle == PopupControlStyle.NEON -> CutCornerShape(style.cornerRadiusDp.coerceAtMost(14).dp)
    else -> RoundedCornerShape(style.cornerRadiusDp.dp)
}

private fun popupControlShape(style: ResolvedFloatingCardStyle, radiusDp: Int): Shape = when (style.controlStyle) {
    PopupControlStyle.PIXEL -> RoundedCornerShape(radiusDp.coerceAtMost(2).dp)
    PopupControlStyle.NEON -> CutCornerShape(radiusDp.coerceIn(6, 10).dp)
    PopupControlStyle.RETRO -> RoundedCornerShape(radiusDp.coerceIn(2, 4).dp)
    PopupControlStyle.TAPE -> RoundedCornerShape(radiusDp.coerceIn(4, 8).dp)
    else -> RoundedCornerShape(radiusDp.dp)
}

private fun popupButtonShape(style: ResolvedFloatingCardStyle): Shape = when (style.controlStyle) {
    PopupControlStyle.PIXEL -> RoundedCornerShape(1.dp)
    PopupControlStyle.NEON -> CutCornerShape(7.dp)
    PopupControlStyle.RETRO -> RoundedCornerShape(2.dp)
    PopupControlStyle.TAPE -> RoundedCornerShape(7.dp)
    else -> CircleShape
}

/**
 * 展开后的 Orbis 后台悬浮回复窗：
 * - 100% 对齐 Orbis-popup.png / Orbis-preview.html：一体化单轮廓、正文直写窗面、无整窗 alpha、
 *   底材实时模糊 + 局部读字区对比度保底 veil + 窄窗折叠更多 + 停止/排队双键 + 可选 @3x 九宫格装饰帧与 11 种控件材质。
 */
@Composable
internal fun OrbisFloatingPanel(
    state: OrbisFloatingChatUiState,
    style: ResolvedFloatingCardStyle,
    installedSkins: List<LoadedPopupSkin>,
    panelWidth: Dp,
    panelHeight: Dp,
    isResizing: Boolean,
    hasManualHeight: Boolean = false,
    sizePreset: OrbisFloatingSizePreset,
    userOpacityOverride: Float?,
    userTextColorOverride: String?,
    rawPointerProvider: () -> Pair<Float, Float>,
    onDragStart: () -> Unit,
    onDragDelta: (dxPx: Float, dyPx: Float) -> Unit,
    onDragEnd: () -> Unit,
    onResizeStart: () -> Unit,
    onResizeDelta: (dxPx: Float, dyPx: Float) -> Unit,
    onResizeEnd: () -> Unit,
    onCycleSizePreset: () -> Unit,
    onSelectSizePreset: (OrbisFloatingSizePreset) -> Unit,
    onResetBounds: () -> Unit,
    onSelectStylePreset: (OrbisFloatingCardPreset) -> Unit,
    onSelectSkin: (String?) -> Unit,
    onChangeOpacity: (Float?) -> Unit,
    onChangeTextColor: (String?) -> Unit,
    onCollapse: () -> Unit,
    onDismiss: () -> Unit,
    onOpenConversation: () -> Unit,
    onToolApproval: (toolCallId: String, approved: Boolean) -> Unit,
    onStop: () -> Unit,
    onSend: (String) -> Unit,
    onResumeQueue: () -> Unit,
) {
    var showQuickStyleBar by rememberSaveable(state.conversationId.toString()) { mutableStateOf(false) }
    var showNarrowMoreMenu by rememberSaveable(state.conversationId.toString()) { mutableStateOf(false) }
    var reasoningExpanded by rememberSaveable(state.conversationId.toString()) { mutableStateOf(false) }

    val frameBitmap = rememberPopupFrameBitmap(style.frameFile)
    val hasFrame = style.frameFile != null && style.capDp > 0
    val shape = popupPanelShape(style)
    val hasRichBody = state.preview.isNotEmpty() || state.pendingTools.isNotEmpty() || state.queuedCount > 0 || state.failed
    val useFixedHeight = isResizing || hasManualHeight || showQuickStyleBar

    val horizontalPad = if (hasFrame) 20.dp else 18.dp
    val topPad = if (hasFrame) 20.dp else 17.dp
    val bottomPad = if (hasFrame) popupFrameBottomPadDp(style.controlStyle) else 19.dp

    val outerModifier = Modifier
        .width(panelWidth)
        .then(
            if (useFixedHeight) Modifier.height(panelHeight) else Modifier.heightIn(max = panelHeight)
        )

    BoxWithConstraints(modifier = outerModifier) {
        val narrowHeader = maxWidth <= 290.dp
        val ultraNarrowHeader = maxWidth <= 203.dp
        val compactBodySpacing = maxWidth <= 333.dp

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (useFixedHeight) Modifier.fillMaxHeight() else Modifier)
                .clip(shape)
                .background(
                    brush = Brush.linearGradient(
                        colors = listOf(
                            style.containerBg.copy(alpha = style.materialAlpha),
                            style.containerGradientEnd.copy(alpha = style.materialAlpha),
                        )
                    )
                )
                .drawBehind {
                    // Layer 2: optional @3x nine-patch decorative PNG frame (ABOVE material, BELOW text & reading veil)
                    if (frameBitmap != null && style.capDp > 0) {
                        drawPopupNinePatchFrame(frameBitmap, style.capDp)
                    }
                    // Layer 3: local contrast-floor reading veil (strictly guarantees >=4.5 contrast over pure white/black)
                    if (style.finish == null && style.readingVeilAlpha > 0.002f) {
                        val veil = style.readingVeilColor.copy(alpha = style.readingVeilAlpha)
                        drawRect(
                            brush = Brush.verticalGradient(
                                0.0f to Color.Transparent,
                                0.06f to veil,
                                0.91f to veil,
                                1.0f to Color.Transparent,
                            )
                        )
                    }
                    // Subtle optical glass diagonal sheen for frosted presets
                    if (style.isFrosted && frameBitmap == null) {
                        drawRect(
                            brush = Brush.linearGradient(
                                0.0f to Color.White.copy(alpha = if (style.isDarkBacking) 0.12f else 0.18f),
                                0.19f to Color.Transparent,
                                0.83f to Color.Transparent,
                                1.0f to Color.White.copy(alpha = if (style.isDarkBacking) 0.06f else 0.10f),
                            )
                        )
                    }
                }
                .then(
                    if (isResizing) {
                        Modifier.border(1.5.dp, SolidColor(style.accentColor.copy(alpha = 0.9f)), shape)
                    } else if (!hasFrame) {
                        Modifier.border(style.rimWidthDp.dp, Brush.linearGradient(style.rimColors), shape)
                    } else {
                        Modifier
                    }
                ),
        ) {
            GlassFinish(style)
            // 1. Top centered subtle drag handle pill (32dp x 3dp, matches Orbis-preview.html .handle)
            TopDragHandleBar(
                handleColor = style.handleColor,
                accentColor = style.accentColor,
                rawPointerProvider = rawPointerProvider,
                onDragStart = onDragStart,
                onDragDelta = onDragDelta,
                onDragEnd = onDragEnd,
                onDoubleTap = onCycleSizePreset,
                modifier = Modifier.align(Alignment.TopCenter),
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (useFixedHeight) Modifier.fillMaxHeight() else Modifier)
                    .padding(start = horizontalPad, end = horizontalPad, top = topPad, bottom = bottomPad),
            ) {
                // 2. Clean Header (32dp circle avatar + rotating progress ring, 15sp title / 12sp status, responsive ops)
                PanelHeader(
                    state = state,
                    style = style,
                    narrowHeader = narrowHeader,
                    ultraNarrowHeader = ultraNarrowHeader,
                    quickStyleOpen = showQuickStyleBar,
                    rawPointerProvider = rawPointerProvider,
                    onToggleQuickStyle = {
                        showNarrowMoreMenu = false
                        showQuickStyleBar = !showQuickStyleBar
                    },
                    onToggleNarrowMore = {
                        showQuickStyleBar = false
                        showNarrowMoreMenu = !showNarrowMoreMenu
                    },
                    onDragStart = onDragStart,
                    onDragDelta = onDragDelta,
                    onDragEnd = onDragEnd,
                    onDoubleTap = onCycleSizePreset,
                    onOpenConversation = onOpenConversation,
                    onCollapse = onCollapse,
                    onDismiss = onDismiss,
                )

                // Narrow-width overflow menu (when <= 290dp)
                AnimatedVisibility(
                    visible = narrowHeader && showNarrowMoreMenu,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    NarrowOverflowDrawer(
                        style = style,
                        includeCollapse = ultraNarrowHeader,
                        onOpenStyle = {
                            showNarrowMoreMenu = false
                            showQuickStyleBar = true
                        },
                        onOpenConversation = {
                            showNarrowMoreMenu = false
                            onOpenConversation()
                        },
                        onCollapse = {
                            showNarrowMoreMenu = false
                            onCollapse()
                        },
                    )
                }

                // 3. Inline Quick Style / Opacity / Text Color / Size / Market Skins Drawer
                AnimatedVisibility(
                    visible = showQuickStyleBar,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    FloatingQuickStyleDrawer(
                        style = style,
                        installedSkins = installedSkins,
                        sizePreset = sizePreset,
                        userOpacityOverride = userOpacityOverride,
                        userTextColorOverride = userTextColorOverride,
                        onSelectStylePreset = onSelectStylePreset,
                        onSelectSkin = onSelectSkin,
                        onChangeOpacity = onChangeOpacity,
                        onChangeTextColor = onChangeTextColor,
                        onSelectSizePreset = onSelectSizePreset,
                        onResetBounds = onResetBounds,
                    )
                }

                // 4. Unified Body directly on the window canvas (ZERO nested chat bubble!)
                val bodyTopGap = if (compactBodySpacing) 12.dp else if (style.inlineIdentity) 14.dp else 16.dp
                val bodyBottomGap = if (compactBodySpacing) 14.dp else 18.dp
                Spacer(modifier = Modifier.height(bodyTopGap))

                val bodyScrollState = rememberScrollState()
                LaunchedEffect(state.generating) {
                    if (state.generating) {
                        snapshotFlow { bodyScrollState.maxValue }.collect { bodyScrollState.scrollTo(it) }
                    }
                }
                Column(
                    modifier = Modifier
                        .weight(1f, fill = useFixedHeight)
                        .fillMaxWidth()
                        .heightIn(min = 42.dp)
                        .verticalScroll(bodyScrollState)
                        .then(if (style.finish == null) Modifier else Modifier.wrapContentSize(Alignment.TopStart))
                        .readingGlass(style),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    UnifiedBodyContent(
                        state = state,
                        style = style,
                        reasoningExpanded = reasoningExpanded,
                        onToggleReasoning = { reasoningExpanded = !reasoningExpanded },
                        onToolApproval = onToolApproval,
                        onOpenConversation = onOpenConversation,
                        onResumeQueue = onResumeQueue,
                    )
                }

                Spacer(modifier = Modifier.height(bodyBottomGap))

                // 5. 44dp Quick Reply Bar + Stop & Queue/Interrupt Send Dual Buttons styled by controlStyle
                ReplyBar(
                    conversationId = state.conversationId,
                    generating = state.generating,
                    queueSendWhileGenerating = LocalSettings.current.displaySetting.queueSendWhileGenerating,
                    style = style,
                    onSend = onSend,
                    onStop = onStop,
                )
            }

            // 6. Subtle bottom-right resize grip (rawX/rawY 1:1 tracking, long-press resets)
            CornerResizeGrip(
                color = if (isResizing) style.sparkColor else style.handleColor,
                active = isResizing,
                rawPointerProvider = rawPointerProvider,
                onResizeStart = onResizeStart,
                onResizeDelta = onResizeDelta,
                onResizeEnd = onResizeEnd,
                onLongPressReset = onResetBounds,
                modifier = Modifier.align(Alignment.BottomEnd),
            )
        }
    }
}

@Composable
private fun TopDragHandleBar(
    handleColor: Color,
    accentColor: Color,
    rawPointerProvider: () -> Pair<Float, Float>,
    onDragStart: () -> Unit,
    onDragDelta: (dxPx: Float, dyPx: Float) -> Unit,
    onDragEnd: () -> Unit,
    onDoubleTap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var dragging by remember { mutableStateOf(false) }
    var lastTapMs by remember { mutableLongStateOf(0L) }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(16.dp)
            .semantics { contentDescription = "拖动移动浮窗，双击切换窗口大小" }
            .pointerInput(rawPointerProvider) {
                val touchSlop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val (startRawX, startRawY) = rawPointerProvider()
                    var moved = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            if (moved) {
                                dragging = false
                                onDragEnd()
                            } else {
                                val now = SystemClock.uptimeMillis()
                                if (now - lastTapMs in 1..320L) {
                                    lastTapMs = 0L
                                    onDoubleTap()
                                } else {
                                    lastTapMs = now
                                }
                            }
                            break
                        }
                        val (curRawX, curRawY) = rawPointerProvider()
                        val dx = curRawX - startRawX
                        val dy = curRawY - startRawY
                        if (!moved && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                            moved = true
                            dragging = true
                            onDragStart()
                        }
                        if (moved) {
                            change.consume()
                            onDragDelta(dx, dy)
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .width(if (dragging) 44.dp else 32.dp)
                .height(3.dp)
                .clip(CircleShape)
                .background(if (dragging) accentColor else handleColor),
        )
    }
}

@Composable
private fun CornerResizeGrip(
    color: Color,
    active: Boolean,
    rawPointerProvider: () -> Pair<Float, Float>,
    onResizeStart: () -> Unit,
    onResizeDelta: (dxPx: Float, dyPx: Float) -> Unit,
    onResizeEnd: () -> Unit,
    onLongPressReset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(28.dp)
            .semantics { contentDescription = "拖动调整浮窗大小，长按恢复默认大小和位置" }
            .pointerInput(rawPointerProvider) {
                val touchSlop = viewConfiguration.touchSlop
                val longPressMs = viewConfiguration.longPressTimeoutMillis
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val (startRawX, startRawY) = rawPointerProvider()
                    val downUptime = SystemClock.uptimeMillis()
                    var moved = false
                    var longPressed = false

                    while (!moved && !longPressed) {
                        val elapsed = SystemClock.uptimeMillis() - downUptime
                        val remaining = (longPressMs - elapsed).coerceAtLeast(1L)
                        val event = withTimeoutOrNull(remaining) { awaitPointerEvent() }
                        if (event == null) {
                            longPressed = true
                            onLongPressReset()
                            break
                        }
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        val (curRawX, curRawY) = rawPointerProvider()
                        val dx = curRawX - startRawX
                        val dy = curRawY - startRawY
                        if (hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                            moved = true
                            onResizeStart()
                            change.consume()
                            onResizeDelta(dx, dy)
                            break
                        }
                    }

                    if (moved || longPressed) {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            change.consume()
                            if (!change.pressed) {
                                if (moved) onResizeEnd()
                                break
                            }
                            if (moved) {
                                val (curRawX, curRawY) = rawPointerProvider()
                                onResizeDelta(curRawX - startRawX, curRawY - startRawY)
                            }
                        }
                    }
                }
            },
        contentAlignment = Alignment.BottomEnd,
    ) {
        // Minimalist two diagonal ticks matching Orbis-preview.html .grip
        Canvas(
            modifier = Modifier
                .padding(end = 6.dp, bottom = 5.dp)
                .size(12.dp),
        ) {
            val strokePx = (if (active) 2.0f else 1.5f).dp.toPx()
            val w = size.width
            val h = size.height
            drawLine(
                color = color,
                start = Offset(w * 0.22f, h * 0.88f),
                end = Offset(w * 0.88f, h * 0.22f),
                strokeWidth = strokePx,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = color.copy(alpha = (color.alpha * 0.85f).coerceIn(0.25f, 1f)),
                start = Offset(w * 0.56f, h * 0.90f),
                end = Offset(w * 0.90f, h * 0.56f),
                strokeWidth = strokePx,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
private fun PanelHeader(
    state: OrbisFloatingChatUiState,
    style: ResolvedFloatingCardStyle,
    narrowHeader: Boolean,
    ultraNarrowHeader: Boolean,
    quickStyleOpen: Boolean,
    rawPointerProvider: () -> Pair<Float, Float>,
    onToggleQuickStyle: () -> Unit,
    onToggleNarrowMore: () -> Unit,
    onDragStart: () -> Unit,
    onDragDelta: (dxPx: Float, dyPx: Float) -> Unit,
    onDragEnd: () -> Unit,
    onDoubleTap: () -> Unit,
    onOpenConversation: () -> Unit,
    onCollapse: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var lastTapMs by remember { mutableLongStateOf(0L) }
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val animate = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 42.dp)
            .readingGlass(style, header = true),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        // Pure 32dp circular avatar + smooth conic progress ring while generating (NO avatar frame)
        Box(modifier = Modifier.size(38.dp), contentAlignment = Alignment.Center) {
            if (state.generating && animate) {
                val spinTransition = rememberInfiniteTransition(label = "orbisHeaderRing")
                val angle by spinTransition.animateFloat(
                    initialValue = 0f,
                    targetValue = 360f,
                    animationSpec = infiniteRepeatable(tween(1800, easing = LinearEasing)),
                    label = "orbisHeaderRingAngle",
                )
                Canvas(modifier = Modifier.size(38.dp)) {
                    rotate(angle) {
                        drawArc(
                            brush = Brush.sweepGradient(
                                0.0f to style.sparkColor,
                                0.68f to Color.Transparent,
                                1.0f to style.sparkColor,
                            ),
                            startAngle = 0f,
                            sweepAngle = 360f,
                            useCenter = false,
                            style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round),
                        )
                    }
                }
            }
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(style.washBg),
                contentAlignment = Alignment.Center,
            ) {
                OrbisAssistantOrBrandAvatar(
                    avatar = state.assistantAvatar,
                    assistantName = state.assistantName,
                    emojiFontSizeSp = 15,
                )
            }
        }

        // Draggable identity area (rawX/rawY 1:1 tracking, double-tap toggles size)
        val dragModifier = Modifier
            .weight(1f)
            .pointerInput(rawPointerProvider) {
                val touchSlop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val (startRawX, startRawY) = rawPointerProvider()
                    var moved = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            if (moved) {
                                onDragEnd()
                            } else {
                                val now = SystemClock.uptimeMillis()
                                if (now - lastTapMs in 1..320L) {
                                    lastTapMs = 0L
                                    onDoubleTap()
                                } else {
                                    lastTapMs = now
                                }
                            }
                            break
                        }
                        val (curRawX, curRawY) = rawPointerProvider()
                        val dx = curRawX - startRawX
                        val dy = curRawY - startRawY
                        if (!moved && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                            moved = true
                            onDragStart()
                        }
                        if (moved) {
                            change.consume()
                            onDragDelta(dx, dy)
                        }
                    }
                }
            }

        val displayTitle = state.assistantName.ifBlank { state.title.ifBlank { "Orbis" } }
        val statusLabel = state.statusText()
        if (style.inlineIdentity && !narrowHeader) {
            Row(
                modifier = dragModifier,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Text(
                    text = displayTitle,
                    fontSize = 15.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = style.titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = statusLabel,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    color = if (state.failed) colors.error else style.subtitleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            Column(modifier = dragModifier) {
                Text(
                    text = displayTitle,
                    fontSize = 15.sp,
                    lineHeight = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = style.titleColor,
                    style = if (style.controlStyle == PopupControlStyle.JELLY) {
                        TextStyle(shadow = Shadow(color = Color(0xFFFF6AB7), blurRadius = 14f))
                    } else {
                        TextStyle.Default
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = statusLabel,
                    fontSize = 12.sp,
                    lineHeight = 15.sp,
                    color = when {
                        state.failed -> colors.error
                        style.controlStyle == PopupControlStyle.RETRO -> style.titleColor
                        else -> style.subtitleColor
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Restrained header actions (narrow windows <=290dp fold settings+open into More)
        Row(verticalAlignment = Alignment.CenterVertically) {
            val btnSize = if (narrowHeader) 34.dp else 36.dp
            if (narrowHeader) {
                IconButton(onClick = onToggleNarrowMore, modifier = Modifier.size(btnSize)) {
                    Icon(
                        imageVector = HugeIcons.MoreHorizontal,
                        contentDescription = "更多操作",
                        tint = style.subtitleColor,
                        modifier = Modifier.size(18.dp),
                    )
                }
            } else {
                IconButton(onClick = onToggleQuickStyle, modifier = Modifier.size(btnSize)) {
                    Icon(
                        imageVector = HugeIcons.Sparkles,
                        contentDescription = "弹窗设置",
                        tint = if (quickStyleOpen) style.sparkColor else style.subtitleColor,
                        modifier = Modifier.size(17.dp),
                    )
                }
                IconButton(onClick = onOpenConversation, modifier = Modifier.size(btnSize)) {
                    Icon(
                        imageVector = HugeIcons.Fullscreen,
                        contentDescription = "打开对话",
                        tint = style.subtitleColor,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }
            if (!ultraNarrowHeader) {
                IconButton(onClick = onCollapse, modifier = Modifier.size(btnSize)) {
                    Icon(
                        imageVector = HugeIcons.Remove01,
                        contentDescription = "收起",
                        tint = style.subtitleColor,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }
            IconButton(onClick = onDismiss, modifier = Modifier.size(btnSize)) {
                Icon(
                    imageVector = HugeIcons.Cancel01,
                    contentDescription = "关闭",
                    tint = style.subtitleColor,
                    modifier = Modifier.size(17.dp),
                )
            }
        }
    }
}

@Composable
private fun NarrowOverflowDrawer(
    style: ResolvedFloatingCardStyle,
    includeCollapse: Boolean,
    onOpenStyle: () -> Unit,
    onOpenConversation: () -> Unit,
    onCollapse: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        shape = RoundedCornerShape(14.dp),
        color = style.menuSolidBg.copy(alpha = 0.96f),
        border = BorderStroke(0.75.dp, style.quietLineColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PopupActionPill("弹窗设置", style, primary = false, onClick = onOpenStyle)
            PopupActionPill("打开对话", style, primary = false, onClick = onOpenConversation)
            if (includeCollapse) {
                PopupActionPill("收起", style, primary = false, onClick = onCollapse)
            }
        }
    }
}

@Composable
private fun FloatingQuickStyleDrawer(
    style: ResolvedFloatingCardStyle,
    installedSkins: List<LoadedPopupSkin>,
    sizePreset: OrbisFloatingSizePreset,
    userOpacityOverride: Float?,
    userTextColorOverride: String?,
    onSelectStylePreset: (OrbisFloatingCardPreset) -> Unit,
    onSelectSkin: (String?) -> Unit,
    onChangeOpacity: (Float?) -> Unit,
    onChangeTextColor: (String?) -> Unit,
    onSelectSizePreset: (OrbisFloatingSizePreset) -> Unit,
    onResetBounds: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp),
        shape = RoundedCornerShape(16.dp),
        color = style.menuSolidBg.copy(alpha = 0.95f),
        border = BorderStroke(0.75.dp, style.quietLineColor),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 11.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Row 1: Built-in styles + downloaded market popup skins
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OrbisFloatingCardPreset.entries.forEach { preset ->
                    val selected = style.skinId == null && style.preset == preset
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) style.accentColor else style.washBg,
                        border = BorderStroke(
                            width = 0.75.dp,
                            color = if (selected) style.accentColor else style.quietLineColor,
                        ),
                        modifier = Modifier.clickable { onSelectStylePreset(preset) },
                    ) {
                        Text(
                            text = preset.label,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                            fontSize = 12.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) style.onAccentColor else style.titleColor,
                        )
                    }
                }
                installedSkins.forEach { skin ->
                    val selected = style.skinId == skin.id
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) style.accentColor else style.washBg,
                        border = BorderStroke(
                            width = 0.75.dp,
                            color = if (selected) style.accentColor else style.quietLineColor,
                        ),
                        modifier = Modifier.clickable { onSelectSkin(skin.id) },
                    ) {
                        Text(
                            text = skin.definition.name,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                            fontSize = 12.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) style.onAccentColor else style.titleColor,
                            maxLines = 1,
                        )
                    }
                }
            }

            // Reading adjustments for the original three presets.
            if (style.adjustable) {
                val activeTextKey = OrbisFloatingTextColorOption.fromKey(userTextColorOverride).key
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "字色",
                        fontSize = 12.sp,
                        color = style.subtitleColor,
                    )
                    OrbisFloatingTextColorOption.entries.forEach { option ->
                        val selected = activeTextKey == option.key
                        if (option == OrbisFloatingTextColorOption.AUTO) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = if (selected) style.accentColor else style.washBg,
                                border = BorderStroke(0.75.dp, if (selected) style.accentColor else style.quietLineColor),
                                modifier = Modifier.clickable { onChangeTextColor(null) },
                            ) {
                                Text(
                                    text = option.label,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    fontSize = 11.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (selected) style.onAccentColor else style.titleColor,
                                )
                            }
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .clip(CircleShape)
                                    .background(option.swatchColor)
                                    .border(
                                        width = if (selected) 2.dp else 1.dp,
                                        color = if (selected) style.sparkColor else style.quietLineColor,
                                        shape = CircleShape,
                                    )
                                    .semantics { contentDescription = "文字颜色 ${option.label}" }
                                    .clickable { onChangeTextColor(option.key) },
                            )
                        }
                    }
                }
            } else {
                Text(
                    text = "当前使用成套配色",
                    fontSize = 11.sp,
                    color = style.subtitleColor,
                )
            }

            // Row 3: Material opacity slider (built-in only) + size presets + reset
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (style.adjustable) {
                    val displayOpacity = userOpacityOverride ?: style.effectiveOpacity
                    Text(
                        text = "不透明 ${(displayOpacity * 100).roundToInt()}%",
                        fontSize = 12.sp,
                        color = style.subtitleColor,
                    )
                    Slider(
                        value = displayOpacity.coerceIn(FLOATING_CARD_MIN_OPACITY, FLOATING_CARD_MAX_OPACITY),
                        onValueChange = { onChangeOpacity(it) },
                        valueRange = FLOATING_CARD_MIN_OPACITY..FLOATING_CARD_MAX_OPACITY,
                        modifier = Modifier
                            .weight(1f)
                            .height(24.dp),
                        colors = SliderDefaults.colors(
                            thumbColor = style.actionColor,
                            activeTrackColor = style.actionColor,
                            inactiveTrackColor = style.quietLineColor,
                        ),
                    )
                } else {
                    Text(
                        text = "窗口尺寸",
                        fontSize = 12.sp,
                        color = style.subtitleColor,
                        modifier = Modifier.weight(1f),
                    )
                }
                OrbisFloatingSizePreset.entries.forEach { sp ->
                    val selected = sizePreset == sp
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (selected) style.accentColor else style.washBg,
                        modifier = Modifier.clickable { onSelectSizePreset(sp) },
                    ) {
                        Text(
                            text = sp.shortLabel,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) style.onAccentColor else style.titleColor,
                        )
                    }
                }
                IconButton(
                    onClick = {
                        onChangeOpacity(null)
                        onChangeTextColor(null)
                        onResetBounds()
                    },
                    modifier = Modifier.size(26.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Refresh01,
                        contentDescription = "重置大小、位置与默认外观",
                        tint = style.subtitleColor,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun UnifiedBodyContent(
    state: OrbisFloatingChatUiState,
    style: ResolvedFloatingCardStyle,
    reasoningExpanded: Boolean,
    onToggleReasoning: () -> Unit,
    onToolApproval: (toolCallId: String, approved: Boolean) -> Unit,
    onOpenConversation: () -> Unit,
    onResumeQueue: () -> Unit,
) {
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val animate = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)

    // 1. Optional collapsible thinking summary (14sp, 22sp lineHeight, matches Orbis-preview.html .summary)
    val showReasoningSummary = state.reasoningText.isNotEmpty()
    if (showReasoningSummary) {
        val summaryLabel = if (state.generating && state.phase is OrbisFloatingGenerationPhase.Thinking) {
            "正在整理"
        } else {
            "思考摘要"
        }
        val expandNow = reasoningExpanded || state.previewIsReasoning
        ThinkingSummaryBlock(
            label = summaryLabel,
            reasoning = state.reasoningText,
            expanded = expandNow,
            style = style,
            onToggle = onToggleReasoning,
        )
    }

    // 2. Main prose directly on the window canvas (16sp / 25sp lineHeight)
    val hasMainProse = state.preview.isNotEmpty() && !state.previewIsReasoning
    when {
        hasMainProse -> {
            val displayText = if (state.generating && state.phase is OrbisFloatingGenerationPhase.Writing) {
                state.preview
            } else {
                state.preview
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = displayText,
                    fontSize = 16.sp,
                    lineHeight = 25.sp,
                    color = style.titleColor,
                )
                if (state.generating && animate) {
                    LiveCaretDot(color = style.sparkColor)
                }
            }
        }

        state.generating && !showReasoningSummary -> {
            val phase = state.phase
            if (phase is OrbisFloatingGenerationPhase.RunningTool) {
                Text(
                    text = "正在调用 ${orbisFloatingToolDisplayName(phase.toolName)}…",
                    fontSize = 16.sp,
                    lineHeight = 25.sp,
                    color = style.titleColor,
                )
            } else {
                WaitingPulsingDots(color = style.titleColor, animate = animate)
            }
        }

        state.failed -> {
            Text(
                text = state.error?.title ?: state.error?.error?.message ?: "连接中断，消息还没发出。",
                fontSize = 16.sp,
                lineHeight = 25.sp,
                color = style.titleColor,
            )
        }

        !showReasoningSummary && state.pendingTools.isEmpty() && state.queuedCount == 0 -> {
            Text(
                text = "想从哪一句继续聊？",
                fontSize = 16.sp,
                lineHeight = 25.sp,
                color = style.subtitleColor,
            )
        }
    }

    // 3. Pending tool approvals / ask_user directly on canvas with crisp action pills
    state.pendingTools.forEach { tool ->
        val isAskUser = tool.toolName == ORBIS_ASK_USER_TOOL_NAME
        val friendlyName = orbisFloatingToolDisplayName(tool.toolName)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = if (isAskUser) "AI 有问题需要你回答" else "请求调用：$friendlyName",
                fontSize = 15.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.Medium,
                color = style.titleColor,
            )
            if (!isAskUser && tool.input.isNotBlank()) {
                Text(
                    text = tool.input.take(220),
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    fontFamily = FontFamily.Monospace,
                    color = style.subtitleColor,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                if (isAskUser) {
                    PopupActionPill("去回答", style, primary = true, onClick = onOpenConversation)
                } else {
                    PopupActionPill("拒绝", style, primary = false, onClick = { onToolApproval(tool.toolCallId, false) })
                    PopupActionPill("允许", style, primary = true, onClick = { onToolApproval(tool.toolCallId, true) })
                }
            }
        }
    }

    // 4. Queued message status
    if (state.queuedCount > 0) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = if (state.queuePaused) "还有 ${state.queuedCount} 条消息等待继续发送。" else "已排队 ${state.queuedCount} 条消息",
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = style.subtitleColor,
                modifier = Modifier.weight(1f),
            )
            if (state.queuePaused) {
                PopupActionPill("继续发送", style, primary = true, onClick = onResumeQueue)
            }
        }
    }
}

@Composable
private fun ThinkingSummaryBlock(
    label: String,
    reasoning: String,
    expanded: Boolean,
    style: ResolvedFloatingCardStyle,
    onToggle: () -> Unit,
) {
    val modifier = when (style.thinkingDivider) {
        PopupThinkingDividerStyle.LEFT_BAR -> Modifier
            .fillMaxWidth()
            .drawBehind {
                drawLine(
                    color = style.quietLineColor,
                    start = Offset(1.dp.toPx(), 2.dp.toPx()),
                    end = Offset(1.dp.toPx(), size.height - 2.dp.toPx()),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
            .padding(start = 10.dp)

        PopupThinkingDividerStyle.BOTTOM_HAIRLINE -> Modifier
            .fillMaxWidth()
            .drawBehind {
                drawLine(
                    color = style.quietLineColor,
                    start = Offset(0f, size.height),
                    end = Offset(size.width, size.height),
                    strokeWidth = 1.dp.toPx(),
                )
            }
            .padding(bottom = 9.dp)

        PopupThinkingDividerStyle.DEEPSEEK_BLUE -> Modifier.fillMaxWidth()
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onToggle)
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (style.thinkingDivider == PopupThinkingDividerStyle.DEEPSEEK_BLUE) {
                Icon(
                    imageVector = HugeIcons.Sparkles,
                    contentDescription = null,
                    tint = style.actionColor,
                    modifier = Modifier.size(14.dp),
                )
            }
            Text(
                text = label,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                fontWeight = FontWeight.Medium,
                color = if (style.thinkingDivider == PopupThinkingDividerStyle.DEEPSEEK_BLUE) {
                    style.actionColor
                } else {
                    style.subtitleColor
                },
            )
            Icon(
                imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                contentDescription = if (expanded) "收起思考摘要" else "展开思考摘要",
                tint = if (style.thinkingDivider == PopupThinkingDividerStyle.DEEPSEEK_BLUE) {
                    style.actionColor
                } else {
                    style.subtitleColor
                },
                modifier = Modifier.size(14.dp),
            )
        }
        if (expanded) {
            Text(
                text = reasoning,
                fontSize = 14.sp,
                lineHeight = 22.sp,
                color = style.subtitleColor,
            )
        }
    }
}

@Composable
private fun LiveCaretDot(color: Color) {
    val transition = rememberInfiniteTransition(label = "orbisCaretDot")
    val alpha by transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(tween(750), RepeatMode.Reverse),
        label = "orbisCaretDotAlpha",
    )
    Box(
        modifier = Modifier
            .size(6.dp)
            .clip(CircleShape)
            .background(color.copy(alpha = alpha)),
    )
}

@Composable
private fun WaitingPulsingDots(color: Color, animate: Boolean) {
    val pulse = if (animate) {
        val transition = rememberInfiniteTransition(label = "orbisWaitingDots")
        val value by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing)),
            label = "orbisWaitingPhase",
        )
        value
    } else {
        0.5f
    }
    Row(
        modifier = Modifier.padding(vertical = 8.dp, horizontal = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(3) { idx ->
            val shifted = (pulse - idx * 0.18f + 1f) % 1f
            val alpha = (0.35f + 0.65f * kotlin.math.sin(shifted * Math.PI).toFloat()).coerceIn(0.35f, 1f)
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(color.copy(alpha = alpha)),
            )
        }
    }
}

@Composable
private fun PopupActionPill(
    label: String,
    style: ResolvedFloatingCardStyle,
    primary: Boolean,
    onClick: () -> Unit,
) {
    val shape = popupControlShape(style, 13)
    val bg = if (primary) style.accentColor else style.washBg
    val fg = if (primary) style.onAccentColor else style.titleColor
    Box(
        modifier = Modifier
            .heightIn(min = 38.dp)
            .clip(shape)
            .background(bg)
            .then(
                if (style.controlStyle == PopupControlStyle.PIXEL || style.controlStyle == PopupControlStyle.NEON) {
                    Modifier.border(
                        width = if (style.controlStyle == PopupControlStyle.PIXEL) 1.5.dp else 1.dp,
                        color = if (primary) style.accentColor else style.quietLineColor,
                        shape = shape,
                    )
                } else {
                    Modifier
                }
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = fg,
        )
    }
}

/**
 * 44dp Quick Reply capsule + Stop & Queue/Send dual buttons supporting all 11 `control` archetypes:
 * glass, plain, relief, neon, jelly, tape, sketch, wash, retro, pixel, enamel.
 */
@Composable
private fun ReplyBar(
    conversationId: Uuid,
    generating: Boolean,
    queueSendWhileGenerating: Boolean,
    style: ResolvedFloatingCardStyle,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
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

    val fieldShape = popupControlShape(style, style.fieldRadiusDp)
    val fieldBrush = Brush.horizontalGradient(listOf(style.fieldStart, style.fieldEnd))

    val fieldDecorationModifier = when (style.controlStyle) {
        PopupControlStyle.GLASS -> Modifier
            .clip(fieldShape)
            .background(fieldBrush)
            .then(if (style.finish != null) Modifier.border(1.dp, Brush.linearGradient(style.rimColors), fieldShape)
                  else Modifier.border(1.dp, style.quietLineColor, fieldShape))

        PopupControlStyle.PLAIN -> Modifier
            .clip(fieldShape)
            .background(fieldBrush)

        PopupControlStyle.RELIEF -> Modifier
            .clip(fieldShape)
            .background(fieldBrush)
            .drawWithContent {
                drawContent()
                val r = style.fieldRadiusDp.dp.toPx()
                // Soft inner top-left highlight & bottom-right bevel for neumorphic relief
                drawRoundRect(
                    color = Color.White.copy(alpha = if (style.isDarkBacking) 0.16f else 0.72f),
                    topLeft = Offset(1f, 1f),
                    size = Size(size.width - 2f, size.height - 2f),
                    cornerRadius = CornerRadius(r, r),
                    style = Stroke(width = 1.2.dp.toPx()),
                )
            }
            .border(1.dp, style.quietLineColor, fieldShape)

        PopupControlStyle.NEON -> Modifier
            .clip(fieldShape)
            .background(fieldBrush)
            .border(
                width = 1.25.dp,
                brush = Brush.horizontalGradient(
                    listOf(style.accentColor.copy(alpha = 0.92f), style.fieldEnd.copy(alpha = 0.75f), style.accentColor)
                ),
                shape = fieldShape,
            )

        PopupControlStyle.JELLY -> Modifier
            .drawBehind {
                // Arcade bottom step shadow (#390758) + soft magenta glow matching controls.css
                val r = style.fieldRadiusDp.dp.toPx()
                drawRoundRect(
                    color = Color(0xFF390758),
                    topLeft = Offset(0f, 3.dp.toPx()),
                    size = size,
                    cornerRadius = CornerRadius(r, r),
                )
            }
            .clip(fieldShape)
            .background(
                Brush.horizontalGradient(
                    0.00f to Color(0xFFFF911C),
                    0.09f to style.fieldStart,
                    0.46f to Color(0xFFA12252),
                    0.83f to style.fieldEnd,
                    1.00f to Color(0xFFAD4EFF),
                )
            )
            .drawBehind {
                val r = style.fieldRadiusDp.dp.toPx()
                // Upper glossy translucent white dome (controls.css .jelly .reply:after)
                val domeInsetX = 6.dp.toPx()
                val domeInsetY = 3.dp.toPx()
                drawRoundRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color.White.copy(alpha = 0.72f),
                        0.82f to Color.White.copy(alpha = 0.0f),
                    ),
                    topLeft = Offset(domeInsetX, domeInsetY),
                    size = Size((size.width - domeInsetX * 2).coerceAtLeast(1f), size.height * 0.30f),
                    cornerRadius = CornerRadius(r, r),
                )
                // Soft lower plum shade + subtle lower pink bounce
                drawRoundRect(
                    brush = Brush.verticalGradient(
                        0.61f to Color.Transparent,
                        0.84f to Color(0x68471145),
                        1.0f to Color(0x4AF5AFE8),
                    ),
                    cornerRadius = CornerRadius(r, r),
                )
                // Crisp inner bright line (#FFFAFFDE)
                val inset = 1.8.dp.toPx()
                drawRoundRect(
                    color = Color(0xDEFFFAFF),
                    topLeft = Offset(inset, inset),
                    size = Size(size.width - inset * 2, size.height - inset * 2),
                    cornerRadius = CornerRadius((r - inset).coerceAtLeast(2f), (r - inset).coerceAtLeast(2f)),
                    style = Stroke(width = 0.9.dp.toPx()),
                )
            }
            .border(
                width = 1.4.dp,
                brush = Brush.horizontalGradient(
                    listOf(Color(0xFFFFA84D), Color(0xFFFF68C0), Color(0xFFC178FF))
                ),
                shape = fieldShape,
            )

        PopupControlStyle.TAPE -> Modifier
            .clip(fieldShape)
            .background(fieldBrush)
            .drawBehind {
                // Inner dashed tape stitch line matching controls.css .tape .reply:before
                val inset = 3.dp.toPx()
                val r = (style.fieldRadiusDp.dp.toPx() - inset).coerceAtLeast(2f)
                drawRoundRect(
                    color = style.accentColor.copy(alpha = 0.49f),
                    topLeft = Offset(inset, inset),
                    size = Size(size.width - inset * 2, size.height - inset * 2),
                    cornerRadius = CornerRadius(r, r),
                    style = Stroke(
                        width = 1.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 5f), 0f),
                    ),
                )
            }
            .border(1.dp, style.quietLineColor, fieldShape)

        PopupControlStyle.SKETCH -> Modifier
            .clip(fieldShape)
            .background(fieldBrush)
            .drawBehind {
                val r = style.fieldRadiusDp.dp.toPx()
                drawRoundRect(
                    color = style.fieldInk.copy(alpha = 0.42f),
                    topLeft = Offset(1.5.dp.toPx(), 1.dp.toPx()),
                    size = Size(size.width - 3.dp.toPx(), size.height - 2.dp.toPx()),
                    cornerRadius = CornerRadius(r, r),
                    style = Stroke(width = 0.85.dp.toPx()),
                )
            }
            .border(1.1.dp, style.fieldInk.copy(alpha = 0.68f), fieldShape)

        PopupControlStyle.WASH -> Modifier
            .clip(fieldShape)
            .background(fieldBrush)
            .border(
                width = 1.dp,
                brush = Brush.horizontalGradient(
                    listOf(style.accentColor.copy(alpha = 0.28f), style.fieldInk.copy(alpha = 0.16f))
                ),
                shape = fieldShape,
            )

        PopupControlStyle.RETRO -> Modifier
            .clip(fieldShape)
            .background(fieldBrush)
            .drawBehind {
                // Classic inset 3D bevel (dark top/left, bright bottom/right)
                val sw = 1.5.dp.toPx()
                drawLine(Color.Black.copy(alpha = 0.45f), Offset(0f, sw / 2), Offset(size.width, sw / 2), sw)
                drawLine(Color.Black.copy(alpha = 0.45f), Offset(sw / 2, 0f), Offset(sw / 2, size.height), sw)
                drawLine(Color.White.copy(alpha = 0.55f), Offset(0f, size.height - sw / 2), Offset(size.width, size.height - sw / 2), sw)
                drawLine(Color.White.copy(alpha = 0.55f), Offset(size.width - sw / 2, 0f), Offset(size.width - sw / 2, size.height), sw)
            }

        PopupControlStyle.PIXEL -> Modifier
            .drawBehind {
                // Hard stepped pixel drop shadow (+2dp, +2dp)
                val off = 2.dp.toPx()
                drawRect(
                    color = Color.Black.copy(alpha = 0.55f),
                    topLeft = Offset(off, off),
                    size = size,
                )
            }
            .clip(RectangleShape)
            .background(fieldBrush)
            .border(2.dp, style.fieldInk.copy(alpha = 0.78f), RectangleShape)

        PopupControlStyle.ENAMEL -> Modifier
            .clip(fieldShape)
            .background(fieldBrush)
            .border(
                width = 1.25.dp,
                brush = Brush.linearGradient(
                    listOf(style.accentColor.copy(alpha = 0.85f), Color.White.copy(alpha = 0.60f), style.accentColor.copy(alpha = 0.70f))
                ),
                shape = fieldShape,
            )
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .then(fieldDecorationModifier)
            .padding(start = 13.dp, end = 5.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 34.dp, max = 96.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (text.isEmpty()) {
                Text(
                    text = floatingReplyPlaceholder(generating, queueSendWhileGenerating),
                    fontSize = 15.sp,
                    lineHeight = 22.sp,
                    color = style.fieldPlaceholder,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.fillMaxWidth(),
                textStyle = TextStyle(
                    color = style.fieldInk,
                    fontSize = 15.sp,
                    lineHeight = 22.sp,
                ),
                cursorBrush = SolidColor(style.accentColor),
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { send() }),
            )
        }

        // Stop & Send/Queue dual buttons (matches Orbis-preview.html .reply button)
        if (generating) {
            ControlActionButton(
                style = style,
                bg = style.stopBg,
                fg = style.stopInk,
                isPrimary = false,
                icon = HugeIcons.Stop,
                iconSize = 15.dp,
                contentDescription = "停止回复",
                enabled = true,
                onClick = onStop,
            )
        }
        val sendEnabled = text.isNotBlank()
        ControlActionButton(
            style = style,
            bg = if (sendEnabled) style.accentColor else style.accentColor.copy(alpha = 0.72f),
            fg = style.onAccentColor,
            isPrimary = true,
            icon = HugeIcons.ArrowUp02,
            iconSize = 18.dp,
            contentDescription = floatingReplySendDescription(generating, queueSendWhileGenerating),
            enabled = sendEnabled,
            onClick = ::send,
        )
    }
}

internal fun floatingReplyPlaceholder(generating: Boolean, queueSendWhileGenerating: Boolean): String =
    when {
        !generating -> "回一句…"
        queueSendWhileGenerating -> "排队发送一句…"
        else -> "插话发送（将打断当前回复）…"
    }

internal fun floatingReplySendDescription(generating: Boolean, queueSendWhileGenerating: Boolean): String =
    when {
        !generating -> "发送"
        queueSendWhileGenerating -> "排队发送"
        else -> "插话发送"
    }

@Composable
private fun ControlActionButton(
    style: ResolvedFloatingCardStyle,
    bg: Color,
    fg: Color,
    isPrimary: Boolean,
    icon: ImageVector,
    iconSize: Dp,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val btnShape = popupButtonShape(style)
    val surfaceMod = when (style.controlStyle) {
        PopupControlStyle.JELLY -> Modifier
            .clip(btnShape)
            .background(
                if (isPrimary) {
                    Brush.verticalGradient(listOf(Color(0xFFFFF4D2), bg, Color(0xFFFF8A37)))
                } else {
                    Brush.verticalGradient(listOf(Color(0xFFA665EC), Color(0xFF52127D)))
                }
            )
            .drawBehind {
                drawRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color.White.copy(alpha = if (isPrimary) 0.55f else 0.35f),
                        0.45f to Color.Transparent,
                        1.0f to if (isPrimary) Color(0x44FF9B76) else Color(0x44D7A7FF),
                    )
                )
            }
            .border(1.dp, Color.White.copy(alpha = 0.65f), btnShape)

        PopupControlStyle.RETRO -> Modifier
            .clip(btnShape)
            .background(if (isPrimary) Color(0xFFA1EBDA) else style.fieldEnd)
            .drawBehind {
                // Raised 3D square bevel matching controls.css .retro
                val sw = 1.8.dp.toPx()
                drawLine(Color.White.copy(alpha = 0.92f), Offset(0f, sw / 2), Offset(size.width, sw / 2), sw)
                drawLine(Color.White.copy(alpha = 0.92f), Offset(sw / 2, 0f), Offset(sw / 2, size.height), sw)
                drawLine(Color.Black.copy(alpha = 0.32f), Offset(0f, size.height - sw / 2), Offset(size.width, size.height - sw / 2), sw)
                drawLine(Color.Black.copy(alpha = 0.32f), Offset(size.width - sw / 2, 0f), Offset(size.width - sw / 2, size.height), sw)
            }
            .border(1.dp, style.titleColor, btnShape)

        PopupControlStyle.PIXEL -> Modifier
            .clip(RectangleShape)
            .background(bg)
            .border(1.5.dp, style.fieldInk.copy(alpha = 0.85f), RectangleShape)

        PopupControlStyle.NEON -> Modifier
            .clip(btnShape)
            .background(bg)
            .border(1.dp, style.accentColor.copy(alpha = 0.85f), btnShape)

        PopupControlStyle.ENAMEL -> Modifier
            .clip(btnShape)
            .background(bg)
            .border(1.dp, Color.White.copy(alpha = 0.50f), btnShape)

        else -> Modifier
            .clip(btnShape)
            .background(bg)
    }

    Box(
        modifier = Modifier
            .size(34.dp)
            .then(surfaceMod)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = fg,
            modifier = Modifier.size(iconSize),
        )
    }
}

/**
 * Shared live popup preview card used across Settings, Market import confirmation, and Downloads library.
 * Renders the exact material gradient, @3x nine-patch frame, reading veil, typography, and 11-style reply bar.
 */
@Composable
internal fun OrbisPopupSkinPreviewCard(
    style: ResolvedFloatingCardStyle,
    brightBackdrop: Boolean = false,
    assistantLabel: String = "阿序",
    sampleBody: String = "你先别下桥，往左边看。雪地里那颗歪歪扭扭的心，是我踩的。",
    modifier: Modifier = Modifier,
) {
    val frameBitmap = rememberPopupFrameBitmap(style.frameFile)
    val hasFrame = style.frameFile != null && style.capDp > 0
    val cardShape = popupPanelShape(style)
    val hPad = if (hasFrame) 20.dp else 16.dp
    val topPad = if (hasFrame) 20.dp else 14.dp
    val bottomPad = if (hasFrame) popupFrameBottomPadDp(style.controlStyle) else 14.dp

    val backdropBrush = if (brightBackdrop) {
        Brush.linearGradient(
            listOf(Color(0xFFF9C190), Color(0xFFFFFFFF), Color(0xFF9EDBD6), Color(0xFFF8FAFC))
        )
    } else {
        Brush.linearGradient(
            listOf(Color(0xFF0A171F), Color(0xFF0D2C34), Color(0xFF1C9F9E), Color(0xFF072027))
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(backdropBrush)
            .padding(12.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .background(
                    Brush.linearGradient(
                        listOf(
                            style.containerBg.copy(alpha = style.materialAlpha),
                            style.containerGradientEnd.copy(alpha = style.materialAlpha),
                        )
                    )
                )
                .drawBehind {
                    if (frameBitmap != null && style.capDp > 0) {
                        drawPopupNinePatchFrame(frameBitmap, style.capDp)
                    }
                    if (style.finish == null && style.readingVeilAlpha > 0.002f) {
                        val veil = style.readingVeilColor.copy(alpha = style.readingVeilAlpha)
                        drawRect(
                            Brush.verticalGradient(
                                0.0f to Color.Transparent,
                                0.08f to veil,
                                0.92f to veil,
                                1.0f to Color.Transparent,
                            )
                        )
                    }
                }
                .then(
                    if (!hasFrame) Modifier.border(style.rimWidthDp.dp, Brush.linearGradient(style.rimColors), cardShape) else Modifier
                ),
        ) {
            GlassFinish(style)
            Column(
                modifier = Modifier.fillMaxWidth()
                    .padding(start = hPad, end = hPad, top = topPad, bottom = bottomPad),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Box(
                        modifier = Modifier
                            .width(28.dp)
                            .height(3.dp)
                            .clip(CircleShape)
                            .background(style.handleColor),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().readingGlass(style, header = true),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(style.washBg)
                            .border(1.5.dp, style.sparkColor, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("✦", fontSize = 12.sp, color = style.titleColor)
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = style.skinName ?: "$assistantLabel · ${style.preset.label}",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = style.titleColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "回复中 · 不透明度 ${(style.effectiveOpacity * 100).roundToInt()}%",
                            fontSize = 11.sp,
                            color = style.subtitleColor,
                            maxLines = 1,
                        )
                    }
                }
                Text(
                    text = sampleBody,
                    modifier = Modifier.readingGlass(style),
                    fontSize = 14.sp,
                    lineHeight = 21.sp,
                    color = style.titleColor,
                )
                val previewFieldShape = popupControlShape(style, style.fieldRadiusDp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(38.dp)
                        .clip(previewFieldShape)
                        .background(Brush.horizontalGradient(listOf(style.fieldStart, style.fieldEnd)))
                        .then(if (style.finish != null) Modifier.border(1.dp, Brush.linearGradient(style.rimColors), previewFieldShape)
                            else Modifier.border(0.8.dp, style.quietLineColor, previewFieldShape))
                        .padding(start = 12.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "回一句…",
                        fontSize = 13.sp,
                        color = style.fieldPlaceholder,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(popupButtonShape(style))
                                .background(style.stopBg),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(HugeIcons.Stop, contentDescription = null, tint = style.stopInk, modifier = Modifier.size(12.dp))
                        }
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(popupButtonShape(style))
                                .background(style.accentColor),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(HugeIcons.ArrowUp02, contentDescription = null, tint = style.onAccentColor, modifier = Modifier.size(14.dp))
                        }
                    }
                }
            }
        }
    }
}

internal fun OrbisFloatingChatUiState.statusText(): String {
    if (!generating) {
        return when {
            error != null -> error.title ?: error.error.message ?: "生成失败"
            pendingTools.any { it.toolName == ORBIS_ASK_USER_TOOL_NAME } -> "等待你回答问题"
            pendingTools.isNotEmpty() -> "等待确认工具调用"
            queuePaused && queuedCount > 0 -> "队列暂停"
            hasReply -> "回复完成"
            else -> "空闲"
        }
    }
    processingStatus?.takeIf { it.isNotBlank() }?.let { return it }
    if (queuedCount > 0 && phase is OrbisFloatingGenerationPhase.Writing) return "已排队"
    return when (val currentPhase = phase) {
        is OrbisFloatingGenerationPhase.RunningTool -> "工具执行 · ${orbisFloatingToolDisplayName(currentPhase.toolName)}"
        OrbisFloatingGenerationPhase.Thinking -> "思考中"
        OrbisFloatingGenerationPhase.Writing -> "回复中"
        OrbisFloatingGenerationPhase.Waiting -> "等待中"
    }
}

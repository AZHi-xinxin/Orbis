package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Chatting01
import me.rerere.hugeicons.stroke.HelpCircle
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.isOrbisStickerCaption
import me.rerere.rikkahub.data.orbis.isOrbisMiniGameBanterContext
import me.rerere.rikkahub.data.orbis.isOrbisMiniGameChatTurnMessagePart
import me.rerere.rikkahub.ui.components.message.LocalAvatarFrames
import me.rerere.rikkahub.ui.components.message.OrbisAvatarWithFrame
import me.rerere.rikkahub.ui.components.message.orphanThoughtTagSafePresentation
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import java.util.Locale

internal enum class OrbisGameTabletopMat(val id: String, val label: String) {
    FOLLOW_THEME("follow_theme", "随主题"),
    WARM_WOOD("warm_wood", "暖木茶桌"),
    CREAM_GARDEN("cream_garden", "奶油花笺"),
    STAR_NIGHT("star_night", "星空暗桌");

    fun next(): OrbisGameTabletopMat {
        val list = entries
        return list[(ordinal + 1) % list.size]
    }
}

internal data class OrbisTabletopPalette(
    val mat: OrbisGameTabletopMat,
    val isDark: Boolean,
    val bgTop: Color,
    val bgMid: Color,
    val bgBottom: Color,
    val sunGlow: Color,
    val grain: Color,
    val boardFrame: Color,
    val boardBorder: Color,
    val aiBubbleBg: Color,
    val aiBubbleText: Color,
    val aiPlateBg: Color,
    val aiPlateText: Color,
    val humanBubbleBg: Color,
    val humanBubbleText: Color,
    val humanPlateBg: Color,
    val humanPlateText: Color,
    val chromeBg: Color,
    val chromeInk: Color,
    val chromeMuted: Color,
    val accent: Color,
    val onAccent: Color,
    val inputBg: Color,
) {
    fun toThemeJson(): String = buildJsonObject {
        put("ok", true)
        put("preset", mat.id)
        put("label", mat.label)
        put("is_dark", isDark)
        put("transparent_ready", true)
        put("bg", bgMid.toHexRgb())
        put("surface", boardFrame.toHexRgb())
        put("card", aiBubbleBg.toHexRgb())
        put("accent", accent.toHexRgb())
        put("accent_soft", aiPlateBg.toHexRgb())
        put("ink", aiBubbleText.toHexRgb())
        put("muted", chromeMuted.toHexRgb())
        put("border", boardBorder.toHexRgb())
        put("bubble_ai", aiBubbleBg.toHexRgb())
        put("bubble_me", humanBubbleBg.toHexRgb())
    }.toString()

    fun toInjectionScript(): String {
        val json = toThemeJson()
        val encoded = Json.encodeToString(json)
        return "(function(){try{" +
            "var t=JSON.parse($encoded);" +
            "var r=document.documentElement;" +
            "r.dataset.orbisTableTheme=t.preset;" +
            "r.dataset.orbisDark=String(t.is_dark);" +
            "r.style.setProperty('--orbis-table-bg',t.bg);" +
            "r.style.setProperty('--orbis-surface',t.surface);" +
            "r.style.setProperty('--orbis-card',t.card);" +
            "r.style.setProperty('--orbis-accent',t.accent);" +
            "r.style.setProperty('--orbis-accent-soft',t.accent_soft);" +
            "r.style.setProperty('--orbis-ink',t.ink);" +
            "r.style.setProperty('--orbis-muted',t.muted);" +
            "r.style.setProperty('--orbis-border',t.border);" +
            "r.style.setProperty('--orbis-bubble-ai',t.bubble_ai);" +
            "r.style.setProperty('--orbis-bubble-me',t.bubble_me);" +
            "window.dispatchEvent(new CustomEvent('orbis:theme-change',{detail:t}));" +
            "}catch(e){}})();"
    }
}

private fun Color.toHexRgb(): String = "#%06X".format(Locale.ROOT, toArgb() and 0xFFFFFF)

@Composable
internal fun rememberTabletopPalette(mat: OrbisGameTabletopMat): OrbisTabletopPalette {
    val colors = OrbisTheme.colors
    val darkTheme = colors.page.luminance() < 0.35f
    return remember(mat, colors, darkTheme) {
        when (mat) {
            OrbisGameTabletopMat.WARM_WOOD -> OrbisTabletopPalette(
                mat = mat,
                isDark = false,
                bgTop = Color(0xFFF6E7D1),
                bgMid = Color(0xFFEAD2B5),
                bgBottom = Color(0xFFDFC09C),
                sunGlow = Color(0xFFFFF8EC).copy(alpha = 0.65f),
                grain = Color(0xFF9C6F44).copy(alpha = 0.08f),
                boardFrame = Color(0xFFFFFAF2).copy(alpha = 0.88f),
                boardBorder = Color(0xFFD5B38D),
                aiBubbleBg = Color(0xFFFFFDFA).copy(alpha = 0.96f),
                aiBubbleText = Color(0xFF3E2D20),
                aiPlateBg = Color(0xFF8E95B8),
                aiPlateText = Color(0xFFFFFFFF),
                humanBubbleBg = Color(0xFFFFF9F2).copy(alpha = 0.96f),
                humanBubbleText = Color(0xFF3E2D20),
                humanPlateBg = Color(0xFFC27A76),
                humanPlateText = Color(0xFFFFFFFF),
                chromeBg = Color(0xFFFFFBF4).copy(alpha = 0.86f),
                chromeInk = Color(0xFF3D2C1E),
                chromeMuted = Color(0xFF7B634E),
                accent = Color(0xFF9B6442),
                onAccent = Color(0xFFFFFFFF),
                inputBg = Color(0xFFFFFCF7).copy(alpha = 0.94f),
            )
            OrbisGameTabletopMat.CREAM_GARDEN -> OrbisTabletopPalette(
                mat = mat,
                isDark = false,
                bgTop = Color(0xFFFAF6EC),
                bgMid = Color(0xFFF2EADA),
                bgBottom = Color(0xFFE8DEC8),
                sunGlow = Color(0xFFFFFFFF).copy(alpha = 0.72f),
                grain = Color(0xFF76836B).copy(alpha = 0.06f),
                boardFrame = Color(0xFFFFFDF8).copy(alpha = 0.92f),
                boardBorder = Color(0xFFD4C9B4),
                aiBubbleBg = Color(0xFFFFFFFF).copy(alpha = 0.96f),
                aiBubbleText = Color(0xFF2E382A),
                aiPlateBg = Color(0xFF56735D),
                aiPlateText = Color(0xFFFFFFFF),
                humanBubbleBg = Color(0xFFFFFAF1).copy(alpha = 0.96f),
                humanBubbleText = Color(0xFF3B3025),
                humanPlateBg = Color(0xFFB78469),
                humanPlateText = Color(0xFFFFFFFF),
                chromeBg = Color(0xFFFFFDF8).copy(alpha = 0.88f),
                chromeInk = Color(0xFF2D3628),
                chromeMuted = Color(0xFF6B7364),
                accent = Color(0xFF4F6F58),
                onAccent = Color(0xFFFFFFFF),
                inputBg = Color(0xFFFFFEFB).copy(alpha = 0.95f),
            )
            OrbisGameTabletopMat.STAR_NIGHT -> OrbisTabletopPalette(
                mat = mat,
                isDark = true,
                bgTop = Color(0xFF1A1B2E),
                bgMid = Color(0xFF23243B),
                bgBottom = Color(0xFF171829),
                sunGlow = Color(0xFF9D8CF0).copy(alpha = 0.18f),
                grain = Color(0xFFD8D0F8).copy(alpha = 0.05f),
                boardFrame = Color(0xFF292B45).copy(alpha = 0.90f),
                boardBorder = Color(0xFF4A4B70),
                aiBubbleBg = Color(0xFF2E3150).copy(alpha = 0.96f),
                aiBubbleText = Color(0xFFF3EFFB),
                aiPlateBg = Color(0xFF7A73B9),
                aiPlateText = Color(0xFFFFFFFF),
                humanBubbleBg = Color(0xFF39324F).copy(alpha = 0.96f),
                humanBubbleText = Color(0xFFF7EEF6),
                humanPlateBg = Color(0xFFB5748A),
                humanPlateText = Color(0xFFFFFFFF),
                chromeBg = Color(0xFF2B2D47).copy(alpha = 0.90f),
                chromeInk = Color(0xFFF2EEFB),
                chromeMuted = Color(0xFFB5B0CC),
                accent = Color(0xFF9E8CF2),
                onAccent = Color(0xFF151326),
                inputBg = Color(0xFF2D2F4C).copy(alpha = 0.95f),
            )
            OrbisGameTabletopMat.FOLLOW_THEME -> {
                if (darkTheme) {
                    OrbisTabletopPalette(
                        mat = mat,
                        isDark = true,
                        bgTop = colors.page,
                        bgMid = colors.panel,
                        bgBottom = colors.page,
                        sunGlow = colors.accent.copy(alpha = 0.16f),
                        grain = colors.border.copy(alpha = 0.12f),
                        boardFrame = colors.tintedPanel.copy(alpha = 0.92f),
                        boardBorder = colors.border,
                        aiBubbleBg = colors.panel.copy(alpha = 0.96f),
                        aiBubbleText = colors.ink,
                        aiPlateBg = colors.accent,
                        aiPlateText = colors.onAccent,
                        humanBubbleBg = colors.tintedPanel.copy(alpha = 0.96f),
                        humanBubbleText = colors.ink,
                        humanPlateBg = colors.indigo,
                        humanPlateText = colors.onIndigo,
                        chromeBg = colors.panel.copy(alpha = 0.90f),
                        chromeInk = colors.ink,
                        chromeMuted = colors.mutedInk,
                        accent = colors.accent,
                        onAccent = colors.onAccent,
                        inputBg = colors.panel.copy(alpha = 0.95f),
                    )
                } else {
                    OrbisTabletopPalette(
                        mat = mat,
                        isDark = false,
                        bgTop = colors.page,
                        bgMid = colors.tintedPanel,
                        bgBottom = colors.sand.copy(alpha = 0.65f),
                        sunGlow = Color.White.copy(alpha = 0.65f),
                        grain = colors.accent.copy(alpha = 0.05f),
                        boardFrame = colors.panel.copy(alpha = 0.92f),
                        boardBorder = colors.border,
                        aiBubbleBg = colors.panel.copy(alpha = 0.97f),
                        aiBubbleText = colors.ink,
                        aiPlateBg = colors.accent,
                        aiPlateText = colors.onAccent,
                        humanBubbleBg = colors.panel.copy(alpha = 0.97f),
                        humanBubbleText = colors.ink,
                        humanPlateBg = colors.indigo,
                        humanPlateText = colors.onIndigo,
                        chromeBg = colors.panel.copy(alpha = 0.90f),
                        chromeInk = colors.ink,
                        chromeMuted = colors.mutedInk,
                        accent = colors.accent,
                        onAccent = colors.onAccent,
                        inputBg = colors.panel.copy(alpha = 0.96f),
                    )
                }
            }
        }
    }
}

@Composable
internal fun OrbisTabletopBackdrop(
    palette: OrbisTabletopPalette,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier.background(
            Brush.verticalGradient(listOf(palette.bgTop, palette.bgMid, palette.bgBottom))
        )
    ) {
        Canvas(Modifier.fillMaxSize()) {
            // Soft warm ambient spotlight like a cozy sunlit café table
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(palette.sunGlow, Color.Transparent),
                    center = Offset(size.width * 0.72f, size.height * 0.14f),
                    radius = size.maxDimension * 0.58f,
                ),
                center = Offset(size.width * 0.72f, size.height * 0.14f),
                radius = size.maxDimension * 0.58f,
            )
            // Subtle horizontal wood / linen grain texture lines
            val step = 36f
            var y = 18f
            while (y < size.height) {
                drawLine(
                    color = palette.grain,
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = 1.5f,
                )
                y += step
            }
        }
        content()
    }
}

internal data class OrbisGameChatTurn(
    val isHuman: Boolean,
    val text: String,
)

internal data class OrbisFaceToFaceDialogue(
    val aiLine: String?,
    val aiThinking: Boolean,
    val aiThinkingLabel: String,
    val humanLine: String?,
    val recentTurns: List<OrbisGameChatTurn>,
)

/**
 * Pure extractor turning live conversation messages + latest in-game move comments into
 * clean top-opponent and bottom-human face-to-face dialogue bubbles.
 */
internal fun extractFaceToFaceDialogue(
    messages: List<UIMessage>,
    latestAiGameComment: String? = null,
    latestAiGameCommentAtMs: Long = 0L,
    latestHumanQuickSend: String? = null,
    coPlayBusy: Boolean = false,
    chatGenerating: Boolean = false,
): OrbisFaceToFaceDialogue {
    val turns = mutableListOf<OrbisGameChatTurn>()
    var lastAssistantMsgAt = 0L
    var lastAssistantText: String? = null
    var lastHumanText: String? = null

    for (msg in messages.takeLast(32)) {
        val visibleText = extractVisibleBubbleTextForGameStage(msg) ?: continue
        when (msg.role) {
            MessageRole.ASSISTANT -> {
                turns += OrbisGameChatTurn(isHuman = false, text = visibleText)
                lastAssistantText = visibleText
                lastAssistantMsgAt = runCatching {
                    msg.createdAt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()
                }.getOrDefault(0L)
            }
            MessageRole.USER -> {
                turns += OrbisGameChatTurn(isHuman = true, text = visibleText)
                lastHumanText = visibleText
            }
            else -> Unit
        }
    }

    val cleanComment = latestAiGameComment?.trim()?.takeIf { it.isNotEmpty() }
    val preferComment = cleanComment != null &&
        (!chatGenerating) &&
        (lastAssistantText == null || latestAiGameCommentAtMs >= lastAssistantMsgAt)

    val aiLine = when {
        chatGenerating && !lastAssistantText.isNullOrBlank() && messages.lastOrNull()?.role == MessageRole.ASSISTANT ->
            lastAssistantText
        preferComment -> cleanComment
        !lastAssistantText.isNullOrBlank() -> lastAssistantText
        else -> cleanComment
    }

    val aiStreamingNow = chatGenerating &&
        messages.lastOrNull()?.role == MessageRole.ASSISTANT &&
        extractVisibleBubbleTextForGameStage(messages.last()) != null

    val aiThinking = (coPlayBusy || chatGenerating) && !aiStreamingNow
    val aiThinkingLabel = when {
        coPlayBusy -> "正在看盘思考中…"
        chatGenerating -> "正在回复你…"
        else -> ""
    }

    val humanLine = latestHumanQuickSend?.trim()?.takeIf { it.isNotEmpty() } ?: lastHumanText

    return OrbisFaceToFaceDialogue(
        aiLine = aiLine,
        aiThinking = aiThinking,
        aiThinkingLabel = aiThinkingLabel,
        humanLine = humanLine,
        recentTurns = turns.takeLast(14),
    )
}

private fun extractVisibleBubbleTextForGameStage(msg: UIMessage): String? {
    if (msg.role != MessageRole.USER && msg.role != MessageRole.ASSISTANT) return null
    val safeParts = msg.orphanThoughtTagSafePresentation().parts
    val joined = safeParts.mapNotNull { part ->
        if (part !is UIMessagePart.Text) return@mapNotNull null
        if (msg.role == MessageRole.USER && (
                part.isOrbisMiniGameChatTurnMessagePart() ||
                    part.isOrbisMiniGameBanterContext() ||
                    part.isOrbisStickerCaption()
                )
        ) {
            return@mapNotNull null
        }
        val cleaned = part.text.trim()
        if (cleaned.isEmpty()) return@mapNotNull null
        if (cleaned.startsWith("[ORBIS_EVENT_V1]") || cleaned.startsWith("[Orbis 宿主提示]")) return@mapNotNull null
        cleaned
    }.joinToString("\n").trim()
    return joined.takeIf { it.isNotEmpty() }
}

@Composable
internal fun OrbisTopOpponentSeat(
    assistantName: String,
    assistantAvatar: Avatar,
    dialogue: OrbisFaceToFaceDialogue,
    palette: OrbisTabletopPalette,
    compact: Boolean = false,
    onBubbleClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val avatarFrames = LocalAvatarFrames.current
    val avatarSize = if (compact) 36.dp else 44.dp

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = if (compact) 3.dp else 6.dp)
            .testTag("orbis-game-top-seat"),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.widthIn(min = 52.dp, max = 66.dp),
        ) {
            OrbisAvatarWithFrame(
                avatarSize = avatarSize,
                frame = avatarFrames.assistant,
                assets = avatarFrames.assets,
            ) { clipMod ->
                UIAvatar(
                    name = assistantName,
                    value = assistantAvatar,
                    modifier = clipMod,
                )
            }
            Spacer(Modifier.height(2.dp))
            Surface(
                color = palette.aiPlateBg,
                contentColor = palette.aiPlateText,
                shape = RoundedCornerShape(999.dp),
                shadowElevation = 2.dp,
            ) {
                Text(
                    text = assistantName,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
        }

        val showBubble = dialogue.aiThinking || !dialogue.aiLine.isNullOrBlank()
        if (showBubble) {
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .clickable(role = Role.Button, onClick = onBubbleClick)
                    .testTag("orbis-game-ai-bubble"),
                color = palette.aiBubbleBg,
                contentColor = palette.aiBubbleText,
                shape = RoundedCornerShape(topStart = 6.dp, topEnd = 18.dp, bottomEnd = 18.dp, bottomStart = 18.dp),
                border = BorderStroke(1.dp, palette.boardBorder.copy(alpha = 0.7f)),
                shadowElevation = 3.dp,
            ) {
                if (dialogue.aiThinking) {
                    val pulse = rememberInfiniteTransition(label = "ai-thinking-pulse")
                    val dotAlpha by pulse.animateFloat(
                        initialValue = 0.35f,
                        targetValue = 1f,
                        animationSpec = infiniteRepeatable(tween(750, easing = LinearEasing), RepeatMode.Reverse),
                        label = "dot-alpha",
                    )
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .alpha(dotAlpha)
                                .clip(CircleShape)
                                .background(palette.accent)
                        )
                        Text(
                            text = dialogue.aiThinkingLabel,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = palette.aiBubbleText,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                } else {
                    Text(
                        text = dialogue.aiLine.orEmpty(),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = palette.aiBubbleText,
                        maxLines = if (compact) 2 else 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
        } else {
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .clickable(role = Role.Button, onClick = onBubbleClick),
                color = palette.aiBubbleBg.copy(alpha = 0.72f),
                contentColor = palette.chromeMuted,
                shape = RoundedCornerShape(topStart = 6.dp, topEnd = 18.dp, bottomEnd = 18.dp, bottomStart = 18.dp),
                border = BorderStroke(0.75.dp, palette.boardBorder.copy(alpha = 0.55f)),
            ) {
                Text(
                    text = "就在对面看着呢，边下边跟我说话吧。",
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = palette.chromeMuted,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
    }
}

@Composable
internal fun OrbisBottomHumanSeat(
    userName: String,
    userAvatar: Avatar,
    humanLine: String?,
    palette: OrbisTabletopPalette,
    compact: Boolean = false,
    onBubbleClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val avatarFrames = LocalAvatarFrames.current
    val avatarSize = if (compact) 34.dp else 40.dp
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = if (compact) 2.dp else 4.dp)
            .testTag("orbis-game-bottom-seat"),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterEnd,
        ) {
            if (!humanLine.isNullOrBlank()) {
                Surface(
                    modifier = Modifier
                        .clickable(role = Role.Button, onClick = onBubbleClick)
                        .testTag("orbis-game-human-bubble"),
                    color = palette.humanBubbleBg,
                    contentColor = palette.humanBubbleText,
                    shape = RoundedCornerShape(topStart = 18.dp, topEnd = 6.dp, bottomEnd = 18.dp, bottomStart = 18.dp),
                    border = BorderStroke(1.dp, palette.boardBorder.copy(alpha = 0.7f)),
                    shadowElevation = 2.dp,
                ) {
                    Text(
                        text = humanLine,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = palette.humanBubbleText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    )
                }
            }
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.widthIn(min = 48.dp, max = 64.dp),
        ) {
            OrbisAvatarWithFrame(
                avatarSize = avatarSize,
                frame = avatarFrames.user,
                assets = avatarFrames.assets,
            ) { clipMod ->
                UIAvatar(
                    name = userName,
                    value = userAvatar,
                    modifier = clipMod,
                )
            }
            Spacer(Modifier.height(2.dp))
            Surface(
                color = palette.humanPlateBg,
                contentColor = palette.humanPlateText,
                shape = RoundedCornerShape(999.dp),
                shadowElevation = 2.dp,
            ) {
                Text(
                    text = userName.ifBlank { "我" },
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
        }
    }
}

@Composable
internal fun OrbisGameQuickChatBar(
    assistantName: String,
    enabled: Boolean,
    sending: Boolean,
    palette: OrbisTabletopPalette,
    onSend: (String) -> Unit,
    onOpenHistory: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var draft by remember { mutableStateOf("") }
    fun submit() {
        val text = draft.trim()
        if (text.isEmpty() || !enabled || sending) return
        draft = ""
        onSend(text)
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag("orbis-game-quick-chat-bar"),
        color = palette.inputBg,
        contentColor = palette.chromeInk,
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(1.dp, palette.boardBorder.copy(alpha = 0.85f)),
        shadowElevation = 4.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconButton(
                onClick = onOpenHistory,
                modifier = Modifier.size(34.dp).testTag("orbis-game-chat-history-btn"),
            ) {
                Icon(
                    imageVector = HugeIcons.Chatting01,
                    contentDescription = "查看最近对话",
                    tint = palette.accent,
                    modifier = Modifier.size(18.dp),
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (draft.isEmpty()) {
                    Text(
                        text = if (enabled) "跟 $assistantName 边下边聊…" else "先和 $assistantName 聊一句就能在这里边下边聊",
                        color = palette.chromeMuted,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = draft,
                    onValueChange = { if (it.length <= 500) draft = it },
                    enabled = enabled && !sending,
                    singleLine = true,
                    textStyle = TextStyle(
                        color = palette.chromeInk,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                    ),
                    cursorBrush = SolidColor(palette.accent),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submit() }),
                    modifier = Modifier.fillMaxWidth().testTag("orbis-game-quick-chat-input"),
                )
            }
            Surface(
                shape = CircleShape,
                color = if (draft.isNotBlank() && enabled && !sending) palette.accent else palette.boardBorder.copy(alpha = 0.45f),
                contentColor = if (draft.isNotBlank() && enabled && !sending) palette.onAccent else palette.chromeMuted,
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .clickable(enabled = draft.isNotBlank() && enabled && !sending, role = Role.Button, onClick = ::submit)
                    .testTag("orbis-game-quick-chat-send"),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = HugeIcons.ArrowUp02,
                        contentDescription = "发送对弈聊天",
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun OrbisGameStageTopBar(
    title: String,
    palette: OrbisTabletopPalette,
    mat: OrbisGameTabletopMat,
    onCycleMat: () -> Unit,
    onBackToLibrary: () -> Unit,
    onToggleDetails: () -> Unit,
    onClose: () -> Unit,
    trailingPills: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Surface(
                shape = CircleShape,
                color = palette.chromeBg,
                contentColor = palette.chromeInk,
                border = BorderStroke(0.75.dp, palette.boardBorder.copy(alpha = 0.7f)),
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onBackToLibrary)
                    .semantics { contentDescription = "回游戏库" },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(HugeIcons.ArrowLeft01, contentDescription = null, modifier = Modifier.size(18.dp))
                }
            }
            Text(
                text = title,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.chromeInk,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = palette.chromeBg,
                contentColor = palette.chromeInk,
                border = BorderStroke(0.75.dp, palette.boardBorder.copy(alpha = 0.7f)),
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .clickable(role = Role.Button, onClick = onCycleMat)
                    .testTag("orbis-game-mat-toggle"),
            ) {
                Text(
                    text = "桌布·${mat.label}",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                )
            }
            Surface(
                shape = CircleShape,
                color = palette.chromeBg,
                contentColor = palette.accent,
                border = BorderStroke(0.75.dp, palette.boardBorder.copy(alpha = 0.7f)),
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onToggleDetails)
                    .testTag("orbis-game-info-toggle"),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(HugeIcons.HelpCircle, contentDescription = "游戏说明", modifier = Modifier.size(17.dp))
                }
            }
            Surface(
                shape = CircleShape,
                color = palette.chromeBg,
                contentColor = palette.chromeInk,
                border = BorderStroke(0.75.dp, palette.boardBorder.copy(alpha = 0.7f)),
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onClose)
                    .semantics { contentDescription = "关闭游戏机" },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(HugeIcons.Cancel01, contentDescription = null, modifier = Modifier.size(16.dp))
                }
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            trailingPills()
        }
    }
}

@Composable
internal fun OrbisStagePillButton(
    label: String,
    selected: Boolean = false,
    accentTone: Boolean = false,
    enabled: Boolean = true,
    palette: OrbisTabletopPalette,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = when {
        !enabled -> palette.chromeBg.copy(alpha = 0.45f)
        selected || accentTone -> palette.accent
        else -> palette.chromeBg
    }
    val fg = when {
        !enabled -> palette.chromeMuted
        selected || accentTone -> palette.onAccent
        else -> palette.chromeInk
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = bg,
        contentColor = fg,
        border = BorderStroke(0.75.dp, if (selected || accentTone) palette.accent else palette.boardBorder.copy(alpha = 0.75f)),
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

@Composable
internal fun OrbisGameRecentChatDialog(
    assistantName: String,
    userName: String,
    turns: List<OrbisGameChatTurn>,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "与 $assistantName 的对弈聊天",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            if (turns.isEmpty()) {
                Text("还没有对话记录，在底下输入框说一句就开始边下边聊吧。", style = MaterialTheme.typography.bodySmall)
            } else {
                // Anchor newest message at index 0 at the bottom edge via reverseLayout=true so
                // opening the dialog always lands directly on the latest turn even with tall bubbles.
                val reversedTurns = remember(turns) { turns.asReversed() }
                val listState = rememberLazyListState()
                LaunchedEffect(turns.size, turns.lastOrNull()?.text) {
                    if (reversedTurns.isNotEmpty() && listState.firstVisibleItemIndex <= 1) {
                        listState.scrollToItem(0)
                    }
                }
                LazyColumn(
                    state = listState,
                    reverseLayout = true,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(vertical = 2.dp),
                ) {
                    items(reversedTurns) { turn ->
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = if (turn.isHuman) Alignment.End else Alignment.Start,
                        ) {
                            Text(
                                text = if (turn.isHuman) userName.ifBlank { "我" } else assistantName,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 4.dp),
                            )
                            Surface(
                                color = if (turn.isHuman) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                                shape = RoundedCornerShape(14.dp),
                            ) {
                                Text(
                                    text = turn.text,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("继续对弈") }
        },
    )
}

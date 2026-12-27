package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.rikkahub.data.model.appearanceForStyle
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.context.LocalOrbisChatTextColor
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.orbisChatTextStyle
import me.rerere.rikkahub.ui.pages.orbis.LocalOrbisDeepSeekStyle
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme

/**
 * Resolves the ink color for the human's own thought card inside the user's bubble.
 * Intentionally follows the user bubble's foreground [bodyInk] rather than the AI reasoning
 * override (`appearance.reasoningTextColor`), preventing white-on-white headers when the user
 * sets a light AI reasoning color for a dark AI bubble/wallpaper while keeping a light user bubble.
 */
internal fun resolveHumanThoughtInk(
    bodyInk: Color,
    alpha: Float,
): Color {
    val safeAlpha = if (alpha.isFinite()) alpha.coerceIn(0.62f, 1f) else 0.78f
    return bodyInk.copy(alpha = (bodyInk.alpha * safeAlpha).coerceIn(0f, 1f))
}

/** Presentation state only. Collapsing never changes model-visible human content. */
@Composable
internal fun HumanThoughtCard(content: String, messageKey: String) {
    var expanded by remember(messageKey) { mutableStateOf(false) }
    val display = LocalSettings.current.displaySetting
    val appearance = display.appearanceForStyle(LocalOrbisDeepSeekStyle.current).normalized()
    val baseStyle = LocalTextStyle.current
    val family = baseStyle.fontFamily
    val bodySp = baseStyle.fontSize.takeIf { it.isSp && it.value.isFinite() && it.value > 0f }?.value
        ?: (14f * display.fontSizeRatio)
    val typography = remember(bodySp, display.reasoningFontSizeRatio) {
        computeReasoningTypography(bodySp, display.reasoningFontSizeRatio)
    }
    val baseInk = LocalOrbisChatTextColor.current ?: LocalContentColor.current
    val ink = resolveHumanThoughtInk(
        bodyInk = baseInk,
        alpha = appearance.reasoningTextAlpha,
    )
    val headerStyle = baseStyle.copy(
        fontFamily = family,
        fontSize = typography.headerSp.sp,
        lineHeight = (typography.headerSp * 1.35f).sp,
        fontWeight = FontWeight.Medium,
    )
    val bodyStyle = orbisChatTextStyle(
        baseStyle.copy(
            fontFamily = family,
            fontSize = typography.bodySp.sp,
            lineHeight = typography.bodyLineHeightSp.sp,
            color = ink,
        )
    )
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp)
                .clip(MaterialTheme.shapes.small)
                .clickable { expanded = !expanded }
                .testTag("human-thought-toggle")
                .semantics { stateDescription = if (expanded) "已展开" else "已折叠" },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(HugeIcons.Idea01, null, Modifier.size(16.dp), tint = ink)
            Text("思考链", style = headerStyle,
                color = ink, modifier = Modifier.weight(1f))
            Icon(if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                null, Modifier.size(16.dp), tint = ink)
        }
        if (expanded) CompositionLocalProvider(
            LocalContentColor provides ink,
            LocalOrbisChatTextColor provides ink,
        ) {
            SelectionContainer {
                MarkdownBlock(content = content.ifBlank { "（为空）" },
                    style = bodyStyle,
                    modifier = Modifier.fillMaxWidth().testTag("human-thought-content"))
            }
        }
    }
}

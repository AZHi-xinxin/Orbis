package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkahub.data.ai.hostToolFailure
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.OrbisAppearance
import me.rerere.rikkahub.data.model.OrbisProcessCardStyle
import me.rerere.rikkahub.data.model.appearanceForStyle
import me.rerere.rikkahub.data.model.resolveClearedToolOutcome
import me.rerere.rikkahub.data.model.successfulOrbisVoiceNotes
import me.rerere.rikkahub.data.orbis.theme.ThemeBubble
import me.rerere.rikkahub.data.orbis.theme.ThemeProcessCard
import me.rerere.rikkahub.data.orbis.theme.themeArgb
import me.rerere.rikkahub.data.sync.importer.deepSeekHistoryTool
import me.rerere.rikkahub.ui.components.ui.ChainOfThought
import me.rerere.rikkahub.ui.context.LocalOrbisChatTextColor
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.pages.orbis.LocalChatTheme
import me.rerere.rikkahub.ui.pages.orbis.LocalOrbisDeepSeekStyle
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import java.util.Locale
import kotlin.math.pow
import kotlin.time.Clock
import kotlin.time.DurationUnit

internal data class OrbisLeadingProcessSplit(
    val leadingSteps: List<ThinkingStep>,
    val bodyParts: List<UIMessagePart>,
)

private const val ORPHAN_THOUGHT_OPEN = "<thought>"
private const val ORPHAN_THOUGHT_CLOSE = "</thought>"

/**
 * Presentation-only sanitizer for already-persisted assistant turns where an upstream gateway
 * emitted `<thought>` inside `Reasoning` and left orphan closing `</thought>` (or
 * `</thought></thought>`) inside the immediately following `Text` part. Never mutates persisted
 * messages; keeps unrelated `Text` parts completely untouched.
 */
internal fun UIMessage.orphanThoughtTagSafePresentation(): UIMessage {
    var hasTaggedReasoning = false
    for (p in parts) {
        if (p is UIMessagePart.Reasoning && p.reasoning.trimStart().startsWith(ORPHAN_THOUGHT_OPEN)) {
            hasTaggedReasoning = true
            break
        }
    }
    if (!hasTaggedReasoning) return this
    var expectClosingTag = false
    var changed = false
    val cleaned = buildList(parts.size) {
        for (part in parts) {
            when (part) {
                is UIMessagePart.Reasoning -> {
                    val trimmed = part.reasoning.trimStart()
                    if (trimmed.startsWith(ORPHAN_THOUGHT_OPEN)) {
                        var stripped = trimmed
                        while (stripped.startsWith(ORPHAN_THOUGHT_OPEN)) {
                            stripped = stripped.removePrefix(ORPHAN_THOUGHT_OPEN).trimStart()
                        }
                        while (stripped.trimEnd().endsWith(ORPHAN_THOUGHT_CLOSE)) {
                            stripped = stripped.trimEnd().removeSuffix(ORPHAN_THOUGHT_CLOSE)
                        }
                        expectClosingTag = true
                        changed = true
                        add(part.copy(reasoning = stripped))
                    } else {
                        add(part)
                    }
                }
                is UIMessagePart.Text -> {
                    if (expectClosingTag) {
                        var rest = part.text
                        var strippedAny = false
                        while (true) {
                            val t = rest.trimStart()
                            if (t.startsWith(ORPHAN_THOUGHT_CLOSE)) {
                                rest = t.removePrefix(ORPHAN_THOUGHT_CLOSE)
                                strippedAny = true
                            } else {
                                break
                            }
                        }
                        if (strippedAny) {
                            changed = true
                            if (rest.isBlank()) {
                                // Drop orphan closing-tag-only part so it never renders an empty bubble
                                // or fractures a continuous thinking/tool strip.
                                continue
                            } else {
                                expectClosingTag = false
                                add(part.copy(text = rest))
                            }
                        } else {
                            if (part.text.isNotBlank()) expectClosingTag = false
                            add(part)
                        }
                    } else {
                        add(part)
                    }
                }
                else -> add(part)
            }
        }
    }
    return if (changed) copy(parts = cleaned) else this
}

internal data class OrbisCompactProcessSummary(
    val primaryText: String,
    val failedToolCount: Int = 0,
    val isRunning: Boolean = false,
) {
    val failureBadgeText: String?
        get() = if (failedToolCount > 0) "${failedToolCount}个失败" else null
}

private fun UIMessagePart.toLeadingThinkingStep(): ThinkingStep? = when (this) {
    is UIMessagePart.Reasoning -> ThinkingStep.ReasoningStep(this)
    is UIMessagePart.ServerTool -> ThinkingStep.ServerToolStep(this)
    is UIMessagePart.Tool -> if (successfulOrbisVoiceNotes().isEmpty()) ThinkingStep.ToolStep(this) else null
    is UIMessagePart.Text -> deepSeekHistoryTool()?.let { ThinkingStep.ServerToolStep(it) }
    else -> null
}

/**
 * Losslessly separates a leading thinking/tool prefix (including multi-tool parallel calls and
 * multiple reasoning chains separated only by blank whitespace) from the visible body of an
 * assistant reply so it renders as a single slim Orbis strip above the first bubble.
 */
internal fun splitLeadingOrbisProcessParts(parts: List<UIMessagePart>): OrbisLeadingProcessSplit {
    val leadingSteps = mutableListOf<ThinkingStep>()
    var lastStepEndIndex = 0
    for (index in parts.indices) {
        val part = parts[index]
        val step = part.toLeadingThinkingStep()
        if (step != null) {
            leadingSteps.add(step)
            lastStepEndIndex = index + 1
        } else if (part is UIMessagePart.Text && part.text.isBlank()) {
            continue
        } else {
            break
        }
    }
    if (leadingSteps.isEmpty()) {
        return OrbisLeadingProcessSplit(emptyList(), parts)
    }
    val remaining = parts.drop(lastStepEndIndex)
    val hasVisibleBody = remaining.any { !(it is UIMessagePart.Text && it.text.isBlank()) }
    return if (hasVisibleBody) {
        OrbisLeadingProcessSplit(leadingSteps, remaining)
    } else {
        OrbisLeadingProcessSplit(emptyList(), parts)
    }
}

/**
 * Extracts all thinking & tool steps when a message currently contains ONLY process steps
 * (and optional blank text), such as while tools or reasoning are actively running before
 * visible prose starts streaming. Returns empty if any non-process body part exists.
 */
internal fun extractOrbisProcessOnlySteps(parts: List<UIMessagePart>): List<ThinkingStep> {
    val steps = mutableListOf<ThinkingStep>()
    for (part in parts) {
        val step = part.toLeadingThinkingStep()
        if (step != null) {
            steps.add(step)
        } else if (part is UIMessagePart.Text && part.text.isBlank()) {
            continue
        } else {
            return emptyList()
        }
    }
    return steps
}

/**
 * Returns true ONLY when a tool explicitly awaits human approval or user input.
 * Auto-running tools and active reasoning stay collapsed in the compact Orbis strip by default
 * (tap to inspect live progress) so calling tools never flashes the legacy expanded card.
 */
internal fun hasPendingApprovalProcessStep(steps: List<ThinkingStep>): Boolean = steps.any { step ->
    step is ThinkingStep.ToolStep && step.tool.isPending
}

/**
 * Returns true while a step is actively running or awaiting human approval.
 * Completed failed tools fold cleanly into the compact strip with a dedicated `n个失败` line.
 */
internal fun hasActiveOrPendingProcessStep(
    loading: Boolean,
    steps: List<ThinkingStep>,
): Boolean = steps.any { step ->
    when (step) {
        is ThinkingStep.ReasoningStep -> loading && step.reasoning.finishedAt == null
        is ThinkingStep.ToolStep -> step.tool.isPending || !step.tool.isExecuted
        is ThinkingStep.ServerToolStep -> false
    }
}

/**
 * Decides whether an inline [MessagePartBlock.ThinkingBlock] inside a bubble should collapse into
 * Orbis's compact strip when [compactEnabled] is turned on.
 * Stays expanded ONLY while a tool requires human approval (`isPending`).
 */
internal fun shouldCollapseProcessIntoSingleLine(
    compactEnabled: Boolean,
    loading: Boolean,
    steps: List<ThinkingStep>,
): Boolean {
    if (!compactEnabled || steps.isEmpty()) return false
    if (hasPendingApprovalProcessStep(steps)) return false
    if (!loading && steps.size == 1 && steps[0] is ThinkingStep.ReasoningStep) return false
    return true
}

private val processToolJson = Json { ignoreUnknownKeys = true; isLenient = true }

internal fun isFailedProcessTool(tool: UIMessagePart.Tool): Boolean {
    if (tool.hostToolFailure() != null) return true
    if (!tool.isExecuted) return false
    val outcome = resolveClearedToolOutcome(tool)
    if (outcome == "失败" || outcome == "已中断") return true
    val firstText = tool.output.filterIsInstance<UIMessagePart.Text>()
        .firstOrNull { it.text.isNotBlank() }?.text?.trim().orEmpty()
    if (firstText.startsWith("{") && firstText.length <= 32_768) {
        val obj = runCatching { processToolJson.parseToJsonElement(firstText) as? JsonObject }.getOrNull()
        if (obj != null) {
            val timedOut = (obj["timedOut"] as? JsonPrimitive)?.booleanOrNull == true
            val exitCode = (obj["exitCode"] as? JsonPrimitive)?.intOrNull
                ?: (obj["exit_code"] as? JsonPrimitive)?.intOrNull
            if (timedOut || (exitCode != null && exitCode != 0)) return true
        }
    }
    return false
}

/**
 * Builds the concise Orbis summary for a collapsed thinking/tool strip:
 * - Reasoning + tools (1 or more, including parallel tools & multiple chains): `已思考，调用N个工具`
 * - Tools only: `调用N个工具`
 * - Single reasoning: `思考了 X.X 秒` (or `已思考`)
 * - Multiple reasoning chains without tools: `已思考 · X.X 秒` (or `已思考（N段）`)
 * Plus an optional second line `n个失败` strictly when `failedToolCount > 0`.
 */
internal fun buildOrbisCompactProcessSummary(
    steps: List<ThinkingStep>,
    loading: Boolean = false,
): OrbisCompactProcessSummary {
    var toolCount = 0
    var runningToolCount = 0
    var failedToolCount = 0
    var reasoningCount = 0
    var activeReasoning = false
    var totalReasoningSeconds = 0.0
    val now = Clock.System.now()

    for (step in steps) {
        when (step) {
            is ThinkingStep.ToolStep -> {
                toolCount += 1
                if (isFailedProcessTool(step.tool)) {
                    failedToolCount += 1
                } else if (loading && !step.tool.isExecuted) {
                    runningToolCount += 1
                }
            }
            is ThinkingStep.ServerToolStep -> {
                toolCount += 1
            }
            is ThinkingStep.ReasoningStep -> {
                reasoningCount += 1
                if (loading && step.reasoning.finishedAt == null) {
                    activeReasoning = true
                }
                val duration = reasoningDuration(step.reasoning, generating = loading && step.reasoning.finishedAt == null, now = now)
                if (duration != null && duration.isPositive()) {
                    totalReasoningSeconds += duration.toDouble(DurationUnit.SECONDS)
                }
            }
        }
    }

    val secondsText = if (totalReasoningSeconds >= 0.05) {
        String.format(Locale.US, "%.1f 秒", totalReasoningSeconds)
    } else {
        null
    }

    val isRunning = runningToolCount > 0 || activeReasoning
    val primary = when {
        runningToolCount > 0 && reasoningCount > 0 -> "已思考，正在调用${toolCount}个工具…"
        runningToolCount > 0 -> "正在调用${toolCount}个工具…"
        toolCount > 0 && activeReasoning -> "正在思考，调用${toolCount}个工具…"
        toolCount == 0 && activeReasoning -> "正在思考…"
        toolCount > 0 && reasoningCount > 0 -> "已思考，调用${toolCount}个工具"
        toolCount > 0 -> "调用${toolCount}个工具"
        reasoningCount > 1 -> if (secondsText != null) "已思考 · $secondsText" else "已思考（${reasoningCount}段）"
        reasoningCount == 1 -> if (secondsText != null) "思考了 $secondsText" else "已思考"
        else -> "过程记录"
    }
    return OrbisCompactProcessSummary(
        primaryText = primary,
        failedToolCount = failedToolCount,
        isRunning = isRunning,
    )
}

internal fun formatOrbisCompactProcessSummary(
    steps: List<ThinkingStep>,
    loading: Boolean = false,
): String {
    val summary = buildOrbisCompactProcessSummary(steps, loading = loading)
    val failure = summary.failureBadgeText
    return if (failure != null) "${summary.primaryText} · $failure" else summary.primaryText
}

private val PROCESS_DARK_INK = Color(0xFF1E2A38)
private val PROCESS_LIGHT_INK = Color(0xFFFAF7F2)
private val PROCESS_LIGHT_FAIL_INK = Color(0xFFFFB4A9)
private val PROCESS_DARK_FAIL_INK = Color(0xFFB83428)

internal fun orbisColorLuminance(color: Color): Double {
    fun linear(c: Float): Double =
        if (c <= 0.04045f) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    return 0.2126 * linear(color.red) + 0.7152 * linear(color.green) + 0.0722 * linear(color.blue)
}

internal fun orbisColorContrastRatio(fg: Color, bg: Color): Double {
    val l1 = orbisColorLuminance(fg)
    val l2 = orbisColorLuminance(bg)
    return (maxOf(l1, l2) + 0.05) / (minOf(l1, l2) + 0.05)
}

internal data class OrbisProcessSurfaceSpec(
    val useMaterialBackdrop: Boolean,
    val materialBubble: ThemeBubble?,
    val backgroundColor: Color,
    val borderColor: Color,
    val ink: Color,
    val contentInk: Color,
    val failureInk: Color,
    val pillCornerDp: Int,
    val cardCornerDp: Int,
)

/**
 * Pure adaptive surface & contrast resolver for thinking/tool pills and expanded cards.
 * - Matches translucent liquid/frosted/ice glass themes via real [ThemeBubbleMaterialBackground]
 *   so light text over a translucent glass theme NEVER gets painted onto a solid pale slab.
 * - Guarantees WCAG readability (>= 3.8 contrast) whenever the effective backdrop opacity is
 *   opaque/semi-opaque (>= 0.50), automatically choosing dark/light ink if a theme/override clashes.
 * - Honors user's processCardStyle, processCardOpacity, reasoningTextAlpha, and reasoningTextColor.
 */
internal fun resolveAdaptiveProcessSurface(
    appearance: OrbisAppearance,
    customAssistant: ThemeBubble?,
    themeProcessCard: ThemeProcessCard?,
    panelColor: Color,
    defaultInk: Color,
    darkTheme: Boolean,
    expanded: Boolean,
    frostedOverWallpaper: Boolean,
): OrbisProcessSurfaceSpec {
    val norm = appearance.normalized()
    val effectiveStyle = when (norm.processCardStyle) {
        OrbisProcessCardStyle.MATCH_BUBBLE -> when (themeProcessCard?.style) {
            "borderless" -> OrbisProcessCardStyle.BORDERLESS
            "minimal" -> OrbisProcessCardStyle.MINIMAL
            "frosted" -> OrbisProcessCardStyle.FROSTED
            else -> OrbisProcessCardStyle.MATCH_BUBBLE
        }
        else -> norm.processCardStyle
    }
    val surfaceHex = themeProcessCard?.bg ?: customAssistant?.bg
    val surfaceBase = surfaceHex?.let { Color(themeArgb(it)) } ?: panelColor
    val hasGlassMaterial = customAssistant?.material != null && frostedOverWallpaper
    val userOpacity = norm.processCardOpacity
    val themeOpacity = themeProcessCard?.opacity
    val bubbleMaterial = customAssistant?.material
    val isTransparentZero = userOpacity != null && userOpacity <= 0.01f
    val isBorderless = effectiveStyle == OrbisProcessCardStyle.BORDERLESS || isTransparentZero

    val useMaterialBackdrop = hasGlassMaterial &&
        !isBorderless &&
        effectiveStyle != OrbisProcessCardStyle.MINIMAL &&
        themeProcessCard?.style != "solid" &&
        (userOpacity == null || userOpacity < 0.72f)

    val effectiveAlpha: Float = when {
        isTransparentZero -> 0f
        effectiveStyle == OrbisProcessCardStyle.BORDERLESS -> userOpacity ?: 0f
        !frostedOverWallpaper -> userOpacity ?: if (expanded) 0.08f else 0.09f
        useMaterialBackdrop && bubbleMaterial != null -> {
            val baseTint = userOpacity ?: themeOpacity ?: bubbleMaterial.tintOpacity
            if (expanded) maxOf(baseTint, 0.24f).coerceIn(0.10f, 0.72f) else baseTint.coerceIn(0.08f, 0.65f)
        }
        effectiveStyle == OrbisProcessCardStyle.MINIMAL -> {
            userOpacity ?: if (expanded) 0.64f else 0.20f
        }
        effectiveStyle == OrbisProcessCardStyle.FROSTED -> {
            userOpacity ?: themeOpacity ?: if (expanded) 0.84f else 0.66f
        }
        else -> {
            // MATCH_BUBBLE without glass material (parchment / solid custom theme / native Orbis)
            val fallback = if (expanded) 0.90f else 0.74f
            userOpacity ?: themeOpacity ?: fallback
        }
    }

    val bubbleTextBase = norm.reasoningTextColor?.let { Color(it or 0xFF000000.toInt()) }
        ?: themeProcessCard?.text?.let { Color(themeArgb(it)) }
        ?: customAssistant?.let { Color(themeArgb(it.text)) }
        ?: norm.chatTextColor?.let { Color(it) }
        ?: defaultInk

    // When opaque/semi-opaque (>= 0.50f), enforce real WCAG contrast against surfaceBase so
    // white-on-white or dark-on-dark is impossible when switching themes or raising opacity.
    val resolvedContentBase = if (effectiveAlpha >= 0.50f) {
        if (orbisColorContrastRatio(bubbleTextBase, surfaceBase) >= 3.8) {
            bubbleTextBase
        } else {
            val darkContrast = orbisColorContrastRatio(PROCESS_DARK_INK, surfaceBase)
            val lightContrast = orbisColorContrastRatio(PROCESS_LIGHT_INK, surfaceBase)
            if (darkContrast >= lightContrast) PROCESS_DARK_INK else PROCESS_LIGHT_INK
        }
    } else {
        bubbleTextBase
    }

    val headerAlpha = if (frostedOverWallpaper) {
        if (effectiveAlpha < 0.50f) {
            norm.reasoningTextAlpha.coerceIn(0.76f, 1f)
        } else {
            (norm.reasoningTextAlpha * 1.06f).coerceIn(0.55f, 1f)
        }
    } else {
        norm.reasoningTextAlpha
    }
    val ink = resolvedContentBase.copy(alpha = headerAlpha)
    val contentInk = resolvedContentBase.copy(alpha = maxOf(headerAlpha, 0.88f))

    val useLightFailure = if (effectiveAlpha >= 0.50f) {
        orbisColorLuminance(surfaceBase) < 0.35
    } else {
        orbisColorLuminance(resolvedContentBase) > 0.60 || darkTheme
    }
    val failureInk = if (useLightFailure) PROCESS_LIGHT_FAIL_INK else PROCESS_DARK_FAIL_INK

    val borderBase = themeProcessCard?.border?.let { Color(themeArgb(it)) } ?: resolvedContentBase
    val borderColor = if (isBorderless) {
        Color.Transparent
    } else {
        borderBase.copy(
            alpha = when {
                useMaterialBackdrop -> 0.26f
                effectiveStyle == OrbisProcessCardStyle.MINIMAL && !expanded -> 0.22f
                else -> 0.16f
            },
        )
    }

    val cardRadius = themeProcessCard?.radius ?: 14
    val pillRadius = themeProcessCard?.radius ?: 999

    val materialBubble = if (useMaterialBackdrop && customAssistant != null && bubbleMaterial != null) {
        val adjustedMaterial = bubbleMaterial.copy(
            tintOpacity = effectiveAlpha,
            blur = if (expanded) maxOf(bubbleMaterial.blur, 14f) else maxOf(bubbleMaterial.blur, 8f),
        )
        customAssistant.copy(
            bg = surfaceHex ?: customAssistant.bg,
            radius = if (expanded) cardRadius else 24,
            opacity = customAssistant.opacity.coerceIn(0.75f, 1f),
            material = adjustedMaterial,
            stickers = emptyList(),
            drawing = null,
            tail = "none",
            shape = "round",
            imageFrame = null,
        )
    } else null

    return OrbisProcessSurfaceSpec(
        useMaterialBackdrop = materialBubble != null,
        materialBubble = materialBubble,
        backgroundColor = surfaceBase.copy(alpha = effectiveAlpha),
        borderColor = borderColor,
        ink = ink,
        contentInk = contentInk,
        failureInk = failureInk,
        pillCornerDp = pillRadius,
        cardCornerDp = cardRadius,
    )
}

@Composable
private fun rememberAdaptiveProcessSurface(
    expanded: Boolean,
    frostedOverWallpaper: Boolean,
): OrbisProcessSurfaceSpec {
    val display = LocalSettings.current.displaySetting
    val appearance = display.appearanceForStyle(LocalOrbisDeepSeekStyle.current)
    val chatTheme = LocalChatTheme.current
    val customAssistant = chatTheme?.body?.bubbles?.assistant
    val themeProcessCard = chatTheme?.body?.processCard
    val panelColor = OrbisTheme.colors.panel
    val defaultInk = LocalOrbisChatTextColor.current ?: OrbisTheme.colors.ink
    val darkTheme = LocalDarkMode.current
    return remember(
        appearance,
        customAssistant,
        themeProcessCard,
        panelColor,
        defaultInk,
        darkTheme,
        expanded,
        frostedOverWallpaper,
    ) {
        resolveAdaptiveProcessSurface(
            appearance = appearance,
            customAssistant = customAssistant,
            themeProcessCard = themeProcessCard,
            panelColor = panelColor,
            defaultInk = defaultInk,
            darkTheme = darkTheme,
            expanded = expanded,
            frostedOverWallpaper = frostedOverWallpaper,
        )
    }
}

@Composable
private fun AdaptiveProcessContainer(
    spec: OrbisProcessSurfaceSpec,
    shape: Shape,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (spec.useMaterialBackdrop && spec.materialBubble != null) {
        val glassDetails = rememberLiquidGlassDetails(spec.materialBubble.material?.type == "liquid")
        CompositionLocalProvider(LocalLiquidGlassDetails provides glassDetails) {
            Box(
                modifier = modifier
                    .clip(shape)
                    .then(if (spec.borderColor.alpha > 0f) Modifier.border(BorderStroke(0.5.dp, spec.borderColor), shape) else Modifier),
            ) {
                ThemeBubbleMaterialBackground(spec.materialBubble, shape)
                content()
            }
        }
    } else {
        Box(
            modifier = modifier
                .clip(shape)
                .then(if (spec.backgroundColor.alpha > 0f) Modifier.background(spec.backgroundColor, shape) else Modifier)
                .then(if (spec.borderColor.alpha > 0f) Modifier.border(BorderStroke(0.5.dp, spec.borderColor), shape) else Modifier),
        ) {
            content()
        }
    }
}

/**
 * Quiet Orbis-styled translucent pill that collapses thinking and completed tool calls into
 * a single compact bar (plus an optional second line `n个失败` only when failures occurred).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun OrbisCompactProcessStrip(
    summary: OrbisCompactProcessSummary,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    frostedOverWallpaper: Boolean = false,
    icon: ImageVector = HugeIcons.Sparkles,
    prefix: String = "",
    onLongClick: (() -> Unit)? = null,
) {
    val display = LocalSettings.current.displaySetting
    val bodyFontSizeSp = LocalTextStyle.current.fontSize.takeIf { it.isSp }?.value
        ?: (14f * display.fontSizeRatio)
    val typography = computeReasoningTypography(bodyFontSizeSp, display.reasoningFontSizeRatio)
    val spec = rememberAdaptiveProcessSurface(expanded = false, frostedOverWallpaper = frostedOverWallpaper)
    val chatFontFamily = LocalTextStyle.current.fontFamily
    val failureLine = summary.failureBadgeText
    val cornerDp = if (failureLine != null && !expanded) minOf(spec.pillCornerDp, 12) else spec.pillCornerDp
    val shape = RoundedCornerShape(cornerDp.dp)
    val labelSize = typography.metaSp.coerceAtLeast(10.5f)
    val haptics = LocalHapticFeedback.current

    AdaptiveProcessContainer(
        spec = spec,
        shape = shape,
        modifier = modifier
            .clip(shape)
            .then(
                if (onLongClick != null) {
                    Modifier.combinedClickable(
                        onClick = onToggle,
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onLongClick()
                        },
                    )
                } else {
                    Modifier.clickable(onClick = onToggle)
                }
            )
            .semantics {
                stateDescription = if (expanded) "已展开过程" else "已收起过程"
            }
            .testTag("orbis-compact-process-toggle"),
    ) {
        Column(
            modifier = Modifier
                .heightIn(min = 24.dp)
                .padding(horizontal = 9.dp, vertical = if (failureLine != null && !expanded) 4.dp else 3.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                if (summary.isRunning && !expanded) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(11.dp),
                        strokeWidth = 1.5.dp,
                        color = spec.ink.copy(alpha = (spec.ink.alpha * 0.92f).coerceIn(0.45f, 1f)),
                    )
                } else {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(12.dp),
                        tint = spec.ink.copy(alpha = (spec.ink.alpha * 0.92f).coerceIn(0.45f, 1f)),
                    )
                }
                Text(
                    text = if (prefix.isNotEmpty()) "$prefix${summary.primaryText}" else summary.primaryText,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontFamily = chatFontFamily,
                        fontSize = labelSize.sp,
                        lineHeight = (labelSize * 1.32f).sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = spec.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Icon(
                    imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                    tint = spec.ink,
                )
            }
            if (failureLine != null && !expanded) {
                Text(
                    text = failureLine,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = chatFontFamily,
                        fontSize = (labelSize * 0.92f).coerceAtLeast(9.5f).sp,
                        lineHeight = (labelSize * 1.2f).sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = spec.failureInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 17.dp),
                )
            }
        }
    }
}

/**
 * Renders leading thinking & tool steps in the compact header slot right above the assistant's
 * first speech bubble. When collapsed on a bubble with a top sticker band (e.g. walking cat),
 * the parent layout overlays this semi-transparent pill over the sticker track so the moving
 * decoration emerges softly from behind the card.
 */
@Composable
internal fun OrbisLeadingProcessHeader(
    steps: List<ThinkingStep>,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    model: Model?,
    assistant: Assistant?,
    loading: Boolean,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String, remember: Boolean) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onDeleteToolRecord: ((String) -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
) {
    if (steps.isEmpty()) return
    val isSingleReasoning = steps.size == 1 && steps[0] is ThinkingStep.ReasoningStep
    val mustStayExpanded = hasPendingApprovalProcessStep(steps)
    val summary = remember(steps, loading) { buildOrbisCompactProcessSummary(steps, loading = loading) }
    val chatTextStyle = rememberChatMessageTextStyle(user = false)

    ProvideTextStyle(chatTextStyle) {
    if (!mustStayExpanded && !expanded) {
        OrbisCompactProcessStrip(
            summary = summary,
            expanded = false,
            onToggle = { onExpandedChange(true) },
            frostedOverWallpaper = true,
            icon = if (isSingleReasoning) HugeIcons.Idea01 else HugeIcons.Sparkles,
            onLongClick = onLongClick,
        )
        return@ProvideTextStyle
    }

    val cardSpec = rememberAdaptiveProcessSurface(expanded = true, frostedOverWallpaper = true)
    val cardShape = RoundedCornerShape(cardSpec.cardCornerDp.dp)

    AdaptiveProcessContainer(
        spec = cardSpec,
        shape = cardShape,
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(),
    ) {
        CompositionLocalProvider(
            LocalContentColor provides cardSpec.contentInk,
            LocalOrbisChatTextColor provides cardSpec.contentInk,
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (!mustStayExpanded && !isSingleReasoning) {
                    OrbisCompactProcessStrip(
                        summary = summary,
                        expanded = true,
                        onToggle = { onExpandedChange(false) },
                        frostedOverWallpaper = false,
                        icon = HugeIcons.Sparkles,
                        prefix = "收起 · ",
                        onLongClick = onLongClick,
                    )
                }
                ChainOfThought(
                    modifier = Modifier.animateContentSize(),
                    steps = steps.withIndex().toList(),
                    collapsedVisibleCount = Int.MAX_VALUE,
                    retainWhenCollapsed = { true },
                    collapsedAdaptiveWidth = false,
                    showTimelineLine = false,
                    stepDividerColor = cardSpec.contentInk.copy(alpha = 0.12f),
                    cardColors = CardDefaults.cardColors(containerColor = Color.Transparent),
                    onStepLongClick = onLongClick,
                ) { indexedStep ->
                    val step = indexedStep.value
                    when (step) {
                        is ThinkingStep.ReasoningStep -> {
                            key(indexedStep.index, step.reasoning.createdAt) {
                                ChatMessageReasoningStep(
                                    reasoning = step.reasoning,
                                    generating = loading && step.reasoning.finishedAt == null,
                                    model = model,
                                    assistant = assistant,
                                    collapsedAdaptiveWidth = false,
                                    initiallyExpanded = isSingleReasoning && !mustStayExpanded,
                                    onCollapsed = if (isSingleReasoning && !mustStayExpanded) {
                                        { onExpandedChange(false) }
                                    } else null,
                                )
                            }
                        }

                        is ThinkingStep.ToolStep -> {
                            key(step.tool.toolCallId.ifBlank { step.hashCode().toString() }) {
                                ChatMessageToolStep(
                                    tool = step.tool,
                                    loading = loading && !step.tool.isExecuted,
                                    onToolApproval = onToolApproval,
                                    onToolAnswer = onToolAnswer,
                                    initiallyExpanded = false,
                                    onDeleteRecord = onDeleteToolRecord?.let { action ->
                                        { action(step.tool.toolCallId) }
                                    },
                                )
                            }
                        }

                        is ThinkingStep.ServerToolStep -> {
                            key(step.tool.toolCallId.ifBlank { step.hashCode().toString() }) {
                                ChatMessageServerToolStep(tool = step.tool)
                            }
                        }
                    }
                }
            }
        }
        }
    }
}

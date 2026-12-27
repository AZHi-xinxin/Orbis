package me.rerere.rikkahub.ui.components.message

import me.rerere.rikkahub.ui.pages.orbis.LocalOrbisDeepSeekStyle

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.ai.compaction.isAuthoredCompactionThought
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.appearanceForStyle
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.ui.ChainOfThoughtScope
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalOrbisChatTextColor
import me.rerere.rikkahub.ui.context.orbisChatTextStyle
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import me.rerere.rikkahub.utils.extractThinkingTitle
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit

internal fun UIMessagePart.Reasoning.blankReasoningLabel(): String =
    if (isAuthoredCompactionThought()) "上下文整理摘要" else "服务未返回思考文本"

internal const val DEFAULT_REASONING_FONT_SIZE_RATIO = 0.85f
internal const val MIN_REASONING_FONT_SIZE_RATIO = 0.60f
internal const val MAX_REASONING_FONT_SIZE_RATIO = 1.20f

internal data class ReasoningTypographySpec(
    val bodySp: Float,
    val bodyLineHeightSp: Float,
    val headerSp: Float,
    val metaSp: Float,
)

internal fun normalizeReasoningFontSizeRatio(raw: Float): Float =
    if (raw.isFinite()) raw.coerceIn(MIN_REASONING_FONT_SIZE_RATIO, MAX_REASONING_FONT_SIZE_RATIO)
    else DEFAULT_REASONING_FONT_SIZE_RATIO

/**
 * Scales reasoning typography relative to the effective body prose font size so shrinking
 * chat text (via display fontSizeRatio or custom theme fontSizeScale) never lets reasoning
 * outgrow prose, while allowing independent user scaling.
 */
internal fun computeReasoningTypography(
    bodyFontSizeSp: Float,
    reasoningFontSizeRatio: Float,
): ReasoningTypographySpec {
    val safeBody = if (bodyFontSizeSp.isFinite() && bodyFontSizeSp > 0f) bodyFontSizeSp else 14f
    val ratio = normalizeReasoningFontSizeRatio(reasoningFontSizeRatio)
    val bodySp = (safeBody * ratio).coerceAtLeast(6f)
    val headerCandidate = bodySp * 1.06f
    val headerSp = if (ratio <= 1f) minOf(safeBody, headerCandidate) else headerCandidate
    val metaSp = (bodySp * 0.88f).coerceAtLeast(6f)
    return ReasoningTypographySpec(
        bodySp = bodySp,
        bodyLineHeightSp = bodySp * 1.55f,
        headerSp = headerSp,
        metaSp = metaSp,
    )
}

internal fun resolveReasoningInk(
    customReasoningColor: Int?,
    bodyInk: Color,
    alpha: Float,
): Color {
    val safeAlpha = if (alpha.isFinite()) alpha.coerceIn(0.35f, 1f) else 0.72f
    val base = customReasoningColor?.let { Color(it or 0xFF000000.toInt()) } ?: bodyInk
    return base.copy(alpha = safeAlpha)
}

enum class ReasoningCardState(val expanded: Boolean) {
    Collapsed(false),
    Preview(true),
    Expanded(true),
}

@Stable
private class ReasoningState(
    val scrollState: ScrollState,
    initialDuration: Duration,
    private val collapseWhileLoading: Boolean = false,
    initialExpanded: Boolean = false,
) {
    var expandState by mutableStateOf(if (initialExpanded) ReasoningCardState.Expanded else ReasoningCardState.Collapsed)
    var duration by mutableStateOf(initialDuration)

    fun onExpandedChange(nextExpanded: Boolean, loading: Boolean) {
        expandState = if (loading && !collapseWhileLoading) {
            if (nextExpanded) ReasoningCardState.Expanded else ReasoningCardState.Preview
        } else {
            if (nextExpanded) ReasoningCardState.Expanded else ReasoningCardState.Collapsed
        }
    }
}

@Composable
private fun rememberReasoningState(
    reasoning: UIMessagePart.Reasoning,
    generating: Boolean,
    initiallyExpanded: Boolean = false,
): Pair<ReasoningState, Boolean> {
    val settings = LocalSettings.current
    val collapseByDefault = LocalOrbisDeepSeekStyle.current && settings.displaySetting.deepSeekCollapseThinking
    val loading = generating && reasoning.finishedAt == null
    val scrollState = rememberScrollState()

    val state = remember(reasoning.createdAt, collapseByDefault, initiallyExpanded) {
        ReasoningState(
            scrollState = scrollState,
            collapseWhileLoading = collapseByDefault,
            initialDuration = reasoningDuration(reasoning, loading, Clock.System.now()) ?: Duration.ZERO,
            initialExpanded = initiallyExpanded,
        )
    }

    LaunchedEffect(reasoning.reasoning, loading) {
        if (loading) {
            if (!state.expandState.expanded && settings.displaySetting.showThinkingContent && !collapseByDefault)
                state.expandState = ReasoningCardState.Preview
            scrollState.animateScrollTo(scrollState.maxValue)
        } else if (!initiallyExpanded) {
            if (state.expandState.expanded) {
                state.expandState = if (settings.displaySetting.autoCloseThinking)
                    ReasoningCardState.Collapsed
                else
                    ReasoningCardState.Expanded
            }
        }
    }

    LaunchedEffect(loading, reasoning.createdAt, reasoning.finishedAt) {
        state.duration = reasoningDuration(reasoning, loading, Clock.System.now()) ?: Duration.ZERO
        if (loading) {
            while (isActive) {
                state.duration = reasoningDuration(reasoning, loading, Clock.System.now()) ?: Duration.ZERO
                delay(50)
            }
        }
    }

    return state to loading
}

@Composable
private fun ReasoningContent(
    reasoning: UIMessagePart.Reasoning,
    assistant: Assistant?,
    expandState: ReasoningCardState,
    scrollState: ScrollState,
    fadeHeight: Float,
    loading: Boolean,
    translation: ReasoningTranslationState,
    typography: ReasoningTypographySpec,
    reasoningInk: Color?,
) {
    val isPreview = expandState == ReasoningCardState.Preview
    val baseStyle = MaterialTheme.typography.bodySmall.copy(
        fontFamily = LocalTextStyle.current.fontFamily,
        fontSize = typography.bodySp.sp,
        lineHeight = typography.bodyLineHeightSp.sp,
    )
    val reasoningTextStyle = if (reasoningInk != null) {
        baseStyle.copy(color = reasoningInk)
    } else {
        orbisChatTextStyle(baseStyle)
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .let { contentModifier ->
                if (isPreview) {
                    contentModifier
                        .graphicsLayer { alpha = 0.99f }
                        .drawWithCache {
                            val brush = Brush.verticalGradient(
                                startY = 0f,
                                endY = size.height,
                                colorStops = arrayOf(
                                    0.0f to Color.Transparent,
                                    (fadeHeight / size.height) to Color.Black,
                                    (1 - fadeHeight / size.height) to Color.Black,
                                    1.0f to Color.Transparent
                                )
                            )
                            onDrawWithContent {
                                drawContent()
                                drawRect(
                                    brush = brush,
                                    size = Size(size.width, size.height),
                                    blendMode = BlendMode.DstIn,
                                )
                            }
                        }
                        .heightIn(max = 100.dp)
                        .verticalScroll(scrollState)
                } else {
                    contentModifier
                }
            }
    ) {
        val reasoningContent: @Composable (String) -> Unit = { displayedText ->
            val renderBlock: @Composable () -> Unit = {
                MarkdownBlock(
                    content = displayedText.replaceRegexes(
                        assistant = assistant,
                        scope = AssistantAffectScope.ASSISTANT,
                        visual = true,
                    ),
                    style = reasoningTextStyle,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (reasoningInk != null) {
                CompositionLocalProvider(LocalContentColor provides reasoningInk, content = renderBlock)
            } else {
                renderBlock()
            }
        }
        // 流式生成期间不启用 SelectionContainer，避免 selectable 列表并发修改导致的
        // ConcurrentModificationException（详见 ChatMessage.kt 文本块同样处理）。
        if (loading) {
            reasoningContent(reasoning.reasoning)
        } else {
            ReasoningTranslationContent(translation) { text ->
                SelectionContainer { reasoningContent(text) }
            }
        }
    }
}

@Composable
fun ChainOfThoughtScope.ChatMessageReasoningStep(
    reasoning: UIMessagePart.Reasoning,
    model: Model?,
    assistant: Assistant?,
    generating: Boolean = false,
    fadeHeight: Float = 64f,
    collapsedAdaptiveWidth: Boolean = false,
    initiallyExpanded: Boolean = false,
    onCollapsed: (() -> Unit)? = null,
) {
    val display = LocalSettings.current.displaySetting
    val bodyFontSizeSp = LocalTextStyle.current.fontSize.takeIf { it.isSp }?.value
        ?: (14f * display.fontSizeRatio)
    val typography = computeReasoningTypography(bodyFontSizeSp, display.reasoningFontSizeRatio)
    val appearance = display.appearanceForStyle(LocalOrbisDeepSeekStyle.current).normalized()
    val orbisReasoningInk = resolveReasoningInk(
        customReasoningColor = appearance.reasoningTextColor,
        bodyInk = LocalOrbisChatTextColor.current ?: OrbisTheme.colors.ink,
        alpha = appearance.reasoningTextAlpha,
    )
    // A paired summary can have an intentionally empty thought, including plain-text input.
    if (BuildConfig.ORBIS_ENABLED && !generating && reasoning.reasoning.isBlank()) {
        Text(
            text = reasoning.blankReasoningLabel(),
            style = MaterialTheme.typography.labelLarge.copy(
                fontFamily = LocalTextStyle.current.fontFamily,
                fontSize = typography.headerSp.sp,
                lineHeight = (typography.headerSp * 1.4f).sp,
            ),
            color = orbisReasoningInk,
            modifier = Modifier.padding(vertical = 8.dp),
        )
        return
    }
    val (state, loading) = rememberReasoningState(reasoning, generating, initiallyExpanded = initiallyExpanded)
    val translation = rememberReasoningTranslationState(
        source = reasoning.reasoning, complete = !loading, expanded = state.expandState.expanded,
        owner = assistant?.id?.toString(),
    )
    ReportLiquidGlassDetail(state.expandState != ReasoningCardState.Collapsed)
    val unknownDuration = !loading && reasoning.finishedAt == null
    val thinkingTitle = reasoning.reasoning.extractThinkingTitle()
    val showThinkingTitle = loading && thinkingTitle != null
    val chatFontFamily = LocalTextStyle.current.fontFamily

    if (BuildConfig.ORBIS_ENABLED) {
        val expanded = state.expandState == ReasoningCardState.Expanded
        val ink = orbisReasoningInk
        val compactHeader = !expanded && !loading && collapsedAdaptiveWidth && !translation.busy && !translation.translated
        val showTranslationAction = expanded || loading || translation.busy || translation.translated
        Column {
            Row(
                modifier = Modifier
                    .then(if (compactHeader) Modifier else Modifier.fillMaxWidth())
                    .heightIn(min = if (compactHeader) 28.dp else 36.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable {
                        val next = !expanded
                        state.onExpandedChange(next, loading)
                        if (!next) onCollapsed?.invoke()
                    }
                    .padding(horizontal = if (compactHeader) 2.dp else 4.dp, vertical = 2.dp)
                    .semantics {
                        stateDescription = when (state.expandState) {
                            ReasoningCardState.Collapsed -> "已折叠"
                            ReasoningCardState.Preview -> "预览中"
                            ReasoningCardState.Expanded -> "已展开"
                        }
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (compactHeader) 5.dp else 6.dp),
            ) {
                Icon(HugeIcons.Idea01, null, modifier = Modifier.size(if (compactHeader) 14.dp else 15.dp), tint = ink)
                Text(
                    text = if (showThinkingTitle) thinkingTitle!! else if (unknownDuration) "思考记录" else stringResource(
                        R.string.deep_thinking_seconds,
                        state.duration.toDouble(DurationUnit.SECONDS).toFloat(),
                    ),
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontFamily = chatFontFamily,
                        fontSize = typography.headerSp.sp,
                        lineHeight = (typography.headerSp * 1.35f).sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .then(if (compactHeader) Modifier else Modifier.weight(1f))
                        .shimmer(isLoading = loading),
                )
                if (showThinkingTitle && state.duration > 0.seconds) {
                    Text(
                        text = state.duration.toString(DurationUnit.SECONDS, 1),
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = chatFontFamily,
                            fontSize = typography.metaSp.sp,
                            lineHeight = (typography.metaSp * 1.35f).sp,
                        ),
                        color = ink,
                    )
                }
                if (showTranslationAction) {
                    ReasoningTranslationAction(translation) { state.onExpandedChange(true, loading) }
                }
                Icon(
                    if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                    null, modifier = Modifier.size(if (compactHeader) 14.dp else 15.dp), tint = ink,
                )
            }
            if (state.expandState != ReasoningCardState.Collapsed) {
                HorizontalDivider(
                    modifier = Modifier.padding(top = 2.dp, bottom = 6.dp),
                    thickness = 0.5.dp,
                    color = ink.copy(alpha = 0.12f),
                )
                ReasoningContent(
                    reasoning = reasoning,
                    assistant = assistant,
                    expandState = state.expandState,
                    scrollState = state.scrollState,
                    fadeHeight = fadeHeight,
                    loading = loading,
                    translation = translation,
                    typography = typography,
                    reasoningInk = ink,
                )
            }
        }
        return
    }

    ControlledChainOfThoughtStep(
        expanded = state.expandState == ReasoningCardState.Expanded,
        onExpandedChange = { state.onExpandedChange(it, loading) },
        icon = {
            Icon(
                imageVector = HugeIcons.Idea01,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.secondary,
            )
        },
        label = {
            if (showThinkingTitle) {
                ReasoningTitle(title = thinkingTitle!!)
            } else {
                Text(
                    text = if (unknownDuration) "思考记录" else stringResource(
                        R.string.deep_thinking_seconds,
                        state.duration.toDouble(DurationUnit.SECONDS).toFloat()
                    ),
                    style = MaterialTheme.typography.titleSmall.copy(fontFamily = chatFontFamily),
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.shimmer(isLoading = loading),
                )
            }
        },
        extra = {
            if (showThinkingTitle && state.duration > 0.seconds) {
                Text(
                    text = state.duration.toString(DurationUnit.SECONDS, 1),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = chatFontFamily),
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.shimmer(isLoading = loading),
                )
            }
            ReasoningTranslationAction(translation) { state.onExpandedChange(true, loading) }
        },
        collapsedAdaptiveWidth = collapsedAdaptiveWidth,
        contentVisible = state.expandState != ReasoningCardState.Collapsed,
        content = {
            ReasoningContent(
                reasoning = reasoning,
                assistant = assistant,
                expandState = state.expandState,
                scrollState = state.scrollState,
                fadeHeight = fadeHeight,
                loading = loading,
                translation = translation,
                typography = typography,
                reasoningInk = null,
            )
        },
    )
}


@Composable
private fun ReasoningTitle(title: String) {
    val chatFontFamily = LocalTextStyle.current.fontFamily
    AnimatedContent(
        targetState = title,
        transitionSpec = {
            (slideInVertically { height -> height } + fadeIn()).togetherWith(
                slideOutVertically { height -> -height } + fadeOut()
            )
        }
    ) {
        Text(
            text = it,
            style = MaterialTheme.typography.titleSmall.copy(fontFamily = chatFontFamily),
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier
                .padding(horizontal = 4.dp)
                .shimmer(true),
        )
    }
}

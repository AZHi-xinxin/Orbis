package me.rerere.rikkahub.ui.pages.orbis

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AlertCircle
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.rikkahub.ui.theme.LocalDarkMode

/**
 * Unified click-feedback state for Orbis action buttons so users always get clear,
 * immediately visible confirmation right beside the tapped button.
 */
sealed interface OrbisActionState {
    data object Idle : OrbisActionState
    data class Working(val label: String = "处理中…") : OrbisActionState
    data class Success(val label: String = "已完成", val detail: String? = null) : OrbisActionState
    data class Failure(val label: String = "未完成", val detail: String? = null) : OrbisActionState
}

enum class OrbisActionTone {
    /** High-emphasis filled accent button for primary step actions. */
    PRIMARY,
    /** Clearly clickable accent-tinted button replacing faint grey-looking OutlinedButtons. */
    TONAL,
    /** Compact inline text action (e.g. copy / refresh). */
    SUBTLE,
}

@Immutable
internal data class OrbisFeedbackPalette(
    val successContainer: Color,
    val successBorder: Color,
    val successInk: Color,
    val failureContainer: Color,
    val failureBorder: Color,
    val failureInk: Color,
)

internal fun orbisFeedbackPalette(dark: Boolean): OrbisFeedbackPalette = if (dark) {
    OrbisFeedbackPalette(
        successContainer = Color(0xFF173A28),
        successBorder = Color(0xFF3E8E63),
        successInk = Color(0xFF7BE8AB),
        failureContainer = Color(0xFF421C1E),
        failureBorder = Color(0xFFA84A4F),
        failureInk = Color(0xFFFF9A9E),
    )
} else {
    OrbisFeedbackPalette(
        successContainer = Color(0xFFE7F6ED),
        successBorder = Color(0xFF8CD1AA),
        successInk = Color(0xFF146C3E),
        failureContainer = Color(0xFFFDECEC),
        failureBorder = Color(0xFFE6A1A1),
        failureInk = Color(0xFFB3261E),
    )
}

/** Pure helper for formatting inline status badges consistently (unit-tested). */
internal fun orbisActionBadgeLabel(state: OrbisActionState): String? = when (state) {
    OrbisActionState.Idle -> null
    is OrbisActionState.Working -> state.label.ifBlank { "处理中…" }
    is OrbisActionState.Success -> state.label.ifBlank { "已完成" }
    is OrbisActionState.Failure -> state.label.ifBlank { "未完成" }
}

/** Pure helper for extracting an inline detail callout beneath the clicked button (unit-tested). */
internal fun orbisActionDetailText(state: OrbisActionState): String? = when (state) {
    is OrbisActionState.Success -> state.detail?.trim()?.takeIf { it.isNotEmpty() }
    is OrbisActionState.Failure -> state.detail?.trim()?.takeIf { it.isNotEmpty() }
    else -> null
}

/**
 * Distinct, unmistakably active tonal button colors so secondary action buttons
 * never look like greyed-out / disabled buttons on warm or dark Orbis surfaces.
 */
@Composable
fun orbisTonalButtonColors(): ButtonColors {
    val colors = OrbisTheme.colors
    val dark = LocalDarkMode.current
    val opaquePanel = colors.panel.copy(alpha = 1f)
    return ButtonDefaults.outlinedButtonColors(
        containerColor = colors.accent.copy(alpha = if (dark) 0.24f else 0.14f).compositeOver(opaquePanel),
        contentColor = if (dark) colors.ink else colors.accent,
        disabledContainerColor = colors.border.copy(alpha = if (dark) 0.22f else 0.30f).compositeOver(opaquePanel),
        disabledContentColor = colors.mutedInk.copy(alpha = 0.56f),
    )
}

@Composable
fun orbisTonalButtonBorder(enabled: Boolean, state: OrbisActionState = OrbisActionState.Idle): BorderStroke {
    val colors = OrbisTheme.colors
    val dark = LocalDarkMode.current
    val palette = orbisFeedbackPalette(dark)
    val borderColor = when {
        !enabled -> colors.border.copy(alpha = 0.45f)
        state is OrbisActionState.Success -> palette.successBorder
        state is OrbisActionState.Failure -> palette.failureBorder
        else -> colors.accent.copy(alpha = if (dark) 0.56f else 0.46f)
    }
    return BorderStroke(1.dp, borderColor)
}

/**
 * Compact, high-contrast status badge placed directly beside an action button.
 * Displays an emerald green checkmark pill on success, spinner while working,
 * or coral alert pill on failure.
 */
@Composable
fun OrbisActionStatusBadge(
    state: OrbisActionState,
    modifier: Modifier = Modifier,
) {
    val dark = LocalDarkMode.current
    val palette = orbisFeedbackPalette(dark)
    val colors = OrbisTheme.colors
    AnimatedVisibility(
        visible = state !is OrbisActionState.Idle,
        enter = fadeIn() + scaleIn(initialScale = 0.88f),
        exit = fadeOut() + scaleOut(targetScale = 0.92f),
        modifier = modifier,
    ) {
        val label = orbisActionBadgeLabel(state) ?: return@AnimatedVisibility
        val (bg, border, ink) = when (state) {
            is OrbisActionState.Working -> Triple(
                colors.accent.copy(alpha = if (dark) 0.22f else 0.12f),
                colors.accent.copy(alpha = 0.38f),
                if (dark) colors.ink else colors.accent,
            )
            is OrbisActionState.Success -> Triple(
                palette.successContainer,
                palette.successBorder,
                palette.successInk,
            )
            is OrbisActionState.Failure -> Triple(
                palette.failureContainer,
                palette.failureBorder,
                palette.failureInk,
            )
            OrbisActionState.Idle -> return@AnimatedVisibility
        }
        Surface(
            color = bg,
            contentColor = ink,
            shape = RoundedCornerShape(999.dp),
            border = BorderStroke(1.dp, border),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                when (state) {
                    is OrbisActionState.Working -> CircularProgressIndicator(
                        modifier = Modifier.size(12.dp),
                        strokeWidth = 1.7.dp,
                        color = ink,
                    )
                    is OrbisActionState.Success -> Icon(
                        imageVector = HugeIcons.CheckmarkCircle02,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = ink,
                    )
                    is OrbisActionState.Failure -> Icon(
                        imageVector = HugeIcons.AlertCircle,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = ink,
                    )
                    OrbisActionState.Idle -> Unit
                }
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = ink,
                )
            }
        }
    }
}

/**
 * Compact tinted feedback card displayed immediately beneath a clicked button
 * (never buried at the bottom of a long scrollable sheet).
 */
@Composable
fun OrbisActionDetailCallout(
    state: OrbisActionState,
    modifier: Modifier = Modifier,
) {
    val detail = orbisActionDetailText(state) ?: return
    val dark = LocalDarkMode.current
    val palette = orbisFeedbackPalette(dark)
    val isFailure = state is OrbisActionState.Failure
    val bg = if (isFailure) palette.failureContainer else palette.successContainer
    val border = if (isFailure) palette.failureBorder else palette.successBorder
    val ink = if (isFailure) palette.failureInk else palette.successInk
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = bg,
        contentColor = ink,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, border),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (isFailure) HugeIcons.AlertCircle else HugeIcons.CheckmarkCircle02,
                contentDescription = null,
                modifier = Modifier.padding(top = 1.dp).size(16.dp),
                tint = ink,
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = ink,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/**
 * Action button with unmistakable active styling, inline emerald ✓ / coral ! status badge
 * directly beside the button, haptic pulse on success, and optional detail callout below.
 * Note: [buttonModifier] is placed directly on the clickable button to preserve testTags.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OrbisActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    buttonModifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: OrbisActionTone = OrbisActionTone.TONAL,
    state: OrbisActionState = OrbisActionState.Idle,
    fullWidth: Boolean = false,
    shape: Shape = ButtonDefaults.shape,
) {
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(state) {
        if (state is OrbisActionState.Success) {
            runCatching { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
        }
    }
    val working = state is OrbisActionState.Working
    val effectiveEnabled = enabled && !working
    val dark = LocalDarkMode.current
    val palette = orbisFeedbackPalette(dark)
    val buttonContent: @Composable () -> Unit = {
        val textContent: @Composable () -> Unit = {
            if (working) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 1.8.dp,
                )
                Spacer(Modifier.width(8.dp))
                Text(orbisActionBadgeLabel(state) ?: label)
            } else {
                Text(label, fontWeight = FontWeight.Medium)
                if (state is OrbisActionState.Success) {
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        imageVector = HugeIcons.CheckmarkCircle02,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = if (tone == OrbisActionTone.PRIMARY) MaterialTheme.colorScheme.onPrimary else palette.successInk,
                    )
                } else if (state is OrbisActionState.Failure) {
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        imageVector = HugeIcons.AlertCircle,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = if (tone == OrbisActionTone.PRIMARY) MaterialTheme.colorScheme.onPrimary else palette.failureInk,
                    )
                }
            }
        }
        when (tone) {
            OrbisActionTone.PRIMARY -> Button(
                onClick = onClick,
                enabled = effectiveEnabled,
                shape = shape,
                modifier = if (fullWidth) buttonModifier.fillMaxWidth() else buttonModifier,
            ) { textContent() }
            OrbisActionTone.TONAL -> OutlinedButton(
                onClick = onClick,
                enabled = effectiveEnabled,
                shape = shape,
                colors = orbisTonalButtonColors(),
                border = orbisTonalButtonBorder(effectiveEnabled, state),
                modifier = if (fullWidth) buttonModifier.fillMaxWidth() else buttonModifier,
            ) { textContent() }
            OrbisActionTone.SUBTLE -> TextButton(
                onClick = onClick,
                enabled = effectiveEnabled,
                shape = shape,
                modifier = if (fullWidth) buttonModifier.fillMaxWidth() else buttonModifier,
            ) { textContent() }
        }
    }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (fullWidth) {
            buttonContent()
            if (state !is OrbisActionState.Idle && state !is OrbisActionState.Working && orbisActionDetailText(state) == null) {
                OrbisActionStatusBadge(state = state)
            }
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                buttonContent()
                if (state !is OrbisActionState.Working) {
                    OrbisActionStatusBadge(state = state)
                }
            }
        }
        OrbisActionDetailCallout(state = state)
    }
}

/**
 * Reusable clipboard copy button that NEVER fails silently:
 * clicking immediately shows an emerald ✓ 「已复制」 pill right inside/beside the button
 * with light haptic feedback, and respects Android's EXTRA_IS_SENSITIVE flag for secrets.
 */
@Composable
fun OrbisCopyButton(
    label: String,
    textProvider: () -> String,
    modifier: Modifier = Modifier,
    clipLabel: String = label,
    copiedLabel: String = "已复制",
    isSensitive: Boolean = false,
    enabled: Boolean = true,
    tone: OrbisActionTone = OrbisActionTone.SUBTLE,
    persistSuccess: Boolean = false,
    resetDelayMs: Long = 2800L,
    onCopied: (() -> Unit)? = null,
    onFailed: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    var state by remember { mutableStateOf<OrbisActionState>(OrbisActionState.Idle) }
    var triggerCount by remember { mutableStateOf(0) }
    LaunchedEffect(triggerCount) {
        if (triggerCount > 0 && !persistSuccess && state is OrbisActionState.Success) {
            delay(resetDelayMs)
            state = OrbisActionState.Idle
        }
    }
    val dark = LocalDarkMode.current
    val palette = orbisFeedbackPalette(dark)
    val onCopyClick: () -> Unit = {
        val ok = runCatching {
            val value = textProvider()
            val clip = ClipData.newPlainText(clipLabel, value)
            if (isSensitive) {
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(clip)
        }.isSuccess
        if (ok) {
            state = OrbisActionState.Success(copiedLabel)
            triggerCount++
            runCatching { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
            onCopied?.invoke()
        } else {
            state = OrbisActionState.Failure("复制失败")
            triggerCount++
            onFailed?.invoke()
        }
    }
    val innerContent: @Composable () -> Unit = {
        AnimatedContent(
            targetState = state,
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            label = "orbis-copy-btn",
        ) { current ->
            when (current) {
                is OrbisActionState.Success -> Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.CheckmarkCircle02,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = if (tone == OrbisActionTone.PRIMARY) MaterialTheme.colorScheme.onPrimary else palette.successInk,
                    )
                    Text(
                        text = current.label,
                        fontWeight = FontWeight.SemiBold,
                        color = if (tone == OrbisActionTone.PRIMARY) MaterialTheme.colorScheme.onPrimary else palette.successInk,
                    )
                }
                is OrbisActionState.Failure -> Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.AlertCircle,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = if (tone == OrbisActionTone.PRIMARY) MaterialTheme.colorScheme.onPrimary else palette.failureInk,
                    )
                    Text(
                        text = current.label,
                        fontWeight = FontWeight.SemiBold,
                        color = if (tone == OrbisActionTone.PRIMARY) MaterialTheme.colorScheme.onPrimary else palette.failureInk,
                    )
                }
                else -> Text(label)
            }
        }
    }
    when (tone) {
        OrbisActionTone.PRIMARY -> Button(
            onClick = onCopyClick,
            enabled = enabled,
            modifier = modifier,
        ) { innerContent() }
        OrbisActionTone.TONAL -> OutlinedButton(
            onClick = onCopyClick,
            enabled = enabled,
            colors = if (state is OrbisActionState.Success) {
                ButtonDefaults.outlinedButtonColors(
                    containerColor = palette.successContainer,
                    contentColor = palette.successInk,
                )
            } else orbisTonalButtonColors(),
            border = orbisTonalButtonBorder(enabled, state),
            modifier = modifier,
        ) { innerContent() }
        OrbisActionTone.SUBTLE -> TextButton(
            onClick = onCopyClick,
            enabled = enabled,
            colors = if (state is OrbisActionState.Success) {
                ButtonDefaults.textButtonColors(
                    containerColor = palette.successContainer,
                    contentColor = palette.successInk,
                )
            } else ButtonDefaults.textButtonColors(),
            contentPadding = if (state is OrbisActionState.Success) PaddingValues(horizontal = 10.dp, vertical = 4.dp) else ButtonDefaults.TextButtonContentPadding,
            modifier = modifier,
        ) { innerContent() }
    }
}

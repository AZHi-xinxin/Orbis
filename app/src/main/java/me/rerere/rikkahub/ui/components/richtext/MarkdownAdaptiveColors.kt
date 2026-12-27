package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance

/**
 * Adapts Markdown accent color (inline code, links, list markers, blockquote bar) to the actual
 * bubble surface polarity inferred from [contentColor].
 *
 * When the app is in Light Mode but a message is rendered inside a custom dark bubble (e.g. deep
 * navy), [contentColor] is light (`luminance >= 0.45f`) while `MaterialTheme.colorScheme.primary`
 * is still a dark light-mode tone (`luminance < 0.42f`), causing inline code and bullets to sink
 * into the background. Lifting the accent color toward [contentColor] preserves hue while
 * restoring high readability. The symmetric guard deepens bright dark-mode primaries inside
 * custom light bubbles.
 */
internal fun resolveAdaptiveMarkdownAccent(
    primary: Color,
    contentColor: Color,
): Color {
    val contentLum = contentColor.luminance()
    val primaryLum = primary.luminance()
    if (contentLum >= 0.45f && primaryLum < 0.42f) {
        val target = lerp(Color.White, contentColor.copy(alpha = 1f), 0.35f)
        var fraction = 0.45f
        while (fraction <= 0.90f) {
            val lifted = lerp(primary.copy(alpha = 1f), target, fraction)
            if (lifted.luminance() >= 0.58f) {
                return lifted.copy(alpha = primary.alpha)
            }
            fraction += 0.10f
        }
        return lerp(primary.copy(alpha = 1f), target, 0.85f).copy(alpha = primary.alpha)
    }
    if (contentLum < 0.30f && primaryLum > 0.48f) {
        val target = lerp(Color.Black, contentColor.copy(alpha = 1f), 0.45f)
        var fraction = 0.40f
        while (fraction <= 0.85f) {
            val deepened = lerp(primary.copy(alpha = 1f), target, fraction)
            if (deepened.luminance() <= 0.25f) {
                return deepened.copy(alpha = primary.alpha)
            }
            fraction += 0.10f
        }
        return lerp(primary.copy(alpha = 1f), target, 0.80f).copy(alpha = primary.alpha)
    }
    return primary
}

@Composable
internal fun adaptiveMarkdownAccentColor(): Color =
    resolveAdaptiveMarkdownAccent(MaterialTheme.colorScheme.primary, LocalContentColor.current)

@Composable
internal fun adaptiveMarkdownColorScheme(): ColorScheme {
    val base = MaterialTheme.colorScheme
    val adapted = resolveAdaptiveMarkdownAccent(base.primary, LocalContentColor.current)
    return if (adapted == base.primary) base else base.copy(primary = adapted)
}

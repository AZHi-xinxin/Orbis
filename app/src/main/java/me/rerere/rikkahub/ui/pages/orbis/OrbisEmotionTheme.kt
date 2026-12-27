package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.ui.components.message.*

internal data class EmotionDisplay(val enabled: Boolean = false, val label: String? = null,
    val effects: ThemeExpression? = null, val hasMessageExpressions: Boolean = false, val autoPaused: Boolean = false,
    val autoAvailable: Boolean = false, val busy: Boolean = false,
    val resume: () -> Unit = {}, val clear: () -> Unit = {})
internal val LocalEmotionDisplay = staticCompositionLocalOf { EmotionDisplay() }
internal val LocalEmotionTextEnabled = staticCompositionLocalOf { false }
internal val LocalEmotionAnimate = staticCompositionLocalOf { false }
internal val LocalMessageExpressions = staticCompositionLocalOf<Map<String, ChatTheme>> { emptyMap() }
internal val LocalMessageNotes = staticCompositionLocalOf<Map<String, ResolvedBubbleNote>> { emptyMap() }
internal data class ThemePresentation(val theme: ChatTheme? = null, val emotion: EmotionDisplay = EmotionDisplay(),
    val messages: Map<String, ChatTheme> = emptyMap(), val state: ThemeState? = null,
    val customFont: me.rerere.rikkahub.ui.theme.ActiveCustomFont? = null,
    val messageNotes: Map<String, ResolvedBubbleNote> = emptyMap())

/** Resolves only host-bound display data; message content is never parsed as an instruction. */
@Composable internal fun MessageExpressionProvider(messageId: String, assistant: Boolean, content: @Composable () -> Unit) {
    val display = LocalEmotionDisplay.current
    val theme = LocalMessageExpressions.current[messageId]?.takeIf { display.enabled && assistant }
    if (theme == null) { content(); return }
    CompositionLocalProvider(LocalChatTheme provides theme,
        LocalThemeVisualTransition provides null,
        LocalEmotionDisplay provides display.copy(label = null, effects = theme.body.expression)) { content() }
}

@Composable internal fun ThemeMoodBackdrop(modifier: Modifier = Modifier) {
    val display = LocalEmotionDisplay.current
    val effects = display.effects?.takeIf { display.enabled } ?: return
    val drawing = effects.backdrop ?: return
    val paths = remember(drawing) { drawing.layers.map { parseThemePath(it.path).asThemePath() } }
    val hasMotion = remember(drawing) { drawing.layers.any { it.motion != null } }
    val sampleElapsed = rememberExpressionElapsedSampler(effects, eligible = hasMotion)
    Canvas(modifier) {
        val elapsed = if (hasMotion) sampleElapsed() else 0L
        drawThemeLayers(drawing, paths, expressionMotionTime(elapsed, effects.playback), 1f)
    }
}

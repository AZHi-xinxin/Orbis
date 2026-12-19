package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import me.rerere.rikkahub.data.model.OrbisAppearance
import me.rerere.rikkahub.data.orbis.theme.themeArgb
import me.rerere.rikkahub.ui.components.message.LocalBubbleBackdrop
import me.rerere.rikkahub.ui.components.message.ThemeSurfaceContainer

internal val LocalInterfaceTheme = staticCompositionLocalOf<ChatTheme?> { null }

internal fun ChatTheme.interfaceColors(original: OrbisColors): OrbisColors {
    val c = body.interfaceTheme?.colors ?: body.colors
    fun color(hex: String) = Color(themeArgb(hex))
    return original.copy(page = color(c.background), pageTop = color(c.background), panel = color(c.surface),
        raisedPanel = color(c.surface), tintedPanel = color(c.surface), ink = color(c.text),
        mutedInk = color(c.textSecondary), border = color(c.textSecondary).copy(alpha = .3f),
        accent = color(c.primary), onAccent = color(c.onPrimary), sand = color(c.surface),
        onSand = color(c.text), indigo = color(c.primary), onIndigo = color(c.onPrimary),
        dock = color(if(body.interfaceTheme?.colors == null) body.chrome.dock ?: c.surface else c.surface),
        onDock = color(if(body.interfaceTheme?.colors == null) body.chrome.onDock ?: c.text else c.text),
        homeButton = color(c.surface), star = color(if(body.interfaceTheme?.colors == null) body.chrome.star ?: c.primary else c.primary))
}

/** Each modal window owns its wallpaper source; controls/text never enter a glass capture. */
@Composable internal fun OrbisInterfaceCanvas(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val theme = LocalInterfaceTheme.current
    if (theme == null) { Box(modifier, content = content); return }
    val ui = theme.body.interfaceTheme!!
    val backdrop = rememberHazeState()
    val background = ui.background ?: theme.body.background
    val display = theme.copy(body = theme.body.copy(colors = ui.colors ?: theme.body.colors, background = background),
        image = background.asset?.let { theme.assets[it] })
    Box(modifier) {
        CompositionLocalProvider(LocalChatTheme provides display) {
            OrbisChatBackdrop(OrbisAppearance(), Modifier.matchParentSize().hazeSource(backdrop))
        }
        CompositionLocalProvider(LocalBubbleBackdrop provides backdrop) { content() }
    }
}

/** Cutout paper in a floating sheet reveals the existing page through its transparent edges. */
@Composable internal fun OrbisInterfaceOverlayCanvas(
    role: String, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit,
) {
    if (LocalInterfaceTheme.current?.body?.interfaceTheme?.surfaceFor(role)?.imageFrame != null)
        Box(modifier, content = content)
    else OrbisInterfaceCanvas(modifier, content)
}

@Composable internal fun OrbisInterfaceSurface(
    role: String, modifier: Modifier = Modifier, shape: Shape = RoundedCornerShape(20.dp),
    radius: Int = 20, color: Color = OrbisTheme.colors.panel, contentColor: Color = OrbisTheme.colors.ink,
    border: BorderStroke? = null, onClick: (() -> Unit)? = null, enabled: Boolean = true, content: @Composable () -> Unit,
) {
    val theme = LocalInterfaceTheme.current
    ThemeSurfaceContainer(theme, theme?.body?.interfaceTheme?.surfaceFor(role),
        if (onClick == null) modifier else modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick), shape, radius,
        color, contentColor, border, content = content)
}

/**
 * Provides an opaque readable panel when no full-interface theme is active, and a framed
 * interface card floating over the interface wallpaper when a full-interface theme is active.
 */
@Composable internal fun OrbisSettingsBodyContainer(
    padding: PaddingValues,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val colors = OrbisTheme.colors
    if (LocalInterfaceTheme.current != null) {
        Box(modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp, vertical = 10.dp)) {
            OrbisInterfaceSurface(
                role = "card",
                modifier = Modifier.fillMaxSize(),
                shape = RoundedCornerShape(20.dp),
                radius = 20,
                color = colors.panel,
                contentColor = colors.ink,
                border = BorderStroke(1.dp, colors.border.copy(alpha = 0.65f)),
                content = content,
            )
        }
    } else {
        androidx.compose.material3.Surface(
            modifier = modifier.fillMaxSize().padding(padding),
            color = colors.panel,
            contentColor = colors.ink,
            content = content,
        )
    }
}

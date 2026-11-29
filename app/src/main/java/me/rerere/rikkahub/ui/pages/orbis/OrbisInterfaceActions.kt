package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Backend action strips share the AI's card material; the unthemed outline stays unchanged. */
@Composable internal fun OrbisInterfaceActionBar(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val colors = OrbisTheme.colors
    if (LocalInterfaceTheme.current == null) {
        Surface(modifier = modifier, shape = RoundedCornerShape(50), color = Color.Transparent,
            contentColor = colors.ink, border = BorderStroke(1.dp, colors.border), content = content)
    } else {
        OrbisInterfaceSurface("card", modifier, color = colors.panel, contentColor = colors.ink,
            content = content)
    }
}

@Composable internal fun OrbisInterfaceActionButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    content: @Composable RowScope.() -> Unit,
) {
    val colors = OrbisTheme.colors
    if (LocalInterfaceTheme.current == null) {
        OutlinedButton(onClick = onClick, modifier = modifier, enabled = enabled,
            contentPadding = contentPadding, border = BorderStroke(1.dp, colors.border),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.ink), content = content)
    } else {
        OrbisInterfaceActionBar(modifier) {
            TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth(), enabled = enabled,
                contentPadding = contentPadding,
                colors = ButtonDefaults.textButtonColors(contentColor = colors.ink), content = content)
        }
    }
}

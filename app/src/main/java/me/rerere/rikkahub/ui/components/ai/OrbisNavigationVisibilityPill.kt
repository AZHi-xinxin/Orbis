package me.rerere.rikkahub.ui.components.ai

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Fullscreen

/** This control stays in the composer when the Orbis dock is hidden. */
@Composable
internal fun OrbisNavigationVisibilityPill(hidden: Boolean, onSetHidden: (Boolean) -> Unit) {
    OrbisInputPill(
        label = if (hidden) "显示导航栏" else "隐藏导航栏",
        icon = HugeIcons.Fullscreen,
        onClick = { onSetHidden(!hidden) },
        active = hidden,
        maxWidth = 180.dp,
        modifier = Modifier.testTag("orbis-navigation-visibility"),
    )
}

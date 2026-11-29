package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import me.rerere.rikkahub.data.orbis.theme.ThemeRef
import kotlin.math.roundToInt

@Composable
internal fun InterfaceBackgroundStrengthControl(
    ref: ThemeRef,
    strength: Float?,
    enabled: Boolean,
    onSave: (Float?) -> Unit,
) {
    var draft by remember(ref, strength) { mutableFloatStateOf(strength ?: 1f) }
    Column(Modifier.fillMaxWidth()) {
        Text("后台面板背景强度 ${(draft * 100).roundToInt()}%", style = MaterialTheme.typography.labelLarge)
        Slider(
            value = draft,
            onValueChange = { draft = it },
            onValueChangeFinished = { if (draft != (strength ?: 1f)) onSave(draft) },
            enabled = enabled,
            valueRange = 0f..1f,
            steps = 19,
            modifier = Modifier.fillMaxWidth().testTag("theme-interface-background-strength").semantics {
                contentDescription = "后台面板背景强度，百分之零到百分之一百"
            },
        )
        Text("0% 全透明，100% 保持原设计。调整后台卡片和导航的背景，文字与图标保持清晰；聊天气泡和聊天导航不受影响。",
            style = MaterialTheme.typography.bodySmall)
        Text("松手后保存，同一主题更新后也会保留。", style = MaterialTheme.typography.bodySmall)
        TextButton(
            enabled = enabled && strength != null,
            onClick = { onSave(null) },
            modifier = Modifier.testTag("theme-interface-background-strength-reset"),
        ) { Text("恢复后台原设定") }
    }
}

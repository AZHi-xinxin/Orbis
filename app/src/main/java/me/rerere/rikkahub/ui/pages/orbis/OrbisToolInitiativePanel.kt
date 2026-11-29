package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.ToolInitiative
import org.koin.compose.koinInject

/** A human preference only. Selecting a level never calls, enables or approves a tool. */
@Composable
internal fun OrbisToolInitiativePanel() {
    val store = koinInject<SettingsStore>()
    val settings by store.settingsFlow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    OrbisToolInitiativeCard(settings.toolInitiative, !settings.init && !saving, error) { level ->
        saving = true
        error = null
        scope.launch {
            try {
                // Persist this explicit human choice if the page closes during the write.
                val saved = withContext(NonCancellable) { store.update { it.copy(toolInitiative = level) } }
                if (!saved) error = "主动性设置尚未保存，请重试。"
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) { error = "主动性设置尚未保存，请重试。"
            } finally { saving = false }
        }
    }
}

@Composable
internal fun OrbisToolInitiativeCard(
    value: ToolInitiative,
    enabled: Boolean = true,
    error: String? = null,
    onChange: (ToolInitiative) -> Unit,
) {
    val colors = OrbisTheme.colors
    var expanded by rememberSaveable { mutableStateOf(false) }
    OrbisInterfaceSurface("card", modifier = Modifier.fillMaxWidth().testTag("tool-initiative-card"),
        shape = RoundedCornerShape(20.dp), color = colors.panel, contentColor = colors.ink,
        border = BorderStroke(1.dp, colors.border)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("工具主动性", style = MaterialTheme.typography.titleMedium, color = colors.ink)
            Text("当前：${value.label} · 下一轮生效", modifier = Modifier.testTag("tool-initiative-current"),
                style = MaterialTheme.typography.bodyMedium, color = colors.ink)
            Text("由你选择，适用于本机各个 AI；独立于 AI 全局观测。一般不额外加入提示，低和最高会在每轮表达你的偏好。",
                style = MaterialTheme.typography.bodySmall, color = colors.ink)
            BoxWithConstraints(Modifier.fillMaxWidth().selectableGroup()) {
                val columns = if (maxWidth >= 360.dp && LocalDensity.current.fontScale <= 1.3f) 3 else 1
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToolInitiative.entries.chunked(columns).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { level ->
                                InitiativeOption(level, value == level, enabled, Modifier.weight(1f)) {
                                    if (level != value) onChange(level)
                                }
                            }
                        }
                    }
                }
            }
            Text("主动性越高，通常尝试越多，误调用和出错的机会也可能增加。",
                modifier = Modifier.testTag("tool-initiative-warning"),
                style = MaterialTheme.typography.bodySmall, color = colors.ink)
            Text("这不会增加工具权限、跳过确认或要求必须调用工具。AI 仍可判断不需要使用。",
                style = MaterialTheme.typography.bodySmall, color = colors.ink)
            OrbisInterfaceActionButton(onClick = { expanded = !expanded },
                modifier = Modifier.fillMaxWidth().testTag("tool-initiative-preview-toggle")) {
                Text(if (expanded) "收起实际提示" else "查看实际提示", color = colors.ink)
            }
            if (expanded) Text(value.prompt ?: "一般不额外加入提示。", modifier = Modifier.testTag("tool-initiative-prompt"),
                style = MaterialTheme.typography.bodyMedium, color = colors.ink)
            if (error != null) Text(error, modifier = Modifier.testTag("tool-initiative-error"),
                style = MaterialTheme.typography.bodySmall, color = colors.ink)
        }
    }
}

@Composable
private fun InitiativeOption(level: ToolInitiative, selected: Boolean, enabled: Boolean,
    modifier: Modifier, onClick: () -> Unit) {
    val colors = OrbisTheme.colors
    OrbisInterfaceSurface("card", modifier = modifier.testTag("tool-initiative-${level.storageValue}")
        .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        shape = RoundedCornerShape(14.dp), color = colors.panel, contentColor = colors.ink,
        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) colors.ink else colors.border)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            RadioButton(selected = selected, onClick = null, enabled = enabled,
                colors = RadioButtonDefaults.colors(selectedColor = colors.ink, unselectedColor = colors.ink.copy(alpha = .72f),
                    disabledSelectedColor = colors.ink.copy(alpha = .6f), disabledUnselectedColor = colors.ink.copy(alpha = .5f)))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(level.label, style = MaterialTheme.typography.labelLarge, color = colors.ink)
                Text(when (level) {
                    ToolInitiative.LOW -> "少些额外探索"
                    ToolInitiative.NORMAL -> "不额外提示"
                    ToolInitiative.HIGH -> "更大尝试空间"
                }, style = MaterialTheme.typography.bodySmall, color = colors.ink)
            }
        }
    }
}

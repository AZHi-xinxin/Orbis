package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.ai.tools.withStoppedToolGroup
import org.koin.compose.koinInject
import me.rerere.rikkahub.ui.components.message.LocalBubbleBackdrop
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import me.rerere.rikkahub.data.ai.tools.OrbisToolGroup as CatalogToolGroup
import me.rerere.rikkahub.data.ai.tools.orbisToolGroups
import me.rerere.rikkahub.data.orbis.theme.themeLauncherCatalog


/** Shared native human control; an explicit owner is never replaced with the global selection. */
@Composable internal fun OrbisToolCatalogManager(ownerId: String, onDismiss: () -> Unit) {
    val store = koinInject<SettingsStore>()
    val settings by store.settingsFlow.collectAsStateWithLifecycle()
    val owner = settings.assistants.firstOrNull { it.id.toString() == ownerId }
    val scope = rememberCoroutineScope()
    var busy by remember(ownerId) { mutableStateOf(false) }
    var error by remember(ownerId) { mutableStateOf<String?>(null) }
    OrbisToolCatalogDialog(owner?.name.orEmpty(), owner?.stoppedToolGroups.orEmpty(),
        busy || settings.init || owner == null,
        if (owner == null) "原助手不可用，没有切换到其他助手。" else error,
        onChange = { group, stopped ->
            val capturedOwner = ownerId
            if (!busy && !settings.init && owner != null) {
                busy = true
                error = null
                scope.launch {
                    try {
                        val saved = store.update { latest -> latest.withStoppedToolGroup(capturedOwner, group, stopped) }
                        if (!saved) error = "设置未保存，请稍后重试。"
                    } catch (cancelled: CancellationException) { throw cancelled
                    } catch (_: Exception) { error = "设置未保存；助手可能已被移除，或配置暂时不可用。"
                    } finally { busy = false }
                }
            }
        }, onDismiss = onDismiss)
}

/** Explain an already-stopped group next to the underlying permission switches. */
@Composable internal fun OrbisToolCatalogSettingsNotice(ownerId: String) {
    val settings by koinInject<SettingsStore>().settingsFlow.collectAsStateWithLifecycle()
    val owner = settings.assistants.firstOrNull { it.id.toString() == ownerId } ?: return
    val count = orbisToolGroups.count { it.id in owner.stoppedToolGroups }
    var open by rememberSaveable(ownerId) { mutableStateOf(false) }
    if (count == 0 && !open) return
    AssistantThemeProvider(ownerId) { OrbisInterfaceTheme {
        val colors = OrbisTheme.colors
        if (count > 0) OrbisInterfaceSurface("card", Modifier.fillMaxWidth().testTag("tool-catalog-settings-notice"),
            color = colors.panel, contentColor = colors.ink) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("此助手有 $count 组 AI 工具已停止供给", color = colors.ink, style = MaterialTheme.typography.titleSmall)
                Text("下方权限开关仍保留原值。即使已授权，也需在 AI工具目录恢复该组后才会提供给 AI。",
                    color = colors.ink, style = MaterialTheme.typography.bodySmall)
                OrbisInterfaceActionButton(onClick = { open = true }, enabled = !settings.init,
                    modifier = Modifier.fillMaxWidth()) { Text("打开 AI工具目录") }
            }
        }
        if (open) OrbisToolCatalogManager(ownerId) { open = false }
    } }
}

@Composable
private fun ToolCatalogDialogFrame(tag: String, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    val colors = OrbisTheme.colors
    val height = LocalConfiguration.current.screenHeightDp.dp * .88f
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        CompositionLocalProvider(LocalBubbleBackdrop provides null) {
        OrbisInterfaceSurface("dialog", Modifier.widthIn(max = 560.dp).fillMaxWidth(.94f)
            .heightIn(max = height).testTag(tag), shape = RoundedCornerShape(24.dp),
            color = colors.panel, contentColor = colors.ink, border = BorderStroke(1.dp, colors.border),
            content = content)
        }
    }
}

@Composable
internal fun OrbisToolCatalogDialog(
    assistantName: String,
    stoppedGroups: Set<String>,
    busy: Boolean,
    error: String?,
    onChange: (groupId: String, stopped: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = OrbisTheme.colors
    ToolCatalogDialogFrame("ai-tool-catalog", onDismiss) {
        LazyColumn(Modifier.fillMaxWidth().testTag("ai-tool-catalog-list"),
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("AI工具目录", style = MaterialTheme.typography.titleLarge,
                    color = colors.ink, modifier = Modifier.semantics { heading() })
                Text("当前助手：${assistantName.ifBlank { "未命名助手" }} · 影响该助手全部窗口",
                    style = MaterialTheme.typography.bodyMedium, color = colors.ink)
            } }
            item { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("关闭某组后，下一轮不再向 AI 提供这组工具。重新开启只恢复按原权限供给，不会授予原先未开启的权限。",
                    color = colors.ink, style = MaterialTheme.typography.bodyMedium)
                Text("不删除聊天历史，不会取消已经在运行的任务。排序、仅隐藏或恢复图标都不会自动改变这里的设置。",
                    color = colors.ink, style = MaterialTheme.typography.bodySmall)
            } }
            error?.let { message -> item("error") {
                Text(message, color = colors.ink, modifier = Modifier.testTag("ai-tool-catalog-error"))
            } }
            items(orbisToolGroups, key = { it.id }) { group ->
                val stopped = group.id in stoppedGroups
                OrbisInterfaceSurface("card", Modifier.fillMaxWidth().testTag("tool-catalog-group-${group.id}")
                    .toggleable(value = !stopped, enabled = !busy, role = Role.Switch,
                        onValueChange = { enabled -> onChange(group.id, !enabled) })
                    .semantics { stateDescription = if (stopped) "已停止供给" else "按原权限供给" },
                    color = colors.panel, contentColor = colors.ink, shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, colors.border)) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(group.title, color = colors.ink, style = MaterialTheme.typography.titleSmall)
                            Text(if (stopped) "已停止供给" else "按原权限供给", color = colors.ink,
                                style = MaterialTheme.typography.bodyMedium)
                            Text(group.detail, color = colors.ink, style = MaterialTheme.typography.bodySmall)
                            Text("关联入口：" + group.launcherIds.mapNotNull(themeLauncherCatalog::get).joinToString("、"),
                                color = colors.ink, style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = !stopped, onCheckedChange = null, enabled = !busy,
                            colors = SwitchDefaults.colors(checkedThumbColor = colors.onAccent, checkedTrackColor = colors.accent,
                                uncheckedThumbColor = colors.ink, uncheckedTrackColor = colors.panel, uncheckedBorderColor = colors.border),
                            modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
            item { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("工作区、聊天附件、本地能力与任务诊断等入口包含多种能力，继续在各自的工具与权限设置中管理。",
                    color = colors.ink, style = MaterialTheme.typography.bodySmall)
                OrbisInterfaceActionButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()
                    .testTag("ai-tool-catalog-close")) { Text("完成") }
            } }
        }
    }
}

@Composable
internal fun OrbisLauncherHideDialog(
    entryId: String,
    assistantName: String,
    groups: List<CatalogToolGroup>,
    busy: Boolean,
    error: String?,
    onHideOnly: () -> Unit,
    onHideAndStop: () -> Unit,
    onOpenCatalog: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = OrbisTheme.colors
    ToolCatalogDialogFrame("hide-shortcut-options", { if (!busy) onDismiss() }) {
        LazyColumn(Modifier.fillMaxWidth().testTag("hide-shortcut-options-list"), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Text("隐藏${themeLauncherCatalog[entryId] ?: "入口"}", color = colors.ink,
                style = MaterialTheme.typography.titleLarge, modifier = Modifier.testTag("hide-shortcut-title").semantics { heading() }) }
            item { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("仅隐藏入口会保留 AI 工具供给。", color = colors.ink)
                Text("隐藏并停用会停止「${groups.joinToString("、") { it.title }}」的 AI 工具供给，影响 ${assistantName.ifBlank { "当前助手" }} 的全部窗口。",
                    color = colors.ink)
                groups.forEach { group -> Text(group.detail, color = colors.ink, style = MaterialTheme.typography.bodySmall) }
                val linked = groups.flatMap { it.launcherIds }.distinct().mapNotNull(themeLauncherCatalog::get)
                Text("联动入口：${linked.joinToString("、")}。其他入口图标仍保留。", color = colors.ink,
                    style = MaterialTheme.typography.bodySmall)
                Text("下一轮更新，不删历史，不会取消已经在运行的任务。恢复图标不会重新开启工具；可在「AI工具目录」单独恢复。",
                    color = colors.ink, style = MaterialTheme.typography.bodySmall)
            } }
            error?.let { message -> item { Text(message, color = colors.ink,
                modifier = Modifier.testTag("hide-shortcut-error")) } }
            item { OrbisInterfaceActionButton(onClick = onHideOnly, enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("hide-shortcut-only")) { Text("仅隐藏入口") } }
            item { OrbisInterfaceActionButton(onClick = onHideAndStop, enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("hide-shortcut-and-stop")) {
                Text("隐藏并停用相关 AI 工具")
            } }
            item { TextButton(onClick = onOpenCatalog, enabled = !busy, modifier = Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)) { Text("查看 AI工具目录", color = colors.ink) } }
            item { TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)) { Text("取消", color = colors.ink) } }
        }
    }
}

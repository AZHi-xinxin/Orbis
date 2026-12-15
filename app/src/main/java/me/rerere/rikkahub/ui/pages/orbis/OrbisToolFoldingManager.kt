package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.ai.mcp.mcpModelName
import me.rerere.rikkahub.data.ai.tools.mcpToolsForAssistant
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.OrbisToolFoldingConfig
import me.rerere.rikkahub.data.orbis.agentwork.AgentCatalogReceipt
import me.rerere.rikkahub.data.orbis.agentwork.ORBIS_LOCAL_TOOL_REMARKS
import me.rerere.rikkahub.data.orbis.agentwork.applyToolFoldingUpdate
import me.rerere.rikkahub.data.orbis.agentwork.OrbisToolFoldingSnapshot
import me.rerere.rikkahub.data.orbis.agentwork.catalogPrefs
import me.rerere.rikkahub.data.orbis.agentwork.hasStExecutionBinding
import me.rerere.rikkahub.data.orbis.agentwork.isSystemRequiredDirectToolName
import me.rerere.rikkahub.data.orbis.agentwork.isToolNameFolded
import me.rerere.rikkahub.data.orbis.agentwork.orbisLocalToolRemark
import me.rerere.rikkahub.data.orbis.agentwork.toggleToolFoldingInConfig

internal data class ToolFoldingUiEntry(
    val name: String,
    /** Short Chinese remark strictly for built-in Orbis local tools; null for MCP/external tools. */
    val localRemark: String?,
    val isLockedDirect: Boolean,
    val isFolded: Boolean,
)

/**
 * Pure list builder for the human tool-folding control UI (also unit/UI tested cleanly).
 * Built-in Orbis local tools get a concise Chinese remark; external MCP/plugin tools strictly show
 * only their raw original tool name with `localRemark = null`.
 */
internal fun buildToolFoldingUiEntries(
    toolNames: Collection<String>,
    enabled: Boolean,
    config: OrbisToolFoldingConfig,
    lockedDirectNames: Set<String> = emptySet(),
): List<ToolFoldingUiEntry> {
    fun isLocked(name: String) = name in lockedDirectNames || isSystemRequiredDirectToolName(name)
    return toolNames
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .sortedWith(
            compareBy<String>(
                { isLocked(it) },
                { orbisLocalToolRemark(it) == null }, // Local Orbis tools first, then MCP/external
                { it.lowercase() },
            )
        )
        .map { name ->
            val locked = isLocked(name)
            val folded = !locked && isToolNameFolded(name, config)
            ToolFoldingUiEntry(
                name = name,
                localRemark = orbisLocalToolRemark(name),
                isLockedDirect = locked,
                isFolded = if (enabled) folded else folded,
            )
        }
}

/** Collects known tools for an assistant from the latest live receipt, enabled MCP servers, and built-in catalog. */
internal fun collectAssistantFoldableToolNames(
    assistant: Assistant,
    settings: Settings,
    receipt: AgentCatalogReceipt?,
): List<String> = buildSet {
    val recorded = receipt?.fullNames.orEmpty().ifEmpty { receipt?.names.orEmpty() }
    addAll(recorded)
    addAll(ORBIS_LOCAL_TOOL_REMARKS.keys)
    // Include currently bound & enabled MCP server tools using their real mcp__<server>__<tool> names
    // without inventing any descriptions.
    val boundServerIds = assistant.mcpServers
    for (server in settings.mcpServers) {
        if (!server.commonOptions.enable || server.id !in boundServerIds) continue
        val serverName = server.commonOptions.name
        for (tool in server.commonOptions.tools) {
            if (tool.enable) {
                add("mcp__${serverName}__${tool.name}")
            }
        }
    }
    addAll(assistant.orbisToolFolding.foldedTools)
    addAll(assistant.orbisToolFolding.pinnedDirectTools)
}.toList()

/** Receipts and saved overrides can use either name. Only the current MCP schema establishes a binding. */
internal fun collectAssistantLockedDirectNames(assistant: Assistant, settings: Settings): Set<String> = buildSet {
    for ((_, serverName, tool) in mcpToolsForAssistant(settings, assistant)) {
        if (!hasStExecutionBinding(tool.inputSchema, tool.name)) continue
        val original = "mcp__${serverName}__${tool.name}"
        add(original)
        add(mcpModelName(original))
    }
}

@Composable
internal fun OrbisToolFoldingManagerDialog(
    assistant: Assistant,
    settings: Settings,
    busy: Boolean = false,
    onSave: (enabled: Boolean, config: OrbisToolFoldingConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val ownerId = assistant.id.toString()
    val receipt = remember(ownerId) {
        runCatching {
            catalogPrefs(context).getString(ownerId, null)
                ?.let { Json { ignoreUnknownKeys = true }.decodeFromString<AgentCatalogReceipt>(it) }
        }.getOrNull()
    }
    val allToolNames = remember(assistant.id, assistant.mcpServers, assistant.orbisToolFolding, settings.mcpServers, receipt) {
        collectAssistantFoldableToolNames(assistant, settings, receipt)
    }
    val lockedDirectNames = remember(assistant.mcpServers, settings.mcpServers) {
        collectAssistantLockedDirectNames(assistant, settings)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        OrbisToolFoldingManagerContent(
            assistantName = assistant.name,
            toolNames = allToolNames,
            lockedDirectNames = lockedDirectNames,
            enabled = assistant.orbisDeferredToolsEnabled,
            config = assistant.orbisToolFolding,
            busy = busy,
            onSave = onSave,
            onDismiss = onDismiss,
        )
    }
}

@Composable
internal fun OrbisToolFoldingManagerContent(
    assistantName: String,
    toolNames: List<String>,
    enabled: Boolean,
    config: OrbisToolFoldingConfig,
    busy: Boolean = false,
    lockedDirectNames: Set<String> = emptySet(),
    onSave: (enabled: Boolean, config: OrbisToolFoldingConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    // 0 = 全部, 1 = 已折叠, 2 = 直出, 3 = 本地工具, 4 = MCP/外接
    var filterTab by remember { mutableIntStateOf(0) }

    val entries = remember(toolNames, enabled, config, lockedDirectNames) {
        buildToolFoldingUiEntries(toolNames, enabled, config, lockedDirectNames)
    }
    val foldedCount = remember(entries) { entries.count { it.isFolded } }
    val directCount = remember(entries) { entries.count { !it.isFolded } }

    val filtered = remember(entries, query, filterTab) {
        val q = query.trim()
        entries.filter { entry ->
            val tabOk = when (filterTab) {
                1 -> entry.isFolded
                2 -> !entry.isFolded
                3 -> entry.localRemark != null
                4 -> entry.localRemark == null
                else -> true
            }
            val queryOk = q.isEmpty() ||
                entry.name.contains(q, ignoreCase = true) ||
                (entry.localRemark?.contains(q, ignoreCase = true) == true)
            tabOk && queryOk
        }
    }

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .testTag("orbis-tool-folding-dialog"),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("工具折叠与精简", style = MaterialTheme.typography.titleLarge)
                    Text(
                        text = assistantName.ifBlank { "当前助手" },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onDismiss) { Text("完成") }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("orbis-tool-folding-list"),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item(key = "controls") {
                    Card(
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("启用工具折叠", style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        text = "勾选的工具收纳进按需入口 orbis_tool_call，不勾选的默认直出；下一轮生效。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = enabled,
                                    enabled = !busy,
                                    onCheckedChange = { next -> onSave(next, config) },
                                    modifier = Modifier.testTag("orbis-folding-enable-switch"),
                                )
                            }

                            HorizontalDivider()

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("全部精简（未折叠工具只发名称与一句话定义）", style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        text = "未折叠直出工具只发工具名、一句话定义与精简参数，不发长详情；已折叠工具保持折叠，可随时按需查全参。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = config.compactDirectDescriptions,
                                    enabled = !busy,
                                    onCheckedChange = { next ->
                                        onSave(enabled, config.copy(compactDirectDescriptions = next))
                                    },
                                    modifier = Modifier.testTag("orbis-folding-compact-switch"),
                                )
                            }

                            HorizontalDivider()

                            Text(
                                text = "快捷方案（AI 可用 orbis_tool_folding 执行完全相同的操作）",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = {
                                        val (next, _) = applyToolFoldingUpdate(
                                            current = OrbisToolFoldingSnapshot(enabled, config),
                                            allToolNames = toolNames,
                                            lockedDirectNames = lockedDirectNames,
                                            preset = "default",
                                        )
                                        onSave(next.enabled, next.config)
                                    },
                                    modifier = Modifier.testTag("orbis-folding-preset-default"),
                                ) { Text("一键默认折叠") }
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = {
                                        val (next, _) = applyToolFoldingUpdate(
                                            current = OrbisToolFoldingSnapshot(enabled, config),
                                            allToolNames = toolNames,
                                            lockedDirectNames = lockedDirectNames,
                                            preset = "all_direct",
                                        )
                                        onSave(next.enabled, next.config)
                                    },
                                    modifier = Modifier.testTag("orbis-folding-preset-direct"),
                                ) { Text("全部展开直出") }
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = {
                                        val (next, _) = applyToolFoldingUpdate(
                                            current = OrbisToolFoldingSnapshot(enabled, config),
                                            allToolNames = toolNames,
                                            lockedDirectNames = lockedDirectNames,
                                            preset = "fold_all",
                                        )
                                        onSave(next.enabled, next.config)
                                    },
                                    modifier = Modifier.testTag("orbis-folding-preset-all"),
                                ) { Text("除必需外全折叠") }
                            }
                        }
                    }
                }

                item(key = "filter") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = if (enabled) {
                                "共 ${entries.size} 项工具 · 直出 $directCount 项 · 已勾选折叠 $foldedCount 项"
                            } else {
                                "折叠总开关当前关闭（下方可提前勾选，开启折叠或全部精简后生效；共 ${entries.size} 项）"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.testTag("orbis-folding-summary"),
                        )
                        Text(
                            text = "说明：仅 Orbis 本地工具附中文短备注；MCP 与外接插件只显示原工具名，不擅自解释含义。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it.take(80) },
                            label = { Text("搜索工具名或本地备注") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("orbis-folding-search"),
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            val tabs = listOf(
                                "全部 (${entries.size})",
                                "已折叠 ($foldedCount)",
                                "直出 ($directCount)",
                                "本地工具",
                                "MCP/外接",
                            )
                            tabs.forEachIndexed { idx, label ->
                                FilterChip(
                                    selected = filterTab == idx,
                                    onClick = { filterTab = idx },
                                    label = { Text(label) },
                                    modifier = Modifier.testTag("orbis-folding-tab-$idx"),
                                )
                            }
                        }
                    }
                }

                if (filtered.isEmpty()) {
                    item(key = "empty") {
                        Text(
                            text = "没有匹配的工具项。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 16.dp),
                        )
                    }
                } else {
                    items(filtered, key = { it.name }) { entry ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLowest,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !busy && !entry.isLockedDirect) {
                                    val nextConfig = toggleToolFoldingInConfig(config, entry.name, fold = !entry.isFolded)
                                    val nextEnabled = if (!entry.isFolded && !enabled) true else enabled
                                    onSave(nextEnabled, nextConfig)
                                }
                                .testTag("orbis-folding-item-${entry.name}"),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Checkbox(
                                    checked = entry.isFolded,
                                    enabled = !busy && !entry.isLockedDirect,
                                    onCheckedChange = { checked ->
                                        val nextConfig = toggleToolFoldingInConfig(config, entry.name, fold = checked)
                                        val nextEnabled = if (checked && !enabled) true else enabled
                                        onSave(nextEnabled, nextConfig)
                                    },
                                    modifier = Modifier.testTag("orbis-folding-check-${entry.name}"),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    if (entry.localRemark != null) {
                                        Text(
                                            text = entry.localRemark,
                                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = entry.name,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    } else {
                                        // MCP & external tools: strictly raw name only, never invent explanations.
                                        Text(
                                            text = entry.name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Text(
                                    text = when {
                                        entry.name in lockedDirectNames -> "绑定直出"
                                        entry.isLockedDirect -> "系统必需"
                                        entry.isFolded -> "已折叠"
                                        else -> "直出"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = when {
                                        entry.isLockedDirect -> MaterialTheme.colorScheme.outline
                                        entry.isFolded -> MaterialTheme.colorScheme.tertiary
                                        else -> MaterialTheme.colorScheme.primary
                                    },
                                )
                            }
                        }
                    }
                }
                item(key = "spacer") { Spacer(Modifier.height(16.dp)) }
            }
        }
    }
}

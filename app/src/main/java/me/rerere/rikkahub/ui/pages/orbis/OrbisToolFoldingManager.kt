package me.rerere.rikkahub.ui.pages.orbis

import android.content.SharedPreferences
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
import androidx.compose.runtime.DisposableEffect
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
import me.rerere.rikkahub.data.ai.mcp.StMemoryImageProtocol
import me.rerere.rikkahub.data.ai.mcp.mcpModelName
import me.rerere.rikkahub.data.ai.tools.mcpToolsForAssistant
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.OrbisToolFoldingConfig
import me.rerere.rikkahub.data.orbis.agentwork.AgentCatalogReceipt
import me.rerere.rikkahub.data.orbis.agentwork.ORBIS_LOCAL_TOOL_REMARKS
import me.rerere.rikkahub.data.orbis.agentwork.ORBIS_TOOL_FOLDING_OVERRIDE_LIMIT
import me.rerere.rikkahub.data.orbis.agentwork.applyToolFoldingUpdate
import me.rerere.rikkahub.data.orbis.agentwork.OrbisToolFoldingSnapshot
import me.rerere.rikkahub.data.orbis.agentwork.catalogPrefs
import me.rerere.rikkahub.data.orbis.agentwork.hasStExecutionBinding
import me.rerere.rikkahub.data.orbis.agentwork.isSystemRequiredDirectToolName
import me.rerere.rikkahub.data.orbis.agentwork.isToolNameFolded
import me.rerere.rikkahub.data.orbis.agentwork.orbisLocalToolRemark
import me.rerere.rikkahub.data.orbis.agentwork.toggleToolFoldingInConfig
import me.rerere.rikkahub.data.orbis.agentwork.toolFoldingOverrideLimitViolation

private val toolFoldingCatalogJson = Json { ignoreUnknownKeys = true }

internal data class ToolFoldingUiEntry(
    val name: String,
    /** Short Chinese remark strictly for built-in Orbis local tools; null for MCP/external tools. */
    val localRemark: String?,
    val isLockedDirect: Boolean,
    /** Effective runtime folded state (always false while master switch `enabled` is off). */
    val isFolded: Boolean,
    /** Saved/preselected checkbox state (takes effect once `enabled` is turned on). */
    val isSelectedToFold: Boolean = isFolded,
    /** Model-facing alias or equivalent identities that map to the same live tool. */
    val aliases: Set<String> = emptySet(),
    /** Whether this lock comes from ST execution binding rather than a built-in required tool. */
    val isBindingLocked: Boolean = false,
)

internal data class AssistantToolFoldingUiModel(
    val toolNames: List<String>,
    val lockedDirectNames: Set<String>,
    val aliasGroups: Map<String, Set<String>>,
    val approvalLabels: Map<String, String>,
    /** True when built from the assistant's latest live generation receipt (excludes unenabled local tools). */
    val hasRecentCatalog: Boolean = false,
    /** Out-of-receipt tools (built-in local tools, live MCP tools not in the receipt, and out-of-receipt saved overrides); available for pre-configuration without consuming fold_all quota or active counts. */
    val preconfigurableLocalToolNames: List<String> = emptyList(),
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
    extraAliasesByName: Map<String, Set<String>> = emptyMap(),
    approvalLabelsByName: Map<String, String> = emptyMap(),
): List<ToolFoldingUiEntry> {
    fun equivalents(name: String): Set<String> = buildSet {
        add(name)
        val computed = mcpModelName(name)
        if (computed != name) add(computed)
        extraAliasesByName[name]?.let(::addAll)
    }
    fun isBindingLocked(name: String) = equivalents(name).any { it in lockedDirectNames }
    fun isLocked(name: String) = equivalents(name).any { it in lockedDirectNames || isSystemRequiredDirectToolName(it) }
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
            val equiv = equivalents(name)
            val bindingLocked = isBindingLocked(name)
            val locked = bindingLocked || equiv.any(::isSystemRequiredDirectToolName)
            val selectedToFold = !locked && isToolNameFolded(
                toolName = name,
                config = config,
                originalMcpName = null,
                approvalLabel = approvalLabelsByName[name],
                extraAliases = equiv,
            )
            ToolFoldingUiEntry(
                name = name,
                localRemark = orbisLocalToolRemark(name),
                isLockedDirect = locked,
                isFolded = enabled && selectedToFold,
                isSelectedToFold = selectedToFold,
                aliases = equiv,
                isBindingLocked = bindingLocked,
            )
        }
}

/**
 * Builds canonical UI metadata aligned with `ChatToolFactory` + `partitionDeferredTools`:
 * - Uses the exact same bound MCP filter (`mcpToolsForAssistant`, excluding plugin-owned & host-only upload tools)
 * - Collapses hashed `mcpModelName` aliases from receipts/overrides onto their readable live `mcp__<server>__<tool>` name
 * - Preserves `aliasGroups` and `approvalLabels` (`"MCP $serverName · ${tool.name}"`) so UI matches runtime folding 1:1.
 */
internal fun collectAssistantToolFoldingModel(
    assistant: Assistant,
    settings: Settings,
    receipt: AgentCatalogReceipt?,
): AssistantToolFoldingUiModel {
    val aliasToRaw = linkedMapOf<String, String>()
    val aliasGroups = linkedMapOf<String, Set<String>>()
    val approvalLabels = linkedMapOf<String, String>()
    val lockedDirect = linkedSetOf<String>()
    val liveMcpRawNames = linkedSetOf<String>()

    for ((_, serverName, tool) in mcpToolsForAssistant(settings, assistant)) {
        if (StMemoryImageProtocol.isHostUploadTool(tool)) continue
        val raw = "mcp__${serverName}__${tool.name}"
        val alias = mcpModelName(raw)
        val group = if (alias == raw) setOf(raw) else setOf(raw, alias)
        liveMcpRawNames += raw
        approvalLabels[raw] = "MCP $serverName · ${tool.name}"
        if (alias != raw) {
            aliasToRaw[alias] = raw
            aliasGroups[raw] = group
            aliasGroups[alias] = group
            approvalLabels[alias] = "MCP $serverName · ${tool.name}"
        }
        if (hasStExecutionBinding(tool.inputSchema, tool.name)) {
            lockedDirect += raw
            lockedDirect += alias
        }
    }

    fun canonical(name: String): String = aliasToRaw[name] ?: name

    val recorded = receipt?.fullNames.orEmpty()
        .ifEmpty { receipt?.names.orEmpty() }
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    val hasRecentCatalog = recorded.isNotEmpty()
    val savedOverrides = buildSet {
        assistant.orbisToolFolding.foldedTools
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { add(canonical(it)) }
        assistant.orbisToolFolding.pinnedDirectTools
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { add(canonical(it)) }
    }
    val activeNames = buildSet {
        if (hasRecentCatalog) {
            // Strictly the canonicalized deduplicated receipt catalog: out-of-receipt overrides
            // and live MCP tools stay in preconfigurable so saving a preselection never inflates
            // active counts or fold_all quota.
            recorded.forEach { add(canonical(it)) }
        } else {
            // No generation receipt yet: show live MCP + built-in local catalog + saved overrides for pre-configuration.
            addAll(ORBIS_LOCAL_TOOL_REMARKS.keys)
            addAll(liveMcpRawNames)
            addAll(savedOverrides)
        }
    }
    val preconfigurable = if (hasRecentCatalog) {
        buildSet {
            addAll(ORBIS_LOCAL_TOOL_REMARKS.keys)
            addAll(liveMcpRawNames)
            addAll(savedOverrides)
        }.filterNot { it in activeNames }.sorted()
    } else {
        emptyList()
    }

    return AssistantToolFoldingUiModel(
        toolNames = activeNames.toList(),
        lockedDirectNames = lockedDirect,
        aliasGroups = aliasGroups,
        approvalLabels = approvalLabels,
        hasRecentCatalog = hasRecentCatalog,
        preconfigurableLocalToolNames = preconfigurable,
    )
}

/** Collects known tools for an assistant from the latest live receipt, enabled MCP servers, and built-in catalog. */
internal fun collectAssistantFoldableToolNames(
    assistant: Assistant,
    settings: Settings,
    receipt: AgentCatalogReceipt?,
): List<String> = collectAssistantToolFoldingModel(assistant, settings, receipt).toolNames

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
    var catalogVersion by remember(ownerId) { mutableIntStateOf(0) }
    DisposableEffect(context, ownerId) {
        val prefs = catalogPrefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changedKey ->
            if (changedKey == null || changedKey == ownerId) {
                catalogVersion++
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val receipt = remember(ownerId, catalogVersion, assistant.mcpServers, assistant.orbisToolFolding, settings.mcpServers) {
        runCatching {
            catalogPrefs(context).getString(ownerId, null)
                ?.let { toolFoldingCatalogJson.decodeFromString<AgentCatalogReceipt>(it) }
        }.getOrNull()
    }
    val model = remember(assistant.id, assistant.mcpServers, assistant.orbisToolFolding, settings.mcpServers, receipt) {
        collectAssistantToolFoldingModel(assistant, settings, receipt)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        OrbisToolFoldingManagerContent(
            assistantName = assistant.name,
            toolNames = model.toolNames,
            lockedDirectNames = model.lockedDirectNames,
            extraAliasesByName = model.aliasGroups,
            approvalLabelsByName = model.approvalLabels,
            hasRecentCatalog = model.hasRecentCatalog,
            preconfigurableLocalToolNames = model.preconfigurableLocalToolNames,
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
    extraAliasesByName: Map<String, Set<String>> = emptyMap(),
    approvalLabelsByName: Map<String, String> = emptyMap(),
    hasRecentCatalog: Boolean = false,
    preconfigurableLocalToolNames: List<String> = emptyList(),
    onSave: (enabled: Boolean, config: OrbisToolFoldingConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    // 0 = 全部, 1 = 已折叠/已预选, 2 = 直出, 3 = 本地工具, 4 = MCP/外接
    var filterTab by remember { mutableIntStateOf(0) }
    var limitError by remember(enabled, config) { mutableStateOf<String?>(null) }
    var showPreconfigurable by remember { mutableStateOf(false) }

    fun saveIfWithinLimit(nextEnabled: Boolean, nextConfig: OrbisToolFoldingConfig) {
        val violation = toolFoldingOverrideLimitViolation(nextConfig)
        if (violation != null) {
            limitError = "单组折叠/直出覆盖列表最多保存 $ORBIS_TOOL_FOLDING_OVERRIDE_LIMIT 项（本次需保存 ${violation.second} 项），未截断也未保存；建议改用「一键默认折叠」后再微调。"
            return
        }
        limitError = null
        onSave(nextEnabled, nextConfig)
    }

    fun toggleEntry(entry: ToolFoldingUiEntry, targetFold: Boolean) {
        if (busy || entry.isLockedDirect) return
        val nextConfig = toggleToolFoldingInConfig(
            config = config,
            toolName = entry.name,
            fold = targetFold,
            extraAliases = entry.aliases,
        )
        // Preserve master switch state consistently across row click and checkbox toggle.
        saveIfWithinLimit(enabled, nextConfig)
    }

    val effectiveActive = enabled && hasRecentCatalog
    val entries = remember(toolNames, effectiveActive, config, lockedDirectNames, extraAliasesByName, approvalLabelsByName) {
        buildToolFoldingUiEntries(
            toolNames = toolNames,
            enabled = effectiveActive,
            config = config,
            lockedDirectNames = lockedDirectNames,
            extraAliasesByName = extraAliasesByName,
            approvalLabelsByName = approvalLabelsByName,
        )
    }
    val preconfigurableEntries = remember(
        preconfigurableLocalToolNames,
        config,
        lockedDirectNames,
        extraAliasesByName,
        approvalLabelsByName,
    ) {
        buildToolFoldingUiEntries(
            toolNames = preconfigurableLocalToolNames,
            enabled = false,
            config = config,
            lockedDirectNames = lockedDirectNames,
            extraAliasesByName = extraAliasesByName,
            approvalLabelsByName = approvalLabelsByName,
        )
    }
    val foldedCount = remember(entries) { entries.count { it.isFolded } }
    val selectedFoldCount = remember(entries) { entries.count { it.isSelectedToFold } }
    val preDirectCount = remember(entries, selectedFoldCount) { entries.size - selectedFoldCount }
    val directCount = remember(entries) { entries.count { !it.isFolded } }

    val filtered = remember(entries, query, filterTab, enabled, hasRecentCatalog) {
        val q = query.trim()
        entries.filter { entry ->
            val tabOk = when (filterTab) {
                1 -> if (hasRecentCatalog && enabled) entry.isFolded else entry.isSelectedToFold
                2 -> if (!hasRecentCatalog && enabled) !entry.isSelectedToFold else !entry.isFolded
                3 -> entry.localRemark != null
                4 -> entry.localRemark == null
                else -> true
            }
            val queryOk = q.isEmpty() ||
                entry.name.contains(q, ignoreCase = true) ||
                entry.aliases.any { it.contains(q, ignoreCase = true) } ||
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
                                            aliasGroups = extraAliasesByName,
                                            preset = "fold_all",
                                        )
                                        saveIfWithinLimit(next.enabled, next.config)
                                    },
                                    modifier = Modifier.testTag("orbis-folding-preset-all"),
                                ) { Text("除必需外全折叠") }
                            }
                            limitError?.let { err ->
                                Text(
                                    text = err,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.testTag("orbis-folding-limit-error"),
                                )
                            }
                        }
                    }
                }

                item(key = "filter") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val scopeLabel = if (hasRecentCatalog) "最近一次对话目录" else "可预配置目录（尚无对话回执）"
                        Text(
                            text = when {
                                hasRecentCatalog && enabled ->
                                    "$scopeLabel · 共 ${entries.size} 项工具 · 直出 $directCount 项 · 已生效折叠 $foldedCount 项"
                                !hasRecentCatalog && enabled ->
                                    "$scopeLabel · 共 ${entries.size} 项工具 · 预选直出 $preDirectCount 项 · 预选折叠 $selectedFoldCount 项（对话产生回执后按实际目录生效统计）"
                                hasRecentCatalog ->
                                    "$scopeLabel · 折叠总开关当前关闭（运行时全部直出，实际已折叠 0 项；下方已预选 $selectedFoldCount 项，开启「启用工具折叠」后生效；「全部精简」仅精简直出说明，不会折叠工具；共 ${entries.size} 项）"
                                else ->
                                    "$scopeLabel · 折叠总开关当前关闭（运行时全部直出，实际已折叠 0 项；下方预选折叠 $selectedFoldCount 项 · 预选直出 $preDirectCount 项，开启「启用工具折叠」并对话后生效；「全部精简」仅精简直出说明，不会折叠工具；共 ${entries.size} 项）"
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
                                when {
                                    hasRecentCatalog && enabled -> "已折叠 ($foldedCount)"
                                    !hasRecentCatalog -> "预选折叠 ($selectedFoldCount)"
                                    else -> "已预选 ($selectedFoldCount)"
                                },
                                when {
                                    hasRecentCatalog && enabled -> "直出 ($directCount)"
                                    !hasRecentCatalog && enabled -> "预选直出 ($preDirectCount)"
                                    else -> "全部直出 ($directCount)"
                                },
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
                                    toggleEntry(entry, targetFold = !entry.isSelectedToFold)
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
                                    checked = entry.isSelectedToFold,
                                    enabled = !busy && !entry.isLockedDirect,
                                    onCheckedChange = { checked ->
                                        toggleEntry(entry, targetFold = checked)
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
                                        entry.isBindingLocked -> "绑定直出"
                                        entry.isLockedDirect -> "系统必需"
                                        entry.isFolded -> "已折叠"
                                        !hasRecentCatalog && enabled && entry.isSelectedToFold -> "预选折叠"
                                        !hasRecentCatalog && enabled -> "预选直出"
                                        entry.isSelectedToFold -> "直出（已预选）"
                                        else -> "直出"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = when {
                                        entry.isLockedDirect -> MaterialTheme.colorScheme.outline
                                        entry.isFolded -> MaterialTheme.colorScheme.tertiary
                                        entry.isSelectedToFold -> MaterialTheme.colorScheme.onSurfaceVariant
                                        else -> MaterialTheme.colorScheme.primary
                                    },
                                )
                            }
                        }
                    }
                }
                if (preconfigurableEntries.isNotEmpty()) {
                    item(key = "preconfigurable-toggle") {
                        TextButton(
                            onClick = { showPreconfigurable = !showPreconfigurable },
                            modifier = Modifier.testTag("orbis-folding-preconfigurable-toggle"),
                        ) {
                            Text(
                                if (showPreconfigurable) {
                                    "收起未在最近对话出现的预配置项（${preconfigurableEntries.size} 项）"
                                } else {
                                    "展开未在最近对话出现的预配置项（${preconfigurableEntries.size} 项，不计入生效统计与全折叠）"
                                },
                            )
                        }
                    }
                    if (showPreconfigurable) {
                        val q = query.trim()
                        val filteredPre = preconfigurableEntries.filter { entry ->
                            q.isEmpty() ||
                                entry.name.contains(q, ignoreCase = true) ||
                                entry.aliases.any { it.contains(q, ignoreCase = true) } ||
                                (entry.localRemark?.contains(q, ignoreCase = true) == true)
                        }
                        items(filteredPre, key = { "pre:${it.name}" }) { entry ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !busy && !entry.isLockedDirect) {
                                        toggleEntry(entry, targetFold = !entry.isSelectedToFold)
                                    }
                                    .testTag("orbis-folding-pre-item-${entry.name}"),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Checkbox(
                                        checked = entry.isSelectedToFold,
                                        enabled = !busy && !entry.isLockedDirect,
                                        onCheckedChange = { checked -> toggleEntry(entry, targetFold = checked) },
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        if (entry.localRemark != null) {
                                            Text(entry.localRemark, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(entry.name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        } else {
                                            Text(entry.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    Text(
                                        text = when {
                                            entry.isBindingLocked -> "绑定直出"
                                            entry.isLockedDirect -> "系统必需"
                                            entry.isSelectedToFold -> "预选折叠"
                                            else -> "未在目录·预配置"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.outline,
                                    )
                                }
                            }
                        }
                    }
                }
                item(key = "spacer") { Spacer(Modifier.height(16.dp)) }
            }
        }
    }
}
